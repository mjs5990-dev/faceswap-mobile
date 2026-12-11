package kr.moon.faceswap

import kr.moon.faceswap.ai.FaceEngine
import kr.moon.faceswap.ai.OrtModel
import kr.moon.faceswap.ai.ScrfdDetector
import kr.moon.faceswap.core.FaceAlign
import kr.moon.faceswap.core.SwapOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Kotlin 포팅이 PC 판(Python)과 같은 결과를 내는지 — 실제 모델(det_10g, w600k_r50)과
 * PC 판이 만든 기준값(reference.json / reference_composite.png)으로 비교한다.
 *
 * 기준값 생성: `work/faceswap/v2ref/make_reference.py` (FaceSwap_Studio_v1_0.py 의
 * FaceEngine 을 그대로 호출해 만든다. 합성 모델만 테스트용 fake_inswapper).
 */
class ParityRealModelTest {

    private fun modelsDir(): File =
        File(System.getProperty("modelsDir") ?: "/workspace/work/faceswap/buffalo_l")

    private fun swapModel(): File =
        File(System.getProperty("swapModel") ?: "/workspace/work/faceswap/fake_inswapper.onnx")

    private fun parityDir(): File =
        File(System.getProperty("parityDir") ?: "/workspace/work/faceswap/v2ref/out")

    private class Reference(
        val frameSize: IntArray,
        val detBoxes: List<FloatArray>,
        val detKps: List<FloatArray>,
        val scores: List<Float>,
        val embedding: FloatArray,
        val latent: FloatArray,
        val faceCount: Int,
    )

    private fun facesDir(): File =
        File(System.getProperty("facesDir") ?: "/workspace/work/faceswap")

    private fun loadReference(): Reference {
        val json = File(parityDir(), "reference.json").readText()
        fun floats(key: String): FloatArray {
            val m = Regex("\"$key\"\\s*:\\s*\\[([^\\]]*)\\]").find(json) ?: return FloatArray(0)
            return m.groupValues[1].split(',').filter { it.isNotBlank() }
                .map { it.trim().toFloat() }.toFloatArray()
        }
        fun scalar(key: String): Int {
            val m = Regex("\"$key\"\\s*:\\s*(-?\\d+)").find(json) ?: return 0
            return m.groupValues[1].toInt()
        }
        val frameSize = floats("frameSize").map { it.toInt() }.toIntArray()
        val block = json.substringAfter("\"frameDetections\":").substringBefore("\"sourceKps\"")
        fun arrays(key: String): List<FloatArray> =
            Regex("\"$key\"\\s*:\\s*\\[([^\\]]*)\\]").findAll(block)
                .map { m -> m.groupValues[1].split(',').filter { it.isNotBlank() }.map { it.trim().toFloat() }.toFloatArray() }
                .toList()
        val scores = Regex("\"score\"\\s*:\\s*([0-9.eE+-]+)").findAll(block)
            .map { it.groupValues[1].toFloat() }.toList()
        return Reference(
            frameSize = frameSize,
            detBoxes = arrays("box"),
            detKps = arrays("kps"),
            scores = scores,
            embedding = floats("embedding"),
            latent = floats("latent"),
            faceCount = scalar("faceCount"),
        )
    }

    /** 프레임 덤프(<int32 w><int32 h><ARGB int32 × w·h>)를 읽는다 — javax.imageio 없이. */
    private fun readImage(file: File): Triple<IntArray, Int, Int> {
        val bytes = file.readBytes()
        val buf = java.nio.ByteBuffer.wrap(bytes).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val w = buf.int
        val h = buf.int
        val argb = IntArray(w * h)
        buf.asIntBuffer().get(argb)
        return Triple(argb, w, h)
    }

    private fun cosine(a: FloatArray, b: FloatArray): Double {
        var dot = 0.0
        var na = 0.0
        var nb = 0.0
        for (i in a.indices) {
            dot += a[i].toDouble() * b[i]
            na += a[i].toDouble() * a[i]
            nb += b[i].toDouble() * b[i]
        }
        return dot / (sqrt(na) * sqrt(nb))
    }

    private fun requireModels() {
        assumeTrue("검출 모델 없음", File(modelsDir(), "det_10g.onnx").exists())
        assumeTrue("인식 모델 없음", File(modelsDir(), "w600k_r50.onnx").exists())
        assumeTrue("합성 모델 없음", swapModel().exists())
        assumeTrue("기준값 없음", File(parityDir(), "reference.json").exists())
    }

    @Test
    fun detectionMatchesPythonReference() {
        requireModels()
        val ref = loadReference()
        val (argb, w, h) = readImage(File(parityDir(), "frame_a.argb"))
        assertEquals(ref.frameSize[0], w)
        assertEquals(ref.frameSize[1], h)

        val detector = ScrfdDetector(OrtModel(File(modelsDir(), "det_10g.onnx"), 2))
        val dets = detector.detect(argb, w, h)
        assertEquals("검출 얼굴 수", ref.detBoxes.size, dets.size)
        for (i in dets.indices) {
            for (k in 0 until 10) {
                val diff = abs(dets[i].kps[k] - ref.detKps[i][k])
                assertTrue("landmark[$i][$k] 차이 $diff (Kotlin=${dets[i].kps[k]}, py=${ref.detKps[i][k]})", diff < 3.0f)
            }
            for (k in 0 until 4) {
                val diff = abs(arrayOf(dets[i].x1, dets[i].y1, dets[i].x2, dets[i].y2)[k] - ref.detBoxes[i][k])
                assertTrue("box[$i][$k] 차이 $diff", diff < 6.0f)
            }
        }
    }

    @Test
    fun embeddingAndLatentMatchReference() {
        requireModels()
        val ref = loadReference()
        val engine = FaceEngine.fromFiles(
            File(modelsDir(), "det_10g.onnx"),
            File(modelsDir(), "w600k_r50.onnx"),
            swapModel(),
        )
        engine.load()
        val (argb, w, h) = readImage(File(parityDir(), "source_b.argb"))
        val face = engine.sourceFace(argb, w, h)
        assertNotNull("소스 얼굴 검출", face)
        val emb = face!!.embedding
        assertEquals(512, emb.size)
        val cosEmb = cosine(emb, ref.embedding)
        assertTrue("임베딩 코사인 $cosEmb", cosEmb > 0.995)
        val cosLatent = cosine(face.latent, ref.latent)
        assertTrue("latent 코사인 $cosLatent", cosLatent > 0.995)
        engine.close()
    }

    @Test
    fun compositeMatchesReferenceImage() {
        requireModels()
        val ref = loadReference()
        val engine = FaceEngine.fromFiles(
            File(modelsDir(), "det_10g.onnx"),
            File(modelsDir(), "w600k_r50.onnx"),
            swapModel(),
        )
        engine.load()
        val (sargb, sw, sh) = readImage(File(parityDir(), "source_b.argb"))
        engine.sourceFace(sargb, sw, sh)
        val (frame, w, h) = readImage(File(parityDir(), "frame_a.argb"))
        val out = frame.copyOf()
        val stats = engine.swap(out, w, h, SwapOptions())
        assertEquals(ref.faceCount, stats.faces)
        assertTrue("합성 픽셀", stats.painted > 1000)

        val (refArgB, rw, rh) = readImage(File(parityDir(), "reference_composite.argb"))
        assertEquals(w, rw)
        assertEquals(h, rh)
        var sum = 0.0
        var changed = 0
        val diffs = ArrayList<Int>()
        for (i in out.indices) {
            val a = out[i]
            val b = refArgB[i]
            var maxDiff = 0
            for (shift in intArrayOf(16, 8, 0)) {
                val d = abs(((a shr shift) and 0xFF) - ((b shr shift) and 0xFF))
                if (d > maxDiff) maxDiff = d
            }
            sum += maxDiff
            if (maxDiff > 0) changed++
            diffs.add(maxDiff)
        }
        val mae = sum / out.size
        diffs.sort()
        val p99 = diffs[(diffs.size * 0.99).toInt().coerceAtMost(diffs.size - 1)]
        println("PARITY composite MAE=$mae p99=$p99 changed=$changed / ${out.size}")
        assertTrue("MAE $mae", mae < 4.0)
        assertTrue("p99 $p99", p99 < 45)
        engine.close()
    }

    @Test
    fun cropCentreFollowsFaceCentre() {
        requireModels()
        val detector = ScrfdDetector(OrtModel(File(modelsDir(), "det_10g.onnx"), 2))
        val (argb, w, h) = readImage(File(parityDir(), "frame_a.argb"))
        val d = detector.detect(argb, w, h).first()
        val cropToFrame = FaceAlign.cropToFrame(d.kps, 128)
        val frameToCrop = cropToFrame.invert()!!
        // 5점 중심은 템플릿 중심(≈64, 71.9)으로 간다
        val u = frameToCrop.mapX(FaceAlign.centerX(d.kps), FaceAlign.centerY(d.kps))
        val v = frameToCrop.mapY(FaceAlign.centerX(d.kps), FaceAlign.centerY(d.kps))
        assertEquals(64f, u, 3f)
        assertEquals(71.9f, v, 3f)
        // 정렬 크롭의 얼굴 영역은 검은색이 아니어야 한다
        val warped = kr.moon.faceswap.core.Warp.fromArgb(argb, w, h, cropToFrame, 128, 128)
        assertTrue("크롭 중심 밝기 ${warped.r[64 * 128 + 64]}", warped.r[64 * 128 + 64] > 20f)
        // 역변환 왕복
        val backX = cropToFrame.mapX(u, v)
        assertEquals(FaceAlign.centerX(d.kps), backX, 0.2f)
    }
}
