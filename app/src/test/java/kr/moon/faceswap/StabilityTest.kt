package kr.moon.faceswap

import kr.moon.faceswap.core.CrashBook
import kr.moon.faceswap.core.CrashRecord
import kr.moon.faceswap.core.EngineGate
import kr.moon.faceswap.core.JobJournal
import kr.moon.faceswap.core.MemoryGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * v2.1 '조용히 죽지 않기' 장치 검증 — 진행 기록(journal), 엔진 닫기 문(gate),
 * 메모리 사전 점검(guard), 복구 안내 문구.
 */
class StabilityTest {

    @get:Rule
    val tmp = TemporaryFolder()

    // ---------- JobJournal ----------

    private fun journal(): Pair<JobJournal, File> {
        val file = File(tmp.newFolder("journal"), "job_journal.txt")
        return JobJournal(file) to file
    }

    @Test
    fun journalSurvivesAsInterruptedUntilFinish() {
        val (j, file) = journal()
        assertNull("처음엔 흔적 없음", j.interrupted())
        j.begin("encode", "faceswap_a.mp4 · 0:12 · 1080p")
        assertTrue("시작하면 파일이 남는다", file.isFile)
        j.beat(42, "AI 합성 중 42% · 남은 시간 약 3분", force = true)

        // 프로세스가 여기서 강제 종료됐다고 가정 — 새 인스턴스로 읽는다.
        val entry = JobJournal(file).interrupted()
        assertNotNull("끊긴 작업으로 보인다", entry)
        assertEquals(42, entry!!.percent)
        assertEquals("encode", entry.phase)
        assertTrue("상세 기록: ${entry.detail}", entry.detail.contains("합성 중"))

        j.finish()
        assertNull("정상 종료하면 흔적을 지운다", JobJournal(file).interrupted())
    }

    @Test
    fun journalWritesAtMostEverySecondForSamePercent() {
        var now = 1_000_000L
        val file = File(tmp.newFolder("j2"), "j.txt")
        val j = JobJournal(file) { now }
        j.begin("encode", "시작")
        now += 100
        j.beat(10, "10%")
        val first = file.lastModified()
        now += 200
        j.beat(10, "10%")           // 같은 진행률·짧은 간격 → 쓰지 않는다
        assertEquals("같은 진행률은 몰아 쓰지 않는다", first, file.lastModified())
        now += 5_000
        j.beat(11, "11%", force = true)
        assertEquals(11, JobJournal(file).interrupted()?.percent)
    }

    @Test
    fun journalFormatRoundTrips() {
        val entry = JobJournal.Entry("encode", 1000L, 2000L, 77, "AI 합성 중 77%")
        val text = JobJournal.format(entry)
        val back = JobJournal.parse(text)
        assertEquals(entry, back)
        assertNull("빈 파일", JobJournal.parse(""))
        assertNull("깨진 파일", JobJournal.parse("쓰레기"))
    }

    @Test
    fun journalDetailStaysOnOneLine() {
        val text = JobJournal.format(JobJournal.Entry("encode", 1L, 2L, 3, "줄1\n줄2\t탭"))
        assertFalse("줄바꿈이 남으면 안 된다", text.contains("\n줄"))
        assertEquals(3, JobJournal.parse(text)?.percent)
    }

    // ---------- EngineGate ----------

    @Test
    fun gateNeverClosesWhileBusy() {
        val gate = EngineGate()
        var closes = 0
        assertTrue(gate.enter())
        assertFalse("쓰는 중에는 닫지 않는다", gate.closeIfIdle { closes++ })
        assertEquals(0, closes)
        gate.exit()
        assertTrue("다 쓰면 닫는다", gate.closeIfIdle { closes++ })
        assertEquals(1, closes)
        assertFalse("이미 닫힌 문으로는 못 들어간다", gate.enter())
        assertFalse("두 번 닫지 않는다", gate.closeIfIdle { closes++ })
        assertEquals(1, closes)
    }

    @Test
    fun gateReopensForNewEngine() {
        val gate = EngineGate()
        gate.closeIfIdle { }
        assertTrue(gate.isClosed())
        gate.reopen()
        assertFalse(gate.isClosed())
        assertTrue(gate.enter())
        gate.exit()
    }

    @Test
    fun gateForceCloseForTeardown() {
        val gate = EngineGate()
        var closed = false
        gate.enter()
        gate.forceClose { closed = true }
        assertTrue("비상 정지는 쓰는 중에도 닫는다", closed)
        assertFalse(gate.enter())
    }

    // ---------- MemoryGuard ----------

    private fun device(total: Long, avail: Long, heap: Long = 256, low: Boolean = false, bit64: Boolean = true) =
        MemoryGuard.Device(total, avail, heap, low, bit64)

    @Test
    fun plentyOfMemoryKeepsUserSettings() {
        val advice = MemoryGuard.assess(device(8000, 3000))
        assertEquals(MemoryGuard.Level.OK, advice.level)
        assertFalse("안전 모드로 낮추지 않는다", advice.needsSafeMode)
    }

    @Test
    fun tightMemoryDropsTo720pAndEveryOtherFrame() {
        val advice = MemoryGuard.assess(device(4000, 1200))
        assertEquals(MemoryGuard.Level.TIGHT, advice.level)
        assertTrue(advice.needsSafeMode)
        assertEquals(kr.moon.faceswap.core.Quality.HD720, advice.suggestedQuality)
        assertEquals(kr.moon.faceswap.core.FrameStep.HALF, advice.suggestedStep)
        assertTrue("이유를 알려 준다: ${advice.detail}", advice.detail.contains("720p"))
    }

    @Test
    fun lowMemoryGoesTo480pAndEveryThirdFrame() {
        val advice = MemoryGuard.assess(device(6000, 500))
        assertEquals(MemoryGuard.Level.RISKY, advice.level)
        assertEquals(kr.moon.faceswap.core.Quality.SD480, advice.suggestedQuality)
        assertEquals(kr.moon.faceswap.core.FrameStep.THIRD, advice.suggestedStep)
    }

    @Test
    fun lowMemoryFlagAloneTriggersRisk() {
        val advice = MemoryGuard.assess(device(8000, 4000, low = true))
        assertEquals(MemoryGuard.Level.RISKY, advice.level)
    }

    @Test
    fun thirtyTwoBitBuildIsWarned() {
        val advice = MemoryGuard.assess(device(8000, 3000, bit64 = false))
        assertEquals(MemoryGuard.Level.RISKY, advice.level)
        assertTrue("32비트 안내: ${advice.title}", advice.title.contains("32비트"))
        assertTrue(advice.detail.contains("64비트"))
    }

    @Test
    fun recoveryNoticeExplainsWhereItStopped() {
        val now = 10_000_000L
        val entry = JobJournal.Entry("encode", now - 12 * 60_000L, now - 5_000L, 63, "AI 합성 중 63%")
        val oom = CrashRecord(now, "encode", "encode", CrashBook.KIND_OOM, "메모리 부족", "", true)
        val text = MemoryGuard.recoveryNotice(entry, now, oom)
        assertTrue("진행 지점: $text", text.contains("63%"))
        assertTrue("12분: $text", text.contains("12분"))
        assertTrue("원인: $text", text.contains("메모리"))
        val noCrash = MemoryGuard.recoveryNotice(entry, now, null)
        assertTrue("원인 미상이면 화면 꺼짐 안내", noCrash.contains("화면"))
    }
}
