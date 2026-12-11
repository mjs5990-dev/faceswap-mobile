package kr.moon.faceswap.core

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * 2x3 아핀 변환 — dst = A · src.
 *
 *  dstX = a·x + b·y + c
 *  dstY = d·x + e·y + f
 */
data class Affine(
    val a: Float,
    val b: Float,
    val c: Float,
    val d: Float,
    val e: Float,
    val f: Float,
) {
    fun mapX(x: Float, y: Float): Float = a * x + b * y + c

    fun mapY(x: Float, y: Float): Float = d * x + e * y + f

    /** 역변환 — 없는(특이) 행렬이면 null. */
    fun invert(): Affine? {
        val det = a * e - b * d
        if (abs(det) < 1e-9f) return null
        val ia = e / det
        val ib = -b / det
        val id = -d / det
        val ie = a / det
        return Affine(ia, ib, -(ia * c + ib * f), id, ie, -(id * c + ie * f))
    }

    /** 점 (x,y) 를 변환해 [outX, outY] 에 담는다. */
    fun map(x: Float, y: Float, out: FloatArray) {
        out[0] = mapX(x, y)
        out[1] = mapY(x, y)
    }

    /** 회전각(도) — 화면 표시용. */
    fun rotationDegrees(): Float = Math.toDegrees(atan2(d.toDouble(), a.toDouble())).toFloat()

    fun scale(): Float = sqrt(a * a + d * d)

    companion object {
        val IDENTITY = Affine(1f, 0f, 0f, 0f, 1f, 0f)
    }
}

/**
 * 얼굴 정렬(5점 랜드마크 → ArcFace 템플릿).
 *
 * insightface `face_align.estimate_norm` / `norm_crop` 과 같은 결과를 내도록
 * 유사변환(회전+균일스케일+이동) 최소자승 해를 닫힌 식으로 구한다.
 * (numpy 의 Umeyama 구현과 수치가 일치하는 것은 단위 테스트로 고정)
 */
object FaceAlign {

    /** ArcFace 112×112 기준 5점 템플릿 (왼눈, 오른눈, 코, 왼입꼬리, 오른입꼬리). */
    val ARCFACE_DST_112: FloatArray = floatArrayOf(
        38.2946f, 51.6963f,
        73.5318f, 51.5014f,
        56.0252f, 71.7366f,
        41.5493f, 92.3655f,
        70.7299f, 92.2041f,
    )

    /**
     * 정렬 목표 템플릿. 112 배수면 그대로 확대, 아니면(128 등) 128 기준으로
     * 비율을 맞추고 x 를 8·ratio 만큼 민다.
     */
    fun template(size: Int): FloatArray {
        require(size > 0) { "size" }
        val ratio = if (size % 112 == 0) size.toFloat() / 112f else size.toFloat() / 128f
        val diffX = if (size % 112 == 0) 0f else 8f * ratio
        val out = FloatArray(ARCFACE_DST_112.size)
        for (i in out.indices step 2) {
            out[i] = ARCFACE_DST_112[i] * ratio + diffX
            out[i + 1] = ARCFACE_DST_112[i + 1] * ratio
        }
        return out
    }

    /** 템플릿 5점(찍힌 모양)의 좌우 순서가 뒤집혔는지 — kps[0] 이 kps[2] 보다 왼쪽인지. */
    fun isMirrored(kps: FloatArray): Boolean = kps[0] > kps[2]

    /**
     * src → dst 유사변환(최소자승). 두 배열 모두 [x0,y0,x1,y1,...] 5점.
     *
     *  a = Σ(p·q) / Σ|p|²   (p: src 중심화, q: dst 중심화, · 는 내적)
     *  b = Σ(p×q) / Σ|p|²
     *  A = [[a, -b], [b, a]]
     */
    fun similarity(src: FloatArray, dst: FloatArray): Affine {
        require(src.size == dst.size && src.size >= 6 && src.size % 2 == 0) { "점 배열 크기" }
        val n = src.size / 2
        var sx = 0.0
        var sy = 0.0
        var dx = 0.0
        var dy = 0.0
        for (i in 0 until n) {
            sx += src[i * 2]
            sy += src[i * 2 + 1]
            dx += dst[i * 2]
            dy += dst[i * 2 + 1]
        }
        val smx = sx / n
        val smy = sy / n
        val dmx = dx / n
        val dmy = dy / n
        var den = 0.0
        var sa = 0.0
        var sb = 0.0
        for (i in 0 until n) {
            val px = src[i * 2] - smx
            val py = src[i * 2 + 1] - smy
            val qx = dst[i * 2] - dmx
            val qy = dst[i * 2 + 1] - dmy
            den += px * px + py * py
            sa += px * qx + py * qy
            sb += px * qy - py * qx
        }
        if (den < 1e-12) return Affine.IDENTITY
        val a = (sa / den).toFloat()
        val b = (sb / den).toFloat()
        val tx = (dmx - (a * smx - b * smy)).toFloat()
        val ty = (dmy - (b * smx + a * smy)).toFloat()
        return Affine(a, -b, tx, b, a, ty)
    }

    /** 영상 좌표 5점 → 정렬 크롭 좌표(크롭→영상) 행렬의 역. 즉 영상→크롭. */
    fun frameToCrop(kps: FloatArray, size: Int): Affine =
        similarity(kps, template(size))

    /** 크롭 → 영상 (합성 결과를 되돌릴 때 쓴다). */
    fun cropToFrame(kps: FloatArray, size: Int): Affine =
        frameToCrop(kps, size).invert() ?: Affine.IDENTITY

    /** 눈 좌표로 계산한 기울기(도). 0 이면 눈이 수평. */
    fun rollDegrees(kps: FloatArray): Float {
        val dx = kps[2] - kps[0]
        val dy = kps[3] - kps[1]
        return Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
    }

    /** 5점 중심(얼굴 중심). */
    fun centerX(kps: FloatArray): Float = (kps[0] + kps[2] + kps[4] + kps[6] + kps[8]) / 5f

    fun centerY(kps: FloatArray): Float = (kps[1] + kps[3] + kps[5] + kps[7] + kps[9]) / 5f
}
