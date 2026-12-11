package kr.moon.faceswap

import kr.moon.faceswap.core.Affine
import kr.moon.faceswap.core.FaceAlign
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** 5점 아핀 정렬(유사변환) — insightface estimate_norm 과 같은 결과인지. */
class FaceAlignTest {

    private fun kps(vararg xy: Float) = xy

    @Test
    fun template112MatchesArcFace() {
        val t = FaceAlign.template(112)
        assertEquals(10, t.size)
        for (i in FaceAlign.ARCFACE_DST_112.indices) {
            assertEquals(FaceAlign.ARCFACE_DST_112[i], t[i], 1e-5f)
        }
        assertEquals(38.2946f, t[0], 1e-3f)
    }

    @Test
    fun template128IsScaledAndShifted() {
        val t = FaceAlign.template(128)
        // 128 은 112 배수가 아니므로 ratio=1, x 만 +8
        assertEquals(38.2946f + 8f, t[0], 1e-3f)
        assertEquals(51.6963f, t[1], 1e-3f)
        assertEquals(73.5318f + 8f, t[2], 1e-3f)
    }

    @Test
    fun templateRespectsMultipleOf112() {
        val t = FaceAlign.template(224)
        assertEquals(38.2946f * 2f, t[0], 1e-3f)
        assertEquals(51.6963f * 2f, t[1], 1e-3f)
    }

    @Test
    fun identityWhenLandmarksAreTemplate() {
        val t = FaceAlign.template(112)
        val m = FaceAlign.similarity(t, t)
        assertEquals(1f, m.a, 1e-4f)
        assertEquals(0f, m.b, 1e-4f)
        assertEquals(0f, m.c, 1e-3f)
        assertEquals(1f, m.e, 1e-4f)
        assertEquals(0f, m.f, 1e-3f)
    }

    @Test
    fun recoversKnownSimilarity() {
        val src = FaceAlign.template(112)
        val theta = Math.toRadians(23.0)
        val s = 1.7f
        val a = (s * cos(theta)).toFloat()
        val b = (s * sin(theta)).toFloat()
        val tx = 41.5f
        val ty = -17.25f
        val dst = FloatArray(src.size)
        for (i in src.indices step 2) {
            val x = src[i]
            val y = src[i + 1]
            dst[i] = a * x - b * y + tx
            dst[i + 1] = b * x + a * y + ty
        }
        // dst → src 이므로 크기는 1/s, 회전은 -theta
        val m = FaceAlign.similarity(dst, src)
        val invA = (cos(theta) / s).toFloat()
        val invB = (sin(theta) / s).toFloat()
        assertEquals(invA, m.a, 1e-3f)
        assertEquals(invB, m.b, 1e-3f)
        assertEquals(-invB, m.d, 1e-3f)
        assertEquals(invA, m.e, 1e-3f)
        // 중심이 그대로 대응된다: m(dst_mean) = src_mean
        assertEquals(0f, m.c + m.a * (a * 56f - b * 71.7366f + tx) + m.b * (b * 56f + a * 71.7366f + ty) - 56f, 0.5f)
        assertEquals(0f, m.f + m.d * (a * 56f - b * 71.7366f + tx) + m.e * (b * 56f + a * 71.7366f + ty) - 71.7366f, 0.5f)
    }

    @Test
    fun landmarksMapOntoTemplate() {
        val src = kps(
            612f, 430f,
            810f, 418f,
            716f, 540f,
            646f, 628f,
            797f, 620f,
        )
        // 실제 사진 랜드마크는 템플릿 비율과 달라서 최소자승 잔차가 남는다 — 작아야 한다.
        val t = FaceAlign.template(128)
        val m = FaceAlign.similarity(src, t)
        var worst = 0f
        for (i in 0 until 5) {
            val x = m.mapX(src[i * 2], src[i * 2 + 1])
            val y = m.mapY(src[i * 2], src[i * 2 + 1])
            worst = maxOf(worst, abs(x - t[i * 2]), abs(y - t[i * 2 + 1]))
        }
        assertTrue("5점 정합 최대 잔차 $worst px", worst < 3.0f)
        // 눈 사이 거리는 템플릿과 같아진다(112 기준 35.24 → 128 기준 약 40.3)
        val eyeDist = kotlin.math.hypot(
            (m.mapX(src[2], src[3]) - m.mapX(src[0], src[1])),
            (m.mapY(src[2], src[3]) - m.mapY(src[0], src[1])),
        )
        assertTrue("눈 사이 거리 $eyeDist (템플릿 40.3 근처)", abs(eyeDist - 40.28f) < 3f)
    }

    @Test
    fun inverseRoundTrip() {
        val src = kps(10f, 20f, 60f, 18f, 35f, 45f, 20f, 70f, 52f, 68f)
        val t = FaceAlign.template(112)
        val m = FaceAlign.similarity(src, t)
        val inv = m.invert()
        assertNotNull(inv)
        for (i in src.indices step 2) {
            val x = src[i]
            val y = src[i + 1]
            val mx = m.mapX(x, y)
            val my = m.mapY(x, y)
            assertEquals(x, inv!!.mapX(mx, my), 1e-3f)
            assertEquals(y, inv.mapY(mx, my), 1e-3f)
        }
    }

    @Test
    fun singularMatrixHasNoInverse() {
        assertNull(Affine(0f, 0f, 0f, 0f, 0f, 0f).invert())
    }

    @Test
    fun rollFromEyeLine() {
        assertEquals(0f, FaceAlign.rollDegrees(kps(10f, 10f, 20f, 10f, 15f, 15f, 10f, 20f, 20f, 20f)), 1e-3f)
        val tilted = FaceAlign.rollDegrees(kps(10f, 10f, 20f, 20f, 15f, 15f, 10f, 25f, 20f, 25f))
        assertEquals(45f, tilted, 1e-2f)
    }

    @Test
    fun mirroredSourceHasInvertedSlope() {
        val upright = kps(10f, 10f, 20f, 10f, 15f, 15f, 10f, 20f, 20f, 20f)
        val mirrored = kps(20f, 10f, 10f, 10f, 15f, 15f, 20f, 20f, 10f, 20f)
        assertTrue(FaceAlign.isMirrored(mirrored))
        assertTrue(!FaceAlign.isMirrored(upright))
        val m = FaceAlign.similarity(mirrored, FaceAlign.template(112))
        // 거울상은 회전(반사 아님)으로 흡수된다 — 행렬식이 양수
        assertTrue(m.a * m.e - m.b * m.d > 0f)
    }

    @Test
    fun degenerateLandmarksDoNotCrash() {
        val same = kps(5f, 5f, 5f, 5f, 5f, 5f, 5f, 5f, 5f, 5f)
        val m = FaceAlign.similarity(same, FaceAlign.template(112))
        assertEquals(1f, m.a, 1e-4f)
    }

    @Test
    fun cropMatrixIsScaleAndShiftOnly() {
        // 정면 얼굴: 112 템플릿의 2배 위치에 있으면 0.5배 축소 + 이동
        val t = FaceAlign.template(112)
        val src = FloatArray(t.size) { t[it] * 2f }
        val m = FaceAlign.frameToCrop(src, 112)
        assertEquals(0.5f, m.a, 1e-4f)
        assertEquals(0.5f, m.e, 1e-4f)
        val back = FaceAlign.cropToFrame(src, 112)
        assertEquals(2f, back.a, 1e-4f)
    }
}
