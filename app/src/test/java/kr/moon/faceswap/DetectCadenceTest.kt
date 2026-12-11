package kr.moon.faceswap

import kr.moon.faceswap.core.DetectCadence
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 검출 간격 + 움직임 감시 — 검출 횟수를 1/2~1/3 로 줄이면서도
 * 얼굴이 크게 움직이면 즉시 다시 검출하는지.
 */
class DetectCadenceTest {

    private fun solid(w: Int, h: Int, color: Int): IntArray = IntArray(w * h) { color }

    @Test
    fun detectEveryNthFrame() {
        assertTrue(DetectCadence.shouldDetect(0, 2))
        assertFalse(DetectCadence.shouldDetect(1, 2))
        assertTrue(DetectCadence.shouldDetect(2, 2))
        assertTrue(DetectCadence.shouldDetect(0, 3))
        assertFalse(DetectCadence.shouldDetect(1, 3))
        assertFalse(DetectCadence.shouldDetect(2, 3))
        assertTrue(DetectCadence.shouldDetect(3, 3))
        // every<=1 이면 매 프레임
        assertTrue(DetectCadence.shouldDetect(7, 1))
        assertTrue(DetectCadence.shouldDetect(7, 0))
    }

    @Test
    fun signatureHasFixedGridSize() {
        val sig = DetectCadence.signature(solid(64, 48, 0xFF808080.toInt()), 64, 48)
        assertEquals(64, sig.size) // 8×8
        val boxed = DetectCadence.signature(solid(64, 48, 0xFF808080.toInt()), 64, 48, floatArrayOf(10f, 10f, 30f, 30f))
        assertEquals(64, boxed.size)
        assertEquals(0, DetectCadence.signature(IntArray(0), 0, 0).size)
    }

    @Test
    fun sameFrameHasNoMotion() {
        val frame = solid(64, 64, 0xFF404040.toInt())
        val a = DetectCadence.signature(frame, 64, 64)
        val b = DetectCadence.signature(frame, 64, 64)
        assertEquals(0f, DetectCadence.motion(a, b), 1e-4f)
        assertTrue(DetectCadence.motion(a, b) < DetectCadence.MOTION_THRESHOLD)
    }

    @Test
    fun changedFaceRegionCountsAsMotion() {
        val w = 64
        val h = 64
        val box = floatArrayOf(8f, 8f, 40f, 40f)
        val before = solid(w, h, 0xFF303030.toInt())
        val after = before.copyOf()
        // 얼굴 상자 안을 밝게 바꾼다
        for (y in 10 until 38) for (x in 10 until 38) after[y * w + x] = 0xFFE0D0C0.toInt()
        val m = DetectCadence.motion(
            DetectCadence.signature(before, w, h, box),
            DetectCadence.signature(after, w, h, box),
        )
        assertTrue("움직임 $m", m > DetectCadence.MOTION_THRESHOLD)
        assertTrue(DetectCadence.needsRedetect(1, 2, DetectCadence.signature(before, w, h, box), DetectCadence.signature(after, w, h, box)))
    }

    @Test
    fun changeOutsideTheFaceBoxIsIgnored() {
        val w = 64
        val h = 64
        val box = floatArrayOf(0f, 0f, 32f, 32f)
        val before = solid(w, h, 0xFF303030.toInt())
        val after = before.copyOf()
        for (y in 40 until 64) for (x in 40 until 64) after[y * w + x] = 0xFFFFFFFF.toInt()
        val m = DetectCadence.motion(
            DetectCadence.signature(before, w, h, box),
            DetectCadence.signature(after, w, h, box),
        )
        assertEquals("얼굴 밖 변화는 무시", 0f, m, 1e-4f)
        assertFalse(DetectCadence.needsRedetect(1, 2, DetectCadence.signature(before, w, h, box), DetectCadence.signature(after, w, h, box)))
    }

    @Test
    fun cadenceStillForcesDetectEvenWithoutMotion() {
        val sig = DetectCadence.signature(solid(32, 32, 0), 32, 32, null)
        assertTrue("2프레임마다는 무조건", DetectCadence.needsRedetect(4, 2, sig, sig))
        assertFalse("사이 프레임 + 변화 없음", DetectCadence.needsRedetect(5, 2, sig, sig))
    }

    @Test
    fun missingSignatureForcesDetect() {
        val sig = DetectCadence.signature(solid(32, 32, 0), 32, 32)
        assertTrue(DetectCadence.needsRedetect(1, 2, null, sig))
        assertTrue(DetectCadence.needsRedetect(1, 2, sig, null))
        assertEquals(255f, DetectCadence.motion(null, sig), 1e-4f)
        assertEquals(255f, DetectCadence.motion(sig, IntArray(3)), 1e-4f)
    }

    @Test
    fun lumaUsesRec601Weights() {
        // 순수 초록은 밝기가 약 150
        val sig = DetectCadence.signature(solid(16, 16, 0xFF00FF00.toInt()), 16, 16)
        assertEquals(150, sig[0])
        val white = DetectCadence.signature(solid(16, 16, 0xFFFFFFFF.toInt()), 16, 16)
        assertEquals(255, white[0])
        val black = DetectCadence.signature(solid(16, 16, 0xFF000000.toInt()), 16, 16)
        assertEquals(0, black[0])
    }
}
