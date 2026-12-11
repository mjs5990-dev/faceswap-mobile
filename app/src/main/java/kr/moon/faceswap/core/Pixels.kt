package kr.moon.faceswap.core

import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** RGB 0..255 실수 이미지(평면 3장). 크롭·합성 계산을 부동소수로 처리한다. */
class FloatImage(
    val w: Int,
    val h: Int,
    val r: FloatArray,
    val g: FloatArray,
    val b: FloatArray,
) {
    val size: Int get() = w * h

    fun toArgb(): IntArray {
        val out = IntArray(size)
        for (i in 0 until size) {
            out[i] = argbOf(r[i], g[i], b[i])
        }
        return out
    }

    fun copy(): FloatImage = FloatImage(w, h, r.copyOf(), g.copyOf(), b.copyOf())

    companion object {
        fun zeros(w: Int, h: Int): FloatImage =
            FloatImage(w, h, FloatArray(w * h), FloatArray(w * h), FloatArray(w * h))

        fun fromArgb(argb: IntArray, w: Int, h: Int): FloatImage {
            val n = w * h
            val r = FloatArray(n)
            val g = FloatArray(n)
            val b = FloatArray(n)
            for (i in 0 until n) {
                val p = argb[i]
                r[i] = ((p shr 16) and 0xFF).toFloat()
                g[i] = ((p shr 8) and 0xFF).toFloat()
                b[i] = (p and 0xFF).toFloat()
            }
            return FloatImage(w, h, r, g, b)
        }
    }
}

fun argbOf(r: Float, g: Float, b: Float): Int {
    val ri = r.roundToInt().coerceIn(0, 255)
    val gi = g.roundToInt().coerceIn(0, 255)
    val bi = b.roundToInt().coerceIn(0, 255)
    return (0xFF shl 24) or (ri shl 16) or (gi shl 8) or bi
}

/**
 * 양선형 아핀 워핑 — cv2.warpAffine(..., borderValue=0) 과 같은 규칙.
 * 변환 행렬은 **목적지 → 원본** 방향으로 준다.
 */
object Warp {

    /** ARGB 원본에서 [m] 이 가리키는 위치를 읽어 [dw]×[dh] 실수 이미지로 만든다. */
    fun fromArgb(src: IntArray, sw: Int, sh: Int, m: Affine, dw: Int, dh: Int): FloatImage {
        val out = FloatImage.zeros(dw, dh)
        val px = FloatArray(3)
        for (y in 0 until dh) {
            for (x in 0 until dw) {
                sampleArgb(src, sw, sh, m.mapX(x.toFloat(), y.toFloat()), m.mapY(x.toFloat(), y.toFloat()), px)
                val i = y * dw + x
                out.r[i] = px[0]
                out.g[i] = px[1]
                out.b[i] = px[2]
            }
        }
        return out
    }

    /** 실수 이미지를 다른 좌표계로 다시 그린다(마스크 워핑 등). */
    fun fromRgb(src: FloatImage, m: Affine, dw: Int, dh: Int): FloatImage {
        val out = FloatImage.zeros(dw, dh)
        for (y in 0 until dh) {
            for (x in 0 until dw) {
                val i = y * dw + x
                val fx = m.mapX(x.toFloat(), y.toFloat())
                val fy = m.mapY(x.toFloat(), y.toFloat())
                if (fx < -1f || fy < -1f || fx > src.w.toFloat() || fy > src.h.toFloat()) continue
                out.r[i] = samplePlane(src.r, src.w, src.h, fx, fy)
                out.g[i] = samplePlane(src.g, src.w, src.h, fx, fy)
                out.b[i] = samplePlane(src.b, src.w, src.h, fx, fy)
            }
        }
        return out
    }

    /** 단일 채널(마스크)을 [dw]×[dh] 로 워핑. 범위 밖은 0. */
    fun mask(mask: FloatArray, mw: Int, mh: Int, m: Affine, dw: Int, dh: Int): FloatArray {
        val out = FloatArray(dw * dh)
        for (y in 0 until dh) {
            for (x in 0 until dw) {
                out[y * dw + x] = samplePlane(mask, mw, mh, m.mapX(x.toFloat(), y.toFloat()), m.mapY(x.toFloat(), y.toFloat()))
            }
        }
        return out
    }

    private fun sampleArgb(src: IntArray, sw: Int, sh: Int, fx: Float, fy: Float, out: FloatArray) {
        if (fx < -1f || fy < -1f || fx > sw.toFloat() || fy > sh.toFloat()) {
            out[0] = 0f; out[1] = 0f; out[2] = 0f
            return
        }
        val x0 = floor(fx).toInt()
        val y0 = floor(fy).toInt()
        val tx = fx - x0
        val ty = fy - y0
        var r = 0f
        var g = 0f
        var b = 0f
        for (dy in 0..1) {
            val yy = y0 + dy
            if (yy < 0 || yy >= sh) continue
            val wy = if (dy == 0) 1f - ty else ty
            if (wy == 0f) continue
            for (dx in 0..1) {
                val xx = x0 + dx
                if (xx < 0 || xx >= sw) continue
                val wx = if (dx == 0) 1f - tx else tx
                val wgt = wx * wy
                if (wgt == 0f) continue
                val p = src[yy * sw + xx]
                r += wgt * ((p shr 16) and 0xFF)
                g += wgt * ((p shr 8) and 0xFF)
                b += wgt * (p and 0xFF)
            }
        }
        out[0] = r
        out[1] = g
        out[2] = b
    }

    private fun samplePlane(plane: FloatArray, w: Int, h: Int, fx: Float, fy: Float): Float {
        if (fx < -1f || fy < -1f || fx > w.toFloat() || fy > h.toFloat()) return 0f
        val x0 = floor(fx).toInt()
        val y0 = floor(fy).toInt()
        val tx = fx - x0
        val ty = fy - y0
        var acc = 0f
        for (dy in 0..1) {
            val yy = y0 + dy
            if (yy < 0 || yy >= h) continue
            val wy = if (dy == 0) 1f - ty else ty
            if (wy == 0f) continue
            for (dx in 0..1) {
                val xx = x0 + dx
                if (xx < 0 || xx >= w) continue
                val wx = if (dx == 0) 1f - tx else tx
                val wgt = wx * wy
                if (wgt == 0f) continue
                acc += wgt * plane[yy * w + xx]
            }
        }
        return acc
    }
}

/** 가우시안 블러(분리형) — cv2.GaussianBlur(sigmaX=sigma, ksize=0) 규칙. */
object Blur {

    fun kernel(sigma: Float): FloatArray {
        val radius = ceil(3.0 * sigma).toInt().coerceAtLeast(1)
        val k = FloatArray(radius * 2 + 1)
        var sum = 0f
        val denom = 2.0 * sigma * sigma
        for (i in k.indices) {
            val d = (i - radius).toDouble()
            val v = kotlin.math.exp(-d * d / denom).toFloat()
            k[i] = v
            sum += v
        }
        if (sum > 0f) for (i in k.indices) k[i] /= sum
        return k
    }

    fun radiusOf(sigma: Float): Int = ceil(3.0 * sigma).toInt().coerceAtLeast(1)

    /** BORDER_REFLECT_101 로 채운 분리형 컨볼루션. */
    fun gaussian(src: FloatArray, w: Int, h: Int, sigma: Float): FloatArray {
        val k = kernel(sigma)
        val radius = k.size / 2
        val tmp = FloatArray(w * h)
        val out = FloatArray(w * h)
        for (y in 0 until h) {
            val row = y * w
            for (x in 0 until w) {
                var acc = 0f
                for (i in -radius..radius) {
                    acc += k[i + radius] * src[row + reflect(x + i, w)]
                }
                tmp[row + x] = acc
            }
        }
        for (y in 0 until h) {
            for (x in 0 until w) {
                var acc = 0f
                for (i in -radius..radius) {
                    acc += k[i + radius] * tmp[reflect(y + i, h) * w + x]
                }
                out[y * w + x] = acc
            }
        }
        return out
    }

    /** BORDER_REFLECT_101 인덱스. */
    fun reflect(i: Int, n: Int): Int {
        if (n <= 1) return 0
        var v = i
        while (v < 0 || v >= n) {
            v = if (v < 0) -v else 2 * (n - 1) - v
        }
        return v
    }
}

/** 합성 마스크 — 128 정렬 크롭 기준 타원 + 페더링. */
object FaceMask {

    const val RX = 44f
    const val RY = 50f
    const val SIGMA = 7f

    private val cache = HashMap<Int, FloatArray>()

    /** 128 격자 채로 채운 타원(안 1, 밖 0). */
    fun ellipse(w: Int, h: Int, cx: Float, cy: Float, rx: Float, ry: Float): FloatArray {
        val out = FloatArray(w * h)
        for (y in 0 until h) {
            val dy = (y - cy) / ry
            for (x in 0 until w) {
                val dx = (x - cx) / rx
                if (dx * dx + dy * dy <= 1f) out[y * w + x] = 1f
            }
        }
        return out
    }

    /** 크기별 캐시된 합성 마스크(타원 + 가우시안 페더링). */
    @Synchronized
    fun forSize(size: Int): FloatArray {
        cache[size]?.let { return it }
        val ratio = size.toFloat() / 128f
        val hard = ellipse(size, size, size / 2f, size / 2f, RX * ratio, RY * ratio)
        val soft = Blur.gaussian(hard, size, size, SIGMA * ratio)
        cache[size] = soft
        return soft
    }
}

/** OpenCV 8비트 LAB 규칙(D65). L 0..255, a/b 는 +128 오프셋. */
object Lab {

    private const val XN = 0.950456
    private const val ZN = 1.088754

    fun rgbToLab(r: Float, g: Float, b: Float, out: FloatArray) {
        val rn = (r / 255.0).coerceIn(0.0, 1.0)
        val gn = (g / 255.0).coerceIn(0.0, 1.0)
        val bn = (b / 255.0).coerceIn(0.0, 1.0)
        val x = (0.412453 * rn + 0.357580 * gn + 0.180423 * bn) / XN
        val y = 0.212671 * rn + 0.715160 * gn + 0.072169 * bn
        val z = (0.019334 * rn + 0.119193 * gn + 0.950227 * bn) / ZN
        val fx = f(x)
        val fy = f(y)
        val fz = f(z)
        val l = if (y > 0.008856) 116.0 * fy - 16.0 else 903.3 * y
        out[0] = (l * 255.0 / 100.0).toFloat()
        out[1] = (500.0 * (fx - fy) + 128.0).toFloat()
        out[2] = (200.0 * (fy - fz) + 128.0).toFloat()
    }

    fun labToRgb(l: Float, a: Float, bPar: Float, out: FloatArray) {
        val lv = l.toDouble().coerceIn(0.0, 255.0) * 100.0 / 255.0
        val av = a.toDouble().coerceIn(0.0, 255.0) - 128.0
        val bv = bPar.toDouble().coerceIn(0.0, 255.0) - 128.0
        val fy = (lv + 16.0) / 116.0
        val fx = fy + av / 500.0
        val fz = fy - bv / 200.0
        val x = XN * finv(fx)
        val y = if (lv > 903.3 * 0.008856) ((lv + 16.0) / 116.0).pow(3.0) else lv / 903.3
        val z = ZN * finv(fz)
        var r = 3.240479 * x - 1.537150 * y - 0.498535 * z
        var g = -0.969256 * x + 1.875992 * y + 0.041556 * z
        var bb = 0.055648 * x - 0.204043 * y + 1.057311 * z
        r = r.coerceIn(0.0, 1.0)
        g = g.coerceIn(0.0, 1.0)
        bb = bb.coerceIn(0.0, 1.0)
        out[0] = (r * 255.0).toFloat()
        out[1] = (g * 255.0).toFloat()
        out[2] = (bb * 255.0).toFloat()
    }

    private fun f(t: Double): Double =
        if (t > 0.008856) t.pow(1.0 / 3.0) else 7.787 * t + 16.0 / 116.0

    private fun finv(t: Double): Double {
        val t3 = t * t * t
        return if (t3 > 0.008856) t3 else (t - 16.0 / 116.0) / 7.787
    }
}

/** 합성 얼굴 색감을 원본 얼굴에 맞춘다(LAB 평균·표준편차 + 강도). */
object ColorTransfer {

    fun transfer(source: FloatImage, reference: FloatImage, mask: FloatArray, strength: Float = 0.85f): FloatImage {
        var area = 0
        for (v in mask) if (v > 0.5f) area++
        if (area < 100) return source
        val n = source.size
        val sL = FloatArray(n); val sA = FloatArray(n); val sB = FloatArray(n)
        val rL = FloatArray(n); val rA = FloatArray(n); val rB = FloatArray(n)
        val tmp = FloatArray(3)
        for (i in 0 until n) {
            Lab.rgbToLab(source.r[i], source.g[i], source.b[i], tmp)
            sL[i] = tmp[0]; sA[i] = tmp[1]; sB[i] = tmp[2]
            Lab.rgbToLab(reference.r[i], reference.g[i], reference.b[i], tmp)
            rL[i] = tmp[0]; rA[i] = tmp[1]; rB[i] = tmp[2]
        }
        val out = FloatImage.zeros(source.w, source.h)
        val planes = arrayOf(sL, sA, sB)
        val refs = arrayOf(rL, rA, rB)
        val gain = FloatArray(3)
        val mean = FloatArray(3)
        for (c in 0 until 3) {
            var sSum = 0.0
            var sSumSq = 0.0
            var rSum = 0.0
            var rSumSq = 0.0
            val sP = planes[c]
            val rP = refs[c]
            for (i in 0 until n) {
                if (mask[i] <= 0.5f) continue
                sSum += sP[i]
                sSumSq += sP[i].toDouble() * sP[i]
                rSum += rP[i]
                rSumSq += rP[i].toDouble() * rP[i]
            }
            val sMean = sSum / area
            val rMean = rSum / area
            val sStd = sqrt((sSumSq / area - sMean * sMean).coerceAtLeast(0.0)) + 1e-6
            val rStd = sqrt((rSumSq / area - rMean * rMean).coerceAtLeast(0.0)) + 1e-6
            gain[c] = (rStd / sStd).toFloat()
            mean[c] = (rMean - sMean * gain[c]).toFloat()
        }
        val rgb = FloatArray(3)
        for (i in 0 until n) {
            val l = srcLab(sL[i], gain[0], mean[0], strength)
            val a = srcLab(sA[i], gain[1], mean[1], strength)
            val b = srcLab(sB[i], gain[2], mean[2], strength)
            Lab.labToRgb(l, a, b, rgb)
            out.r[i] = rgb[0]
            out.g[i] = rgb[1]
            out.b[i] = rgb[2]
        }
        return out
    }

    /** (v - sMean)·(rStd/sStd) + rMean 을 strength 만큼 섞고 8비트로 자른다. */
    private fun srcLab(v: Float, gain: Float, offset: Float, strength: Float): Float {
        val scaled = v * gain + offset
        val mixed = v * (1f - strength) + scaled * strength
        return mixed.coerceIn(0f, 255f).toInt().toFloat()
    }
}

/** 언샤프 마스크 — 경계를 살짝 세운다(cv2.addWeighted(1.55, -0.55)). */
object Sharpen {

    fun unsharp(img: FloatImage, sigma: Float = 1.2f, amount: Float = 0.55f): FloatImage {
        val weight = 1f + amount
        val softR = Blur.gaussian(img.r, img.w, img.h, sigma)
        val softG = Blur.gaussian(img.g, img.w, img.h, sigma)
        val softB = Blur.gaussian(img.b, img.w, img.h, sigma)
        val out = FloatImage.zeros(img.w, img.h)
        for (i in img.r.indices) {
            out.r[i] = (img.r[i] * weight - softR[i] * amount).roundToInt().coerceIn(0, 255).toFloat()
            out.g[i] = (img.g[i] * weight - softG[i] * amount).roundToInt().coerceIn(0, 255).toFloat()
            out.b[i] = (img.b[i] * weight - softB[i] * amount).roundToInt().coerceIn(0, 255).toFloat()
        }
        return out
    }
}

/** 역변환 합성 — 정렬 크롭에서 만든 얼굴을 원본 프레임 좌표로 되돌려 알파 합성. */
object Composite {

    /** @return 실제로 덮어 쓴 픽셀 수 */
    fun blend(
        frame: IntArray,
        w: Int,
        h: Int,
        patch: FloatImage,
        mask: FloatArray,
        cropToFrame: Affine,
    ): Int {
        val frameToCrop = cropToFrame.invert() ?: return 0
        val corners = floatArrayOf(0f, 0f, patch.w.toFloat(), 0f, 0f, patch.h.toFloat(), patch.w.toFloat(), patch.h.toFloat())
        var minX = Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        for (i in 0 until 4) {
            val x = cropToFrame.mapX(corners[i * 2], corners[i * 2 + 1])
            val y = cropToFrame.mapY(corners[i * 2], corners[i * 2 + 1])
            if (x < minX) minX = x
            if (y < minY) minY = y
            if (x > maxX) maxX = x
            if (y > maxY) maxY = y
        }
        val x0 = floor(minX).toInt().coerceIn(0, w - 1)
        val y0 = floor(minY).toInt().coerceIn(0, h - 1)
        val x1 = ceil(maxX).toInt().coerceIn(0, w - 1)
        val y1 = ceil(maxY).toInt().coerceIn(0, h - 1)
        var painted = 0
        for (y in y0..y1) {
            for (x in x0..x1) {
                val u = frameToCrop.mapX(x.toFloat(), y.toFloat())
                val v = frameToCrop.mapY(x.toFloat(), y.toFloat())
                if (u < 0f || v < 0f || u > patch.w.toFloat() || v > patch.h.toFloat()) continue
                val alpha = sample(mask, patch.w, patch.h, u, v)
                if (alpha <= 0.002f) continue
                val a = alpha.coerceAtMost(1f)
                val p = y * w + x
                val base = frame[p]
                val fr = (base shr 16) and 0xFF
                val fg = (base shr 8) and 0xFF
                val fb = base and 0xFF
                val sr = sample(patch.r, patch.w, patch.h, u, v)
                val sg = sample(patch.g, patch.w, patch.h, u, v)
                val sb = sample(patch.b, patch.w, patch.h, u, v)
                val rr = (a * sr + (1f - a) * fr).roundToInt().coerceIn(0, 255)
                val gg = (a * sg + (1f - a) * fg).roundToInt().coerceIn(0, 255)
                val bb = (a * sb + (1f - a) * fb).roundToInt().coerceIn(0, 255)
                frame[p] = (0xFF shl 24) or (rr shl 16) or (gg shl 8) or bb
                painted++
            }
        }
        return painted
    }

    private fun sample(plane: FloatArray, w: Int, h: Int, fx: Float, fy: Float): Float {
        val x0 = floor(fx).toInt()
        val y0 = floor(fy).toInt()
        val tx = fx - x0
        val ty = fy - y0
        var acc = 0f
        for (dy in 0..1) {
            val yy = (y0 + dy).coerceIn(0, h - 1)
            val wy = if (dy == 0) 1f - ty else ty
            if (wy == 0f) continue
            for (dx in 0..1) {
                val xx = (x0 + dx).coerceIn(0, w - 1)
                val wx = if (dx == 0) 1f - tx else tx
                val wgt = wx * wy
                if (wgt == 0f) continue
                acc += wgt * plane[yy * w + xx]
            }
        }
        return acc
    }
}

/** 얼굴 박스 유틸(면적·중심) — 대상 얼굴 고르기에 쓴다. */
object Boxes {
    fun area(x1: Float, y1: Float, x2: Float, y2: Float): Float =
        (x2 - x1).coerceAtLeast(0f) * (y2 - y1).coerceAtLeast(0f)

    fun distTo(cx: Float, cy: Float, px: Float, py: Float): Float {
        val dx = cx - px
        val dy = cy - py
        return sqrt(dx * dx + dy * dy)
    }

    fun iou(
        ax1: Float, ay1: Float, ax2: Float, ay2: Float,
        bx1: Float, by1: Float, bx2: Float, by2: Float,
    ): Float {
        val ix1 = maxOf(ax1, bx1)
        val iy1 = maxOf(ay1, by1)
        val ix2 = minOf(ax2, bx2)
        val iy2 = minOf(ay2, by2)
        val inter = (ix2 - ix1 + 1f).coerceAtLeast(0f) * (iy2 - iy1 + 1f).coerceAtLeast(0f)
        val union = (ax2 - ax1 + 1f) * (ay2 - ay1 + 1f) + (bx2 - bx1 + 1f) * (by2 - by1 + 1f) - inter
        return if (union <= 0f) 0f else inter / union
    }

    fun abs(v: Float): Float = if (v < 0f) -v else v

    fun epsilon() = 1e-6f

    fun nearly(a: Float, b: Float): Boolean = abs(a - b) <= 1e-4f
}
