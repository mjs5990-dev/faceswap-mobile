package kr.moon.faceswap

import kr.moon.faceswap.ai.Accelerator
import kr.moon.faceswap.ai.EngineTuning
import kr.moon.faceswap.ai.ExtractedFace
import kr.moon.faceswap.ai.FaceEngine
import kr.moon.faceswap.ai.FloatTensor
import kr.moon.faceswap.ai.OnnxModel
import kr.moon.faceswap.ai.SheetFace
import kr.moon.faceswap.ai.StubModel
import kr.moon.faceswap.ai.TensorInfo
import kr.moon.faceswap.core.FacePose
import kr.moon.faceswap.core.SheetBlend
import kr.moon.faceswap.core.SheetSplit
import kr.moon.faceswap.core.SwapOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import kotlin.math.sqrt

/**
 * 캐릭터 시트 엔진 동작 — 실제 모델 대신 **det_10g 출력 형식을 흉내내는 대역**으로 검증한다.
 *
 *  - 시트 이미지 1장에서 얼굴 여러 개를 찾아 각도 라벨과 함께 뽑는지
 *  - 프레임 얼굴 각도에 맞는 latent 가 inswapper source 로 들어가는지
 *  - 검출을 몇 프레임마다 돌리고, 크게 움직이면 다시 돌리는지
 *  - 프레임 루프에서 인식 모델(임베딩)을 다시 열지 않는지
 */
class SheetEngineTest {

    /** 검출 대역에 넣을 얼굴 하나. */
    private class Face(
        val x1: Float,
        val y1: Float,
        val x2: Float,
        val y2: Float,
        val score: Float,
        val kps: FloatArray,
        val cell: Int,
    )

    /** 눈 중앙 [midX], 눈 거리 [eyeDist], 코끝을 [dx] 만큼 민 정면형 5점. */
    private fun kps(midX: Float = 320f, eyeDist: Float = 240f, dx: Float = 0f): FloatArray {
        val eyeY = 200f
        val mouthHalf = eyeDist * 0.28f
        return floatArrayOf(
            midX - eyeDist / 2f, eyeY,
            midX + eyeDist / 2f, eyeY,
            midX + dx, eyeY + 100f,
            midX + dx - mouthHalf, eyeY + 160f,
            midX + dx + mouthHalf, eyeY + 160f,
        )
    }

    private fun face(
        dx: Float = 0f,
        w: Float = 300f,
        h: Float = 320f,
        score: Float = 0.9f,
        cell: Int = 40 + 40 * 80,
        cx: Float = 320f,
        cy: Float = 280f,
    ): Face {
        return Face(cx - w / 2, cy - h / 2, cx + w / 2, cy + h / 2, score, kps(midX = cx, dx = dx), cell)
    }

    /**
     * det_10g 출력(점수·상자·5점)을 실제 디코더가 읽는 형식 그대로 만든다.
     * stride 8 한 단계만 쓰고, 셀 인덱스 자리에 앵커 기준 오프셋을 적는다.
     */
    private fun detectorStub(
        faces: List<Face>,
        size: Int = 640,
        calls: IntArray? = null,
    ): OnnxModel {
        val side = size / 8
        val cells = side * side * 2
        return StubModel(
            inputs = listOf(TensorInfo("input.1", longArrayOf(1, 3, size.toLong(), size.toLong()))),
            outputs = listOf(
                TensorInfo("s8", longArrayOf(cells.toLong(), 1)),
                TensorInfo("b8", longArrayOf(cells.toLong(), 4)),
                TensorInfo("k8", longArrayOf(cells.toLong(), 10)),
            ),
        ) { _ ->
            calls?.set(0, calls[0] + 1)
            val scores = FloatArray(cells)
            val boxes = FloatArray(cells * 4)
            val landmarks = FloatArray(cells * 10)
            for (f in faces) {
                val i = (f.cell.coerceIn(0, side * side - 1)) * 2
                val ax = (f.cell % side) * 8f
                val ay = (f.cell / side) * 8f
                scores[i] = f.score
                boxes[i * 4] = (ax - f.x1) / 8f
                boxes[i * 4 + 1] = (ay - f.y1) / 8f
                boxes[i * 4 + 2] = (f.x2 - ax) / 8f
                boxes[i * 4 + 3] = (f.y2 - ay) / 8f
                for (k in 0 until 5) {
                    landmarks[i * 10 + k * 2] = (f.kps[k * 2] - ax) / 8f
                    landmarks[i * 10 + k * 2 + 1] = (f.kps[k * 2 + 1] - ay) / 8f
                }
            }
            mapOf(
                "s8" to FloatTensor(scores, longArrayOf(cells.toLong(), 1)),
                "b8" to FloatTensor(boxes, longArrayOf(cells.toLong(), 4)),
                "k8" to FloatTensor(landmarks, longArrayOf(cells.toLong(), 10)),
            )
        }
    }

    /** 인식 대역 — 항상 같은 512 벡터. */
    private fun recognizerStub(opened: MutableList<String>, closed: MutableList<String>): OnnxModel {
        val stub = StubModel(
            inputs = listOf(TensorInfo("input.1", longArrayOf(1, 3, 112, 112))),
            outputs = listOf(TensorInfo("683", longArrayOf(1, 512))),
        ) {
            mapOf("683" to FloatTensor(FloatArray(512) { 0.2f }, longArrayOf(1, 512)))
        }
        return object : OnnxModel {
            override val inputs = stub.inputs
            override val outputs = stub.outputs
            override val inputNames = stub.inputNames
            override fun run(inputs: Map<String, FloatTensor>) = stub.run(inputs)
            override fun describe() = "rec"
            override fun close() {
                closed.add("rec")
            }
            override val acceleratorLabel: String get() = "CPU"
        }.also { opened.add("rec") }
    }

    private fun swapperStub(sources: MutableList<FloatArray>): OnnxModel = StubModel(
        inputs = listOf(
            TensorInfo("target", longArrayOf(1, 3, 128, 128)),
            TensorInfo("source", longArrayOf(1, 512)),
        ),
        outputs = listOf(TensorInfo("output", longArrayOf(1, 3, 128, 128))),
    ) { inputs ->
        sources.add(inputs["source"]!!.data.copyOf())
        mapOf("output" to FloatTensor(FloatArray(3 * 128 * 128) { 0.5f }, longArrayOf(1, 3, 128, 128)))
    }

    private fun engine(
        det: OnnxModel,
        opened: MutableList<String> = Collections.synchronizedList(ArrayList()),
        closed: MutableList<String> = Collections.synchronizedList(ArrayList()),
        sources: MutableList<FloatArray> = Collections.synchronizedList(ArrayList()),
    ): FaceEngine = FaceEngine(
        openDetector = { opened.add("det"); det },
        openRecognizer = { recognizerStub(opened, closed) },
        openSwapper = { opened.add("swap"); swapperStub(sources) },
        emapProvider = { identityEmap() },
    )

    private fun identityEmap(): FloatArray {
        val m = FloatArray(512 * 512)
        for (i in 0 until 512) m[i * 512 + i] = 1f
        return m
    }

    private fun frame(color: Int = 0xFF303030.toInt()): IntArray = IntArray(640 * 640) { color }

    private fun norm(v: FloatArray): Double {
        var s = 0.0
        for (x in v) s += x.toDouble() * x
        return sqrt(s)
    }

    private fun basis(index: Int): FloatArray = FloatArray(512) { if (it == index) 1f else 0f }

    // ---------- 시트 이미지 자동 분할 ----------

    @Test
    fun sheetImageFindsAllFacesWithAngleLabels() {
        val det = detectorStub(
            listOf(
                face(dx = -36f, w = 170f, h = 210f, cx = 100f, cy = 300f, cell = 12 + 37 * 80),
                face(dx = 0f, w = 170f, h = 210f, cx = 320f, cy = 300f, cell = 40 + 37 * 80),
                face(dx = 36f, w = 170f, h = 210f, cx = 540f, cy = 300f, cell = 67 + 37 * 80),
            ),
        )
        val e = engine(det)
        e.load()
        val faces = e.extractSheetFaces(frame(), 640, 640, 6)
        assertEquals("시트 한 장에서 얼굴 3개", 3, faces.size)
        val labels = faces.map { FacePose.band(it.yaw) }.toSet()
        assertEquals(3, labels.size)
        for (f in faces) {
            assertTrue("임베딩 512", f.embedding.size == 512)
            assertTrue("latent 512", f.latent.size == 512)
            assertTrue("썸네일", f.argb.isNotEmpty() && f.width in 1..180 && f.height in 1..180)
            assertTrue("검출됨", f.detected)
            assertEquals(1.0, norm(f.latent), 1e-4)
        }
        // 큰 얼굴이 먼저
        assertTrue(faces[0].box[2] - faces[0].box[0] >= faces[2].box[2] - faces[2].box[0] ||
            faces[0].score >= faces[2].score)
    }

    @Test
    fun moreFacesThanSlotsKeepTheBiggest() {
        val faces = (0 until 5).map { i ->
            face(
                w = 80f + i * 16f,
                h = 100f + i * 16f,
                cx = 80f + i * 120f,
                cy = 300f,
                cell = (10 + i * 15) + 37 * 80,
            )
        }
        val e = engine(detectorStub(faces))
        e.load()
        val out = e.extractSheetFaces(frame(), 640, 640, 3)
        assertEquals(3, out.size)
        val widths = out.map { it.box[2] - it.box[0] }
        assertTrue("큰 것부터: $widths", widths == widths.sortedDescending())
    }

    @Test
    fun gridSplitReturnsOneSlotPerCell() {
        val e = engine(detectorStub(listOf(face(dx = 0f))))
        e.load()
        val cells = SheetSplit.cells(640, 640, SheetSplit.Grid.GRID_2X2)
        val out = e.extractGrid(frame(), 640, 640, cells)
        assertEquals("2×2 → 4칸", 4, out.size)
        assertEquals(4, out.map { it.argb.first() }.size)
        val row = e.extractGrid(frame(), 640, 640, SheetSplit.cells(640, 640, SheetSplit.Grid.ROW_3))
        assertEquals("1×3 → 3칸", 3, row.size)
    }

    @Test
    fun gridCellWithoutFaceStillBecomesASlot() {
        // 검출이 하나도 없는 이미지 → 영역 전체를 폴백으로 담는다(수동 분할이 막히지 않게)
        val e = engine(detectorStub(emptyList()))
        e.load()
        val out = e.extractGrid(frame(), 640, 480, SheetSplit.cells(640, 480, SheetSplit.Grid.ROW_3))
        assertEquals(3, out.size)
        for (f in out) {
            assertFalse("검출 아님", f.detected)
            assertEquals(0f, f.yaw, 1e-4f)
            assertEquals("분할", f.yawLabel())
            assertEquals(512, f.embedding.size)
        }
    }

    @Test
    fun extractionOpensRecognizerOnceAndClosesIt() {
        val opened = Collections.synchronizedList(ArrayList<String>())
        val closed = Collections.synchronizedList(ArrayList<String>())
        val e = engine(detectorStub(listOf(face(), face(dx = 30f, cell = 20))), opened, closed)
        e.load()
        assertEquals(listOf("det"), opened.toList())
        e.extractSheetFaces(frame(), 640, 640, 6)
        assertEquals("인식 모델은 한 번만", 1, opened.count { it == "rec" })
        assertEquals("끝나면 닫는다(174MB 회수)", 1, closed.count { it == "rec" })
    }

    @Test
    fun noFaceInRegionFallsBackToWholeArea() {
        val e = engine(detectorStub(emptyList()))
        e.load()
        val one = e.extractRegion(frame(), 640, 480)
        assertNotNull(one)
        assertFalse(one!!.detected)
        assertEquals("분할", one.yawLabel())
        assertEquals(180, maxOf(one.width, one.height))
    }

    // ---------- 각도 기반 블렌딩 ----------

    @Test
    fun frameAngleSelectsTheMatchingSheetFace() {
        val sources = Collections.synchronizedList(ArrayList<FloatArray>())
        val e = engine(detectorStub(listOf(face(dx = 120f))), sources = sources)
        e.load()
        e.setSheet(
            listOf(
                SheetFace("left", -0.5f, basis(3), basis(3)),
                SheetFace("right", 0.5f, basis(400), basis(400)),
            ),
        )
        assertEquals(2, e.sheetSize())
        val stats = e.swap(frame(), 640, 640, SwapOptions(detectEvery = 1))
        assertTrue("얼굴을 그렸다", stats.painted > 0)
        assertEquals(1, sources.size)
        val used = sources[0]
        assertEquals(1.0, norm(used), 1e-4)
        assertTrue("각도가 맞는 얼굴(우측)이 쓰인다: ${used[400]}", used[400] > 0.97f)
        assertTrue("반대쪽은 거의 없다: ${used[3]}", kotlin.math.abs(used[3]) < 0.1f)

        // 반대 각도 프레임 — 왼쪽 얼굴이 선택된다
        val leftSources = Collections.synchronizedList(ArrayList<FloatArray>())
        val e2 = engine(detectorStub(listOf(face(dx = -120f))), sources = leftSources)
        e2.load()
        e2.setSheet(
            listOf(
                SheetFace("left", -0.5f, basis(3), basis(3)),
                SheetFace("right", 0.5f, basis(400), basis(400)),
            ),
        )
        e2.swap(frame(), 640, 640, SwapOptions(detectEvery = 1))
        assertTrue("좌측 얼굴: ${leftSources[0][3]}", leftSources[0][3] > 0.97f)
    }

    @Test
    fun blendMatchesSheetBlendForTheFrameYaw() {
        val sources = Collections.synchronizedList(ArrayList<FloatArray>())
        val e = engine(detectorStub(listOf(face(dx = 0f))), sources = sources)
        e.load()
        val yaws = floatArrayOf(-0.4f, 0f, 0.4f)
        val vectors = listOf(basis(10), basis(20), basis(30))
        e.setSheet(yaws.indices.map { SheetFace("s$it", yaws[it], vectors[it], vectors[it]) })
        e.swap(frame(), 640, 640, SwapOptions(detectEvery = 1))
        val expected = SheetBlend.blendForYaw(0f, yaws, vectors)
        assertEquals(1.0, SheetBlend.cosine(expected, sources[0]), 1e-4)
    }

    @Test
    fun singleSheetSlotBehavesLikeASinglePhoto() {
        val sources = Collections.synchronizedList(ArrayList<FloatArray>())
        val e = engine(detectorStub(listOf(face())), sources = sources)
        e.load()
        val only = basis(77)
        e.setSheet(listOf(SheetFace("only", 0f, only, only)))
        e.swap(frame(), 640, 640, SwapOptions(detectEvery = 1))
        assertEquals(1.0, SheetBlend.cosine(only, sources[0]), 1e-4)
    }

    @Test
    fun clearingTheSheetFallsBackToSinglePhoto() {
        val sources = Collections.synchronizedList(ArrayList<FloatArray>())
        val e = engine(detectorStub(listOf(face())), sources = sources)
        e.load()
        e.setSheet(listOf(SheetFace("only", 0f, basis(5), basis(5))))
        assertEquals(1, e.sheetSize())
        e.setSheet(emptyList())
        assertEquals(0, e.sheetSize())
        // 시트가 없고 사진도 없으면 아무 것도 하지 않는다
        val stats = e.swap(frame(), 640, 640, SwapOptions(detectEvery = 1))
        assertEquals(0, stats.painted)
    }

    @Test
    fun swapNeverOpensRecognizerInSheetMode() {
        val opened = Collections.synchronizedList(ArrayList<String>())
        val e = engine(detectorStub(listOf(face())), opened)
        e.load()
        e.setSheet(listOf(SheetFace("a", 0f, basis(1), basis(1))))
        repeat(3) { e.reset(); e.swap(frame(), 640, 640, SwapOptions(detectEvery = 1)) }
        assertFalse("프레임 루프에서 임베딩을 다시 계산하지 않는다: $opened", opened.contains("rec"))
    }

    // ---------- 검출 간격 ----------

    @Test
    fun detectionRunsOnlyEveryNthFrame() {
        val calls = intArrayOf(0)
        val e = engine(detectorStub(listOf(face()), calls = calls))
        e.load()
        e.setSheet(listOf(SheetFace("a", 0f, basis(1), basis(1))))
        val opts = SwapOptions(detectEvery = 2)
        val same = frame()
        repeat(4) { e.swap(same.copyOf(), 640, 640, opts) }
        assertEquals("4프레임 중 2번만 검출", 2, calls[0])
    }

    @Test
    fun bigMotionForcesExtraDetection() {
        val calls = intArrayOf(0)
        val e = engine(detectorStub(listOf(face()), calls = calls))
        e.load()
        e.setSheet(listOf(SheetFace("a", 0f, basis(1), basis(1))))
        val opts = SwapOptions(detectEvery = 8)
        e.swap(frame(0xFF202020.toInt()), 640, 640, opts)
        assertEquals(1, calls[0])
        // 얼굴 영역이 확 밝아졌다 → 간격을 기다리지 않고 다시 검출
        val moved = frame(0xFF202020.toInt())
        for (y in 150 until 420) for (x in 150 until 500) moved[y * 640 + x] = 0xFFF0E0D0.toInt()
        val same = moved.copyOf() // 합성은 프레임을 그 자리에서 바꾼다 — 다음 프레임은 원본을 따로 둔다
        e.swap(moved, 640, 640, opts)
        assertEquals("움직임 감지로 재검출", 2, calls[0])
        // 이어서 같은 화면이면 다시 건너뛴다
        e.swap(same, 640, 640, opts)
        assertEquals(2, calls[0])
    }

    @Test
    fun everyFrameOptionKeepsOldBehaviour() {
        val calls = intArrayOf(0)
        val e = engine(detectorStub(listOf(face()), calls = calls))
        e.load()
        e.setSheet(listOf(SheetFace("a", 0f, basis(1), basis(1))))
        repeat(3) { e.swap(frame().copyOf(), 640, 640, SwapOptions()) }
        assertEquals("기본값(1)은 매 프레임 검출 — v2.1 패리티", 3, calls[0])
    }

    @Test
    fun smallerDetectSizeIsPassedToTheDetector() {
        // 320 입력 대역을 따로 만들어, 속도 프리셋에서 320 blob 이 실제로 들어가는지 확인
        val sizes = Collections.synchronizedList(ArrayList<Int>())
        val side = 320 / 8
        val cells = side * side * 2
        val det: OnnxModel = StubModel(
            inputs = listOf(TensorInfo("input.1", longArrayOf(1, 3, 320, 320))),
            outputs = listOf(
                TensorInfo("s8", longArrayOf(cells.toLong(), 1)),
                TensorInfo("b8", longArrayOf(cells.toLong(), 4)),
                TensorInfo("k8", longArrayOf(cells.toLong(), 10)),
            ),
        ) { inputs ->
            sizes.add(inputs["input.1"]!!.data.size / 3)
            mapOf(
                "s8" to FloatTensor(FloatArray(cells), longArrayOf(cells.toLong(), 1)),
                "b8" to FloatTensor(FloatArray(cells * 4), longArrayOf(cells.toLong(), 4)),
                "k8" to FloatTensor(FloatArray(cells * 10), longArrayOf(cells.toLong(), 10)),
            )
        }
        val e = engine(det)
        e.load()
        e.extractSheetFaces(frame(), 640, 640, 6, detectSize = 320)
        assertEquals("320×320 blob", 320 * 320, sizes[0])
    }

    @Test
    fun engineTuningUsesBigLittleFriendlyThreadCounts() {
        assertEquals(1, EngineTuning.threads(2))
        assertEquals(2, EngineTuning.threads(4))
        assertEquals(4, EngineTuning.threads(6))
        assertEquals(5, EngineTuning.threads(8))
        assertEquals(6, EngineTuning.threads(16))
        val plan = EngineTuning.plan(bigModel = false)
        assertTrue("검출/인식은 GPU급 가속부터", plan.isNotEmpty())
        assertTrue("마지막은 CPU 폴백", plan.last() == Accelerator.CPU)
        assertFalse("합성 모델은 NNAPI 를 쓰지 않는다", EngineTuning.plan(bigModel = true).contains(Accelerator.NNAPI))
        assertTrue(EngineTuning.summary(5, Accelerator.XNNPACK, true).contains("XNNPACK"))
    }

    @Test
    fun extractedFaceKeepsYawLabelForSlots() {
        val e = engine(detectorStub(listOf(face(dx = -60f))))
        e.load()
        val out: ExtractedFace = e.extractSheetFaces(frame(), 640, 640, 1).first()
        assertTrue("좌측으로 돌아간 얼굴: ${out.yaw}", out.yaw < -0.1f)
        assertEquals("좌측", out.yawLabel().substringBefore(" "))
    }
}
