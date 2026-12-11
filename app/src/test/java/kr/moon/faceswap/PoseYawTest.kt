package kr.moon.faceswap

import kr.moon.faceswap.core.AngleBand
import kr.moon.faceswap.core.FaceAlign
import kr.moon.faceswap.core.FacePose
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * 고개 각도(yaw) 추정 — det_10g 5점 랜드마크의 좌우 편차 비율.
 * 캐릭터 시트의 각도 라벨과 프레임 각도 매칭이 이 값에 달려 있다.
 */
class PoseYawTest {

    /** 눈 사이 거리 [eyeDist], 코끝을 눈 중앙에서 [dx] 만큼 민 5점. */
    private fun kps(eyeDist: Float = 240f, dx: Float = 0f, mirrored: Boolean = false): FloatArray {
        val midX = 320f
        val eyeY = 200f
        val leftEye = midX - eyeDist / 2f
        val rightEye = midX + eyeDist / 2f
        val noseX = midX + dx
        val mouthMidX = midX + dx
        val mouthHalf = eyeDist * 0.28f
        val k = floatArrayOf(
            leftEye, eyeY,
            rightEye, eyeY,
            noseX, eyeY + 100f,
            mouthMidX - mouthHalf, eyeY + 160f,
            mouthMidX + mouthHalf, eyeY + 160f,
        )
        if (!mirrored) return k
        // 좌우를 뒤집은 셀피
        val m = k.copyOf()
        m[0] = k[2]; m[1] = k[3]; m[2] = k[0]; m[3] = k[1]
        m[6] = k[8]; m[7] = k[9]; m[8] = k[6]; m[9] = k[7]
        return m
    }

    @Test
    fun frontFaceIsNearZero() {
        assertEquals(0f, FacePose.yaw(kps()), 0.01f)
        assertEquals(AngleBand.FRONT, FacePose.band(FacePose.yaw(kps())))
        assertEquals("정면", FacePose.label(0f))
    }

    @Test
    fun noseToTheRightIsPositiveYaw() {
        val yaw = FacePose.yaw(kps(dx = 36f)) // 눈 거리 240 의 15%
        assertTrue("yaw=$yaw", yaw in 0.13f..0.17f)
        assertEquals(AngleBand.RIGHT, FacePose.band(yaw))
        assertTrue(FacePose.label(yaw).startsWith("우"))
    }

    @Test
    fun noseToTheLeftIsNegativeYaw() {
        val yaw = FacePose.yaw(kps(dx = -36f))
        assertTrue("yaw=$yaw", yaw in -0.17f..-0.13f)
        assertEquals(AngleBand.LEFT, FacePose.band(yaw))
        assertTrue(FacePose.label(yaw).startsWith("좌"))
    }

    @Test
    fun mirroredSelfieUsesTheSameSignConvention() {
        // 뒤집힌 사진은 부호를 뒤집어 '영상 좌표' 기준으로 통일한다.
        // (사진 자체가 거울이라 코끝이 화면 왼쪽으로 가 있으면, 뒤집으면 오른쪽과 같은 각도)
        val flipped = FacePose.yaw(kps(dx = 36f, mirrored = true))
        assertTrue("flipped=$flipped", flipped in -0.17f..-0.13f)
        val plain = FacePose.yaw(kps(dx = -36f))
        assertEquals(plain, flipped, 1e-4f)
    }

    @Test
    fun yawIsScaleInvariant() {
        val small = FacePose.yaw(kps(eyeDist = 60f, dx = 9f))
        val large = FacePose.yaw(kps(eyeDist = 600f, dx = 90f))
        assertEquals(small, large, 1e-4f)
    }

    @Test
    fun yawIsClampedToOne() {
        val extreme = FacePose.yaw(kps(dx = 900f))
        assertTrue("yaw=$extreme", abs(extreme) <= 1f)
        assertEquals(1f, extreme, 1e-4f)
    }

    @Test
    fun degenerateLandmarksReturnZero() {
        assertEquals(0f, FacePose.yaw(FloatArray(0)), 1e-6f)
        assertEquals(0f, FacePose.yaw(floatArrayOf(1f, 2f, 3f)), 1e-6f)
        // 두 눈이 같은 점 — 거리 0
        assertEquals(0f, FacePose.yaw(kps(eyeDist = 0f)), 1e-6f)
        assertEquals(0f, FacePose.yaw(FloatArray(10) { Float.NaN }), 1e-6f)
    }

    @Test
    fun degreesGrowWithRatioAndClamp() {
        assertEquals(0f, FacePose.degrees(0f), 0.5f)
        val d1 = FacePose.degrees(0.10f)
        val d2 = FacePose.degrees(0.25f)
        assertTrue("10% → $d1, 25% → $d2", d1 in 10f..20f && d2 in 30f..45f)
        assertTrue(d2 > d1)
        assertEquals(70f, FacePose.degrees(5f), 0.01f)
        assertEquals(-70f, FacePose.degrees(-5f), 0.01f)
    }

    @Test
    fun bandThresholdsAreSymmetric() {
        assertEquals(AngleBand.FRONT, FacePose.band(0.09f))
        assertEquals(AngleBand.FRONT, FacePose.band(-0.09f))
        assertEquals(AngleBand.RIGHT, FacePose.band(0.11f))
        assertEquals(AngleBand.LEFT, FacePose.band(-0.11f))
    }

    @Test
    fun labelReadsLikeAPersonWrote() {
        val left = FacePose.label(-0.3f)
        val right = FacePose.label(0.3f)
        assertTrue("좌 라벨: $left", left.startsWith("좌") && left.endsWith("°"))
        assertTrue("우 라벨: $right", right.startsWith("우") && right.endsWith("°"))
        assertEquals(
            "정면 / ${FacePose.label(-0.3f)} / ${FacePose.label(0.3f)}",
            FacePose.summary(floatArrayOf(0f, -0.3f, 0.3f)),
        )
        assertEquals("없음", FacePose.summary(FloatArray(0)))
    }

    @Test
    fun arcfaceTemplateIsAFrontFace() {
        // ArcFace 템플릿(정면)에서 yaw 는 0 이어야 한다 — 보정 계수가 없어도 맞는지 확인.
        val template = FaceAlign.ARCFACE_DST_112
        assertEquals(0f, FacePose.yaw(template), 0.02f)
        // 템플릿을 좌우로 밀면 부호가 바뀐다
        val shifted = template.copyOf()
        shifted[4] = template[4] + 8f
        assertTrue("코를 오른쪽으로: ${FacePose.yaw(shifted)}", FacePose.yaw(shifted) > 0.05f)
    }

    @Test
    fun anglesAreStableForRealisticHeadTurns() {
        // 눈 간격의 10% / 20% / 30% 편차 → 15° / 30° / 45° 근처
        val y10 = FacePose.degrees(FacePose.yaw(kps(dx = 24f)))
        val y20 = FacePose.degrees(FacePose.yaw(kps(dx = 48f)))
        val y30 = FacePose.degrees(FacePose.yaw(kps(dx = 72f)))
        assertTrue("10%=$y10", y10 in 10f..20f)
        assertTrue("20%=$y20", y20 in 22f..36f)
        assertTrue("30%=$y30", y30 in 32f..52f)
        assertTrue(y10 < y20 && y20 < y30)
    }
}
