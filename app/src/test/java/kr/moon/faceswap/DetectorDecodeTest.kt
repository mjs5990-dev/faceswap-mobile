package kr.moon.faceswap

import kr.moon.faceswap.ai.FloatTensor
import kr.moon.faceswap.ai.ScrfdDetector
import kr.moon.faceswap.ai.StubModel
import kr.moon.faceswap.ai.TensorInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** SCRFD 후처리(앵커·distance2bbox/kps·NMS·스케일 복원)와 전처리(blob) 검증. */
class DetectorDecodeTest {

    private fun stub(): StubModel = StubModel(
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
    ) { emptyMap() }

    private fun outputs(
        scores: Map<Int, Float>,
        boxes: Map<Int, FloatArray> = emptyMap(),
        kps: Map<Int, FloatArray> = emptyMap(),
    ): Map<String, FloatTensor> {
        val s = FloatArray(12800)
        val b = FloatArray(12800 * 4)
        val k = FloatArray(12800 * 10)
        for ((i, v) in scores) s[i] = v
        for ((i, arr) in boxes) for (j in 0 until 4) b[i * 4 + j] = arr[j]
        for ((i, arr) in kps) for (j in 0 until 10) k[i * 10 + j] = arr[j]
        return mapOf(
            "s8" to FloatTensor(s, longArrayOf(12800, 1)),
            "s16" to FloatTensor(FloatArray(3200), longArrayOf(3200, 1)),
            "s32" to FloatTensor(FloatArray(800), longArrayOf(800, 1)),
            "b8" to FloatTensor(b, longArrayOf(12800, 4)),
            "b16" to FloatTensor(FloatArray(3200 * 4), longArrayOf(3200, 4)),
            "b32" to FloatTensor(FloatArray(800 * 4), longArrayOf(800, 4)),
            "k8" to FloatTensor(k, longArrayOf(12800, 10)),
            "k16" to FloatTensor(FloatArray(3200 * 10), longArrayOf(3200, 10)),
            "k32" to FloatTensor(FloatArray(800 * 10), longArrayOf(800, 10)),
        )
    }

    @Test
    fun emptyWhenNoScorePassesThreshold() {
        val det = ScrfdDetector(stub())
        assertTrue(det.decode(outputs(emptyMap()), 1f).isEmpty())
    }

    @Test
    fun decodesBoxAndLandmarksFromAnchors() {
        // 앵커 (y=10, x=20, anchor0) → 인덱스 (10*80+20)*2
        val idx = (10 * 80 + 20) * 2
        val cx = 20f * 8f
        val cy = 10f * 8f
        // bbox 예측은 stride 단위 — 10픽셀 상자를 만들려면 10/8
        val d = 10f / 8f
        // kps 예측도 stride 단위 → 0.5 * 8 = 4px
        val kp = floatArrayOf(-0.5f, -0.5f, 0.5f, -0.5f, 0f, 0f, -0.5f, 0.5f, 0.5f, 0.5f)
        val det = ScrfdDetector(stub())
        val found = det.decode(
            outputs(mapOf(idx to 0.87f), mapOf(idx to floatArrayOf(d, d, d, d)), mapOf(idx to kp)),
            1f,
        )
        assertEquals(1, found.size)
        val f = found[0]
        assertEquals(0.87f, f.score, 1e-5f)
        assertEquals(cx - 10f, f.x1, 1e-3f)
        assertEquals(cy - 10f, f.y1, 1e-3f)
        assertEquals(cx + 10f, f.x2, 1e-3f)
        assertEquals(cy + 10f, f.y2, 1e-3f)
        assertEquals(cx - 4f, f.kps[0], 1e-3f)
        assertEquals(cy - 4f, f.kps[1], 1e-3f)
        assertEquals(cx + 4f, f.kps[8], 1e-3f)
        assertEquals(cy + 4f, f.kps[9], 1e-3f)
    }

    @Test
    fun anchorOfSecondSlotUsesSameCentre() {
        val cell = (3 * 80 + 7)
        val idx = cell * 2 + 1 // 두 번째 앵커
        val det = ScrfdDetector(stub())
        val found = det.decode(
            outputs(mapOf(idx to 0.6f), mapOf(idx to floatArrayOf(0f, 0f, 0f, 0f))),
            1f,
        )
        assertEquals(1, found.size)
        // 두 앵커 모두 같은 중심 좌표를 쓴다(모델이 오프셋을 예측한다)
        assertEquals(7f * 8f, found[0].x1, 1e-3f)
        assertEquals(3f * 8f, found[0].y1, 1e-3f)
    }

    @Test
    fun detScaleRestoresOriginalCoordinates() {
        val idx = (10 * 80 + 10) * 2
        val det = ScrfdDetector(stub())
        val found = det.decode(
            outputs(mapOf(idx to 0.9f), mapOf(idx to floatArrayOf(2f, 2f, 2f, 2f))),
            0.5f, // 캔버스가 원본의 절반 → 좌표를 2배로
        )
        assertEquals(1, found.size)
        // 앵커 (80,80), ±2*8 = 16px → 원본 좌표는 2배
        assertEquals(128f, found[0].x1, 1e-3f)
        assertEquals(192f, found[0].x2, 1e-3f)
    }

    @Test
    fun nmsKeepsHigherScoreOfOverlappingBoxes() {
        val a = 0
        val b = 1
        val box = floatArrayOf(-4f, -4f, 4f, 4f)
        // 같은 위치·크기 두 후보 → 하나만 남는다
        val det = ScrfdDetector(stub())
        val found = det.decode(
            outputs(mapOf(a to 0.95f, b to 0.60f), mapOf(a to box, b to box)),
            1f,
        )
        assertEquals(1, found.size)
        assertEquals(0.95f, found[0].score, 1e-5f)
    }

    @Test
    fun nmsKeepsSeparatedBoxes() {
        val a = 0
        val b = 4000
        val det = ScrfdDetector(stub())
        val found = det.decode(
            outputs(
                mapOf(a to 0.9f, b to 0.8f),
                mapOf(a to floatArrayOf(-2f, -2f, 2f, 2f), b to floatArrayOf(-2f, -2f, 2f, 2f)),
            ),
            1f,
        )
        assertEquals(2, found.size)
    }

    @Test
    fun maxNumKeepsLargestFaces() {
        val small = 0
        val big = 2000
        val det = ScrfdDetector(stub())
        val found = det.decode(
            outputs(
                mapOf(small to 0.9f, big to 0.9f),
                mapOf(
                    small to floatArrayOf(1f, 1f, 1f, 1f),
                    big to floatArrayOf(8f, 8f, 8f, 8f),
                ),
            ),
            1f,
            maxNum = 1,
        )
        assertEquals(1, found.size)
        assertTrue(found[0].area > 100f)
    }

    @Test
    fun blobNormalisesAndPadsCanvas() {
        val w = 64
        val h = 32
        val argb = IntArray(w * h) { 0xFF808080.toInt() }
        val det = ScrfdDetector(stub())
        val (blob, nh) = det.toBlob(argb, w, h)
        assertEquals(3 * 640 * 640, blob.size)
        assertEquals(320, nh)
        // 가운데 픽셀: (128-127.5)/128
        val plane = 640 * 640
        val idx = 100 * 640 + 100
        assertEquals((128 - 127.5f) / 128f, blob[idx], 1e-5f)
        assertEquals((128 - 127.5f) / 128f, blob[plane + idx], 1e-5f)
        assertEquals((128 - 127.5f) / 128f, blob[plane * 2 + idx], 1e-5f)
        // 패딩 영역(아래쪽)은 0 픽셀 → -127.5/128
        assertEquals(-127.5f / 128f, blob[500 * 640 + 100], 1e-5f)
    }

    @Test
    fun blobIsRgbNotBgr() {
        val w = 8
        val h = 8
        val argb = IntArray(w * h) { 0xFF204080.toInt() } // R=0x20, G=0x40, B=0x80
        val det = ScrfdDetector(stub())
        val (blob, _) = det.toBlob(argb, w, h)
        val plane = 640 * 640
        val idx = 10 * 640 + 10
        assertEquals((0x20 - 127.5f) / 128f, blob[idx], 1e-5f)
        assertEquals((0x40 - 127.5f) / 128f, blob[plane + idx], 1e-5f)
        assertEquals((0x80 - 127.5f) / 128f, blob[plane * 2 + idx], 1e-5f)
        assertTrue(abs(blob[idx] - ((0x80 - 127.5f) / 128f)) > 0.1f)
    }
}
