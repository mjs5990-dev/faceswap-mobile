package kr.moon.faceswap

import kr.moon.faceswap.core.SheetBlend
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * 각도 기반 임베딩/latent 블렌딩 — 캐릭터 시트의 핵심 계산.
 * 가까운 각도의 사진이 우세하되, 전환에서 튀지 않아야 한다.
 */
class SheetBlendTest {

    private fun unit(size: Int, index: Int): FloatArray =
        FloatArray(size) { if (it == index) 1f else 0f }

    private fun norm(v: FloatArray): Double {
        var s = 0.0
        for (x in v) s += x.toDouble() * x
        return sqrt(s)
    }

    @Test
    fun weightsSumToOne() {
        val w = SheetBlend.weights(0.12f, floatArrayOf(-0.4f, 0f, 0.4f))
        assertEquals(3, w.size)
        assertEquals(1.0, w.sumOf { it.toDouble() }, 1e-5)
        for (x in w) assertTrue("가중치 $x", x > 0f)
    }

    @Test
    fun nearestAngleWins() {
        val yaws = floatArrayOf(-0.4f, 0f, 0.4f)
        val w = SheetBlend.weights(0.06f, yaws)
        assertTrue("정면 가중치가 가장 커야: ${w.toList()}", w[1] > w[0] && w[1] > w[2])
        assertTrue("정면이 절반 이상: ${w[1]}", w[1] > 0.5f)
    }

    @Test
    fun farAnglesGetLittleWeight() {
        val w = SheetBlend.weights(0.5f, floatArrayOf(-0.5f, 0f, 0.5f))
        assertTrue("0.5 각도가 우세: ${w.toList()}", w[2] > 0.6f)
        assertTrue("반대쪽은 거의 0: ${w[0]}", w[0] < 0.05f)
    }

    @Test
    fun exactAngleKeepsIdentity() {
        val a = unit(512, 3)
        val b = unit(512, 400)
        val w = SheetBlend.weights(0.4f, floatArrayOf(-0.4f, 0.4f))
        val blended = SheetBlend.blend(listOf(a, b), w)
        // 자기 각도에서는 자기 벡터가 95% 이상 살아 있어야 한다(다른 사진이 섞여도 정체성 유지)
        assertTrue("자기 성분 ${blended[400]}", blended[400] > 0.95f)
        assertTrue("다른 성분 ${blended[3]}", abs(blended[3]) < 0.2f)
    }

    @Test
    fun blendIsUnitLength() {
        val v1 = FloatArray(512) { (it % 7).toFloat() }
        val v2 = FloatArray(512) { ((it * 3) % 11).toFloat() }
        val out = SheetBlend.blend(listOf(v1, v2), floatArrayOf(0.3f, 0.7f))
        assertEquals(1.0, norm(out), 1e-5)
    }

    @Test
    fun blendOfIdenticalVectorsIsTheSameVector() {
        val v = FloatArray(512) { 1f }
        val out = SheetBlend.blend(listOf(v.copyOf(), v.copyOf()), floatArrayOf(0.4f, 0.6f))
        for (x in out) assertEquals(1f / sqrt(512f), x, 1e-5f)
    }

    @Test
    fun singleSlotAlwaysReturnsThatSlot() {
        val v = unit(512, 9)
        for (yaw in floatArrayOf(-1f, 0f, 0.7f)) {
            val out = SheetBlend.blendForYaw(yaw, floatArrayOf(0.2f), listOf(v))
            assertEquals(1f, out[9], 1e-5f)
        }
        assertEquals(0, SheetBlend.blend(emptyList(), FloatArray(0)).size)
        assertEquals(0, SheetBlend.weights(0f, FloatArray(0)).size)
    }

    @Test
    fun emaSmoothsBetweenFrames() {
        val prev = unit(512, 0)
        val cur = unit(512, 1)
        val out = SheetBlend.ema(prev, cur, alpha = 0.5f)
        assertEquals(1.0, norm(out), 1e-5)
        val first = out[0]
        val second = out[1]
        assertTrue("이전 값도 남아 있다: $first", first > 0.5f)
        assertTrue("현재 값이 절반: $second", abs(second - 1f / sqrt(2f)) < 1e-3f)
    }

    @Test
    fun emaWithNoPreviousNormalisesCurrent() {
        val out = SheetBlend.ema(null, FloatArray(512) { 2f })
        assertEquals(1.0, norm(out), 1e-5)
        assertEquals(1f / sqrt(512f), out[0], 1e-5f)
    }

    @Test
    fun emaNeverJumpsAsFarAsTheRawFrame() {
        // 시트가 좌/우로 확 튀는 상황: EMA 는 두 벡터 사이에 머문다.
        val left = unit(512, 10)
        val right = unit(512, 20)
        var state = SheetBlend.ema(null, left, 0.45f)
        for (i in 0 until 8) state = SheetBlend.ema(state, right, 0.45f)
        assertTrue("오른쪽으로 수렴: ${state[20]}", state[20] > 0.95f)
        assertTrue("왼쪽 성분 소멸: ${state[10]}", state[10] < 0.1f)
        assertEquals(1.0, norm(state), 1e-5)
    }

    @Test
    fun dominantUsesSeventyThirtySplit() {
        val near = unit(512, 1)
        val far = unit(512, 2)
        val out = SheetBlend.dominant(0.1f, floatArrayOf(0f, 0.9f), listOf(near, far))
        assertEquals(1.0, norm(out), 1e-5)
        // 최인접 70% + 평균 15% → 0.85 : 0.15 비율(정규화 전)
        val ratio = out[1] / out[2]
        assertTrue("비율 $ratio", ratio in 4.5f..7f)
    }

    @Test
    fun cosineMatchesItselfAndRejectsOpposites() {
        val a = FloatArray(512) { (it % 5).toFloat() }
        assertEquals(1.0, SheetBlend.cosine(a, a), 1e-6)
        val b = FloatArray(512) { -(it % 5).toFloat() }
        assertEquals(-1.0, SheetBlend.cosine(a, b), 1e-6)
    }

    @Test
    fun mismatchedLengthsDoNotCrash() {
        val a = FloatArray(10) { 1f }
        val b = FloatArray(6) { 2f }
        val out = SheetBlend.blend(listOf(a, b), floatArrayOf(0.5f, 0.5f))
        assertEquals(6, out.size)
        assertEquals(1.0, norm(out), 1e-5)
    }
}
