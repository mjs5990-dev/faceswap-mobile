package kr.moon.faceswap.media

import java.nio.ByteBuffer

/** 디코더가 준 YUV420 평면(플레인별 stride 포함). */
class YuvPlanes(
    val y: ByteBuffer,
    val yRowStride: Int,
    val yPixelStride: Int,
    val u: ByteBuffer,
    val uRowStride: Int,
    val uPixelStride: Int,
    val v: ByteBuffer,
    val vRowStride: Int,
    val vPixelStride: Int,
    val width: Int,
    val height: Int,
    val cropLeft: Int = 0,
    val cropTop: Int = 0,
)

class YuvFrame(
    val width: Int,
    val height: Int,
    val y: ByteArray,
    val u: ByteArray,
    val v: ByteArray,
)

/**
 * YUV420 ↔ ARGB 변환. 모든 계산은 ByteBuffer/배열만 다뤄 JVM 테스트로 검증한다.
 * (앱에서는 MediaCodec 디코더 출력 → 프레임 합성 → 인코더 입력에 그대로 쓰인다)
 */
object YuvArgb {

    /**
     * YUV420(제한 범위 BT.601) → ARGB. 원본과 출력 크기가 다르면 그 비율로 샘플링해 바로 줄인다.
     * 4K 원본도 1080p 로 바로 읽어 메모리·연산을 아낀다.
     */
    fun toArgb(src: YuvPlanes, outW: Int, outH: Int, reuse: IntArray? = null): IntArray {
        require(outW > 0 && outH > 0) { "출력 크기" }
        val out = if (reuse != null && reuse.size >= outW * outH) reuse else IntArray(outW * outH)
        val sw = src.width
        val sh = src.height
        val sxStep = sw.toFloat() / outW
        val syStep = sh.toFloat() / outH
        val cw = (sw + 1) / 2
        val ch = (sh + 1) / 2

        for (y in 0 until outH) {
            val sy = ((y + 0.5f) * syStep - 0.5f).coerceIn(0f, (sh - 1).toFloat()).toInt()
            val yRow = (src.cropTop + sy) * src.yRowStride
            val cRow = ((src.cropTop + sy) / 2).coerceIn(0, ch - 1)
            val uRow = cRow * src.uRowStride
            val vRow = cRow * src.vRowStride
            val outRow = y * outW
            for (x in 0 until outW) {
                val sx = ((x + 0.5f) * sxStep - 0.5f).coerceIn(0f, (sw - 1).toFloat()).toInt()
                val yy = src.y.get(yRow + (src.cropLeft + sx) * src.yPixelStride).toInt() and 0xFF
                val cx = ((src.cropLeft + sx) / 2).coerceIn(0, cw - 1)
                val uu = src.u.get(uRow + cx * src.uPixelStride).toInt() and 0xFF
                val vv = src.v.get(vRow + cx * src.vPixelStride).toInt() and 0xFF
                out[outRow + x] = rgbFromYuv(yy, uu, vv)
            }
        }
        return out
    }

    fun rgbFromYuv(y: Int, u: Int, v: Int): Int {
        val yf = (y - 16).toFloat().coerceAtLeast(0f) * (255f / 219f)
        val cb = (u - 128).toFloat() * (255f / 224f)
        val cr = (v - 128).toFloat() * (255f / 224f)
        val r = (yf + 1.402f * cr).toInt().coerceIn(0, 255)
        val g = (yf - 0.344136f * cb - 0.714136f * cr).toInt().coerceIn(0, 255)
        val b = (yf + 1.772f * cb).toInt().coerceIn(0, 255)
        return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    /** ARGB → YUV420 planar(BT.601 제한 범위). [reuse] 를 주면 같은 배열을 다시 쓴다(프레임마다 할당하지 않도록). */
    fun fromArgb(argb: IntArray, width: Int, height: Int, reuse: YuvFrame? = null): YuvFrame {
        require(width > 0 && height > 0) { "잘못된 크기" }
        require(argb.size >= width * height) { "픽셀 버퍼가 작습니다" }
        val cw = (width + 1) / 2
        val ch = (height + 1) / 2
        val yPlane: ByteArray
        val uPlane: ByteArray
        val vPlane: ByteArray
        if (reuse != null && reuse.width == width && reuse.height == height &&
            reuse.y.size == width * height && reuse.u.size == cw * ch && reuse.v.size == cw * ch
        ) {
            yPlane = reuse.y
            uPlane = reuse.u
            vPlane = reuse.v
        } else {
            yPlane = ByteArray(width * height)
            uPlane = ByteArray(cw * ch)
            vPlane = ByteArray(cw * ch)
        }

        for (j in 0 until height) {
            val row = j * width
            for (i in 0 until width) {
                val c = argb[row + i]
                yPlane[row + i] = luma((c shr 16) and 0xFF, (c shr 8) and 0xFF, c and 0xFF)
            }
        }
        for (j in 0 until ch) {
            val y0 = j * 2
            val y1 = (y0 + 1).coerceAtMost(height - 1)
            for (i in 0 until cw) {
                val x0 = i * 2
                val x1 = (x0 + 1).coerceAtMost(width - 1)
                var r = 0
                var g = 0
                var b = 0
                for (yy in intArrayOf(y0, y1)) {
                    val row = yy * width
                    for (xx in intArrayOf(x0, x1)) {
                        val c = argb[row + xx]
                        r += (c shr 16) and 0xFF
                        g += (c shr 8) and 0xFF
                        b += c and 0xFF
                    }
                }
                r /= 4
                g /= 4
                b /= 4
                val idx = j * cw + i
                uPlane[idx] = chromaU(r, g, b)
                vPlane[idx] = chromaV(r, g, b)
            }
        }
        return YuvFrame(width, height, yPlane, uPlane, vPlane)
    }

    fun luma(r: Int, g: Int, b: Int): Byte {
        val y = ((66 * r + 129 * g + 25 * b + 128) shr 8) + 16
        return y.coerceIn(16, 235).toByte()
    }

    fun chromaU(r: Int, g: Int, b: Int): Byte {
        val u = ((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128
        return u.coerceIn(16, 240).toByte()
    }

    fun chromaV(r: Int, g: Int, b: Int): Byte {
        val v = ((112 * r - 94 * g - 18 * b + 128) shr 8) + 128
        return v.coerceIn(16, 240).toByte()
    }

    /** 평면 버퍼(rowStride/pixelStride 반영)에 원본 평면을 채운다. */
    fun writePlane(
        buffer: ByteBuffer,
        planeWidth: Int,
        planeHeight: Int,
        rowStride: Int,
        pixelStride: Int,
        src: ByteArray,
        srcWidth: Int,
    ) {
        buffer.rewind()
        if (pixelStride == 1 && rowStride == planeWidth && srcWidth == planeWidth) {
            buffer.put(src, 0, planeWidth * planeHeight)
            buffer.rewind()
            return
        }
        for (row in 0 until planeHeight) {
            val srcOffset = row * srcWidth
            val dstBase = row * rowStride
            if (pixelStride == 1) {
                buffer.position(dstBase)
                buffer.put(src, srcOffset, planeWidth)
            } else {
                for (col in 0 until planeWidth) {
                    buffer.position(dstBase + col * pixelStride)
                    buffer.put(src[srcOffset + col])
                }
            }
        }
        buffer.rewind()
    }
}
