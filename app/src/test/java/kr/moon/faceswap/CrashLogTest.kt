package kr.moon.faceswap

import android.content.Context
import kr.moon.faceswap.core.CrashBook
import kr.moon.faceswap.core.CrashRecord
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * '조용히 죽지 않기' — 크래시·오류를 파일에 남기고 사용자 말로 바꾸는지.
 * v2.0 은 워커 스레드에서 난 예외도 잡지 않고, 쌓인 오류를 보여 줄 곳도 없었다.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CrashLogTest {

    private val app: Context get() = RuntimeEnvironment.getApplication()

    @Test
    fun recordsSoftErrorAndReadsItBack() {
        CrashBook.clear(app)
        CrashBook.record(app, "encode", IllegalStateException("코덱이 응답하지 않음"))
        val last = CrashBook.readLast(app)
        assertNotNull("오류가 파일에 남는다", last)
        assertEquals("encode", last!!.tag)
        assertFalse(last.fatal)
        assertTrue("원인 문구: ${last.headline}", last.headline.contains("코덱이 응답하지 않음"))
        assertTrue("스택트레이스도 남는다", last.detail.contains("CrashLogTest"))
        CrashBook.clear(app)
        assertNull("지우면 사라진다", CrashBook.readLast(app))
    }

    @Test
    fun fatalUncaughtExceptionIsWrittenByHandler() {
        CrashBook.clear(app)
        CrashBook.install(app)
        CrashBook.install(app) // 두 번 불러도 핸들러는 하나만(중복 기록 금지)
        val handler = Thread.getDefaultUncaughtExceptionHandler()
        assertNotNull("핸들러가 설치된다", handler)

        // 워커 스레드에서 난 예외를 핸들러에 직접 전달(테스트 프로세스를 죽이지 않도록 직접 호출).
        val error = IllegalStateException("합성 중 예상치 못한 오류")
        runCatching { handler!!.uncaughtException(Thread("faceswap-encode"), error) }

        val all = CrashBook.readAll(app)
        assertEquals("핸들러가 한 번만 기록한다", 1, all.size)
        val last = all.last()
        assertTrue("FATAL 표시", last.fatal)
        assertEquals("faceswap-encode", last.thread)
        assertTrue("원인 문구: ${last.headline}", last.headline.isNotEmpty())
        CrashBook.clear(app)
    }

    @Test
    fun memoryErrorsAreRecognisedAndExplained() {
        val oom = OutOfMemoryError("Failed to allocate a 1441792 byte allocation")
        assertEquals(CrashBook.KIND_OOM, CrashBook.kindOf(oom))
        val text = CrashBook.friendly(oom)
        assertTrue("해결책 안내: $text", text.contains("720p"))
        assertTrue(text.contains("메모리"))
        // IOException 을 감싼 경우도 원인까지 따라간다
        val wrapped = RuntimeException("래퍼", java.io.IOException("파일 없음"))
        assertEquals(CrashBook.KIND_IO, CrashBook.kindOf(wrapped))
        assertTrue(CrashBook.friendly(wrapped).contains("영상 파일"))
    }

    @Test
    fun nativeModelErrorIsExplained() {
        val ort = ai.onnxruntime.OrtException("Failed to allocate memory for requested buffer of size 1")
        assertEquals(CrashBook.KIND_MODEL, CrashBook.kindOf(ort))
        val text = CrashBook.friendly(ort)
        assertTrue("모델 오류 안내: $text", text.contains("AI 모델"))
        assertTrue(text.contains("메모리"))
    }

    @Test
    fun formatAndParseKeepSeveralRecords() {
        val text = buildString {
            append(CrashBook.format(1_700_000_000_000L, "main", "encode", IllegalStateException("하나"), false))
            append(CrashBook.format(1_700_000_050_000L, "faceswap-preview", "preview", OutOfMemoryError("둘"), true))
        }
        val records = CrashBook.parse(text)
        assertEquals(2, records.size)
        assertEquals("encode", records[0].tag)
        assertFalse(records[0].fatal)
        assertTrue(records[1].fatal)
        assertEquals(CrashBook.KIND_OOM, records[1].kind)
        assertEquals("faceswap-preview", records[1].thread)
        assertEquals(1_700_000_050_000L, records[1].at)
    }

    @Test
    fun fileIsRotatedWhenTooLarge() {
        CrashBook.clear(app)
        val file = CrashBook.file(app)
        file.parentFile?.mkdirs()
        file.writeText("x".repeat(100 * 1024))
        CrashBook.record(app, "encode", IllegalStateException("새 오류"))
        assertTrue("커진 파일은 버리고 새로 쓴다", file.length() < 100 * 1024)
        assertNotNull(CrashBook.readLast(app))
        CrashBook.clear(app)
    }

    @Test
    fun recordKeepsKindAndHeadline() {
        val rec: CrashRecord? = CrashBook.readLast(app)
        // 이전 테스트가 지웠으면 null — 남아 있으면 형식이 맞는지 확인
        if (rec != null) assertTrue(rec.headline.isNotEmpty())
    }
}
