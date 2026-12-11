package kr.moon.faceswap

import kr.moon.faceswap.ai.EngineClosedException
import kr.moon.faceswap.ai.FaceEngine
import kr.moon.faceswap.ai.FloatTensor
import kr.moon.faceswap.ai.ScrfdDetector
import kr.moon.faceswap.ai.StubModel
import kr.moon.faceswap.ai.TensorInfo
import kr.moon.faceswap.core.FloatImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Collections
import kotlin.concurrent.thread

/**
 * 엔진 수명 검증 — v2.0 의 '되다가 앱이 사라짐'의 핵심 원인 두 가지를 고정한다.
 *  1) 액티비티가 사라질 때 진행 중인 추론을 무시하고 모델을 닫아 native 크래시
 *     → 이제 close() 는 진행 중인 추론이 끝날 때까지 기다리고, 닫힌 뒤 쓰면 예외로 알린다.
 *  2) 세 모델(745MB)을 한꺼번에 열어 메모리 부족
 *     → 검출만 먼저 열고, 인식·합성은 필요할 때 하나씩(동시에 두 개는 들지 않는다).
 */
class EngineLifecycleTest {

    private val opened = Collections.synchronizedList(ArrayList<String>())
    private val closedNames = Collections.synchronizedList(ArrayList<String>())

    private fun detectorStub(capture: MutableList<FloatArray>? = null): StubModel = StubModel(
        inputs = listOf(TensorInfo("input.1", longArrayOf(1, 3, 640, 640))),
        outputs = listOf(
            TensorInfo("s8", longArrayOf(12800, 1)),
            TensorInfo("s16", longArrayOf(3200, 1)),
            TensorInfo("s32", longArrayOf(800, 1)),
            TensorInfo("b8", longArrayOf(12800, 4)),
            TensorInfo("b16", longArrayOf(3200, 4)),
            TensorInfo("b32", longArrayOf(800, 4)),
            TensorInfo("k8", longArrayOf(12800, 10)),
            TensorInfo("k16", longArrayOf(3200, 10)),
            TensorInfo("k32", longArrayOf(800, 10)),
        ),
    ) { inputs ->
        capture?.add(inputs["input.1"]!!.data)
        val cells = mapOf(8 to 12800, 16 to 3200, 32 to 800)
        val out = LinkedHashMap<String, FloatTensor>()
        for ((stride, n) in cells) {
            out["s$stride"] = FloatTensor(FloatArray(n), longArrayOf(n.toLong(), 1))
            out["b$stride"] = FloatTensor(FloatArray(n * 4), longArrayOf(n.toLong(), 4))
            out["k$stride"] = FloatTensor(FloatArray(n * 10), longArrayOf(n.toLong(), 10))
        }
        out
    }

    private fun recStub(): StubModel = StubModel(
        inputs = listOf(TensorInfo("input.1", longArrayOf(1, 3, 112, 112))),
        outputs = listOf(TensorInfo("683", longArrayOf(1, 512))),
    ) {
        mapOf("683" to FloatTensor(FloatArray(512) { 0.25f }, longArrayOf(1, 512)))
    }

    private fun swapStub(delayMs: Long = 0L): StubModel = StubModel(
        inputs = listOf(
            TensorInfo("target", longArrayOf(1, 3, 128, 128)),
            TensorInfo("source", longArrayOf(1, 512)),
        ),
        outputs = listOf(TensorInfo("output", longArrayOf(1, 3, 128, 128))),
    ) {
        if (delayMs > 0) Thread.sleep(delayMs)
        mapOf("output" to FloatTensor(FloatArray(3 * 128 * 128) { 0.5f }, longArrayOf(1, 3, 128, 128)))
    }

    private fun tracked(name: String, model: StubModel): kr.moon.faceswap.ai.OnnxModel = object : kr.moon.faceswap.ai.OnnxModel {
        override val inputs = model.inputs
        override val outputs = model.outputs
        override val inputNames = model.inputNames
        override fun run(inputs: Map<String, FloatTensor>) = model.run(inputs)
        override fun describe() = name
        override fun close() {
            closedNames.add(name)
        }
    }

    private fun engine(delayMs: Long = 0L, capture: MutableList<FloatArray>? = null): FaceEngine = FaceEngine(
        openDetector = { opened.add("det"); tracked("det", detectorStub(capture)) },
        openRecognizer = { opened.add("rec"); tracked("rec", recStub()) },
        openSwapper = { opened.add("swap"); tracked("swap", swapStub(delayMs)) },
        emapProvider = { identityEmap() },
    )

    private fun identityEmap(): FloatArray {
        val m = FloatArray(512 * 512)
        for (i in 0 until 512) m[i * 512 + i] = 1f
        return m
    }

    @Test
    fun loadOpensOnlyTheDetector() {
        val e = engine()
        e.load()
        assertEquals("v2.0 은 여기서 745MB 를 다 열었다", listOf("det"), opened.toList())
        assertTrue(e.loaded)
    }

    @Test
    fun recognizerAndSwapperOpenLazilyAndNeverTogether() {
        val e = engine()
        e.load()
        e.embed(FloatImage.zeros(112, 112))
        assertTrue("사진 처리 때 인식 모델", opened.contains("rec"))
        assertFalse("아직 합성 모델은 열지 않는다", opened.contains("swap"))

        e.inferSwap(FloatImage.zeros(128, 128), FloatArray(512) { 0.1f })
        assertTrue("첫 합성 때 합성 모델", opened.contains("swap"))
        assertTrue("합성을 열며 인식 모델(174MB)은 내린다", closedNames.contains("rec"))
    }

    @Test
    fun closedEngineThrowsInsteadOfNativeCrash() {
        val e = engine()
        e.load()
        e.close()
        assertTrue(e.isClosed)
        assertFalse(e.loaded)
        try {
            e.swap(IntArray(64 * 64), 64, 64)
            fail("닫힌 엔진 사용은 예외로 알려야 한다")
        } catch (expected: EngineClosedException) {
            assertTrue(expected.message!!.contains("닫혔"))
        }
        try {
            e.sourceFace(IntArray(32 * 32), 32, 32)
            fail("닫힌 엔진에서 사진 처리도 예외")
        } catch (expected: EngineClosedException) {
        }
        try {
            e.inferSwap(FloatImage.zeros(128, 128), FloatArray(512))
            fail("닫힌 엔진에서 합성도 예외")
        } catch (expected: EngineClosedException) {
        }
    }

    @Test
    fun closeWaitsForInFlightInference() {
        val e = engine(delayMs = 250)
        e.load()
        e.inferSwap(FloatImage.zeros(128, 128), FloatArray(512) { 0.1f }) // 모델을 미리 열어 둔다
        val started = System.currentTimeMillis()
        val worker = thread(name = "test-swap") {
            e.inferSwap(FloatImage.zeros(128, 128), FloatArray(512) { 0.1f })
        }
        Thread.sleep(60)
        e.close() // 진행 중인 추론이 끝날 때까지 기다린다
        val waited = System.currentTimeMillis() - started
        worker.join(2_000)
        assertFalse("추론 스레드가 끝났다", worker.isAlive)
        assertTrue("닫기는 추론을 기다린다(기다린 시간 ${waited}ms)", waited >= 150)
        assertTrue(e.isClosed)
    }

    @Test
    fun detectorReusesItsBlobBuffer() {
        val capture = ArrayList<FloatArray>()
        val det = ScrfdDetector(detectorStub(capture))
        val frame = IntArray(96 * 96) { 0xFF404040.toInt() }
        det.detect(frame, 96, 96)
        det.detect(frame, 96, 96)
        assertEquals(2, capture.size)
        assertSame("프레임마다 4.9MB 를 새로 만들지 않는다", capture[0], capture[1])

        // toBlob 은 밖에서 쓰는 값이라 매번 새 배열을 준다(재사용하면 다른 결과를 덮어쓴다).
        val a = det.toBlob(frame, 96, 96).first
        val b = det.toBlob(frame, 96, 96).first
        assertFalse(a === b)
    }

    @Test
    fun engineWithoutFaceReturnsNull() {
        val e = engine()
        e.load()
        val face = e.sourceFace(IntArray(96 * 96) { 0xFF404040.toInt() }, 96, 96)
        assertNull("얼굴이 없으면 null(예외 아님)", face)
        assertFalse(e.hasSource())
    }
}
