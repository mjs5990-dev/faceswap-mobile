package kr.moon.faceswap

import kr.moon.faceswap.core.MuxPlan
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** MP4 저장(muxer) 결정 — 오디오 복사·길이 자르기·회전 힌트. */
class MuxPlanTest {

    @Test
    fun audioIsCopiedWhenSourceHasIt() {
        assertTrue(MuxPlan.shouldCopyAudio(TestArt.meta(audio = true)))
        assertFalse(MuxPlan.shouldCopyAudio(TestArt.meta(audio = false)))
        // 오디오 트랙은 있는데 샘플레이트를 못 읽은 깨진 파일은 복사하지 않는다
        assertFalse(MuxPlan.shouldCopyAudio(TestArt.meta(audio = true).copy(audioSampleRate = 0)))
    }

    @Test
    fun audioSamplesBeyondVideoEndAreDropped() {
        val duration = 10_000_000L
        assertTrue(MuxPlan.keepSample(0L, duration))
        assertTrue(MuxPlan.keepSample(9_999_000L, duration))
        assertTrue("프레임 경계 오차 허용", MuxPlan.keepSample(10_010_000L, duration))
        assertFalse(MuxPlan.keepSample(10_100_000L, duration))
        assertFalse(MuxPlan.keepSample(-1L, duration))
        assertTrue("길이를 모르면 그대로", MuxPlan.keepSample(99_000_000L, 0L))
    }

    @Test
    fun rotationHintIsNormalized() {
        assertEquals(0, MuxPlan.orientationHint(0))
        assertEquals(90, MuxPlan.orientationHint(90))
        assertEquals(180, MuxPlan.orientationHint(180))
        assertEquals(270, MuxPlan.orientationHint(270))
        assertEquals(90, MuxPlan.orientationHint(-270))
        assertEquals(0, MuxPlan.orientationHint(360))
        assertEquals(0, MuxPlan.orientationHint(20))
        assertTrue(MuxPlan.needsOrientationHint(90))
        assertFalse(MuxPlan.needsOrientationHint(0))
    }

    @Test
    fun audioLabelReflectsCopyDecision() {
        assertEquals("원본 오디오 유지", MuxPlan.audioLabelFallback(TestArt.meta(audio = true)))
        assertEquals("오디오 없음", MuxPlan.audioLabelFallback(TestArt.meta(audio = false)))
    }
}
