package kr.moon.faceswap

import kr.moon.faceswap.core.FrameStep
import kr.moon.faceswap.core.OutputSpecs
import kr.moon.faceswap.core.Quality
import kr.moon.faceswap.core.SwapOptions
import kr.moon.faceswap.core.SwapState
import kr.moon.faceswap.core.TargetFace
import kr.moon.faceswap.core.Timeline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 영상 파이프라인 규칙(출력 크기·fps·타임라인·진행률·예상 시간). */
class VideoPipelineTest {

    private fun meta(
        w: Int = 1920,
        h: Int = 1080,
        rotation: Int = 0,
        durationUs: Long = 12_000_000L,
        fps: Float = 30f,
        audio: Boolean = true,
    ) = TestArt.meta(w, h, rotation, durationUs, fps, audio)

    @Test
    fun qualityCapsLongSide() {
        val (w720, h720) = OutputSpecs.size(meta(1920, 1080), Quality.HD720)
        assertEquals(720, maxOf(w720, h720))
        val (w1080, h1080) = OutputSpecs.size(meta(1920, 1080), Quality.FHD1080)
        assertEquals(1080, maxOf(w1080, h1080))
        val (w480, h480) = OutputSpecs.size(meta(1920, 1080), Quality.SD480)
        assertEquals(480, maxOf(w480, h480))
    }

    @Test
    fun originalKeepsSmallVideoAndCapsLarge() {
        val (w, h) = OutputSpecs.size(meta(640, 360), Quality.ORIGINAL)
        assertEquals(640, w)
        assertEquals(360, h)
        val (bw, bh) = OutputSpecs.size(meta(3840, 2160), Quality.ORIGINAL)
        assertTrue("4K 는 1920 으로 제한", maxOf(bw, bh) <= 1920)
    }

    @Test
    fun outputSizeIsEven() {
        val (w, h) = OutputSpecs.size(meta(1921, 1081), Quality.HD720)
        assertEquals(0, w % 2)
        assertEquals(0, h % 2)
    }


    @Test
    fun rotationIsCarriedByHintNotBySwappingSize() {
        // 세로 촬영(회전 90°) 영상: 디코더 프레임은 가로(1920×1080) 그대로 두고,
        // 회전은 MediaMuxer 힌트로만 넘긴다. 여기서 크기를 바꾸면 결과가 찌그러진다.
        val m = meta(1920, 1080, rotation = 90)
        val (w, h) = OutputSpecs.size(m, Quality.ORIGINAL)
        assertEquals(1920, w)
        assertEquals(1080, h)
        val (w2, h2) = OutputSpecs.size(m, Quality.FHD1080)
        assertTrue("화질을 낮춰도 가로가 길다(회전으로 뒤집지 않는다): ${w2}×${h2}", w2 > h2)
        assertTrue("회전 힌트 필요", kr.moon.faceswap.core.MuxPlan.needsOrientationHint(m.rotationDeg))
        assertEquals(90, kr.moon.faceswap.core.MuxPlan.orientationHint(90))
        assertEquals(270, kr.moon.faceswap.core.MuxPlan.orientationHint(-90))
        assertEquals(0, kr.moon.faceswap.core.MuxPlan.orientationHint(0))
    }

    @Test
    fun fpsIsCappedAt30() {
        assertEquals(30, OutputSpecs.fps(meta(fps = 60f)))
        assertEquals(24, OutputSpecs.fps(meta(fps = 24f)))
        assertEquals(1, OutputSpecs.fps(meta(fps = 0f)))
    }

    @Test
    fun bitrateGrowsWithPixels() {
        val small = OutputSpecs.bitrate(640, 360, 30)
        val big = OutputSpecs.bitrate(1920, 1080, 30)
        assertTrue(big > small)
        assertTrue(small >= 1_000_000)
        assertTrue(big <= 20_000_000)
    }

    @Test
    fun totalFramesFromDuration() {
        assertEquals(360, Timeline.totalFrames(12_000_000L, 30))
        assertEquals(0, Timeline.totalFrames(0L, 30))
        assertEquals(1, Timeline.totalFrames(1L, 30))
    }

    @Test
    fun ptsFollowsFrameIndex() {
        assertEquals(0L, Timeline.ptsUs(0, 30))
        assertEquals(33_333L, Timeline.ptsUs(1, 30))
        assertEquals(1_000_000L, Timeline.ptsUs(30, 30))
    }

    @Test
    fun readyCountNeverNegative() {
        assertEquals(1, Timeline.readyCount(0L, 30, 100, 0))
        assertEquals(0, Timeline.readyCount(0L, 30, 100, 1))
        assertEquals(1, Timeline.readyCount(33_333L, 30, 100, 1))
        assertEquals(0, Timeline.readyCount(10_000_000L, 30, 5, 5))
    }

    @Test
    fun percentIsBounded() {
        assertEquals(0, Timeline.percent(0, 100))
        assertEquals(50, Timeline.percent(50, 100))
        assertEquals(100, Timeline.percent(120, 100))
        assertEquals(100, Timeline.percent(0, 0))
    }

    @Test
    fun remainingSecondsUsesAverageSpeed() {
        assertEquals(0L, Timeline.remainingSeconds(0, 100, 0))
        // 10프레임에 20초 → 프레임당 2초, 90프레임 남음 → 180초
        val left = Timeline.remainingSeconds(10, 100, 20_000)
        assertTrue("남은 시간 $left", left in 175..185)
    }

    @Test
    fun durationLabelHandlesHours() {
        assertEquals("0:12", Timeline.durationLabel(12))
        assertEquals("1:02", Timeline.durationLabel(62))
        assertEquals("1:02:03", Timeline.durationLabel(3723))
    }

    @Test
    fun frameStepDividesInferenceCount() {
        assertEquals(1, FrameStep.EVERY.step)
        assertEquals(2, FrameStep.HALF.step)
        assertEquals(3, FrameStep.THIRD.step)
        assertTrue(FrameStep.THIRD.label.contains("3"))
    }

    @Test
    fun canStartNeedsModelsFaceAndVideo() {
        assertFalse(SwapState().canStart())
        assertFalse(SwapState(modelReady = true, hasFace = true).canStart())
        assertTrue(SwapState(modelReady = true, hasFace = true, hasVideo = true).canStart())
        assertFalse(SwapState(hasFace = true, hasVideo = true).canStart())
    }

    @Test
    fun qualityLabelsAreShort() {
        for (q in Quality.entries) assertTrue("라벨 ${q.label}", q.label.length <= 5)
    }

    @Test
    fun swapOptionsDefaultsAreSensible() {
        val o = SwapOptions()
        assertEquals(TargetFace.LARGEST, o.target)
        assertTrue(o.feather)
        assertTrue(o.colorfix)
        assertTrue(o.sharpen)
        assertEquals(FrameStep.EVERY, o.frameStep)
        for (t in TargetFace.entries) assertTrue(t.label.isNotBlank())
    }

    @Test
    fun displaySizeFollowsRotation() {
        assertEquals(1920 to 1080, meta(1920, 1080, 0).displaySize())
        assertEquals(1080 to 1920, meta(1920, 1080, 90).displaySize())
        assertEquals(1920 to 1080, meta(1920, 1080, 180).displaySize())
    }
}
