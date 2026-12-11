package kr.moon.faceswap

import kr.moon.faceswap.core.OutputSpecs
import kr.moon.faceswap.core.Quality
import kr.moon.faceswap.core.SpeedPreset
import kr.moon.faceswap.core.SwapOptions
import kr.moon.faceswap.core.Timeline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * 속도 프리셋과 **오디오 싱크**.
 *
 * 15fps 로 프레임을 솎아내도 영상 길이는 원본 길이와 1프레임 이내로 맞아야 한다.
 * 오디오는 원본 타임스탬프 그대로 복사하므로, 영상 타임라인이 어긋나면 입 모양이 밀린다.
 */
class SpeedPresetTest {

    private fun meta(
        w: Int = 1920,
        h: Int = 1080,
        durationUs: Long = 120_000_000L,
        fps: Float = 30f,
    ) = TestArt.meta(w, h, 0, durationUs, fps, true)

    @Test
    fun presetsCoverTheThreeRequestedChoices() {
        assertEquals(3, SpeedPreset.entries.size)
        assertEquals("빠름", SpeedPreset.FAST.label)
        assertEquals("균형", SpeedPreset.BALANCED.label)
        assertEquals("고화질", SpeedPreset.QUALITY.label)
        assertEquals(Quality.SD480, SpeedPreset.FAST.quality)
        assertEquals(15, SpeedPreset.FAST.fpsCap)
        assertEquals(Quality.HD720, SpeedPreset.BALANCED.quality)
        assertEquals(24, SpeedPreset.BALANCED.fpsCap)
        assertEquals(Quality.ORIGINAL, SpeedPreset.QUALITY.quality)
        assertEquals(30, SpeedPreset.QUALITY.fpsCap)
        // 속도 모드는 검출도 싸게
        assertEquals(320, SpeedPreset.FAST.detectSize)
        assertEquals(640, SpeedPreset.QUALITY.detectSize)
        for (p in SpeedPreset.entries) {
            assertEquals(2, p.detectEvery)
            assertTrue(p.detail.isNotBlank())
            assertTrue(p.chipLabel().contains(p.label))
        }
    }

    @Test
    fun presetDrivesDetectionOptions() {
        val base = SwapOptions()
        val fast = base.withPreset(SpeedPreset.FAST)
        assertEquals(320, fast.detectSize)
        assertEquals(2, fast.detectEvery)
        assertEquals("다른 설정은 그대로", base.target, fast.target)
        assertEquals(640, base.withPreset(SpeedPreset.QUALITY).detectSize)
        // 기본값은 v2.1 과 같아야 한다(패리티 테스트가 기대하는 경로)
        assertEquals(640, SwapOptions().detectSize)
        assertEquals(1, SwapOptions().detectEvery)
    }

    @Test
    fun outputFpsFollowsPresetAndSource() {
        assertEquals(15, OutputSpecs.fps(meta(fps = 30f), 15))
        assertEquals(24, OutputSpecs.fps(meta(fps = 30f), 24))
        assertEquals(30, OutputSpecs.fps(meta(fps = 30f), 30))
        // 원본이 더 낮으면 원본을 따른다(늘리지 않는다)
        assertEquals(12, OutputSpecs.fps(meta(fps = 12f), 15))
        assertEquals(1, OutputSpecs.fps(meta(fps = 0f), 15))
        // 60fps 원본도 상한을 넘지 않는다
        assertEquals(15, OutputSpecs.fps(meta(fps = 60f), 15))
        assertEquals(30, OutputSpecs.fps(meta(fps = 60f), 30))
    }

    @Test
    fun samplingCutsWorkInHalfOrMore() {
        val meta = meta(fps = 30f, durationUs = 120_000_000L)
        val at30 = Timeline.totalFrames(meta.durationUs, 30)
        val at24 = Timeline.totalFrames(meta.durationUs, 24)
        val at15 = Timeline.totalFrames(meta.durationUs, 15)
        assertEquals(3600, at30)
        assertEquals(2880, at24)
        assertEquals(1800, at15)
        assertTrue("24fps 는 20% 절감", at24 <= at30 * 4 / 5)
        assertEquals("15fps 는 정확히 절반", at30 / 2, at15)
    }

    @Test
    fun videoEndMatchesAudioLengthWithinOneFrame() {
        for (fps in intArrayOf(15, 24, 30)) {
            val frameUs = 1_000_000L / fps
            for (durationSec in intArrayOf(1, 2, 5, 12, 60, 121, 180)) {
                val durationUs = durationSec * 1_000_000L + 37_000L
                val total = Timeline.totalFrames(durationUs, fps)
                val end = Timeline.videoEndUs(total, fps)
                val drift = Timeline.audioDriftUs(durationUs, fps)
                assertTrue(
                    "${durationSec}s ${fps}fps: 영상 끝 $end vs 원본 $durationUs (드리프트 $drift)",
                    abs(drift) <= frameUs,
                )
                assertTrue("마지막 프레임이 원본 끝을 덮는다", end + frameUs >= durationUs)
            }
        }
    }

    @Test
    fun sampledFrameTimestampsAreEvenlySpaced() {
        for (fps in intArrayOf(15, 24, 30)) {
            var prev = -1L
            for (i in 0 until 400) {
                val pts = Timeline.ptsUs(i, fps)
                if (prev >= 0) {
                    val step = pts - prev
                    assertTrue("$fps fps 간격 $step", abs(step - 1_000_000L / fps) <= 1L)
                }
                prev = pts
            }
        }
    }

    @Test
    fun sampledFramesNeverDriftMoreThanOneMicrosecondPerFrame() {
        // 누적 오차가 없어야 2분 영상에서도 오디오가 밀리지 않는다.
        val fps = 15
        val frames = Timeline.totalFrames(120_000_000L, fps)
        val end = Timeline.ptsUs(frames, fps)
        assertEquals("120초", 120_000_000L, end)
    }

    @Test
    fun readyCountSkipsFramesForLowerOutputFps() {
        // 30fps 원본 프레임을 15fps 로 솎아낸다 — 그냥 두면 1800번 합성할 것을 900번으로.
        val fps = 15
        val total = Timeline.totalFrames(2_000_000L, fps) // 2초 → 30프레임
        var emitted = 0
        var painted = 0
        for (i in 0 until 60) { // 30fps 원본 2초 = 60 디코더 프레임
            val pts = Timeline.ptsUs(i, 30)
            val ready = Timeline.readyCount(pts, fps, total, emitted)
            if (ready > 0) {
                painted++
                emitted += ready
            }
        }
        assertEquals("출력 프레임은 모두 채운다", total, emitted)
        assertTrue("합성 횟수 $painted (디코더 60프레임)", painted <= 32)
        assertTrue("너무 적게 합성하지도 않는다: $painted", painted >= total - 2)
    }

    @Test
    fun percentAndEtaStillWorkWithSampledTimeline() {
        assertEquals(50, Timeline.percent(900, 1800))
        assertEquals(100, Timeline.percent(1800, 1800))
        val left = Timeline.remainingSeconds(100, 1800, 100_000)
        assertTrue("남은 시간 $left", left > 1_000)
    }

    @Test
    fun estimateStringShowsPresetAndFrameCount() {
        val text = kr.moon.faceswap.ui.FaceSwapScreen.Estimate.plan(
            meta(fps = 30f, durationUs = 120_000_000L),
            SpeedPreset.FAST.quality,
            SwapOptions().withPreset(SpeedPreset.FAST),
            SpeedPreset.FAST,
        )
        assertTrue(text, text.contains("빠름"))
        assertTrue(text, text.contains("15fps"))
        assertTrue(text, text.contains("1800"))
        // 실측값을 넣으면 그 값으로 계산한다(빠름 0.9초 가정보다 짧아야)
        val measured = kr.moon.faceswap.ui.FaceSwapScreen.Estimate.plan(
            meta(fps = 30f, durationUs = 120_000_000L),
            SpeedPreset.FAST.quality,
            SwapOptions().withPreset(SpeedPreset.FAST),
            SpeedPreset.FAST,
            200L,
        )
        assertTrue("실측 반영: $measured", measured != text)
    }

    @Test
    fun qualitySizesFollowPreset() {
        val (fw, fh) = OutputSpecs.size(meta(), SpeedPreset.FAST.quality)
        assertEquals(480, maxOf(fw, fh))
        val (bw, bh) = OutputSpecs.size(meta(), SpeedPreset.BALANCED.quality)
        assertEquals(720, maxOf(bw, bh))
        val (qw, qh) = OutputSpecs.size(meta(), SpeedPreset.QUALITY.quality)
        assertEquals(1920, maxOf(qw, qh))
        assertFalse("짝수 크기", fw % 2 == 1 || fh % 2 == 1)
    }

    @Test
    fun lowerFpsAlsoLowersBitrate() {
        val high = OutputSpecs.bitrate(1280, 720, 30)
        val low = OutputSpecs.bitrate(1280, 720, 15)
        assertTrue("$low < $high", low < high)
    }
}
