package kr.moon.faceswap.core

/** ARGB IntArray 이미지의 확대·축소·회전 샘플링 — 모두 순수 계산이라 JVM 테스트로 검증한다. */
object Resample {

    fun at(argb: IntArray, w: Int, h: Int, x: Float, y: Float): Int {
        if (w <= 0 || h <= 0) return 0
        val cx = x.coerceIn(0f, (w - 1).toFloat())
        val cy = y.coerceIn(0f, (h - 1).toFloat())
        val x0 = cx.toInt()
        val y0 = cy.toInt()
        val x1 = (x0 + 1).coerceAtMost(w - 1)
        val y1 = (y0 + 1).coerceAtMost(h - 1)
        val tx = cx - x0
        val ty = cy - y0
        val p00 = argb[y0 * w + x0]
        val p10 = argb[y0 * w + x1]
        val p01 = argb[y1 * w + x0]
        val p11 = argb[y1 * w + x1]
        return bilinear(p00, p10, p01, p11, tx, ty)
    }

    private fun bilinear(p00: Int, p10: Int, p01: Int, p11: Int, tx: Float, ty: Float): Int {
        var out = 0xFF000000.toInt()
        for (shift in intArrayOf(16, 8, 0)) {
            val c00 = (p00 shr shift) and 0xFF
            val c10 = (p10 shr shift) and 0xFF
            val c01 = (p01 shr shift) and 0xFF
            val c11 = (p11 shr shift) and 0xFF
            val top = c00 + (c10 - c00) * tx
            val bottom = c01 + (c11 - c01) * tx
            val v = (top + (bottom - top) * ty).toInt().coerceIn(0, 255)
            out = out or (v shl shift)
        }
        return out
    }

    /** 임의 크기로 다시 그리기(양선형). */
    fun resize(argb: IntArray, w: Int, h: Int, outW: Int, outH: Int): IntArray {
        require(w > 0 && h > 0 && outW > 0 && outH > 0) { "잘못된 크기" }
        val out = IntArray(outW * outH)
        val sx = w.toFloat() / outW
        val sy = h.toFloat() / outH
        for (y in 0 until outH) {
            val fy = (y + 0.5f) * sy - 0.5f
            for (x in 0 until outW) {
                val fx = (x + 0.5f) * sx - 0.5f
                out[y * outW + x] = at(argb, w, h, fx, fy)
            }
        }
        return out
    }

    /**
     * 비율을 지키며 긴 변을 maxSide 이하로 줄인 크기.
     * 원본이 이미 작으면 그대로(확대하지 않는다).
     */
    fun fitWithin(w: Int, h: Int, maxSide: Int): Pair<Int, Int> {
        if (w <= 0 || h <= 0) return 2 to 2
        val long = maxOf(w, h)
        if (long <= maxSide) return even(w) to even(h)
        val k = maxSide.toFloat() / long
        return even((w * k).toInt()) to even((h * k).toInt())
    }

    private fun even(v: Int): Int = if (v % 2 == 0) v else v + 1

    /** 마스크(0..255) 알파를 양선형으로 읽는다. */
    fun maskAt(mask: ByteArray, w: Int, h: Int, x: Float, y: Float): Float {
        if (w <= 0 || h <= 0) return 0f
        val cx = x.coerceIn(0f, (w - 1).toFloat())
        val cy = y.coerceIn(0f, (h - 1).toFloat())
        val x0 = cx.toInt()
        val y0 = cy.toInt()
        val x1 = (x0 + 1).coerceAtMost(w - 1)
        val y1 = (y0 + 1).coerceAtMost(h - 1)
        val tx = cx - x0
        val ty = cy - y0
        fun v(ix: Int, iy: Int): Float = (mask[iy * w + ix].toInt() and 0xFF) / 255f
        val top = v(x0, y0) + (v(x1, y0) - v(x0, y0)) * tx
        val bottom = v(x0, y1) + (v(x1, y1) - v(x0, y1)) * tx
        return top + (bottom - top) * ty
    }
}
