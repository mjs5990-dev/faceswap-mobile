package kr.moon.faceswap.core

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 캐릭터 시트 한 칸 — 각도 하나의 얼굴.
 *
 * @param yaw [FacePose.yaw] 비율(-1 좌 .. +1 우)
 * @param embedding w600k_r50 512차원 L2 정규화 임베딩
 * @param latent 임베딩 @ emap 결과(1×512, 단위벡터) — 매 프레임 재계산하지 않는다
 * @param thumb 저장·표시용 작은 ARGB 미리보기
 */
class SheetSlot(
    val id: String,
    val yaw: Float,
    val embedding: FloatArray,
    val latent: FloatArray = FloatArray(0),
    val thumb: IntArray = IntArray(0),
    val thumbWidth: Int = 0,
    val thumbHeight: Int = 0,
    /** 랜드마크로 검출된 얼굴인지(격자 분할 폴백이면 false). */
    val detected: Boolean = true,
) {
    val angleLabel: String get() = FacePose.label(yaw)
    val band: AngleBand get() = FacePose.band(yaw)
    fun thumbLabel(): String = if (detected) angleLabel else "분할"

    fun withLatent(next: FloatArray): SheetSlot =
        SheetSlot(id, yaw, embedding, next, thumb, thumbWidth, thumbHeight, detected)

    fun withThumb(argb: IntArray, w: Int, h: Int): SheetSlot =
        SheetSlot(id, yaw, embedding, latent, argb, w, h, detected)
}

/** 이름이 붙은 캐릭터 시트 세트(최대 [MAX_SLOTS]칸). */
class CharacterSheet(
    val id: String,
    val name: String,
    val slots: List<SheetSlot>,
    val updatedAt: Long = System.currentTimeMillis(),
) {
    fun yaws(): FloatArray = FloatArray(slots.size) { slots[it].yaw }

    fun summary(): String = FacePose.summary(yaws())

    companion object {
        const val MAX_SLOTS = 6
    }
}

/** 시트 목록 한 줄(불러오기 화면용). */
data class SheetInfo(
    val id: String,
    val name: String,
    val slotCount: Int,
    val updatedAt: Long,
) {
    fun label(): String = "$name · ${slotCount}장"
}

object SheetNaming {
    private val BAD = Regex("[\\\\/:*?\"<>|\\u0000-\\u001f]")

    /** 파일 이름으로 쓸 수 있는 이름. 비었으면 null. */
    fun sanitize(raw: String): String? {
        val cleaned = BAD.replace(raw, "").replace(Regex("\\s+"), " ").trim()
        if (cleaned.isEmpty()) return null
        return cleaned.take(24).trim()
    }

    fun defaultName(count: Int): String = "캐릭터 시트 $count"
}

/**
 * 캐릭터 시트를 폰 안(`filesDir/character_sheets/`)에 저장·불러오기·삭제한다.
 *
 * 네트워크를 쓰지 않고, 썸네일도 텍스트도 이 폴더 밖으로 나가지 않는다.
 * 형식은 사람이 읽을 수 있는 한 줄짜리 텍스트 + 썸네일 원시 ARGB 파일이다.
 *
 *  ```
 *  FACESHEET 1
 *  name=캐릭터 시트 1
 *  updated=1765...
 *  slots=3
 *  slot=<id>|<yaw>|<w>|<h>|<thumb파일>|<임베딩 512개>
 *  ```
 */
class CharacterSheetStore(private val dir: File) {

    fun list(): List<SheetInfo> {
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(EXT) } ?: return emptyList()
        val out = ArrayList<SheetInfo>()
        for (f in files) {
            val id = f.name.removeSuffix(EXT)
            val head = try {
                parseHeader(f)
            } catch (t: Throwable) {
                null
            } ?: continue
            out.add(SheetInfo(id, head.name, head.slotCount, head.updated))
        }
        return out.sortedByDescending { it.updatedAt }
    }

    fun exists(id: String): Boolean = fileOf(id).exists()

    /** 저장(같은 이름은 덮어쓴다). @return 저장된 시트 id, 실패하면 null */
    fun save(sheet: CharacterSheet): String? {
        val id = SheetNaming.sanitize(sheet.id) ?: return null
        val slots = sheet.slots.take(CharacterSheet.MAX_SLOTS)
        if (slots.isEmpty()) return null
        if (!dir.exists() && !dir.mkdirs()) return null
        // 이전 썸네일 정리(칸 수가 줄었을 때 남지 않게)
        deleteThumbs(id, keep = slots.map { "${id}__${it.id}$THUMB" }.toSet())
        val lines = ArrayList<String>()
        lines.add(HEADER)
        lines.add("name=${sheet.name.replace('\n', ' ')}")
        lines.add("updated=${System.currentTimeMillis()}")
        lines.add("slots=${slots.size}")
        for (slot in slots) {
            val safeSlot = SheetNaming.sanitize(slot.id) ?: "slot${slots.indexOf(slot)}"
            val thumbName = "${id}__${safeSlot}$THUMB"
            if (slot.thumb.isNotEmpty() && slot.thumbWidth > 0 && slot.thumbHeight > 0) {
                writeThumb(File(dir, thumbName), slot.thumb, slot.thumbWidth, slot.thumbHeight)
            }
            lines.add(
                "slot=$safeSlot|${fmt(slot.yaw)}|${slot.thumbWidth}|${slot.thumbHeight}|$thumbName|" +
                    slot.embedding.joinToString(",") { fmt(it) },
            )
        }
        val target = fileOf(id)
        try {
            target.writeText(lines.joinToString("\n"), Charsets.UTF_8)
        } catch (t: Throwable) {
            return null
        }
        return id
    }

    fun load(id: String): CharacterSheet? {
        val safe = SheetNaming.sanitize(id) ?: return null
        val file = fileOf(safe)
        if (!file.exists()) return null
        val text = try {
            file.readText(Charsets.UTF_8)
        } catch (t: Throwable) {
            return null
        }
        val lines = text.split('\n')
        if (lines.isEmpty() || !lines[0].startsWith(HEADER)) return null
        var name = safe
        var updated = 0L
        val slots = ArrayList<SheetSlot>()
        for (line in lines.drop(1)) {
            when {
                line.startsWith("name=") -> name = line.removePrefix("name=")
                line.startsWith("updated=") -> updated = line.removePrefix("updated=").toLongOrNull() ?: 0L
                line.startsWith("slot=") -> {
                    val parts = line.removePrefix("slot=").split('|')
                    if (parts.size < 6) continue
                    val slotId = parts[0].ifBlank { "slot${slots.size}" }
                    val yaw = parts[1].toFloatOrNull() ?: continue
                    val tw = parts[2].toIntOrNull() ?: 0
                    val th = parts[3].toIntOrNull() ?: 0
                    val thumbName = parts[4]
                    val embedding = parts[5].split(',').mapNotNull { it.trim().toFloatOrNull() }.toFloatArray()
                    if (embedding.size < 8) continue
                    val thumb = try {
                        readThumb(File(dir, thumbName))
                    } catch (t: Throwable) {
                        null
                    }
                    slots.add(
                        SheetSlot(
                            id = slotId,
                            yaw = yaw,
                            embedding = embedding,
                            thumb = thumb?.first ?: IntArray(0),
                            thumbWidth = thumb?.second ?: tw,
                            thumbHeight = thumb?.third ?: th,
                        ),
                    )
                }
            }
        }
        if (slots.isEmpty()) return null
        return CharacterSheet(safe, name, slots.take(CharacterSheet.MAX_SLOTS), updated)
    }

    fun delete(id: String): Boolean {
        val safe = SheetNaming.sanitize(id) ?: return false
        val file = fileOf(safe)
        deleteThumbs(safe, keep = emptySet())
        return if (file.exists()) file.delete() else false
    }

    private fun fileOf(id: String): File = File(dir, "$id$EXT")

    private fun deleteThumbs(id: String, keep: Set<String>) {
        val files = dir.listFiles() ?: return
        val prefix = "${id}__"
        for (f in files) {
            if (!f.isFile) continue
            if (!f.name.endsWith(THUMB)) continue
            if (!f.name.startsWith(prefix)) continue
            if (f.name in keep) continue
            try {
                f.delete()
            } catch (ignored: Throwable) {
            }
        }
    }

    private fun writeThumb(file: File, argb: IntArray, w: Int, h: Int) {
        DataOutputStream(FileOutputStream(file).buffered()).use { out ->
            out.writeInt(w)
            out.writeInt(h)
            for (i in 0 until w * h) out.writeInt(argb.getOrElse(i) { 0 })
        }
    }

    private fun readThumb(file: File): Triple<IntArray, Int, Int>? {
        if (!file.exists()) return null
        DataInputStream(FileInputStream(file).buffered()).use { input ->
            val w = input.readInt()
            val h = input.readInt()
            if (w <= 0 || h <= 0 || w * h > 4_000_000) return null
            val argb = IntArray(w * h)
            for (i in 0 until w * h) argb[i] = input.readInt()
            return Triple(argb, w, h)
        }
    }

    private class Head(val name: String, val slotCount: Int, val updated: Long)

    private fun parseHeader(file: File): Head? {
        var name = file.name.removeSuffix(EXT)
        var slots = 0
        var updated = 0L
        var seen = false
        file.useLines(Charsets.UTF_8) { lines ->
            for (line in lines) {
                if (line.startsWith(HEADER)) {
                    seen = true
                } else if (line.startsWith("name=")) {
                    name = line.removePrefix("name=")
                } else if (line.startsWith("updated=")) {
                    updated = line.removePrefix("updated=").toLongOrNull() ?: 0L
                } else if (line.startsWith("slots=")) {
                    slots = line.removePrefix("slots=").toIntOrNull() ?: 0
                }
                if (line.isNotEmpty() && !line.startsWith(HEADER) && slots > 0 && updated > 0) break
            }
        }
        return if (seen) Head(name, slots, updated) else null
    }

    private fun fmt(v: Float): String = String.format(Locale.US, "%.5f", v)

    companion object {
        const val HEADER = "FACESHEET 1"
        const val EXT = ".sheet"
        const val THUMB = ".argb"
    }
}

/** 정수 사각형(좌상·우하, 우하 제외). */
data class IntRect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
    val area: Long get() = width.toLong() * height.toLong()
    fun clampTo(w: Int, h: Int): IntRect = IntRect(
        left.coerceIn(0, max(0, w - 1)),
        top.coerceIn(0, max(0, h - 1)),
        right.coerceIn(1, w),
        bottom.coerceIn(1, h),
    )
}

/**
 * 캐릭터 시트 이미지 1장을 **수동 격자 분할**한다.
 *
 * 자동 얼굴 검출이 일부 얼굴을 놓치는 시트(콜라주·만화풍·작은 얼굴)를 위해
 * 사용자가 2×2 / 1×3 / 1×4 로 한 번에 잘라 쓸 수 있게 한다.
 */
object SheetSplit {

    enum class Grid(val label: String, val cols: Int, val rows: Int) {
        GRID_2X2("2×2", 2, 2),
        ROW_3("1×3", 3, 1),
        ROW_4("1×4", 4, 1),
    }

    /** 격자 칸들 — 나머지 픽셀은 마지막 칸이 가져간다(빈 틈 없음). */
    fun cells(width: Int, height: Int, grid: Grid): List<IntRect> {
        if (width <= 0 || height <= 0) return emptyList()
        val out = ArrayList<IntRect>(grid.cols * grid.rows)
        for (r in 0 until grid.rows) {
            val top = height * r / grid.rows
            val bottom = if (r == grid.rows - 1) height else height * (r + 1) / grid.rows
            for (c in 0 until grid.cols) {
                val left = width * c / grid.cols
                val right = if (c == grid.cols - 1) width else width * (c + 1) / grid.cols
                if (right > left && bottom > top) out.add(IntRect(left, top, right, bottom))
            }
        }
        return out
    }

    /** 얼굴 상자에 여백을 더한 크롭 영역(이미지 밖으로 나가지 않게 자른다). */
    fun withMargin(box: IntRect, width: Int, height: Int, margin: Float): IntRect {
        val mw = (box.width * margin).roundToInt()
        val mh = (box.height * margin).roundToInt()
        return IntRect(
            left = (box.left - mw).coerceIn(0, max(0, width - 1)),
            top = (box.top - mh).coerceIn(0, max(0, height - 1)),
            right = (box.right + mw).coerceIn(1, width),
            bottom = (box.bottom + mh).coerceIn(1, height),
        )
    }

    /** ARGB 이미지에서 사각형만 잘라 새 배열로 준다. */
    fun crop(argb: IntArray, width: Int, height: Int, rect: IntRect): IntArray {
        val r = rect.clampTo(width, height)
        val w = r.width
        val h = r.height
        if (w <= 0 || h <= 0) return IntArray(0)
        val out = IntArray(w * h)
        for (y in 0 until h) {
            val src = (r.top + y) * width + r.left
            if (src < 0 || src + w > argb.size) continue
            System.arraycopy(argb, src, out, y * w, w)
        }
        return out
    }

    /** 미리보기 썸네일 — 긴 변 [maxSide] 로 줄인 ARGB(박스 평균, 알파는 255). */
    fun thumb(argb: IntArray, width: Int, height: Int, maxSide: Int = 180): Triple<IntArray, Int, Int> {
        if (width <= 0 || height <= 0 || argb.isEmpty()) return Triple(IntArray(0), 0, 0)
        val long = max(width, height)
        if (long <= maxSide) return Triple(argb.copyOf(), width, height)
        val scale = maxSide.toFloat() / long
        val tw = max(1, (width * scale).roundToInt())
        val th = max(1, (height * scale).roundToInt())
        val out = IntArray(tw * th)
        val sx = width.toFloat() / tw
        val sy = height.toFloat() / th
        for (y in 0 until th) {
            val y0 = (y * sy).toInt().coerceIn(0, height - 1)
            val y1 = (((y + 1) * sy).toInt()).coerceIn(y0 + 1, height)
            for (x in 0 until tw) {
                val x0 = (x * sx).toInt().coerceIn(0, width - 1)
                val x1 = (((x + 1) * sx).toInt()).coerceIn(x0 + 1, width)
                var r = 0L
                var g = 0L
                var b = 0L
                var n = 0
                for (yy in y0 until y1) {
                    val row = yy * width
                    for (xx in x0 until x1) {
                        val p = argb[row + xx]
                        r += (p shr 16) and 0xFF
                        g += (p shr 8) and 0xFF
                        b += p and 0xFF
                        n++
                    }
                }
                val cnt = max(1, n)
                out[y * tw + x] = (0xFF shl 24) or
                    ((r / cnt).toInt() shl 16) or
                    ((g / cnt).toInt() shl 8) or
                    (b / cnt).toInt()
            }
        }
        return Triple(out, tw, th)
    }

    /** 검출 얼굴들을 신뢰도×크기 순으로 정렬해 최대 [max] 개. */
    fun <T> rank(items: List<T>, area: (T) -> Float, score: (T) -> Float, max: Int): List<T> =
        items.sortedByDescending { area(it) * score(it) }.take(max)

    fun clamp(v: Int, lo: Int, hi: Int): Int = min(max(v, lo), hi)
}
