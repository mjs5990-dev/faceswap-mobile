package kr.moon.faceswap.ai

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.providers.NNAPIFlags
import java.io.Closeable
import java.io.File
import java.nio.FloatBuffer
import java.util.EnumSet

/** 모델 입출력 정보(이름·모양). 모양이 모르는 값이면 -1. */
data class TensorInfo(val name: String, val shape: LongArray) {
    val lastDim: Long get() = shape.lastOrNull() ?: -1L
    val firstDim: Long get() = shape.firstOrNull() ?: -1L
    fun label(): String = name + shape.joinToString(prefix = "[", postfix = "]")
}

/** NCHW 등 임의 모양의 float32 텐서. */
class FloatTensor(val data: FloatArray, val shape: LongArray) {
    val size: Int get() = data.size
    fun shapeLabel(): String = shape.joinToString(prefix = "[", postfix = "]")
}

/** 모델을 열지 못했을 때(용량 부족·손상 등) — 사용자에게 그대로 보여 줄 수 있는 문구를 담는다. */
class ModelOpenException(message: String, cause: Throwable? = null) : IllegalStateException(message, cause)

/** 추론 가속 장치. 큰 모델은 NNAPI 파티션이 메모리를 크게 잡아 XNNPACK/CPU 만 쓴다. */
enum class Accelerator(val label: String) {
    NNAPI("NNAPI"),
    XNNPACK("XNNPACK"),
    CPU("CPU"),
}

/**
 * 기기별 추론 튜닝값.
 *
 * - 스레드: big.LITTLE 폰에서 코어를 전부 쓰면 작은 코어가 큰 코어를 기다리게 되어 오히려 느리다.
 *   4~6개가 실측상 가장 안정적이다(스냅드래곤 8코어 기준 5).
 * - 가속: 검출/인식(17MB·174MB)은 NNAPI → XNNPACK → CPU 순으로 시도하고,
 *   합성(554MB)은 NNAPI 파티션 메모리 폭발 위험이 있어 XNNPACK → CPU 만 시도한다.
 *   어느 단계든 예외가 나면 조용히 다음 단계로 내려간다(기기별 호환성).
 */
object EngineTuning {

    fun isAndroid(): Boolean =
        System.getProperty("java.vm.name")?.contains("Dalvik", ignoreCase = true) == true

    fun threads(cores: Int = Runtime.getRuntime().availableProcessors()): Int = when {
        cores <= 2 -> 1
        cores <= 4 -> 2
        cores <= 6 -> 4
        cores <= 8 -> 5
        else -> 6
    }

    fun plan(bigModel: Boolean, preferNnapi: Boolean = true): List<Accelerator> {
        if (!isAndroid()) return listOf(Accelerator.CPU)
        val preferred = if (preferNnapi && !bigModel) Accelerator.NNAPI else Accelerator.XNNPACK
        val order = ArrayList<Accelerator>()
        order.add(preferred)
        // NNAPI 가 안 되면 XNNPACK, XNNPACK 도 안 되면 CPU
        if (preferred != Accelerator.XNNPACK) order.add(Accelerator.XNNPACK)
        order.add(Accelerator.CPU)
        return order
    }

    fun summary(threads: Int, accelerator: Accelerator, allOpt: Boolean): String =
        "${accelerator.label} · ${threads}스레드 · ${if (allOpt) "ALL_OPT" else "BASIC_OPT"}"
}

/**
 * 추론 세션 추상화 — 앱에서는 ONNX Runtime(안드로이드), 테스트에서는
 * 같은 인터페이스의 대역(stub)을 써서 파이프라인을 검증할 수 있게 한다.
 */
interface OnnxModel : Closeable {
    val inputNames: List<String>
    val inputs: List<TensorInfo>
    val outputs: List<TensorInfo>
    fun run(inputs: Map<String, FloatTensor>): Map<String, FloatTensor>
    fun describe(): String

    /** 실제로 쓰인 가속기 이름(테스트 대역은 기본 CPU). */
    val acceleratorLabel: String get() = "CPU"
}

/**
 * ONNX Runtime 안드로이드 구현 — v2.2 속도 개선판.
 *
 * - `OptLevel.ALL_OPT` + 코어 수 기반 intra-op 스레드(4~6) + XNNPACK/NNAPI(가능한 기기만)
 * - 세션을 열 때 가속기 후보를 차례로 시도하고, 실패하면 조용히 CPU 로 내려간다.
 * - 출력 버퍼를 이름별로 재사용해 프레임마다 200KB 안팎의 쓰레기를 만들지 않는다.
 */
class OrtModel(
    private val file: File,
    intraThreads: Int = EngineTuning.threads(),
    private val onLog: (String) -> Unit = {},
    preferNnapi: Boolean = true,
    allOpt: Boolean = true,
) : OnnxModel {

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val bigModel: Boolean = file.length() > 200L * 1024 * 1024

    private class Opened(
        val session: OrtSession,
        val options: OrtSession.SessionOptions,
        val accelerator: Accelerator,
        val threads: Int,
        val allOpt: Boolean,
    )

    private val opened: Opened = openWithFallback(intraThreads.coerceIn(1, 8), preferNnapi, allOpt)

    private val session: OrtSession get() = opened.session

    override val acceleratorLabel: String
        get() = EngineTuning.summary(opened.threads, opened.accelerator, opened.allOpt)

    /** 이름별 출력 버퍼 재사용 — 반환 배열은 다음 run 에서 덮어써진다(오래 들고 있지 말 것). */
    private val outputCache = HashMap<String, FloatArray>()

    private fun openWithFallback(requestedThreads: Int, preferNnapi: Boolean, allOpt: Boolean): Opened {
        var last: Throwable? = null
        for (accel in EngineTuning.plan(bigModel, preferNnapi)) {
            val attempt = buildAttempt(requestedThreads, lean = false, accel = accel, allOpt = allOpt)
            try {
                val session = env.createSession(file.absolutePath, attempt.options)
                onLog(
                    "모델 열기: ${file.name} · " +
                        EngineTuning.summary(requestedThreads, attempt.accelerator, allOpt),
                )
                return Opened(session, attempt.options, attempt.accelerator, requestedThreads, allOpt)
            } catch (t: Throwable) {
                last = t
                onLog("${accel.label} 로 열기 실패(${t.message}) — 다음 가속으로")
                quiet { attempt.options.close() }
            }
        }
        // 마지막 안전망: 스레드 1 + 메모리 절약 + 최적화 최소 (554MB 모델이 메모리에 안 들어갈 때)
        val lean = buildAttempt(1, lean = true, accel = Accelerator.CPU, allOpt = false)
        try {
            val session = env.createSession(file.absolutePath, lean.options)
            onLog("모델 열기(절약 모드): ${file.name} · CPU · 1스레드 · BASIC_OPT")
            return Opened(session, lean.options, Accelerator.CPU, 1, false)
        } catch (t: Throwable) {
            quiet { lean.options.close() }
            throw ModelOpenException(
                "AI 모델 파일을 열 수 없습니다(${file.name}, ${file.length() / (1024 * 1024)}MB). " +
                    "메모리를 확보하거나 모델을 다시 받아 주세요.",
                last ?: t,
            )
        }
    }

    private class Attempt(val accelerator: Accelerator, val options: OrtSession.SessionOptions)

    private fun buildAttempt(threads: Int, lean: Boolean, accel: Accelerator, allOpt: Boolean): Attempt {
        val options = OrtSession.SessionOptions()
        options.setIntraOpNumThreads(if (lean) 1 else threads.coerceIn(1, 8))
        options.setInterOpNumThreads(1)
        options.setOptimizationLevel(
            if (allOpt) OrtSession.SessionOptions.OptLevel.ALL_OPT
            else OrtSession.SessionOptions.OptLevel.BASIC_OPT,
        )
        val applied = when (accel) {
            Accelerator.NNAPI -> tryAdd {
                // CPU_DISABLED 는 NNAPI 가 모르는 연산에서 실패하므로 쓰지 않는다(자동 폴백 유지).
                options.addNnapi(EnumSet.of(NNAPIFlags.USE_FP16))
            }
            Accelerator.XNNPACK -> tryAdd {
                options.addXnnpack(
                    mapOf(
                        "intra_op_num_threads" to threads.coerceIn(1, 8).toString(),
                        "enable_cpu_mem_arena" to "1",
                    ),
                )
            }
            Accelerator.CPU -> true
        }
        if (lean) {
            quiet { options.setCPUArenaAllocator(false) }
            quiet { options.setMemoryPatternOptimization(false) }
        }
        return Attempt(if (applied) accel else Accelerator.CPU, options)
    }

    private inline fun tryAdd(block: () -> Unit): Boolean = try {
        block()
        true
    } catch (ignored: Throwable) {
        // 이 기기의 ORT 빌드에 해당 EP 가 없거나 등록에 실패 — CPU 로 계속한다.
        false
    }

    private inline fun quiet(block: () -> Unit) {
        try {
            block()
        } catch (ignored: Throwable) {
        }
    }

    override val inputNames: List<String> = session.inputNames.toList()

    override val inputs: List<TensorInfo> = inputNames.map { name ->
        // 주의: 여기서 쓰는 것은 ONNX Runtime 의 TensorInfo(ai.onnxruntime.TensorInfo)다.
        // (같은 이름의 이 파일 클래스로 캐스팅하면 항상 null 이 되어 모양이 전부 사라진다)
        val info = session.inputInfo[name]?.info as? ai.onnxruntime.TensorInfo
        TensorInfo(name, info?.shape ?: LongArray(0))
    }

    override val outputs: List<TensorInfo> = session.outputNames.map { name ->
        val info = session.outputInfo[name]?.info as? ai.onnxruntime.TensorInfo
        TensorInfo(name, info?.shape ?: LongArray(0))
    }

    init {
        onLog("모델 정보: ${file.name} · 입력 ${inputs.map { it.label() }} · 출력 ${outputs.map { it.label() }}")
    }

    override fun run(inputs: Map<String, FloatTensor>): Map<String, FloatTensor> {
        val feed = HashMap<String, OnnxTensor>()
        try {
            for ((name, tensor) in inputs) {
                require(tensor.size > 0) { "빈 텐서: $name" }
                feed[name] = OnnxTensor.createTensor(env, FloatBuffer.wrap(tensor.data), tensor.shape)
            }
            // 결과(Result)와 출력 텐서는 반드시 닫는다 — 안 닫으면 native 메모리가 남아 프레임마다 샌다.
            val result = session.run(feed)
            try {
                val out = LinkedHashMap<String, FloatTensor>()
                val it = result.iterator()
                while (it.hasNext()) {
                    val entry = it.next()
                    val value = entry.value
                    if (value is OnnxTensor) {
                        val buffer = value.floatBuffer
                        val size = buffer.remaining()
                        var arr = outputCache[entry.key]
                        if (arr == null || arr.size != size) {
                            arr = FloatArray(size)
                            outputCache[entry.key] = arr
                        }
                        buffer.get(arr)
                        out[entry.key] = FloatTensor(arr, value.info.shape)
                    }
                }
                return out
            } finally {
                result.close()
            }
        } finally {
            for (t in feed.values) {
                try {
                    t.close()
                } catch (ignored: Throwable) {
                }
            }
        }
    }

    override fun describe(): String = "${file.name} (${file.length() / (1024 * 1024)}MB)"

    override fun close() {
        try {
            session.close()
        } catch (ignored: Throwable) {
        }
        try {
            opened.options.close()
        } catch (ignored: Throwable) {
        }
    }
}

/** 테스트 대역 — 준비된 함수로 출력 텐서를 만든다. */
class StubModel(
    override val inputs: List<TensorInfo>,
    override val outputs: List<TensorInfo>,
    private val body: (Map<String, FloatTensor>) -> Map<String, FloatTensor>,
) : OnnxModel {
    override val inputNames: List<String> get() = inputs.map { it.name }
    override fun run(inputs: Map<String, FloatTensor>): Map<String, FloatTensor> = body(inputs)
    override fun describe(): String = "stub"
    override fun close() {}
}
