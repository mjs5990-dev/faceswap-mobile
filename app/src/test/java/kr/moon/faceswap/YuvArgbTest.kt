package kr.moon.faceswap

import kr.moon.faceswap.media.YuvArgb
import kr.moon.faceswap.media.YuvPlanes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer

/** YUV420 ↔ ARGB 변환(디코더/인코더 경계) 검증. */
class YuvArgbTest {

    private fun planes(
        w: Int,
        h: Int,
        y: Int,
        u: Int,
        v: Int,
        yRowStride: Int = w,
        yPixelStride: Int = 1,
        cRowStride: Int = (w + 1) / 2,
        cPixelStride: Int = 1,
    ): YuvPlanes {
        val cw = (w + 1) / 2
        val ch = (h + 1) / 2
        val yBuf = ByteBuffer.allocate(yRowStride * h)
        for (row in 0 until h) for (col in 0 until w) {
            yBuf.put(row * yRowStride + col * yPixelStride, y.toByte())
        }
        val uBuf = ByteBuffer.allocate(cRowStride * ch)
        val vBuf = ByteBuffer.allocate(cRowStride * ch)
        for (row in 0 until ch) for (col in 0 until cw) {
            uBuf.put(row * cRowStride + col * cPixelStride, u.toByte())
            vBuf.put(row * cRowStride + col * cPixelStride, v.toByte())
        }
        return YuvPlanes(
            yBuf, yRowStride, yPixelStride,
            uBuf, cRowStride, cPixelStride,
            vBuf, cRowStride, cPixelStride,
            w, h,
        )
    }

    @Test
    fun neutralGrayStaysGray() {
        val argb = YuvArgb.toArgb(planes(8, 8, 128, 128, 128), 8, 8)
        val c = argb[0]
        assertTrue("R=${(c shr 16) and 0xFF}", kotlin.math.abs(((c shr 16) and 0xFF) - 128) <= 3)
        assertTrue("G=${(c shr 8) and 0xFF}", kotlin.math.abs(((c shr 8) and 0xFF) - 128) <= 3)
        assertTrue("B=${c and 0xFF}", kotlin.math.abs((c and 0xFF) - 128) <= 3)
    }

    @Test
    fun redYuvBecomesRedArgb() {
        val argb = YuvArgb.toArgb(planes(8, 8, 81, 90, 240), 8, 8)
        val c = argb[40]
        assertTrue("R=${(c shr 16) and 0xFF}", ((c shr 16) and 0xFF) > 200)
        assertTrue("G=${(c shr 8) and 0xFF}", ((c shr 8) and 0xFF) < 60)
        assertTrue("B=${c and 0xFF}", (c and 0xFF) < 60)
    }

    @Test
    fun rowStridePaddingIsRespected() {
        val w = 4
        val h = 2
        val argb = YuvArgb.toArgb(planes(w, h, 200, 100, 150, yRowStride = 16), 4, 2)
        // 두 번째 행도 첫 행과 같은 값이어야 한다(패딩을 픽셀로 읽지 않음)
        assertEquals(argb[0], argb[4])
        assertEquals(argb[1], argb[5])
        assertEquals(4 * 2, argb.size)
    }

    @Test
    fun pixelStrideTwoChromaWorks() {
        val argb = YuvArgb.toArgb(
            planes(8, 8, 81, 90, 240, cPixelStride = 2, cRowStride = 16),
            8, 8,
        )
        val c = argb[10]
        assertTrue("R=${(c shr 16) and 0xFF}", ((c shr 16) and 0xFF) > 200)
    }

    @Test
    fun downscaleSamplesWholeFrame() {
        // 4x4 빨강 → 2x2 로 줄여도 빨강
        val src = planes(4, 4, 81, 90, 240)
        val argb = YuvArgb.toArgb(src, 2, 2)
        assertEquals(4, argb.size)
        for (c in argb) assertTrue("R=${(c shr 16) and 0xFF}", ((c shr 16) and 0xFF) > 200)
    }

    @Test
    fun argbToYuvAndBackKeepsColor() {
        val w = 16
        val h = 8
        val src = IntArray(w * h) { (0xFF shl 24) or (10 shl 16) or (200 shl 8) or 30 }
        val yuv = YuvArgb.fromArgb(src, w, h)
        assertEquals(w * h, yuv.y.size)
        assertEquals((w + 1) / 2 * ((h + 1) / 2), yuv.u.size)
        val back = YuvArgb.toArgb(
            YuvPlanes(
                ByteBuffer.wrap(yuv.y), w, 1,
                ByteBuffer.wrap(yuv.u), (w + 1) / 2, 1,
                ByteBuffer.wrap(yuv.v), (w + 1) / 2, 1,
                w, h,
            ),
            w, h,
        )
        val c = back[w + 3]
        assertTrue("R=${(c shr 16) and 0xFF}", kotlin.math.abs(((c shr 16) and 0xFF) - 10) <= 8)
        assertTrue("G=${(c shr 8) and 0xFF}", kotlin.math.abs(((c shr 8) and 0xFF) - 200) <= 8)
        assertTrue("B=${c and 0xFF}", kotlin.math.abs((c and 0xFF) - 30) <= 8)
    }

    @Test
    fun fromArgbReusesBuffers() {
        val w = 8
        val h = 4
        val src = IntArray(w * h) { 0xFF808080.toInt() }
        val first = YuvArgb.fromArgb(src, w, h)
        val second = YuvArgb.fromArgb(src, w, h, first)
        assertTrue(first.y === second.y)
        assertTrue(first.u === second.u)
    }

    @Test
    fun writePlaneHandlesStrideAndPixelStride() {
        val w = 4
        val h = 2
        val buffer = ByteBuffer.allocate(16 * 2)
        val src = byteArrayOf(10, 20, 30, 40, 50, 60, 70, 80)
        YuvArgb.writePlane(buffer, w, h, 16, 1, src, w)
        assertEquals(10, buffer.get(0).toInt())
        assertEquals(40, buffer.get(3).toInt())
        assertEquals(50, buffer.get(16).toInt())

        val interleaved = ByteBuffer.allocate(32)
        YuvArgb.writePlane(interleaved, 2, 1, 16, 2, byteArrayOf(1, 2), 2)
        assertEquals(1, interleaved.get(0).toInt())
        assertEquals(2, interleaved.get(2).toInt())
    }
}
