package kr.moon.faceswap.ai

import kr.moon.faceswap.core.Boxes
import kr.moon.faceswap.core.ColorTransfer
import kr.moon.faceswap.core.Composite
import kr.moon.faceswap.core.DetectCadence
import kr.moon.faceswap.core.FaceAlign
import kr.moon.faceswap.core.FaceMask
import kr.moon.faceswap.core.FacePose
import kr.moon.faceswap.core.FloatImage
import kr.moon.faceswap.core.Sharpen
import kr.moon.faceswap.core.SheetBlend
import kr.moon.faceswap.core.SheetSplit
import kr.moon.faceswap.core.SwapOptions
import kr.moon.faceswap.core.TargetFace
import kr.moon.faceswap.core.Warp
import java.io.Closeable
import java.io.File
import kotlin.math.min
import kotlin.math.sqrt

/** 이미 닫힌 엔진을 쓰려 할 때 — native 크래시 대신 이 예외로 알린다. */
class EngineClosedException : IllegalStateException("AI 엔진이 이미 닫혔습니다 — 다시 열어 주세요")

/** 사진에서 뽑은 소스 얼굴 — 임베딩과 합성용 latent(행렬 곱 결과). */
class SourceFace(
    val embedding: FloatArray,
    val latent: FloatArray,
    val faces: Int,
    val faceWidth: Int,
    val faceHeight: Int,
    val rollDeg: Float,
    val preview: IntArray,
    val previewWidth: Int,
    val previewHeight: Int,
)

/**
 * 캐릭터 시트 한 칸(메모리 표현) — 고개 각도와 그 각도의 임베딩/latent.
 * [kr.moon.faceswap.core.SheetSlot] 에서 저장용 썸네일을 뺀 합성용 값만 들고 있다.
 */
class SheetFace(
    val id: String,
    val yaw: Float,
    val embedding: FloatArray,
    val latent: FloatArray,
)

/** 시트 이미지 1장에서 찾아낸 얼굴 하나 — 슬롯으로 등록할 값 + 미리보기. */
class ExtractedFace(
    val embedding: FloatArray,
    val latent: FloatArray,
    val yaw: Float,
    val argb: IntArray,
    val width: Int,
    val height: Int,
    val score: Float,
    val box: IntArray,
    val detected: Boolean,
) {
    fun yawLabel(): String = if (detected) FacePose.label(yaw) else "분할"
}

/** 프레임 한 장 처리 결과. */
data class SwapStats(
    val faces: Int,
    val painted: Int,
    val inferred: Boolean,
    val detectMs: Long = 0,
    val inferMs: Long = 0,
    val detected: Boolean = true,
)

/** 영상 파이프라인이 쓰는 프레임 합성기 인터페이스. */
interface FrameSwapper {
    fun swap(argb: IntArray, width: Int, height: Int): SwapStats
    fun reset()
}

/**
 * AI 딥페이크 엔진.
 *
 * 원본 영상 프레임 → SCRFD(det_10g)로 얼굴+5점 랜드마크 → ArcFace 템플릿 정렬 → inswapper_128
 * 추론 → 색감·페더링 보정 → 역변환 합성. 매 프레임 새로 합성하므로 표정·입 모양·고개
 * 움직임이 원본 인물을 따라간다.
 *
 * v2.2 — 캐릭터 시트:
 *  - [setSheet] 로 각도별 얼굴(임베딩·latent·yaw)을 등록하면, 프레임 얼굴의 yaw 에 맞춰
 *    가까운 각도에 큰 가중치를 준 블렌드 latent 를 inswapper 에 넘긴다(프레임 간 EMA).
 *  - [extractSheetFaces] 로 시트 이미지 1장에서 얼굴 여러 개를 한 번에 뽑는다.
 *
 * v2.2 — 속도:
 *  - 검출을 [SwapOptions.detectEvery] 프레임마다만 돌리고 사이 프레임은 상자를 재사용
 *    (얼굴이 크게 움직이면 즉시 재검출).
 *  - 검출 입력을 [SwapOptions.detectSize](320/640) 로 조절.
 *  - 소스 임베딩은 등록 때 한 번만 계산하고 프레임 루프에서는 절대 다시 계산하지 않는다.
 */
class FaceEngine(
    private val openDetector: () -> OnnxModel,
    private val openRecognizer: () -> OnnxModel,
    private val openSwapper: () -> OnnxModel,
    private val emapProvider: () -> FloatArray?,
    private val log: (String) -> Unit = {},
) : FrameSwapper, Closeable {

    private var detector: ScrfdDetector? = null
    private var recognizer: OnnxModel? = null
    private var swapper: OnnxModel? = null
    private var emap: FloatArray? = null
    private var swapInputTarget = "target"
    private var swapInputSource = "source"

    private var latent: FloatArray? = null
    private var sourceEmbedding: FloatArray? = null

    // ---------- 캐릭터 시트 ----------
    private var sheet: List<SheetFace> = emptyList()
    private var sheetYaws = FloatArray(0)
    private var sheetVectors: List<FloatArray> = emptyList()
    private var prevBlend: FloatArray? = null

    // ---------- 검출 간격/움직임 감시 ----------
    private var lastSig: IntArray? = null

    private var lastFake: FloatImage? = null
    private var frameCounter = 0
    private var cachedDets = emptyList<Detection>()

    @Volatile
    private var closed = false

    var loaded: Boolean = false
        private set

    var loadMs: Long = 0
        private set

    var providerLabel: String = "폰 CPU (ONNX Runtime)"
        private set

    /** 합성 모델이 실제로 쓴 가속기(있으면 화면에 표시). */
    @Volatile
    var acceleratorLabel: String = ""

    /**
     * 엔진을 연다 — **검출 모델(17MB)만** 먼저 연다.
     *
     * v2.0 은 이 자리에서 세 모델을 한꺼번에 열었다(검출 17 + 인식 174 + 합성 554 = 745MB).
     * 폰에서는 그 순간부터 이 프로세스가 메모리 회수 1순위가 되어, 오래 걸리는 합성 도중
     * 조용히 죽었다. 그래서 인식 모델은 사진을 고를 때, 합성 모델은 첫 합성 때 열고,
     * 둘은 동시에 들고 있지 않는다(피크 745MB → 570MB).
     */
    fun load() {
        if (loaded) return
        if (closed) throw EngineClosedException()
        val t0 = System.currentTimeMillis()
        log("AI 모델 여는 중…")
        val detModel = openDetector()
        detector = ScrfdDetector(detModel)
        acceleratorLabel = detModel.acceleratorLabel
        emap = emapProvider() ?: throw IllegalStateException(
            "합성 모델에서 변환 행렬(emap 512×512)을 읽지 못했습니다. 모델 파일을 다시 받아 주세요.",
        )
        loadMs = System.currentTimeMillis() - t0
        loaded = true
        log("AI 검출 모델 준비 완료 (${loadMs / 1000.0}초 · ${detModel.acceleratorLabel}) — 인식·합성 모델은 필요할 때 엽니다")
    }

    /** 합성 모델(554MB)을 연다 — 인식 모델(174MB)은 먼저 내려 메모리를 비운다. */
    @Synchronized
    private fun swapperOrOpen(): OnnxModel {
        swapper?.let { return it }
        if (closed) throw EngineClosedException()
        releaseRecognizer()
        val t0 = System.currentTimeMillis()
        log("AI 합성 모델 여는 중… (554MB)")
        val model = openSwapper()
        val names = model.inputNames
        // 이름으로 고른다 — Set 순서에 기대면 target/source 가 뒤바뀌어 매 프레임 실패한다.
        swapInputTarget = names.firstOrNull { it.equals("target", ignoreCase = true) }
            ?: names.getOrElse(0) { "target" }
        swapInputSource = names.firstOrNull { it.equals("source", ignoreCase = true) }
            ?: names.getOrElse(1) { "source" }
        acceleratorLabel = model.acceleratorLabel
        swapper = model
        log("AI 합성 모델 준비 완료 (${(System.currentTimeMillis() - t0) / 1000.0}초 · ${model.acceleratorLabel})")
        return model
    }

    // ---------- 캐릭터 시트 ----------

    /**
     * 시트 얼굴들을 등록한다(각도 매칭용). 빈 목록이면 단일 사진 모드로 돌아간다.
     * 임베딩만 넘어와도 되고, 미리 계산한 latent 가 있으면 그대로 쓴다(프레임 루프에서 재계산 금지).
     */
    @Synchronized
    fun setSheet(faces: List<SheetFace>) {
        sheet = faces.take(6)
        sheetYaws = FloatArray(sheet.size) { sheet[it].yaw }
        sheetVectors = sheet.map { face ->
            if (face.latent.size == 512) face.latent else project(face.embedding)
        }
        prevBlend = null
        log("캐릭터 시트 등록: ${sheet.size}칸 (${FacePose.summary(sheetYaws)})")
    }

    fun sheetSize(): Int = sheet.size

    fun sheetYaws(): FloatArray = sheetYaws.copyOf()

    /** 시트에 담긴 모든 임베딩의 평균(정면 대체용·표시용). */
    private fun sheetMean(): FloatArray? {
        if (sheetVectors.isEmpty()) return null
        val out = FloatArray(512)
        for (v in sheetVectors) for (i in 0 until min(512, v.size)) out[i] += v[i] / sheetVectors.size
        return SheetBlend.l2(out)
    }

    /**
     * 이 각도에 쓸 source latent.
     * 시트가 없으면 단일 사진 latent. 있으면 가우시안 가중 블렌드 + EMA(튐 방지).
     */
    @Synchronized
    fun latentForYaw(yaw: Float): FloatArray? {
        if (sheet.isEmpty()) return latent
        val instant = if (options.sheetBlend) {
            SheetBlend.blendForYaw(yaw, sheetYaws, sheetVectors)
        } else {
            var best = 0
            var bestD = Float.MAX_VALUE
            for (i in sheetYaws.indices) {
                val d = kotlin.math.abs(sheetYaws[i] - yaw)
                if (d < bestD) {
                    bestD = d
                    best = i
                }
            }
            sheetVectors[best]
        }
        if (instant.isEmpty()) return latent ?: sheetMean()
        val smoothed = SheetBlend.ema(prevBlend, instant, SheetBlend.EMA_ALPHA)
        prevBlend = smoothed
        return smoothed
    }

    // ---------- 소스 얼굴 ----------

    /** 사진(ARGB)에서 소스 얼굴을 뽑는다. 얼굴이 없으면 null. (단일 사진 모드) */
    @Synchronized
    fun sourceFace(argb: IntArray, width: Int, height: Int): SourceFace? {
        ensureLoaded()
        val det = detector ?: return null
        val dets = det.detect(argb, width, height)
        if (dets.isEmpty()) return null
        val pick = dets.maxByOrNull { it.area } ?: return null
        val cropToFrame = FaceAlign.cropToFrame(pick.kps, 112)
        val crop = Warp.fromArgb(argb, width, height, cropToFrame, 112, 112)
        val embedding = embed(crop)
        val latentVec = project(embedding)
        this.sourceEmbedding = embedding
        this.latent = latentVec
        val pad = 0.25f
        val fw = pick.x2 - pick.x1
        val fh = pick.y2 - pick.y1
        val cx1 = (pick.x1 - fw * pad).toInt().coerceIn(0, width - 1)
        val cy1 = (pick.y1 - fh * pad).toInt().coerceIn(0, height - 1)
        val cx2 = (pick.x2 + fw * pad).toInt().coerceIn(cx1 + 1, width)
        val cy2 = (pick.y2 + fh * pad).toInt().coerceIn(cy1 + 1, height)
        val pw = cx2 - cx1
        val ph = cy2 - cy1
        val preview = IntArray(pw * ph)
        for (y in 0 until ph) {
            System.arraycopy(argb, (cy1 + y) * width + cx1, preview, y * pw, pw)
        }
        // 영상 처리 동안에는 인식 모델(174MB)을 내려 메모리를 아낀다.
        releaseRecognizer()
        return SourceFace(
            embedding = embedding,
            latent = latentVec,
            faces = dets.size,
            faceWidth = (pick.x2 - pick.x1).toInt(),
            faceHeight = (pick.y2 - pick.y1).toInt(),
            rollDeg = FaceAlign.rollDegrees(pick.kps),
            preview = preview,
            previewWidth = pw,
            previewHeight = ph,
        )
    }

    /**
     * 시트 이미지 1장에서 **모든 얼굴**을 찾아 슬롯용 값으로 뽑는다(자동 분할).
     * 신뢰도×크기 순으로 최대 [maxFaces]개. 얼굴을 못 찾으면 빈 목록.
     *
     * 인식 모델은 이 호출 안에서만 열고 닫는다(영상 처리 중 메모리 확보).
     */
    @Synchronized
    fun extractSheetFaces(
        argb: IntArray,
        width: Int,
        height: Int,
        maxFaces: Int = 6,
        detectSize: Int = 640,
    ): List<ExtractedFace> {
        ensureLoaded()
        val det = detector ?: return emptyList()
        if (width <= 0 || height <= 0) return emptyList()
        val dets = det.detect(argb, width, height, maxFaces * 3, detectSize)
        if (dets.isEmpty()) return emptyList()
        val picked = dets.sortedByDescending { it.area * it.score }.take(maxFaces.coerceIn(1, 6))
        val out = ArrayList<ExtractedFace>(picked.size)
        try {
            for (d in picked) out.add(faceFromDetection(argb, width, height, d))
        } finally {
            releaseRecognizer()
        }
        return out
    }

    /**
     * 한 영역(격자로 자른 칸 등)에서 얼굴 하나를 뽑는다.
     * 검출이 안 되면 **영역 전체를 얼굴로 간주**해 등록한다(수동 분할 폴백, yaw 0).
     */
    @Synchronized
    fun extractRegion(
        argb: IntArray,
        width: Int,
        height: Int,
        detectSize: Int = 640,
    ): ExtractedFace? {
        ensureLoaded()
        if (width <= 0 || height <= 0 || argb.isEmpty()) return null
        try {
            val det = detector
            val best = det?.detect(argb, width, height, 1, detectSize)?.maxByOrNull { it.area }
            return if (best != null) faceFromDetection(argb, width, height, best) else fallbackFace(argb, width, height)
        } finally {
            releaseRecognizer()
        }
    }

    /**
     * 수동 격자 분할 — 시트 이미지를 [cells] 로 잘라 각 칸마다 얼굴 하나씩 뽑는다.
     * 인식 모델은 이 호출 안에서 한 번만 열고 모두 처리한 뒤 닫는다(칸마다 174MB 를 다시 열지 않는다).
     */
    @Synchronized
    fun extractGrid(
        argb: IntArray,
        width: Int,
        height: Int,
        cells: List<kr.moon.faceswap.core.IntRect>,
        detectSize: Int = 640,
        maxFaces: Int = 6,
    ): List<ExtractedFace> {
        ensureLoaded()
        if (width <= 0 || height <= 0 || argb.isEmpty()) return emptyList()
        val out = ArrayList<ExtractedFace>(cells.size)
        try {
            for (cell in cells.take(maxFaces)) {
                val rect = cell.clampTo(width, height)
                if (rect.width <= 0 || rect.height <= 0) continue
                val crop = SheetSplit.crop(argb, width, height, rect)
                if (crop.isEmpty()) continue
                val best = detector?.detect(crop, rect.width, rect.height, 1, detectSize)
                    ?.maxByOrNull { it.area }
                out.add(
                    if (best != null) faceFromDetection(crop, rect.width, rect.height, best)
                    else fallbackFace(crop, rect.width, rect.height),
                )
            }
        } finally {
            releaseRecognizer()
        }
        return out
    }

    private fun faceFromDetection(argb: IntArray, width: Int, height: Int, d: Detection): ExtractedFace {
        val cropToFrame = FaceAlign.cropToFrame(d.kps, 112)
        val crop = Warp.fromArgb(argb, width, height, cropToFrame, 112, 112)
        val embedding = embed(crop)
        val latentVec = project(embedding)
        val box = IntRectOf(d, width, height)
        val thumbRect = SheetSplit.withMargin(box, width, height, 0.22f)
        val thumb = SheetSplit.thumb(
            SheetSplit.crop(argb, width, height, thumbRect),
            thumbRect.width,
            thumbRect.height,
            180,
        )
        return ExtractedFace(
            embedding = embedding,
            latent = latentVec,
            yaw = FacePose.yaw(d.kps),
            argb = thumb.first,
            width = thumb.second,
            height = thumb.third,
            score = d.score,
            box = intArrayOf(box.left, box.top, box.right, box.bottom),
            detected = true,
        )
    }

    /** 검출 실패한 영역 — 정사각으로 가운데를 잘라 112 로 줄여 임베딩(정면 가정). */
    private fun fallbackFace(argb: IntArray, width: Int, height: Int): ExtractedFace {
        val side = min(width, height)
        val left = (width - side) / 2
        val top = (height - side) / 2
        val scale = 112f / side
        val crop = Warp.fromArgb(
            argb,
            width,
            height,
            kr.moon.faceswap.core.Affine(scale, 0f, -left * scale, 0f, scale, -top * scale),
            112,
            112,
        )
        val embedding = embed(crop)
        val latentVec = project(embedding)
        val thumb = SheetSplit.thumb(argb, width, height, 180)
        return ExtractedFace(
            embedding = embedding,
            latent = latentVec,
            yaw = 0f,
            argb = thumb.first,
            width = thumb.second,
            height = thumb.third,
            score = 0f,
            box = intArrayOf(left, top, left + side, top + side),
            detected = false,
        )
    }

    private fun IntRectOf(d: Detection, width: Int, height: Int): kr.moon.faceswap.core.IntRect =
        kr.moon.faceswap.core.IntRect(
            d.x1.toInt().coerceIn(0, width - 1),
            d.y1.toInt().coerceIn(0, height - 1),
            d.x2.toInt().coerceIn(1, width),
            d.y2.toInt().coerceIn(1, height),
        )
    /** 인식 모델을 닫아 메모리를 확보한다(다음 사진 선택 때 다시 연다). */
    @Synchronized
    fun releaseRecognizer() {
        try {
            recognizer?.close()
        } catch (ignored: Throwable) {
        }
        recognizer = null
    }

    @Synchronized
    private fun recognizerOrOpen(): OnnxModel {
        recognizer?.let { return it }
        if (closed) throw EngineClosedException()
        return openRecognizer().also { recognizer = it }
    }

    /** 112 정렬 크롭 → 정규화된 512 임베딩. */
    @Synchronized
    fun embed(crop112: FloatImage): FloatArray {
        val rec = recognizerOrOpen()
        val input = rec.inputs.firstOrNull()?.name ?: throw IllegalStateException("인식 모델 입력 없음")
        val blob = toBlob(crop112, 127.5f, 1f / 127.5f)
        val out = rec.run(mapOf(input to FloatTensor(blob, longArrayOf(1, 3, 112, 112))))
        val raw = out.values.first().data
        var norm = 0.0
        for (v in raw) norm += v.toDouble() * v
        norm = sqrt(norm) + 1e-6
        val res = FloatArray(raw.size)
        for (i in raw.indices) res[i] = (raw[i] / norm).toFloat()
        return res
    }

    /** 임베딩 @ emap → 정규화된 latent(1×512). */
    fun project(embedding: FloatArray): FloatArray {
        val map = emap ?: throw IllegalStateException("emap 이 없습니다")
        val n = 512
        val out = FloatArray(n)
        for (j in 0 until n) {
            var acc = 0.0
            for (i in 0 until n) {
                acc += embedding[i].toDouble() * map[i * n + j]
            }
            out[j] = acc.toFloat()
        }
        var norm = 0.0
        for (v in out) norm += v.toDouble() * v
        norm = sqrt(norm) + 1e-6
        for (i in out.indices) out[i] = (out[i] / norm).toFloat()
        return out
    }

    /** 영상 파이프라인이 쓰는 설정(대상 얼굴·페더링·프레임 간격·검출 크기). */
    @Volatile
    var options: SwapOptions = SwapOptions()

    /** 한 프레임 합성. 얼굴이 없으면 아무 것도 바꾸지 않는다. */
    override fun swap(argb: IntArray, width: Int, height: Int): SwapStats = swap(argb, width, height, options)

    @Synchronized
    fun swap(argb: IntArray, width: Int, height: Int, opts: SwapOptions): SwapStats {
        ensureLoaded()
        val options = opts
        val sheetActive = sheet.isNotEmpty()
        val single = latent
        if (!sheetActive && single == null) return SwapStats(0, 0, false)
        val det = detector ?: return SwapStats(0, 0, false)
        val frameIndex = frameCounter++

        // ---- 검출: 간격 + 움직임 감시 ----
        val t0 = System.nanoTime()
        val sig = DetectCadence.signature(argb, width, height, cachedBox(options.target))
        val needDetect = cachedDets.isEmpty() ||
            DetectCadence.needsRedetect(frameIndex, options.detectEvery, lastSig, sig)
        val dets: List<Detection>
        val detectMs: Long
        if (needDetect) {
            dets = det.detect(argb, width, height, 0, options.detectSize)
            detectMs = (System.nanoTime() - t0) / 1_000_000
            cachedDets = dets
            lastSig = DetectCadence.signature(argb, width, height, cachedBoxOf(dets, options.target))
        } else {
            dets = cachedDets
            detectMs = 0
        }
        if (dets.isEmpty()) {
            cachedDets = emptyList()
            lastFake = null
            return SwapStats(0, 0, false, detectMs, 0, needDetect)
        }
        if (!needDetect) cachedDets = dets

        val runInference = options.frameStep.step <= 1 || frameIndex % options.frameStep.step == 0
        val reuse = lastFake
        if (!runInference && reuse != null) {
            // 직전 합성 얼굴을 지금 위치에 맞춰 다시 얹는다(빠른 모드).
            var painted = 0
            for (d in choose(dets, options.target)) {
                val cropToFrame = FaceAlign.cropToFrame(d.kps, 128)
                painted += Composite.blend(argb, width, height, reuse, FaceMask.forSize(128), cropToFrame)
            }
            return SwapStats(dets.size, painted, false, detectMs, 0, needDetect)
        }
        var inferTotal = 0L
        var painted = 0
        var inferredFace: FloatImage? = null
        for (d in choose(dets, options.target)) {
            val vec = if (sheetActive || single == null) {
                latentForYaw(FacePose.yaw(d.kps)) ?: single ?: continue
            } else {
                single
            }
            val cropToFrame = FaceAlign.cropToFrame(d.kps, 128)
            val crop = Warp.fromArgb(argb, width, height, cropToFrame, 128, 128)
            val t1 = System.nanoTime()
            var fake = inferSwap(crop, vec)
            inferTotal += (System.nanoTime() - t1) / 1_000_000
            val mask = FaceMask.forSize(128)
            if (options.feather && options.colorfix) {
                fake = ColorTransfer.transfer(fake, crop, mask, 0.85f)
            }
            if (options.sharpen) {
                fake = Sharpen.unsharp(fake)
            }
            val alpha = if (options.feather) mask else hardMask(mask)
            painted += Composite.blend(argb, width, height, fake, alpha, cropToFrame)
            if (inferredFace == null) inferredFace = fake
        }
        lastFake = inferredFace
        return SwapStats(dets.size, painted, true, detectMs, inferTotal, needDetect)
    }

    /** 방금 쓴 얼굴 상자(움직임 감시 기준). */
    private fun cachedBox(target: TargetFace): FloatArray? = cachedBoxOf(cachedDets, target)

    private fun cachedBoxOf(dets: List<Detection>, target: TargetFace): FloatArray? {
        val d = choose(dets, target).firstOrNull() ?: return null
        return floatArrayOf(d.x1, d.y1, d.x2, d.y2)
    }

    private fun hardMask(soft: FloatArray): FloatArray {
        val out = FloatArray(soft.size)
        for (i in soft.indices) out[i] = if (soft[i] > 0.5f) 1f else 0f
        return out
    }

    /** inswapper 1회 추론 → 128×128 합성 얼굴. */
    @Synchronized
    fun inferSwap(crop128: FloatImage, latentVec: FloatArray): FloatImage {
        val swap = swapperOrOpen()
        val blob = toBlob(crop128, 0f, 1f / 255f)
        val out = swap.run(
            mapOf(
                swapInputTarget to FloatTensor(blob, longArrayOf(1, 3, 128, 128)),
                swapInputSource to FloatTensor(latentVec.copyOf(), longArrayOf(1, 512)),
            ),
        )
        val tensor = out[swap.outputs.firstOrNull()?.name] ?: out.values.first()
        val data = tensor.data
        val plane = 128 * 128
        val img = FloatImage.zeros(128, 128)
        for (i in 0 until plane) {
            img.r[i] = (data.getOrElse(i) { 0f } * 255f).coerceIn(0f, 255f)
            img.g[i] = (data.getOrElse(plane + i) { 0f } * 255f).coerceIn(0f, 255f)
            img.b[i] = (data.getOrElse(plane * 2 + i) { 0f } * 255f).coerceIn(0f, 255f)
        }
        return img
    }

    /** 대상 얼굴 고르기. */
    fun choose(dets: List<Detection>, target: TargetFace): List<Detection> = when (target) {
        TargetFace.ALL -> dets
        TargetFace.LARGEST -> listOfNotNull(dets.maxByOrNull { it.area })
        TargetFace.CENTER -> {
            if (dets.isEmpty()) emptyList() else {
                var sumX = 0f
                var sumY = 0f
                for (d in dets) {
                    sumX += d.centerX()
                    sumY += d.centerY()
                }
                val mx = sumX / dets.size
                val my = sumY / dets.size
                listOf(dets.minByOrNull { Boxes.distTo(it.centerX(), it.centerY(), mx, my) }!!)
            }
        }
    }

    /** float 이미지 → NCHW blob. (v - mean) * scale, RGB 순서. */
    fun toBlob(img: FloatImage, mean: Float, scale: Float): FloatArray {
        val plane = img.w * img.h
        val out = FloatArray(plane * 3)
        for (i in 0 until plane) {
            out[i] = (img.r[i] - mean) * scale
            out[plane + i] = (img.g[i] - mean) * scale
            out[plane * 2 + i] = (img.b[i] - mean) * scale
        }
        return out
    }

    @Synchronized
    override fun reset() {
        frameCounter = 0
        lastFake = null
        cachedDets = emptyList()
        lastSig = null
        prevBlend = null
    }

    /** 현재까지 감지된 얼굴(미리보기·테스트용). */
    fun lastDetections(): List<Detection> = cachedDets

    fun hasSource(): Boolean = latent != null || sheet.isNotEmpty()

    fun sourceEmbedding(): FloatArray? = sourceEmbedding

    private fun ensureLoaded() {
        if (closed) throw EngineClosedException()
        if (!loaded) load()
    }

    /** 닫힌 엔진을 다시 쓰면 native 크래시 대신 이 예외가 난다. */
    val isClosed: Boolean get() = closed

    /**
     * 엔진을 닫는다. **@Synchronized** 라서 진행 중인 swap/embed 가 끝난 뒤에 닫힌다.
     * (v2.0 은 동기화 없이 닫아, 다른 스레드가 해제된 세션을 건드려 앱이 그대로 죽었다)
     */
    @Synchronized
    override fun close() {
        closed = true
        try {
            recognizer?.close()
        } catch (ignored: Throwable) {
        }
        try {
            swapper?.close()
        } catch (ignored: Throwable) {
        }
        recognizer = null
        swapper = null
        detector = null
        loaded = false
    }

    companion object {
        /** 파일 경로로 엔진을 만든다(앱에서 쓰는 기본 경로).
         *
         * @param allOpt ALL_OPT 최적화. 그래프 최적화는 이득이 크지만 554MB 모델을 열 때
         *   일시적으로 메모리를 더 쓴다 — 메모리가 빠듯한 기기에서는 false 로 내린다
         *   (v2.1 의 "되다가 사라짐"을 다시 만들지 않기 위함).
         */
        fun fromFiles(
            det: File,
            rec: File,
            swapFile: File,
            intraThreads: Int = EngineTuning.threads(),
            allOpt: Boolean = true,
            log: (String) -> Unit = {},
        ): FaceEngine = FaceEngine(
            openDetector = {
                if (!det.exists()) throw IllegalStateException("검출 모델이 없습니다: ${det.name}")
                OrtModel(det, intraThreads, log, allOpt = allOpt)
            },
            openRecognizer = {
                if (!rec.exists()) throw IllegalStateException("인식 모델이 없습니다: ${rec.name}")
                OrtModel(rec, intraThreads, log, allOpt = allOpt)
            },
            openSwapper = {
                if (!swapFile.exists()) throw IllegalStateException("합성 모델이 없습니다: ${swapFile.name}")
                // 554MB 합성 모델은 NNAPI 파티션이 메모리를 크게 잡는다 — XNNPACK/CPU 로.
                OrtModel(swapFile, intraThreads, log, preferNnapi = false, allOpt = allOpt)
            },
            emapProvider = { OnnxProto.readEmap(swapFile) },
            log = log,
        )
    }
}
