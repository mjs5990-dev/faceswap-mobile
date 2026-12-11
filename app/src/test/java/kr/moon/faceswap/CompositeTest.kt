package kr.moon.faceswap

import kr.moon.faceswap.core.Affine
import kr.moon.faceswap.core.Blur
import kr.moon.faceswap.core.ColorTransfer
import kr.moon.faceswap.core.Composite
import kr.moon.faceswap.core.FaceMask
import kr.moon.faceswap.core.FloatImage
import kr.moon.faceswap.core.Lab
import kr.moon.faceswap.core.Sharpen
import kr.moon.faceswap.core.Warp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 역변환 합성·마스크·색감 보정 검증. */
class CompositeTest {

    private fun solid(w: Int, h: Int, r: Float, g: Float, b: Float): FloatImage {
        val img = FloatImage.zeros(w, h)
        for (i in 0 until w * h) {
            img.r[i] = r
            img.g[i] = g
            img.b[i] = b
        }
        return img
    }

    private fun chan(argb: Int, shift: Int) = (argb shr shift) and 0xFF

    @Test
    fun maskIsOneAtCentreAndZeroAtCorner() {
        val m = FaceMask.forSize(128)
        assertEquals(1f, m[64 * 128 + 64], 0.02f)
        assertEquals(0f, m[0], 1e-4f)
        assertEquals(0f, m[127 * 128 + 127], 1e-4f)
        // 중심에서 멀어질수록 단조 감소
        val mid = m[64 * 128 + 64 + 20]
        assertTrue("중심 > 중간", m[64 * 128 + 64] > mid)
        assertTrue("중간 > 가장자리", mid > m[64 * 128 + 100])
    }

    @Test
    fun maskIsSymmetric() {
        val m = FaceMask.forSize(128)
        assertEquals(m[64 * 128 + 40], m[64 * 128 + 88], 1e-3f)
        assertEquals(m[40 * 128 + 64], m[88 * 128 + 64], 1e-3f)
    }

    @Test
    fun hardEllipseMatchesRadii() {
        val e = FaceMask.ellipse(128, 128, 64f, 64f, 44f, 50f)
        assertEquals(1f, e[64 * 128 + 64], 1e-6f)
        assertEquals(1f, e[64 * 128 + 64 + 43], 1e-6f) // 가로 반지름 44 안쪽
        assertEquals(0f, e[64 * 128 + 64 + 45], 1e-6f)
        assertEquals(1f, e[(64 + 49) * 128 + 64], 1e-6f) // 세로 반지름 50 안쪽
        assertEquals(0f, e[(64 + 51) * 128 + 64], 1e-6f)
    }

    @Test
    fun blendReplacesCentreAndLeavesOutside() {
        val w = 32
        val h = 32
        val frame = IntArray(w * h) { 0xFF646464.toInt() }
        val patch = solid(16, 16, 200f, 100f, 50f)
        val mask = FaceMask.ellipse(16, 16, 8f, 8f, 6f, 6f)
        // 크롭 좌상단을 (4,4) 에 놓는다.
        val cropToFrame = Affine(1f, 0f, 4f, 0f, 1f, 4f)
        val painted = Composite.blend(frame, w, h, patch, mask, cropToFrame)
        assertTrue("덮은 픽셀", painted > 0)
        val centre = frame[(4 + 8) * w + (4 + 8)]
        assertEquals(200, chan(centre, 16))
        assertEquals(100, chan(centre, 8))
        assertEquals(50, chan(centre, 0))
        // 크롭 밖은 그대로
        assertEquals(0x64, chan(frame[0], 16))
        assertEquals(0x64, chan(frame[w * h - 1], 8))
    }

    @Test
    fun blendRespectsScaleMatrix() {
        val w = 40
        val h = 40
        val frame = IntArray(w * h) { 0xFF000000.toInt() }
        val patch = solid(8, 8, 255f, 255f, 255f)
        val mask = FloatArray(8 * 8) { 1f }
        // 2배 확대 + (10,10) 이동
        val cropToFrame = Affine(2f, 0f, 10f, 0f, 2f, 10f)
        Composite.blend(frame, w, h, patch, mask, cropToFrame)
        // 크롭 (2,2) → 프레임 (14,14)
        assertEquals(255, chan(frame[14 * w + 14], 16))
        assertEquals(255, chan(frame[15 * w + 15], 16))
        assertEquals(0, chan(frame[4 * w + 4], 16))
    }

    @Test
    fun zeroMaskChangesNothing() {
        val frame = IntArray(16 * 16) { 0xFF202020.toInt() }
        val patch = solid(8, 8, 255f, 255f, 255f)
        val painted = Composite.blend(frame, 16, 16, patch, FloatArray(64), Affine.IDENTITY)
        assertEquals(0, painted)
        assertTrue(frame.all { it == 0xFF202020.toInt() })
    }

    @Test
    fun colorTransferMovesMeanTowardReference() {
        val source = solid(32, 32, 50f, 50f, 50f)
        val reference = solid(32, 32, 150f, 150f, 150f)
        val mask = FloatArray(32 * 32) { 1f }
        val out = ColorTransfer.transfer(source, reference, mask, 0.85f)
        // (50 → 150) 을 85% 섞으면 135 근처
        assertTrue("평균 ${out.r.average()}", kotlin.math.abs(out.r.average() - 135.0) < 6.0)
    }

    @Test
    fun colorTransferIgnoresEmptyMask() {
        val source = solid(16, 16, 30f, 40f, 50f)
        val reference = solid(16, 16, 200f, 200f, 200f)
        val out = ColorTransfer.transfer(source, reference, FloatArray(16 * 16), 0.85f)
        assertEquals(30f, out.r[0], 1e-4f)
    }

    @Test
    fun sharpenKeepsFlatImage() {
        val img = solid(24, 24, 120f, 120f, 120f)
        val out = Sharpen.unsharp(img)
        assertEquals(120f, out.r[12 * 24 + 12], 1f)
    }

    @Test
    fun sharpenEnhancesEdge() {
        val img = FloatImage.zeros(9, 9)
        for (y in 0 until 9) for (x in 0 until 9) {
            val v = if (x < 4) 40f else 200f
            val i = y * 9 + x
            img.r[i] = v; img.g[i] = v; img.b[i] = v
        }
        val out = Sharpen.unsharp(img)
        // 경계 바로 옆 어두운 쪽은 더 어두워지고 밝은 쪽은 더 밝아진다
        assertTrue(out.r[4 * 9 + 3] <= 41f)
        assertTrue(out.r[4 * 9 + 4] >= 199f)
    }

    @Test
    fun labRoundTripIsClose() {
        val rgb = floatArrayOf(120f, 90f, 60f)
        val lab = FloatArray(3)
        Lab.rgbToLab(rgb[0], rgb[1], rgb[2], lab)
        val back = FloatArray(3)
        Lab.labToRgb(lab[0], lab[1], lab[2], back)
        assertEquals(rgb[0], back[0], 2f)
        assertEquals(rgb[1], back[1], 2f)
        assertEquals(rgb[2], back[2], 2f)
    }

    @Test
    fun warpSamplesWithBorderZero() {
        val src = IntArray(4 * 4) { 0xFF808080.toInt() }
        // 0.5 이동 — 양선형 보간으로 가장자리는 0 쪽으로 섞인다
        val out = Warp.fromArgb(src, 4, 4, Affine(1f, 0f, 0.5f, 0f, 1f, 0.5f), 4, 4)
        assertEquals(128f, out.r[1 * 4 + 1], 1f)
        assertEquals(128f, out.r[0], 1f)
        // 8px 밀면 원본 밖을 읽으므로 0 (borderValue=0)
        val shifted = Warp.fromArgb(src, 4, 4, Affine(1f, 0f, 8f, 0f, 1f, 8f), 4, 4)
        assertEquals(0f, shifted.r[0], 1f)
    }

    @Test
    fun blurPreservesTotal() {
        val w = 32
        val h = 32
        val src = FloatArray(w * h) { if (it == 16 * w + 16) 255f else 0f }
        val out = Blur.gaussian(src, w, h, 2f)
        val sumIn = src.sum()
        val sumOut = out.sum()
        assertEquals(sumIn.toDouble(), sumOut.toDouble(), sumIn * 0.02)
        assertTrue(out[16 * w + 16] < 255f)
    }

    @Test
    fun reflectIndexHandlesBorders() {
        assertEquals(0, Blur.reflect(-0, 5))
        assertEquals(1, Blur.reflect(-1, 5))
        assertEquals(3, Blur.reflect(5, 5))
        assertEquals(2, Blur.reflect(6, 5))
    }
}
