package kr.moon.faceswap.core

import java.io.File

/** 화면·파일에 넣을 한 줄 문구(줄바꿈·탭 제거, 길이 제한). */
fun oneLine(text: String, limit: Int = 120): String {
    val flat = text.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ').trim()
    return if (flat.length <= limit) flat else flat.take((limit - 1).coerceAtLeast(1)) + "…"
}

/**
 * 진행 중인 작업의 흔적(journal).
 *
 * 폰이 오래 걸리는 합성을 하다가 화면이 꺼지거나 메모리가 밀려 **프로세스가 통째로 죽으면**
 * 앱 안에서는 아무 흔적도 남지 않는다. 그래서 1.5초에 한 번씩 "지금 몇 %까지 했는지"를
 * 파일에 적어 두고, 다음 실행 때 이 파일이 남아 있으면 "지난번 작업이 강제로 끊겼다"고
 * 사용자에게 알려 준다. 정상 종료·실패·취소 때는 [finish] 로 지운다.
 */
class JobJournal(
    private val file: File,
    private val clock: () -> Long = { System.currentTimeMillis() },
) {

    data class Entry(
        val phase: String,
        val startedAt: Long,
        val updatedAt: Long,
        val percent: Int,
        val detail: String,
    ) {
        fun lastedSeconds(now: Long): Long = ((now - startedAt) / 1000L).coerceAtLeast(0L)
    }

    private var lastBeatAt = 0L
    private var lastPercent = -1
    private var phaseName = "encode"
    private var startedAt = 0L

    /** 작업 시작 — 이 순간부터 파일이 남는다. */
    @Synchronized
    fun begin(phase: String, detail: String) {
        val now = clock()
        lastBeatAt = now
        lastPercent = -1
        phaseName = phase
        startedAt = now
        write(Entry(phase, now, now, 0, oneLine(detail)))
    }

    /**
     * 진행률 기록. 실제 파일 쓰기는 [MIN_INTERVAL_MS] 보다 자주 하지 않는다
     * (프레임마다 쓰면 저장장치를 긁어 오히려 느려진다). 진행률이 바뀌면 조금 더 자주 쓴다.
     */
    @Synchronized
    fun beat(percent: Int, detail: String, force: Boolean = false) {
        val now = clock()
        val changed = percent != lastPercent
        if (!force && !changed && now - lastBeatAt < MIN_INTERVAL_MS) return
        if (!force && changed && now - lastBeatAt < 400L) return
        if (startedAt == 0L) startedAt = read()?.startedAt ?: now
        lastBeatAt = now
        lastPercent = percent
        write(Entry(phaseName, startedAt, now, percent, oneLine(detail)))
    }

    /** 정상 종료(성공·실패·취소) — 더 이상 '끊긴 작업'이 아니다. */
    @Synchronized
    fun finish() {
        try {
            if (file.exists()) file.delete()
        } catch (ignored: Throwable) {
        }
    }

    fun read(): Entry? = try {
        if (file.isFile) parse(file.readText(Charsets.UTF_8)) else null
    } catch (t: Throwable) {
        null
    }

    /** 지난번 작업이 끝맺지 못하고 끊겼으면 그 기록을 돌려준다. */
    fun interrupted(): Entry? = read()

    private fun write(entry: Entry) {
        try {
            file.parentFile?.mkdirs()
            val tmp = File(file.parentFile, file.name + ".tmp")
            tmp.writeText(format(entry), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(format(entry), Charsets.UTF_8)
                tmp.delete()
            }
        } catch (ignored: Throwable) {
        }
    }

    companion object {
        const val MIN_INTERVAL_MS = 1500L

        fun format(e: Entry): String = buildString {
            append("version=1\n")
            append("phase=").append(oneLine(e.phase, 40)).append('\n')
            append("started=").append(e.startedAt).append('\n')
            append("updated=").append(e.updatedAt).append('\n')
            append("percent=").append(e.percent.coerceIn(0, 100)).append('\n')
            append("detail=").append(oneLine(e.detail)).append('\n')
        }

        fun parse(text: String): Entry? {
            if (text.isBlank()) return null
            val map = HashMap<String, String>()
            for (line in text.lineSequence()) {
                val at = line.indexOf('=')
                if (at <= 0) continue
                map[line.substring(0, at).trim()] = line.substring(at + 1).trim()
            }
            if (map["started"] == null) return null
            return Entry(
                phase = map["phase"] ?: "encode",
                startedAt = map["started"]?.toLongOrNull() ?: 0L,
                updatedAt = map["updated"]?.toLongOrNull() ?: 0L,
                percent = map["percent"]?.toIntOrNull()?.coerceIn(0, 100) ?: 0,
                detail = map["detail"] ?: "",
            )
        }
    }
}
