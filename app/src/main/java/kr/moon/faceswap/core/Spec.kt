package kr.moon.faceswap.core

import java.util.Locale
import kotlin.math.min
import kotlin.math.roundToInt

/** 출력 화질 — 긴 변 기준. */
enum class Quality(val label: String, val maxLongSide: Int) {
    SD480("480p", 480),
    HD720("720p", 720),
    FHD1080("1080p", 1080),
    ORIGINAL("원본", 1920),
}

/**
 * 처리 속도 프리셋 — 화질·출력 프레임레이트·검출 해상도를 한 번에 정한다.
 *
 * v2.0 은 2분 영상에 4시간이 걸렸다(30fps 전 프레임 × 640 검출 × 554MB 합성).
 * 프레임을 15fps 로 샘플링하면 합성 횟수가 절반이 되고, 480p 출력은 워핑·합성 비용도 줄인다.
 * 검출 해상도 320 + 2프레임마다 검출은 검출 비용을 1/4~1/8 로 떨어뜨린다.
 *
 * [fpsCap] 출력 프레임레이트 상한(원본이 더 낮으면 원본을 따른다).
 * [detectSize] det_10g 입력 한 변(320/640).
 * [detectEvery] 몇 프레임마다 얼굴을 새로 검출할지(사이 프레임은 상자 재사용 + 움직임 감시).
 * [guessMs] 실측 전 예상 시간 계산에 쓰는 프레임당 추론 시간(ms).
 */
enum class SpeedPreset(
    val label: String,
    val detail: String,
    val quality: Quality,
    val fpsCap: Int,
    val detectSize: Int,
    val detectEvery: Int,
    val guessMs: Long,
) {
    FAST("빠름", "480p · 15fps", Quality.SD480, 15, 320, 2, 900L),
    BALANCED("균형", "720p · 24fps", Quality.HD720, 24, 320, 2, 1_300L),
    QUALITY("고화질", "원본 해상도·fps", Quality.ORIGINAL, 30, 640, 2, 1_800L),
    ;

    fun chipLabel(): String = "$label\n$detail"
}

/** 소스 얼굴 입력 방식. */
enum class SourceMode(val label: String) {
    SINGLE("단일 사진"),
    SHEET("캐릭터 시트"),
}

/** 어느 얼굴을 바꿀지. */
enum class TargetFace(val label: String) {
    LARGEST("가장 큰 얼굴"),
    CENTER("가운데 얼굴"),
    ALL("모두"),
}

/** AI 추론을 몇 프레임마다 돌릴지(나머지 프레임은 직전 합성 결과를 따라간다). */
enum class FrameStep(val label: String, val step: Int) {
    EVERY("매 프레임", 1),
    HALF("2프레임마다", 2),
    THIRD("3프레임마다", 3),
}

/** AI 합성 세부 설정. */
data class SwapOptions(
    val target: TargetFace = TargetFace.LARGEST,
    val feather: Boolean = true,
    val colorfix: Boolean = true,
    val sharpen: Boolean = true,
    val frameStep: FrameStep = FrameStep.EVERY,
    /** 검출 입력 한 변 — 속도 모드 320, 화질 모드 640. */
    val detectSize: Int = 640,
    /** 몇 프레임마다 검출할지(1 = 매 프레임). */
    val detectEvery: Int = 1,
    /** 캐릭터 시트 각도 블렌딩 사용. */
    val sheetBlend: Boolean = true,
) {
    fun withPreset(preset: SpeedPreset): SwapOptions = copy(
        detectSize = preset.detectSize,
        detectEvery = preset.detectEvery,
    )
}

/** 원본 영상 정보(회전 포함). */
data class VideoMeta(
    val width: Int,
    val height: Int,
    val rotationDeg: Int,
    val durationUs: Long,
    val fps: Float,
    val hasAudio: Boolean,
    val fileName: String = "",
    val audioSampleRate: Int = 0,
    val audioChannels: Int = 0,
) {
    /** 화면에 보이는 크기(회전 90/270 이면 가로·세로 교환). */
    fun displaySize(): Pair<Int, Int> =
        if (rotationDeg % 180 == 0) width to height else height to width

    fun sizeLabel(): String {
        val (w, h) = displaySize()
        return "${w}×${h}"
    }

    fun durationLabel(): String {
        val totalSec = (durationUs / 1_000_000L).toInt().coerceAtLeast(0)
        return String.format(Locale.US, "%d:%02d", totalSec / 60, totalSec % 60)
    }

    fun durationSeconds(): Float = (durationUs / 1_000_000f).coerceAtLeast(0f)

    fun audioLabel(): String = if (hasAudio) "원본 오디오 유지" else "오디오 없음"

    fun fpsLabel(): String = String.format(Locale.US, "%.0ffps", fps.coerceIn(1f, 120f))
}

object OutputSpecs {

    /** 합성 결과 프레임레이트. 원본이 더 낮으면 원본을 따른다. */
    const val MAX_FPS = 30

    fun fps(meta: VideoMeta): Int = fps(meta, MAX_FPS)

    /** 출력 fps — 원본과 상한 중 낮은 쪽(15fps 프리셋 등에서 프레임 수를 줄인다). */
    fun fps(meta: VideoMeta, cap: Int): Int {
        val limit = cap.coerceIn(1, MAX_FPS)
        return meta.fps.coerceIn(1f, limit.toFloat()).roundToInt().coerceAtLeast(1)
    }

    /**
     * 출력 프레임 크기 — 원본(디코더) 방향 그대로, 긴 변만 화질 상한으로 줄인다.
     * 회전은 MediaMuxer 의 orientation hint 로 넘기므로 여기서 가로·세로를 바꾸지 않는다.
     */
    fun size(meta: VideoMeta, quality: Quality): Pair<Int, Int> {
        val (w, h) = Resample.fitWithin(meta.width, meta.height, quality.maxLongSide)
        return even(w.coerceAtLeast(2)) to even(h.coerceAtLeast(2))
    }

    fun bitrate(width: Int, height: Int, fps: Int): Int {
        val px = width.toLong() * height.toLong()
        val raw = (px * fps * 0.16).toLong()
        val lo = min(2_500_000L, px * 10L)
        return (raw.coerceIn(lo, 20_000_000L) / 1000L * 1000L).toInt()
    }

    private fun even(v: Int): Int = if (v % 2 == 0) v else v + 1
}

object Timeline {

    fun ptsUs(index: Int, fps: Int): Long = index.toLong() * 1_000_000L / fps.coerceAtLeast(1)

    fun totalFrames(durationUs: Long, fps: Int): Int {
        if (durationUs <= 0L) return 0
        val f = ((durationUs / 1_000_000.0) * fps).roundToInt()
        return f.coerceAtLeast(1)
    }

    /**
     * 다음 디코더 프레임이 [ptsUs] 일 때, 지금까지 [emitted] 개를 내보냈다면
     * 이번에 추가로 내보낼 프레임 수. (가장 최근 디코더 프레임을 복사해 채운다)
     */
    fun readyCount(ptsUs: Long, fps: Int, total: Int, emitted: Int): Int {
        if (total <= 0) return 0
        // 디코더 타임스탬프는 1/30초를 µs 로 반올림해 오므로, 내림이 아니라 가까운 쪽으로 계산한다.
        val oneBased = ((ptsUs * fps + 500_000L) / 1_000_000L).toInt() + 1
        val ready = oneBased.coerceAtMost(total)
        return (ready - emitted).coerceAtLeast(0)
    }

    fun percent(emitted: Int, total: Int): Int {
        if (total <= 0) return 100
        return (emitted.toLong() * 100L / total).toInt().coerceIn(0, 100)
    }

    /** 남은 예상 시간(초) — 지금까지 평균 처리 시간 × 남은 프레임. */
    fun remainingSeconds(done: Int, total: Int, elapsedMs: Long): Long {
        if (done <= 0 || total <= 0) return 0
        val perFrame = elapsedMs.toDouble() / done
        val left = (total - done).coerceAtLeast(0)
        return (perFrame * left / 1000.0).roundToInt().toLong()
    }

    fun durationLabel(seconds: Long): String {
        val s = seconds.coerceAtLeast(0)
        return if (s >= 3600) {
            String.format(Locale.US, "%d:%02d:%02d", s / 3600, (s % 3600) / 60, s % 60)
        } else {
            String.format(Locale.US, "%d:%02d", s / 60, s % 60)
        }
    }

    /**
     * 출력 영상의 마지막 프레임이 끝나는 시각(µs).
     * 오디오는 원본 타임스탬프 그대로 복사되므로, 이 값이 원본 길이와 1프레임 이내로 맞아야
     * 입 모양과 소리가 밀리지 않는다(15fps 샘플링에서도).
     */
    fun videoEndUs(totalFrames: Int, fps: Int): Long {
        if (totalFrames <= 0 || fps <= 0) return 0L
        return totalFrames.toLong() * 1_000_000L / fps
    }

    /** 15fps 샘플링에서 원본 길이 대비 영상 길이 오차(µs). 오디오와 어긋나는 정도. */
    fun audioDriftUs(durationUs: Long, fps: Int): Long {
        val total = totalFrames(durationUs, fps)
        return videoEndUs(total, fps) - durationUs
    }
}

/** 화면과 인코더가 함께 보는 사용자 설정. */
data class SwapState(
    val modelReady: Boolean = false,
    val modelDownloading: Boolean = false,
    val hasFace: Boolean = false,
    val hasVideo: Boolean = false,
    val options: SwapOptions = SwapOptions(),
    val quality: Quality = Quality.FHD1080,
    val previewReady: Boolean = false,
    val engineReady: Boolean = false,
    val preset: SpeedPreset = SpeedPreset.FAST,
    val sourceMode: SourceMode = SourceMode.SINGLE,
    val sheetCount: Int = 0,
) {
    /** 얼굴 소스가 준비됐는가 — 단일 사진 또는 캐릭터 시트 1칸 이상. */
    fun hasSource(): Boolean = when (sourceMode) {
        SourceMode.SINGLE -> hasFace
        SourceMode.SHEET -> sheetCount > 0
    }

    fun canStart(): Boolean = hasSource() && hasVideo && modelReady

    /** 이 설정으로 만드는 영상의 출력 fps. */
    fun outputFps(meta: VideoMeta): Int = OutputSpecs.fps(meta, preset.fpsCap)
}
