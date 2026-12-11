package kr.moon.faceswap

import kr.moon.faceswap.core.IntRect
import kr.moon.faceswap.core.SheetSplit
import kr.moon.faceswap.core.SheetSplit.Grid
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 시트 1장 격자 분할 기하 — 2×2 / 1×3 / 1×4, 여백 크롭, 썸네일 축소. */
class SheetSplitTest {

    @Test
    fun grid2x2CoversWholeImageWithoutGaps() {
        val cells = SheetSplit.cells(1000, 800, Grid.GRID_2X2)
        assertEquals(4, cells.size)
        assertEquals(IntRect(0, 0, 500, 400), cells[0])
        assertEquals(IntRect(500, 0, 1000, 400), cells[1])
        assertEquals(IntRect(0, 400, 500, 800), cells[2])
        assertEquals(IntRect(500, 400, 1000, 800), cells[3])
        for (c in cells) assertEquals(200_000L, c.area)
    }

    @Test
    fun grid1x3SplitsHorizontally() {
        val cells = SheetSplit.cells(900, 600, Grid.ROW_3)
        assertEquals(3, cells.size)
        assertEquals(0, cells[0].left)
        assertEquals(300, cells[0].right)
        assertEquals(300, cells[1].left)
        assertEquals(600, cells[1].right)
        assertEquals(900, cells[2].right)
        for (c in cells) {
            assertEquals(0, c.top)
            assertEquals(600, c.bottom)
        }
    }

    @Test
    fun grid1x4KeepsRemainderInLastCell() {
        val cells = SheetSplit.cells(1000, 500, Grid.ROW_4)
        assertEquals(4, cells.size)
        val sum = cells.sumOf { it.width }
        assertEquals("빈 틈 없이 전체 폭", 1000, sum)
        assertEquals(1000, cells.last().right)
        assertEquals(250, cells[0].width)
        assertEquals(250, cells[3].width)
    }

    @Test
    fun oddSizeHasNoHoles() {
        val cells = SheetSplit.cells(641, 481, Grid.GRID_2X2)
        assertEquals(0, cells[0].left)
        assertEquals(641, cells[1].right)
        assertEquals(481, cells[3].bottom)
        // 칸 사이 경계가 맞물린다
        assertEquals(cells[0].right, cells[1].left)
        assertEquals(cells[0].bottom, cells[2].top)
    }

    @Test
    fun marginExpandsButStaysInsideImage() {
        val box = IntRect(100, 100, 200, 200)
        val padded = SheetSplit.withMargin(box, 640, 480, 0.25f)
        assertEquals(75, padded.left)
        assertEquals(225, padded.right)
        val edge = SheetSplit.withMargin(IntRect(0, 0, 100, 100), 640, 480, 0.5f)
        assertEquals(0, edge.left)
        assertEquals(0, edge.top)
        assertEquals(150, edge.right)
    }

    @Test
    fun cropExtractsTheRightPixels() {
        val w = 4
        val h = 3
        val argb = IntArray(w * h) { it } // 값 = 인덱스
        val crop = SheetSplit.crop(argb, w, h, IntRect(1, 1, 3, 3))
        assertEquals(4, crop.size)
        assertEquals(intArrayOf(5, 6, 9, 10).toList(), crop.toList())
    }

    @Test
    fun cropClampsOutOfBounds() {
        val argb = IntArray(9) { 0xFF00FF00.toInt() }
        val crop = SheetSplit.crop(argb, 3, 3, IntRect(-5, -5, 99, 99))
        assertEquals(9, crop.size)
        assertEquals(0, SheetSplit.crop(argb, 3, 3, IntRect(2, 2, 2, 2)).size)
    }

    @Test
    fun thumbKeepsAspectAndCapsLongSide() {
        val w = 640
        val h = 480
        val argb = IntArray(w * h) { 0xFF336699.toInt() }
        val (thumb, tw, th) = SheetSplit.thumb(argb, w, h, 180)
        assertEquals(180, tw)
        assertEquals(135, th)
        assertEquals(180 * 135, thumb.size)
        // 작은 이미지는 그대로 둔다
        val small = IntArray(100 * 50) { 0xFF336699.toInt() }
        val (same, sw, sh) = SheetSplit.thumb(small, 100, 50, 180)
        assertEquals(100, sw)
        assertEquals(50, sh)
        assertEquals(5000, same.size)
    }

    @Test
    fun thumbPreservesColourMix() {
        val argb = intArrayOf(
            0xFFFF0000.toInt(), 0xFF00FF00.toInt(),
            0xFF0000FF.toInt(), 0xFFFFFFFF.toInt(),
        )
        val (thumb, tw, th) = SheetSplit.thumb(argb, 2, 2, 1)
        assertEquals(1, tw)
        assertEquals(1, th)
        val r = (thumb[0] shr 16) and 0xFF
        val g = (thumb[0] shr 8) and 0xFF
        val b = thumb[0] and 0xFF
        assertTrue("평균 색 ($r,$g,$b)", r in 120..140 && g in 120..140 && b in 120..140)
        assertEquals(0xFF, (thumb[0] ushr 24) and 0xFF)
    }

    @Test
    fun rankPutsBigAndConfidentFirst() {
        data class F(val name: String, val area: Float, val score: Float)
        val faces = listOf(
            F("small-bright", 10f, 0.99f),
            F("big", 100f, 0.7f),
            F("medium", 40f, 0.95f),
        )
        val ranked = SheetSplit.rank(faces, { it.area }, { it.score }, 2)
        assertEquals(listOf("big", "medium"), ranked.map { it.name })
        assertEquals(3, SheetSplit.rank(faces, { it.area }, { it.score }, 10).size)
    }

    @Test
    fun gridLabelsMatchButtons() {
        assertEquals("2×2", Grid.GRID_2X2.label)
        assertEquals("1×3", Grid.ROW_3.label)
        assertEquals("1×4", Grid.ROW_4.label)
        assertEquals(3, Grid.entries.size)
        assertEquals(0, SheetSplit.cells(0, 100, Grid.GRID_2X2).size)
    }
}
