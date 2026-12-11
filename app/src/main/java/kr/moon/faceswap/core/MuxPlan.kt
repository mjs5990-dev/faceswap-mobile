package kr.moon.faceswap.core

/**
 * MediaMuxer 로 넘길 값 결정 — 기기 없이(JVM) 검증할 수 있게 순수 함수로 분리한다.
 * (영상 트랙·오디오 트랙·회전 힌트·샘플 유지 여부)
 */
object MuxPlan {

    /** 원본에 오디오가 있으면 그대로 옮긴다(재인코딩 없음). */
    fun shouldCopyAudio(meta: VideoMeta): Boolean = meta.hasAudio && meta.audioSampleRate > 0

    /** 영상 길이를 넘는 오디오 샘플은 잘라 낸다 — 결과 파일 길이가 늘어나지 않게. */
    fun keepSample(ptsUs: Long, durationUs: Long): Boolean {
        if (ptsUs < 0) return false
        if (durationUs <= 0L) return true
        // 마지막 샘플이 영상 끝을 아주 조금 넘는 것은 허용(프레임 경계 오차)
        return ptsUs <= durationUs + 20_000L
    }

    /** MediaMuxer 에 넘길 회전 값. 90/180/270 만 의미가 있다. */
    fun orientationHint(rotationDeg: Int): Int {
        val normalized = ((rotationDeg % 360) + 360) % 360
        return when {
            normalized >= 45 && normalized < 135 -> 90
            normalized >= 135 && normalized < 225 -> 180
            normalized >= 225 && normalized < 315 -> 270
            else -> 0
        }
    }

    fun needsOrientationHint(rotationDeg: Int): Boolean = orientationHint(rotationDeg) != 0

    /** 오디오가 있는데 샘플레이트를 못 읽은 경우 — 트랙은 복사하되 정보 문구만 다르게. */
    fun audioLabelFallback(meta: VideoMeta): String =
        if (shouldCopyAudio(meta)) "원본 오디오 유지" else "오디오 없음"
}
