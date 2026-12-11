package kr.moon.faceswap

import kr.moon.faceswap.ai.OnnxProto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File

/** emap(마지막 initializer) protobuf 파서 — 실제 .onnx 파일로 검증. */
class EmapReaderTest {

    private fun swapModel(): File {
        val path = System.getProperty("swapModel") ?: "/workspace/work/faceswap/fake_inswapper.onnx"
        return File(path)
    }

    private fun modelsDir(): File =
        File(System.getProperty("modelsDir") ?: "/workspace/work/faceswap/buffalo_l")

    @Test
    fun readsEmapFromInswapperShapedFile() {
        val f = swapModel()
        assumeTrue("합성 모델 없음: $f", f.exists())
        val emap = OnnxProto.readEmap(f)
        assertNotNull("emap 512×512 를 읽어야 한다", emap)
        assertEquals(512 * 512, emap!!.size)
        // 테스트용 모델의 emap 은 단위행렬이다.
        assertEquals(1f, emap[0], 1e-6f)
        assertEquals(1f, emap[512 * 512 - 1], 1e-6f)
        assertEquals(0f, emap[1], 1e-6f)
        assertEquals(0f, emap[512], 1e-6f)
    }

    @Test
    fun lastInitializerMetadata() {
        val f = swapModel()
        assumeTrue(f.exists())
        val last = OnnxProto.lastInitializer(f)
        assertNotNull(last)
        assertNotNull(last!!.dims)
        assertEquals(2, last.dims.size)
        assertEquals(512, last.dims[0])
        assertEquals(512, last.dims[1])
        assertEquals(1, last.dataType) // FLOAT
    }

    @Test
    fun readsLastInitializerOfRealDetector() {
        val det = File(modelsDir(), "det_10g.onnx")
        assumeTrue("검출 모델 없음", det.exists())
        val last = OnnxProto.lastInitializer(det)
        assertNotNull("검출 모델에서도 마지막 initializer 를 찾는다", last)
        assertTrue("값이 있어야", last!!.floats.isNotEmpty())
        val product = last.dims.fold(1L) { acc, d -> acc * d }
        assertEquals(product.toInt(), last.floats.size)
    }

    @Test
    fun emapShapeMismatchIsRejected() {
        val det = File(modelsDir(), "det_10g.onnx")
        assumeTrue(det.exists())
        // det_10g 의 마지막 initializer 는 512×512 가 아니다 → null
        assertNull(OnnxProto.readEmap(det))
    }

    @Test
    fun missingFileIsNull() {
        assertNull(OnnxProto.readEmap(File("/nonexistent/model.onnx")))
        assertNull(OnnxProto.lastInitializer(File("/nonexistent/model.onnx")))
    }

    @Test
    fun halfToFloatHandlesCommonValues() {
        assertEquals(0f, OnnxProto.halfToFloat(0x0000), 1e-6f)
        assertEquals(1f, OnnxProto.halfToFloat(0x3C00), 1e-6f)
        assertEquals(-2f, OnnxProto.halfToFloat(0xC000), 1e-6f)
        assertEquals(0.5f, OnnxProto.halfToFloat(0x3800), 1e-6f)
        assertEquals(65504f, OnnxProto.halfToFloat(0x7BFF), 1f)
    }
}
