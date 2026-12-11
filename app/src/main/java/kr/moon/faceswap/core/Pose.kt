package kr.moon.faceswap.core

import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.hypot
import kotlin.math.roundToInt

/** 고개 수평 각도 구역 — 캐릭터 시트 슬롯 라벨과 각도 매칭에 쓴다. */
enum class AngleBand(val label: String) {
    LEFT("좌측"),
    FRONT("정면"),
    RIGHT("우측"),
}

/**
 * det_10g 의 5점 랜드마크로 **고개 수평 각도(yaw)** 를 추정한다.
 *
 *  kps = [왼눈x,왼눈y, 오른눈x,오른눈y, 코끝x,코끝y, 왼입꼬리x,왼입꼬리y, 오른입꼬리x,오른입꼬리y]
 *
 * 사람이 고개를 돌리면 코끝과 입꼬리 중심이 **눈 중앙에서 좌우로** 밀린다.
 * 그 편차를 **눈 사이 거리로 나눠** 카메라 거리·얼굴 크기에 무관한 비율(-1..1)로 만든다.
 * (정면 얼굴은 코끝·입 중심이 눈 중앙과 거의 같은 x — ArcFace 템플릿도 그렇게 생겼다)
 *
 * 셀피처럼 좌우가 뒤집힌 사진(kps[0] 이 kps[2] 보다 오른쪽)은 부호를 뒤집어
 * **영상 좌표 기준**으로 통일한다. 시트와 영상 프레임이 같은 기준을 쓰게 하기 위함이다.
 */
object FacePose {

    /** |yaw| 이 이 값보다 작으면 정면으로 본다(비율 단위). */
    const val FRONT_BAND = 0.10f

    /** 코끝 편차와 입꼬리 편차의 비중. */
    private const val NOSE_WEIGHT = 0.62f
    private const val MOUTH_WEIGHT = 0.38f

    /** 비율 → 각도 변환 계수(경험치). 비율 0.42 를 90° 로 두고 asin 으로 편다. */
    private const val RATIO_TO_SINE = 0.42f
    private const val MAX_DEGREES = 70f

    /** 수평 고개 각도 비율(-1 좌 .. 0 정면 .. +1 우). 랜드마크가 없거나 퇴화하면 0. */
    fun yaw(kps: FloatArray): Float {
        if (kps.size < 10) return 0f
        val eyeDx = kps[2] - kps[0]
        val eyeDy = kps[3] - kps[1]
        val eyeDist = hypot(eyeDx, eyeDy)
        if (eyeDist < 1e-3f || !eyeDist.isFinite()) return 0f
        val mirrored = kps[0] > kps[2]
        val eyeMidX = (kps[0] + kps[2]) / 2f
        val mouthMidX = (kps[6] + kps[8]) / 2f
        val noseDx = kps[4] - eyeMidX
        val mouthDx = mouthMidX - eyeMidX
        val ratio = (NOSE_WEIGHT * noseDx + MOUTH_WEIGHT * mouthDx) / eyeDist
        val signed = if (mirrored) -ratio else ratio
        if (!signed.isFinite()) return 0f
        return signed.coerceIn(-1f, 1f)
    }

    /** 비율 → 사람이 읽는 각도(도). 정면 0°, 오른쪽으로 돌면 +. */
    fun degrees(yaw: Float): Float {
        val sine = (yaw / RATIO_TO_SINE).coerceIn(-1f, 1f)
        return (Math.toDegrees(asin(sine.toDouble())).toFloat()).coerceIn(-MAX_DEGREES, MAX_DEGREES)
    }

    fun band(yaw: Float): AngleBand = when {
        yaw <= -FRONT_BAND -> AngleBand.LEFT
        yaw >= FRONT_BAND -> AngleBand.RIGHT
        else -> AngleBand.FRONT
    }

    /** 썸네일·슬롯에 쓰는 짧은 라벨 — "정면", "좌 24°", "우 31°". */
    fun label(yaw: Float): String {
        val band = band(yaw)
        if (band == AngleBand.FRONT) return band.label
        val deg = abs(degrees(yaw)).roundToInt().coerceAtLeast(1)
        return "${band.label} ${deg}°"
    }

    /** 시트 화면 안내문 — "정면 / 좌 24° / 우 31°". */
    fun summary(yaws: FloatArray): String =
        if (yaws.isEmpty()) "없음" else yaws.map { label(it) }.joinToString(" / ")
}
