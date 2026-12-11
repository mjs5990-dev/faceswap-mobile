package kr.moon.faceswap

import kr.moon.faceswap.ai.FaceEngine
import kr.moon.faceswap.ai.FloatTensor
import kr.moon.faceswap.ai.StubModel
import kr.moon.faceswap.ai.TensorInfo
import kr.moon.faceswap.core.FloatImage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

/** ONNX 텐서 입출력 변환(NCHW·RGB·정규화·역변환) 검증. */
class TensorBlobTest {

    private fun identityEmap(): FloatArray {
        val m = FloatArray(512 * 512)
        for (i in 0 until 512) m[i * 512 + i] = 1f
        return m
    }

    private fun engineWithStubs(
        swapOutput: FloatArray = FloatArray(3 * 128 * 128) { 0.5f },
    ): FaceEngine {
        val det = StubModel(
            inputs = listOf(TensorInfo("input.1", longArrayOf(1, 3, 640, 640))),
            outputs = listOf(
                TensorInfo("s8", longArrayOf(12800, 1)),
                TensorInfo("s16", longArrayOf(3200, 1)),
                TensorInfo("s32", longArrayOf(800, 1)),
                TensorInfo("b8", longArrayOf(12800, 4)),
                TensorInfo("b16", longArrayOf(3200, 4)),
                TensorInfo("b32", longArrayOf(800, 4)),
                TensorInfo("k8", longArrayOf(12800, 10)),
                TensorInfo("k16", longArrayOf(3200, 10)),
                TensorInfo("k32", longArrayOf(800, 10)),
            ),
        ) { inputs ->
            val cells = mapOf(8 to 12800, 16 to 3200, 32 to 800)
            val out = LinkedHashMap<String, FloatTensor>()
            for ((stride, n) in cells) {
                out["s$stride"] = FloatTensor(FloatArray(n), longArrayOf(n.toLong(), 1))
                out["b$stride"] = FloatTensor(FloatArray(n * 4), longArrayOf(n.toLong(), 4))
                out["k$stride"] = FloatTensor(FloatArray(n * 10), longArrayOf(n.toLong(), 10))
            }
            out
        }
        val rec = StubModel(
            inputs = listOf(TensorInfo("input.1", longArrayOf(1, 3, 112, 112))),
            outputs = listOf(TensorInfo("683", longArrayOf(1, 512))),
        ) { _ -> mapOf("683" to FloatTensor(FloatArray(512) { 0.25f }, longArrayOf(1, 512))) }
        val swap = StubModel(
            inputs = listOf(
                TensorInfo("target", longArrayOf(1, 3, 128, 128)),
                TensorInfo("source", longArrayOf(1, 512)),
            ),
            outputs = listOf(TensorInfo("output", longArrayOf(1, 3, 128, 128))),
        ) { _ -> mapOf("output" to FloatTensor(swapOutput, longArrayOf(1, 3, 128, 128))) }
        val engine = FaceEngine(
            openDetector = { det },
            openRecognizer = { rec },
            openSwapper = { swap },
            emapProvider = { identityEmap() },
        )
        engine.load()
        return engine
    }

    @Test
    fun blobKeepsRgbOrderAndScales() {
        val engine = engineWithStubs()
        val img = FloatImage.zeros(2, 1)
        img.r[0] = 255f; img.g[0] = 0f; img.b[0] = 0f
        img.r[1] = 127.5f; img.g[1] = 127.5f; img.b[1] = 127.5f
        val blob = engine.toBlob(img, 127.5f, 1f / 127.5f)
        assertEquals(6, blob.size)
        // plane 0 = R
        // plane0(R) = [1, 0], plane1(G) = [-1, -1], plane2(B) = [-1, 0]
        assertEquals(1f, blob[0], 1e-5f)
        assertEquals(0f, blob[1], 1e-5f)
        assertEquals(-1f, blob[2], 1e-5f)
        assertEquals(0f, blob[3], 1e-5f)
        assertEquals(-1f, blob[4], 1e-5f)
        assertEquals(0f, blob[5], 1e-5f)
    }

    @Test
    fun swapOutputIsScaledTo0to255() {
        val engine = engineWithStubs(FloatArray(3 * 128 * 128) { 0.5f })
        val crop = FloatImage.zeros(128, 128)
        val fake = engine.inferSwap(crop, FloatArray(512) { 1f })
        assertEquals(128, fake.w)
        assertEquals(127.5f, fake.r[0], 0.6f)
        assertEquals(127.5f, fake.g[0], 0.6f)
        assertEquals(127.5f, fake.b[0], 0.6f)
    }

    @Test
    fun embeddingIsNormalised() {
        val engine = engineWithStubs()
        val emb = engine.embed(FloatImage.zeros(112, 112))
        var norm = 0.0
        for (v in emb) norm += v.toDouble() * v
        assertEquals(1.0, sqrt(norm), 1e-5)
        assertEquals(1f / sqrt(512.0).toFloat(), emb[0], 1e-5f)
    }

    @Test
    fun latentUsesEmapMatrixAndNormalises() {
        val engine = engineWithStubs()
        val emb = FloatArray(512) { if (it == 3) 0.6f else 0f }
        val latent = engine.project(emb)
        assertEquals(511, latent.count { it == 0f }) // 단위행렬이라 한 칸만 살아 있다
        assertEquals(1f, latent[3], 1e-5f)
    }

    @Test
    fun engineLoadsWithStubModels() {
        val engine = engineWithStubs()
        assertTrue(engine.loaded)
        assertTrue(engine.hasSource().not())
    }
}
