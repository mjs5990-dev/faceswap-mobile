package kr.moon.faceswap.core

/**
 * 이 폰이 554MB 합성 모델을 감당할 수 있는지 **시작 전에** 판단한다.
 *
 * v2.0 은 아무 확인 없이 모델 세 개(약 745MB)를 한꺼번에 열었다. 메모리가 모자라면
 * Android 가 조용히 프로세스를 죽여 "되다가 앱이 사라지는" 증상이 된다.
 * 그래서 (1) 여유 메모리를 보고 (2) 부족하면 화질·추론 간격을 낮춘 '안전 모드'를 권한다.
 */
object MemoryGuard {

    enum class Level { OK, TIGHT, RISKY }

    data class Device(
        val totalMb: Long,
        val availMb: Long,
        val maxHeapMb: Long,
        val lowMemory: Boolean,
        val is64Bit: Boolean,
    )

    data class Advice(
        val level: Level,
        val title: String,
        val detail: String,
        val suggestedQuality: Quality?,
        val suggestedStep: FrameStep?,
    ) {
        val needsSafeMode: Boolean get() = suggestedQuality != null
        val blocked: Boolean get() = level == Level.RISKY && suggestedQuality == null
    }

    /** 검출 17MB + 인식 174MB(사진 처리 때만) + 합성 554MB + 실행 여유. */
    const val SWAP_FOOTPRINT_MB = 780L

    fun assess(d: Device): Advice {
        if (!d.is64Bit) {
            return Advice(
                level = Level.RISKY,
                title = "32비트 앱으로 설치되어 있습니다",
                detail = "550MB AI 모델은 64비트 앱에서만 안정적으로 열립니다. " +
                    "폰 설정 → 앱 → 얼굴 합성 모델 → 저장공간에서 데이터를 지운 뒤, " +
                    "플레이스토어가 아닌 APK 로 다시 설치하면 대부분 64비트로 설치됩니다.",
                suggestedQuality = Quality.SD480,
                suggestedStep = FrameStep.THIRD,
            )
        }
        val tight = d.totalMb < 4500L || d.availMb < 1100L || d.maxHeapMb < 256L
        val risky = d.totalMb < 3000L || d.availMb < 700L || d.lowMemory
        if (risky) {
            return Advice(
                level = Level.RISKY,
                title = "메모리가 부족해 보입니다 (${d.availMb}MB 남음)",
                detail = "다른 앱을 모두 닫고(특히 카메라·게임) 다시 열어 주세요. " +
                    "그래도 부족하면 480p·'3프레임마다'로 낮춰 진행합니다.",
                suggestedQuality = Quality.SD480,
                suggestedStep = FrameStep.THIRD,
            )
        }
        if (tight) {
            return Advice(
                level = Level.TIGHT,
                title = "안전 모드로 시작합니다",
                detail = "여유 메모리가 ${d.availMb}MB 입니다. 화질 720p·'2프레임마다'로 낮춰 " +
                    "중간에 꺼지지 않게 했습니다. 설정에서 언제든 바꿀 수 있어요.",
                suggestedQuality = Quality.HD720,
                suggestedStep = FrameStep.HALF,
            )
        }
        return Advice(
            level = Level.OK,
            title = "메모리 충분",
            detail = "여유 메모리 ${d.availMb}MB — 원하는 화질로 끝까지 진행할 수 있습니다.",
            suggestedQuality = null,
            suggestedStep = null,
        )
    }

    /** 지난 작업이 강제로 끊겼을 때 보여 줄 복구 안내. */
    fun recoveryNotice(entry: JobJournal.Entry, now: Long, lastCrash: CrashRecord?): String {
        val lasted = entry.lastedSeconds(now)
        val minutes = (lasted / 60).toInt()
        val whenText = if (minutes >= 1) "${minutes}분쯤" else "${lasted}초"
        val where = if (entry.percent > 0) "${entry.percent}% 지점" else "시작 직후"
        val cause = when {
            lastCrash != null && lastCrash.isOutOfMemory -> "메모리 부족"
            lastCrash != null -> lastCrash.headline
            else -> "화면이 꺼지거나 다른 앱이 메모리를 가져감"
        }
        return "지난번 합성이 $whenText 진행되다 $where 에서 끊겼습니다 ($cause). " +
            "다시 시작하면 처음부터 하지만, 이번엔 알림으로 계속 살아 있게 했습니다."
    }
}
