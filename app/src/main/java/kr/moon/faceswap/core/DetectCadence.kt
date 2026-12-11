package kr.moon.faceswap.core

import kotlin.math.abs

/**
 * 얼굴 검출 호출 간격 조절 — 검출(det_10g)은 프레임당 수십 ms~수백 ms 를 쓰는데,
 * 얼굴은 프레임마다 거의 같은 자리에 있다. 그래서
 *
 *  - 평소에는 [every] 프레임마다만 검출하고, 그 사이 프레임은 직전 얼굴 상자를 재사용한다.
 *  - 대신 얼굴이 **크게 움직였는지**를 아주 싼 신호(얼굴 영역의 8×8 밝기 견본 변화)로 보고,
 *    움직임이 크면 즉시 다시 검출한다. 그래서 빠른 동작에서도 얼굴을 놓치지 않는다.
 *
 * 견본 8×8 = 64픽셀만 읽으므로 검출 대비 비용이 사실상 0 이다.
 */
object DetectCadence {

    /** 이 값(0~255 평균 차)을 넘으면 '얼굴이 크게 움직였다'로 본다. */
    const val MOTION_THRESHOLD = 12f

    fun shouldDetect(frameIndex: Int, every: Int): Boolean {
        val n = every.coerceAtLeast(1)
        return frameIndex <= 0 || frameIndex % n == 0
    }

    /** 얼굴 상자(없으면 화면 전체) 안의 밝기를 [grid]×[grid] 로 견본해 둔다. */
    fun signature(
        argb: IntArray,
        width: Int,
        height: Int,
        box: FloatArray? = null,
        grid: Int = 8,
    ): IntArray {
        if (width <= 0 || height <= 0 || argb.isEmpty()) return IntArray(0)
        val g = grid.coerceIn(2, 16)
        val x1: Int
        val y1: Int
        val x2: Int
        val y2: Int
        if (box != null && box.size >= 4) {
            x1 = box[0].toInt().coerceIn(0, width - 1)
            y1 = box[1].toInt().coerceIn(0, height - 1)
            x2 = box[2].toInt().coerceIn(x1 + 1, width)
            y2 = box[3].toInt().coerceIn(y1 + 1, height)
        } else {
            x1 = 0
            y1 = 0
            x2 = width
            y2 = height
        }
        val out = IntArray(g * g)
        val sx = (x2 - x1).toFloat() / g
        val sy = (y2 - y1).toFloat() / g
        for (gy in 0 until g) {
            val py = (y1 + (gy + 0.5f) * sy).toInt().coerceIn(0, height - 1)
            val row = py * width
            for (gx in 0 until g) {
                val px = (x1 + (gx + 0.5f) * sx).toInt().coerceIn(0, width - 1)
                val p = argb[row + px]
                out[gy * g + gx] = (((p shr 16) and 0xFF) * 77 + ((p shr 8) and 0xFF) * 151 + (p and 0xFF) * 28) shr 8
            }
        }
        return out
    }

    /** 두 견본의 평균 절대 차(0~255). 길이가 다르면 큰 쪽을 255 로 본다. */
    fun motion(prev: IntArray?, current: IntArray?): Float {
        if (prev == null || current == null) return 255f
        if (prev.isEmpty() || prev.isEmpty() || prev.size != current.size) return 255f
        var sum = 0L
        for (i in prev.indices) sum += abs(prev[i] - current[i])
        return sum.toFloat() / prev.size
    }

    /** 이번 프레임에 검출을 다시 돌려야 하는가. */
    fun needsRedetect(
        frameIndex: Int,
        every: Int,
        prevSig: IntArray?,
        current: IntArray?,
        threshold: Float = MOTION_THRESHOLD,
    ): Boolean {
        if (shouldDetect(frameIndex, every)) return true
        if (prevSig == null || current == null) return true
        return motion(prevSig, current) > threshold
    }
}
