package kr.moon.faceswap.core

import android.content.Context
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** 앱에서 잡은 오류 한 건. */
data class CrashRecord(
    val at: Long,
    val thread: String,
    val tag: String,
    val kind: String,
    val headline: String,
    val detail: String,
    val fatal: Boolean,
) {
    val isOutOfMemory: Boolean get() = kind == CrashBook.KIND_OOM
    val whenLabel: String
        get() = SimpleDateFormat("M월 d일 HH:mm", Locale.KOREA).format(Date(at))
}

/**
 * 앱이 조용히 죽지 않도록 만드는 기록소.
 *
 * - [install] 로 `Thread.UncaughtExceptionHandler` 를 걸어 두면, 워커 스레드에서 난 예외도
 *   `filesDir/last_crash.txt` 에 남고 다음 실행 때 화면에 원인을 보여 줄 수 있다.
 * - 작업 중 예외는 [record] 로 남기고 [friendly] 로 사용자 말로 바꿔 안내한다.
 * - native(SIGSEGV) 처럼 자바에서 못 잡는 죽음은 여기 남지 않으므로,
 *   그 몫은 [JobJournal] 의 '끊긴 작업' 기록이 대신한다.
 */
object CrashBook {

    const val FILE_NAME = "last_crash.txt"
    const val KIND_OOM = "oom"
    const val KIND_CODEC = "codec"
    const val KIND_MODEL = "model"
    const val KIND_IO = "io"
    const val KIND_OTHER = "other"

    private const val MAX_BYTES = 96 * 1024

    private val STAMP = Regex("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}\\.\\d{3}")

    @Volatile
    private var installed = false

    @Volatile
    private var fatalHandlerInstalled = false

    /** 전역 예외 핸들러 설치(여러 번 불러도 한 번만). */
    fun install(context: Context) {
        if (fatalHandlerInstalled) return
        synchronized(this) {
            if (fatalHandlerInstalled) return
            val app = context.applicationContext ?: context
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { thread, error ->
                try {
                    record(app, "uncaught", error, fatal = true, threadName = thread?.name ?: "?")
                } catch (ignored: Throwable) {
                }
                if (previous != null) {
                    previous.uncaughtException(thread, error)
                } else {
                    android.os.Process.killProcess(android.os.Process.myPid())
                }
            }
            fatalHandlerInstalled = true
            installed = true
        }
    }

    /** 잡은 오류를 파일에 남긴다(앱은 계속 실행). */
    fun record(
        context: Context,
        tag: String,
        error: Throwable,
        fatal: Boolean = false,
        threadName: String = Thread.currentThread().name,
    ) {
        try {
            val file = file(context)
            val text = format(
                at = System.currentTimeMillis(),
                thread = threadName,
                tag = tag,
                error = error,
                fatal = fatal,
            )
            if (file.isFile && file.length() > MAX_BYTES) file.delete()
            file.appendText(text, Charsets.UTF_8)
            installed = true
        } catch (ignored: Throwable) {
        }
    }

    fun file(context: Context): File = File(context.filesDir, FILE_NAME)

    /** 가장 최근 오류(없으면 null). */
    fun readLast(context: Context): CrashRecord? {
        val records = readAll(context)
        return records.lastOrNull()
    }

    fun readAll(context: Context): List<CrashRecord> {
        return try {
            val f = file(context)
            if (!f.isFile) emptyList() else parse(f.readText(Charsets.UTF_8))
        } catch (t: Throwable) {
            emptyList()
        }
    }

    fun clear(context: Context) {
        try {
            file(context).delete()
        } catch (ignored: Throwable) {
        }
    }

    /** 사용자에게 보여 줄 한 줄 원인. */
    fun headline(error: Throwable): String = when (kindOf(error)) {
        KIND_OOM -> "메모리 부족 (OutOfMemory)"
        KIND_CODEC -> "폰 영상 코덱 오류"
        KIND_MODEL -> "AI 모델 실행 오류"
        KIND_IO -> "파일 읽기/쓰기 오류"
        else -> {
            val msg = error.message?.takeIf { it.isNotBlank() }
            val name = error.javaClass.simpleName
            if (msg != null) "$name: ${oneLine(msg, 80)}" else name
        }
    }

    /** 사용자가 바로 할 수 있는 일까지 적은 안내문. */
    fun friendly(error: Throwable): String = when (kindOf(error)) {
        KIND_OOM ->
            "메모리가 부족해 작업이 멈췄습니다. 화질을 720p로, 'AI 추론 간격'을 2~3프레임으로 낮춰 다시 시작해 주세요."
        KIND_CODEC -> {
            val info = (error as? android.media.MediaCodec.CodecException)?.diagnosticInfo
                ?.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""
            "이 영상의 코덱을 폰이 처리하지 못했습니다$info — 다른 영상(MP4/H.264)으로 시도해 주세요."
        }
        KIND_MODEL ->
            "AI 모델을 실행하지 못했습니다. 다른 앱을 닫아 메모리를 확보한 뒤 다시 시도하고, 계속되면 모델을 다시 받아 주세요."
        KIND_IO ->
            "영상 파일을 읽거나 결과를 쓰지 못했습니다. 갤러리에서 영상을 다시 골라 주세요."
        else -> {
            val msg = error.message?.takeIf { it.isNotBlank() }
            if (msg != null) oneLine(msg, 160) else error.javaClass.simpleName
        }
    }

    fun kindOf(error: Throwable): String {
        var t: Throwable? = error
        var guard = 0
        while (t != null && guard < 8) {
            when {
                t is OutOfMemoryError -> return KIND_OOM
                t is android.media.MediaCodec.CodecException -> return KIND_CODEC
                t is ai.onnxruntime.OrtException -> return KIND_MODEL
                t is java.io.IOException -> return KIND_IO
            }
            t = t.cause
            guard++
        }
        return KIND_OTHER
    }

    // ---------- 형식 ----------

    internal fun format(at: Long, thread: String, tag: String, error: Throwable, fatal: Boolean): String {
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date(at))
        val sw = StringWriter()
        PrintWriter(sw).use { error.printStackTrace(it) }
        val stack = sw.toString().trimEnd()
        val body = if (stack.length > 6000) stack.take(6000) + "\n…(생략)" else stack
        return buildString {
            append("=== ").append(stamp).append(' ').append(if (fatal) "FATAL" else "ERROR")
            append(" [").append(tag).append("] thread=").append(oneLine(thread, 40)).append('\n')
            append("kind=").append(kindOf(error)).append('\n')
            append("headline=").append(oneLine(headline(error), 160)).append('\n')
            append(body).append('\n')
        }
    }

    internal fun parse(text: String): List<CrashRecord> {
        if (text.isBlank()) return emptyList()
        val out = ArrayList<CrashRecord>()
        val chunks = text.split("\n=== ")
        for (raw in chunks) {
            val chunk = if (raw.startsWith("=== ")) raw else "=== $raw"
            val firstLine = chunk.lineSequence().firstOrNull() ?: continue
            if (!firstLine.startsWith("=== ")) continue
            val isFatal = firstLine.contains("FATAL")
            val head = firstLine.removePrefix("=== ")
            val stampText = STAMP.find(head)?.value
            val at = if (stampText == null) {
                0L
            } else {
                try {
                    SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).parse(stampText)?.time ?: 0L
                } catch (t: Throwable) {
                    0L
                }
            }
            val tag = Regex("\\[([^\\]]*)]").find(firstLine)?.groupValues?.getOrNull(1) ?: ""
            val thread = Regex("thread=([^\\s]+)").find(firstLine)?.groupValues?.getOrNull(1) ?: "?"
            val kind = chunk.lineSequence().firstOrNull { it.startsWith("kind=") }
                ?.removePrefix("kind=")?.trim() ?: KIND_OTHER
            val headline = chunk.lineSequence().firstOrNull { it.startsWith("headline=") }
                ?.removePrefix("headline=")?.trim() ?: ""
            out.add(
                CrashRecord(
                    at = at,
                    thread = thread,
                    tag = tag,
                    kind = kind,
                    headline = headline,
                    detail = oneLine(chunk, 4000),
                    fatal = isFatal,
                ),
            )
        }
        return out
    }
}
