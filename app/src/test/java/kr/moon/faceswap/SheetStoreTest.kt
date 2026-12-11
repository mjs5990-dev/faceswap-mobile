package kr.moon.faceswap

import kr.moon.faceswap.core.CharacterSheet
import kr.moon.faceswap.core.CharacterSheetStore
import kr.moon.faceswap.core.SheetNaming
import kr.moon.faceswap.core.SheetSlot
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
 * 캐릭터 시트 로컬 저장/불러오기 — 100% 오프라인(`filesDir/character_sheets`).
 * 임베딩·각도·썸네일이 그대로 살아나야 앱을 껐다 켜도 각도 매칭이 유지된다.
 */
class SheetStoreTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private fun store(): CharacterSheetStore = CharacterSheetStore(File(tmp.root, "character_sheets"))

    private fun embedding(seed: Int, size: Int = 512): FloatArray =
        FloatArray(size) { i -> ((i * 31 + seed * 17) % 97) / 97f - 0.5f }

    private fun slot(index: Int, yaw: Float, w: Int = 8, h: Int = 8): SheetSlot = SheetSlot(
        id = "s$index",
        yaw = yaw,
        embedding = embedding(index),
        latent = FloatArray(0),
        thumb = IntArray(w * h) { 0xFF000000.toInt() or (index * 128 + it % 128) },
        thumbWidth = w,
        thumbHeight = h,
    )

    private fun sheet(id: String = "내 얼굴", slots: List<SheetSlot> = listOf(
        slot(1, -0.35f),
        slot(2, 0.02f),
        slot(3, 0.31f),
    )): CharacterSheet = CharacterSheet(id, id, slots)

    @Test
    fun saveThenLoadKeepsEverything() {
        val store = store()
        val id = store.save(sheet())
        assertEquals("내 얼굴", id)
        val loaded = store.load("내 얼굴")
        assertNotNull(loaded)
        loaded!!
        assertEquals("내 얼굴", loaded.name)
        assertEquals(3, loaded.slots.size)
        assertEquals(-0.35f, loaded.slots[0].yaw, 1e-4f)
        assertEquals(0.31f, loaded.slots[2].yaw, 1e-4f)
        assertEquals(512, loaded.slots[1].embedding.size)
        assertEquals(embedding(2)[100], loaded.slots[1].embedding[100], 1e-4f)
        // 썸네일은 원시 ARGB 로 그대로
        assertEquals(8, loaded.slots[0].thumbWidth)
        assertEquals(8, loaded.slots[0].thumbHeight)
        assertEquals(64, loaded.slots[0].thumb.size)
        assertEquals(slot(3, 0f).thumb[5], loaded.slots[2].thumb[5])
    }

    @Test
    fun listReportsSheetsAndCounts() {
        val store = store()
        store.save(sheet(id = "시트A"))
        store.save(sheet(id = "시트B", slots = listOf(slot(1, 0f), slot(2, 0.4f))))
        val list = store.list()
        assertEquals(2, list.size)
        assertEquals(setOf("시트A", "시트B"), list.map { it.id }.toSet())
        assertEquals(3, list.first { it.id == "시트A" }.slotCount)
        assertEquals(2, list.first { it.id == "시트B" }.slotCount)
        assertTrue(list.first().label().contains("장"))
    }

    @Test
    fun savingSameNameOverwritesAndDropsStaleThumbs() {
        val store = store()
        store.save(sheet(id = "같은이름", slots = listOf(slot(1, 0f), slot(2, 0.2f), slot(3, 0.4f))))
        store.save(sheet(id = "같은이름", slots = listOf(slot(1, 0f))))
        val dir = File(tmp.root, "character_sheets")
        val thumbs = dir.listFiles { f -> f.name.endsWith(".argb") }!!.map { it.name }
        assertEquals("썸네일이 남지 않는다: $thumbs", 1, thumbs.size)
        assertEquals(1, store.list().size)
        assertEquals(1, store.load("같은이름")!!.slots.size)
    }

    @Test
    fun deleteRemovesSheetAndThumbs() {
        val store = store()
        store.save(sheet(id = "지울시트"))
        assertTrue(store.delete("지울시트"))
        assertNull(store.load("지울시트"))
        assertEquals(0, store.list().size)
        val leftovers = File(tmp.root, "character_sheets").listFiles()!!.filter { it.name.contains("지울시트") }
        assertTrue("남은 파일: $leftovers", leftovers.isEmpty())
        assertFalse(store.delete("없는시트"))
    }

    @Test
    fun missingAndCorruptFilesReturnNull() {
        val store = store()
        assertNull(store.load("없음"))
        val dir = File(tmp.root, "character_sheets")
        dir.mkdirs()
        File(dir, "깨진.sheet").writeText("이건 시트 파일이 아님")
        assertNull(store.load("깨진"))
        assertEquals("헤더 없는 파일은 목록에도 안 나온다", 0, store.list().size)

        File(dir, "빈칸.sheet").writeText("FACESHEET 1\nname=빈칸\nupdated=1\nslots=1\n")
        assertNull("슬롯이 없으면 null", store.load("빈칸"))
    }

    @Test
    fun corruptThumbDoesNotLoseTheSheet() {
        val store = store()
        store.save(sheet(id = "썸네일손상"))
        val dir = File(tmp.root, "character_sheets")
        val thumb = dir.listFiles { f -> f.name.endsWith(".argb") }!!.first()
        thumb.writeBytes(byteArrayOf(0, 0))
        val loaded = store.load("썸네일손상")
        assertNotNull("임베딩·각도는 살아남는다", loaded)
        assertEquals(3, loaded!!.slots.size)
        assertEquals(512, loaded.slots[0].embedding.size)
    }

    @Test
    fun namesAreSanitisedForFiles() {
        assertEquals("내얼굴", SheetNaming.sanitize("내/얼굴"))
        assertEquals("abc", SheetNaming.sanitize("  abc  "))
        assertNull(SheetNaming.sanitize("   "))
        assertNull(SheetNaming.sanitize("///"))
        val long = SheetNaming.sanitize("가".repeat(60))
        assertTrue("길이 제한: ${long!!.length}", long.length <= 24)
        assertEquals("캐릭터 시트 2", SheetNaming.defaultName(2))
    }

    @Test
    fun storeRejectsEmptySheet() {
        val store = store()
        assertNull(store.save(CharacterSheet("빈", "빈", emptyList())))
        assertNull(store.load(""))
    }

    @Test
    fun atMostSixSlotsAreStored() {
        val store = store()
        val many = (1..9).map { slot(it, (it - 5) * 0.1f) }
        store.save(CharacterSheet("많음", "많음", many))
        val loaded = store.load("많음")!!
        assertEquals(CharacterSheet.MAX_SLOTS, loaded.slots.size)
        assertEquals(6, store.list().first().slotCount)
    }

    @Test
    fun sheetSummaryUsesAngleLabels() {
        val loaded = run {
            val store = store()
            store.save(sheet(id = "각도"))
            store.load("각도")!!
        }
        assertTrue("요약: ${loaded.summary()}", loaded.summary().contains("정면"))
        assertTrue(loaded.summary().contains("좌측") || loaded.summary().contains("우측"))
        assertEquals(3, loaded.yaws().size)
    }

    @Test
    fun reloadSurvivesNewStoreInstance() {
        val dir = File(tmp.root, "character_sheets")
        CharacterSheetStore(dir).save(sheet(id = "재시작"))
        val again = CharacterSheetStore(dir)
        assertEquals(1, again.list().size)
        assertEquals(3, again.load("재시작")!!.slots.size)
    }
}
