package kr.moon.faceswap.ai

import kr.moon.faceswap.core.Boxes
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 감지된 얼굴 하나 — 상자(영상 좌표) + 5점 랜드마크. */
class Detection(
    val x1: Float,
    val y1: Float,
    val x2: Float,
    val y2: Float,
    val score: Float,
    val kps: FloatArray,
) {
    val area: Float get() = Boxes.area(x1, y1, x2, y2)
    fun centerX(): Float = (x1 + x2) / 2f
    fun centerY(): Float = (y1 + y2) / 2f
}

/**
 * SCRFD(insightface `det_10g`) 얼굴 검출 — 5점 랜드마크까지 한 번에 낸다.
 *
 * 입력은 긴 변을 [inputSize] 로 줄여 정사각 캔버스에 붙이고(0 패딩),
 * (x-127.5)/128 정규화·RGB·NCHW 로 넣는다. 출력은 stride 8/16/32 별
 * score / bbox(4) / kps(10) 9개 텐서.
 *
 * 모델이 출력 모양을 선언하지 않는 경우가 있어(det_10g), 처음 추론 결과의
 * 실제 텐서 모양을 보고 이름 묶음을 정한다(파이썬판과 같은 순서 규칙:
 * 마지막 차원이 1=score, 4=bbox, 10=kps / 첫 차원 큰 것부터 stride 8,16,32).
 */
class ScrfdDetector(
    private val model: OnnxModel,
    val inputSize: Int = 640,
    val threshold: Float = 0.5f,
    private val nmsThreshold: Float = 0.4f,
) {
    private val inputName: String = model.inputs.firstOrNull()?.name
        ?: throw IllegalStateException("검출 모델 입력을 찾지 못했습니다")

    private class Plan(
        val scoreNames: List<String>,
        val boxNames: List<String>,
        val kpsNames: List<String>,
        val strides: List<Int>,
        val cells: List<Int>,
    )

    private val plans = HashMap<Int, Plan>()
    private val anchorCache = HashMap<Int, FloatArray>()

    /**
     * 프레임마다 쓰는 **크기별** 고정 버퍼(3×size×size float).
     *
     * v2.0 은 검출할 때마다 4.9MB 를 새로 만들어 GC 를 계속 깨웠다. 합성은 프레임당 1~2초라
     * 큰 native 모델과 함께 있으면 그 쓰레기만으로도 메모리 압박이 커진다 → 한 번만 만든다.
     * 320(속도 모드)·640(화질 모드) 두 크기를 오가도 각각 재사용한다.
     * (`OrtModel.run` 이 텐서를 만들며 값을 복사하므로 재사용해도 안전하다)
     */
    private val blobScratch = HashMap<Int, FloatArray>()

    /** 속도 모드에서 입력 크기를 낮춰 검출 비용을 1/4 로 줄인다. */
    fun detect(
        argb: IntArray,
        width: Int,
        height: Int,
        maxNum: Int = 0,
        size: Int = inputSize,
    ): List<Detection> {
        if (width <= 0 || height <= 0) return emptyList()
        val side = if (size <= 0) inputSize else size
        val blob = blobScratch.getOrPut(side) { FloatArray(3 * side * side) }
        val nh = fillBlob(argb, width, height, blob, side)
        val outputs = model.run(
            mapOf(
                inputName to FloatTensor(
                    blob,
                    longArrayOf(1, 3, side.toLong(), side.toLong()),
                ),
            ),
        )
        val detScale = nh.toFloat() / height.toFloat()
        return decode(outputs, detScale, maxNum, side)
    }

    /** 디코딩만 따로 — 단위 테스트에서 합성 텐서로 검증한다. */
    fun decode(
        outputs: Map<String, FloatTensor>,
        detScale: Float,
        maxNum: Int = 0,
        size: Int = inputSize,
    ): List<Detection> {
        // 검출 입력 크기가 바뀌면(320↔640) 셀 수가 달라진다 — 크기별로 계획을 따로 둔다.
        val p = plans.getOrPut(size) { buildPlan(outputs, size) }
        val scores = ArrayList<Float>()
        val boxes = ArrayList<FloatArray>()
        val kpsList = ArrayList<FloatArray>()
        val scoreScale = if (detScale <= 0f) 1f else 1f / detScale
        for (idx in p.scoreNames.indices) {
            val stride = p.strides[idx]
            val scoreTensor = outputs[p.scoreNames[idx]] ?: continue
            val boxTensor = outputs[p.boxNames[idx]] ?: continue
            val kpsTensor = p.kpsNames.getOrNull(idx)?.let { outputs[it] }
            val cells = p.cells[idx]
            val anchors = anchors(cells, size)
            val sData = scoreTensor.data
            val bData = boxTensor.data
            val kData = kpsTensor?.data
            for (i in 0 until cells) {
                val s = sData.getOrElse(i) { 0f }
                if (s < threshold) continue
                val cx = anchors.getOrElse(i * 2) { 0f }
                val cy = anchors.getOrElse(i * 2 + 1) { 0f }
                val bx1 = (cx - bData.getOrElse(i * 4) { 0f } * stride) * scoreScale
                val by1 = (cy - bData.getOrElse(i * 4 + 1) { 0f } * stride) * scoreScale
                val bx2 = (cx + bData.getOrElse(i * 4 + 2) { 0f } * stride) * scoreScale
                val by2 = (cy + bData.getOrElse(i * 4 + 3) { 0f } * stride) * scoreScale
                val kps = FloatArray(10)
                if (kData != null) {
                    for (k in 0 until 5) {
                        kps[k * 2] = (cx + kData.getOrElse(i * 10 + k * 2) { 0f } * stride) * scoreScale
                        kps[k * 2 + 1] = (cy + kData.getOrElse(i * 10 + k * 2 + 1) { 0f } * stride) * scoreScale
                    }
                }
                scores.add(s)
                boxes.add(floatArrayOf(bx1, by1, bx2, by2))
                kpsList.add(kps)
            }
        }
        if (scores.isEmpty()) return emptyList()

        // 점수 높은 순(파이썬 argsort(-scores) 와 같은 순서)
        val order = scores.indices.sortedByDescending { scores[it] }
        val kept = ArrayList<Int>()
        val keptDets = ArrayList<Detection>()
        for (i in order) {
            val b = boxes[i]
            var keep = true
            for (k in kept) {
                val o = boxes[k]
                if (Boxes.iou(b[0], b[1], b[2], b[3], o[0], o[1], o[2], o[3]) > nmsThreshold) {
                    keep = false
                    break
                }
            }
            if (!keep) continue
            kept.add(i)
            keptDets.add(Detection(b[0], b[1], b[2], b[3], scores[i], kpsList[i]))
        }
        if (maxNum > 0 && keptDets.size > maxNum) {
            return keptDets.sortedByDescending { it.area }.take(maxNum)
        }
        return keptDets
    }

    private fun buildPlan(outputs: Map<String, FloatTensor>, size: Int): Plan {
        val byLast = HashMap<Long, MutableList<Pair<String, FloatTensor>>>()
        for ((name, tensor) in outputs) {
            val last = tensor.shape.lastOrNull() ?: -1L
            byLast.getOrPut(last) { ArrayList() }.add(name to tensor)
        }
        fun pick(dim: Long): List<Pair<String, FloatTensor>> =
            byLast[dim]?.sortedByDescending { it.second.shape.firstOrNull() ?: 0L } ?: emptyList()

        val scoreEntries = pick(1L)
        val boxEntries = pick(4L)
        val kpsEntries = pick(10L)
        if (scoreEntries.isEmpty() || boxEntries.isEmpty()) {
            throw IllegalStateException("검출 모델 출력 형식이 예상과 다릅니다: ${outputs.map { it.key + it.value.shapeLabel() }}")
        }
        val strides = scoreEntries.indices.map { STRIDES[min(it, STRIDES.size - 1)] }
        val cells = scoreEntries.mapIndexed { i, e ->
            val declared = e.second.shape.firstOrNull() ?: -1L
            if (declared > 0) declared.toInt() else cellsFor(size, strides[i])
        }
        return Plan(
            scoreNames = scoreEntries.map { it.first },
            boxNames = boxEntries.map { it.first },
            kpsNames = kpsEntries.map { it.first },
            strides = strides,
            cells = cells,
        )
    }

    private fun cellsFor(size: Int, stride: Int): Int = (size / stride) * (size / stride) * NUM_ANCHORS

    private fun anchors(cells: Int, size: Int): FloatArray {
        val stride = when (cells) {
            cellsFor(size, 8) -> 8
            cellsFor(size, 16) -> 16
            else -> 32
        }
        anchorCache[cells]?.let { return it }
        val side = size / stride
        val out = FloatArray(cells * 2)
        var i = 0
        for (y in 0 until side) {
            for (x in 0 until side) {
                for (a in 0 until NUM_ANCHORS) {
                    out[i * 2] = (x * stride).toFloat()
                    out[i * 2 + 1] = (y * stride).toFloat()
                    i++
                }
            }
        }
        anchorCache[cells] = out
        return out
    }

    /** 원본 ARGB → 정사각 캔버스(0 패딩) → (x-127.5)/128 RGB NCHW. @return blob, 줄인 높이 */
    fun toBlob(argb: IntArray, width: Int, height: Int, size: Int = inputSize): Pair<FloatArray, Int> {
        val blob = FloatArray(3 * size * size)
        return blob to fillBlob(argb, width, height, blob, size)
    }

    /** [blob] 을 그 자리에서 채운다. @return 캔버스에 그린 높이(스케일 복원용) */
    fun fillBlob(argb: IntArray, width: Int, height: Int, blob: FloatArray, size: Int = inputSize): Int {
        val plane = size * size
        require(blob.size >= plane * 3) { "blob 크기 부족" }
        val scale = size.toFloat() / max(width, height).toFloat()
        val nw = max(1, (width * scale).roundToInt()).coerceAtMost(size)
        val nh = max(1, (height * scale).roundToInt()).coerceAtMost(size)
        val pad = (-127.5f) / 128f
        java.util.Arrays.fill(blob, pad)
        val sx = width.toFloat() / nw
        val sy = height.toFloat() / nh
        for (y in 0 until nh) {
            val fy = (y + 0.5f) * sy - 0.5f
            for (x in 0 until nw) {
                val fx = (x + 0.5f) * sx - 0.5f
                val p = sampleArgb(argb, width, height, fx, fy)
                val idx = y * size + x
                blob[idx] = (((p shr 16) and 0xFF) - 127.5f) / 128f
                blob[plane + idx] = (((p shr 8) and 0xFF) - 127.5f) / 128f
                blob[plane * 2 + idx] = ((p and 0xFF) - 127.5f) / 128f
            }
        }
        return nh
    }

    private fun sampleArgb(argb: IntArray, w: Int, h: Int, fx: Float, fy: Float): Int {
        val cx = fx.coerceIn(0f, (w - 1).toFloat())
        val cy = fy.coerceIn(0f, (h - 1).toFloat())
        val x0 = floor(cx).toInt()
        val y0 = floor(cy).toInt()
        val x1 = (x0 + 1).coerceAtMost(w - 1)
        val y1 = (y0 + 1).coerceAtMost(h - 1)
        val tx = cx - x0
        val ty = cy - y0
        val p00 = argb[y0 * w + x0]
        val p10 = argb[y0 * w + x1]
        val p01 = argb[y1 * w + x0]
        val p11 = argb[y1 * w + x1]
        var out = 0xFF shl 24
        for (shift in intArrayOf(16, 8, 0)) {
            val c00 = (p00 shr shift) and 0xFF
            val c10 = (p10 shr shift) and 0xFF
            val c01 = (p01 shr shift) and 0xFF
            val c11 = (p11 shr shift) and 0xFF
            val top = c00 + (c10 - c00) * tx
            val bottom = c01 + (c11 - c01) * tx
            val v = (top + (bottom - top) * ty).roundToInt().coerceIn(0, 255)
            out = out or (v shl shift)
        }
        return out
    }

    companion object {
        val STRIDES = intArrayOf(8, 16, 32)
        const val NUM_ANCHORS = 2
    }
}
