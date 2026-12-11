package kr.moon.faceswap.core

import kotlin.math.exp
import kotlin.math.sqrt

/**
 * 각도별 임베딩/latent 블렌딩.
 *
 * 캐릭터 시트에는 정면·좌측·우측 등 서로 다른 고개 각도의 얼굴이 들어 있다. 합성할 프레임의
 * 얼굴 각도에 맞춰 **가까운 각도의 사진에 큰 가중치**를 주고 섞은 뒤 L2 정규화해 inswapper 의
 * source(1×512)로 넘긴다. 각도가 비슷한 사진이 70% 이상을 차지하되, 먼 각도도 조금씩 섞여
 * 정면↔측면 전환에서 얼굴이 갑자기 바뀌지 않는다.
 *
 * 두 가지 모드를 제공한다.
 *  - [weights]/[blend] : 각도 거리 가우시안 가중 평균(기본). 프레임 간 부드럽다.
 *  - [dominant]        : 최인접 각도 70% + 전체 평균 30%. 각도 차이가 클 때 더 또렷하다.
 *
 * 블렌딩은 **선형**이므로 임베딩을 섞어 emap 을 곱한 것과 latent 를 섞은 것이 같다
 * (project 는 행렬 곱). 그래서 프레임마다 비싼 512×512 투영을 다시 하지 않고
 * 미리 계산해 둔 latent 를 섞는다.
 */
object SheetBlend {

    /** 가우시안 폭(비율 단위). 0.22 ≈ 약 12° — 가장 가까운 각도가 확실히 우세해진다. */
    const val SIGMA = 0.22f

    /** 프레임 간 EMA 계수 — 클수록 현재 프레임을 빨리 따라간다(튐은 커진다). */
    const val EMA_ALPHA = 0.45f

    /** 최인접 각도 가중치(나머지는 전체 평균). */
    const val NEAREST_SHARE = 0.7f

    private const val FLOOR = 1e-3f

    /** 각 슬롯의 가중치(합 1). 슬롯이 없으면 빈 배열. */
    fun weights(yaw: Float, slotYaws: FloatArray, sigma: Float = SIGMA): FloatArray {
        if (slotYaws.isEmpty()) return FloatArray(0)
        val s = if (sigma <= 1e-4f) SIGMA else sigma
        val out = FloatArray(slotYaws.size)
        var sum = 0.0
        for (i in slotYaws.indices) {
            val d = ((yaw - slotYaws[i]) / s).toDouble()
            val w = maxOf(exp(-0.5 * d * d).toFloat(), FLOOR)
            out[i] = w
            sum += w
        }
        if (sum <= 0.0) {
            val even = 1f / out.size
            for (i in out.indices) out[i] = even
            return out
        }
        for (i in out.indices) out[i] = (out[i] / sum).toFloat()
        return out
    }

    /**
     * 벡터들을 가중 평균하고 L2 정규화한다. 크기가 다른 벡터는 가장 짧은 길이만 쓴다.
     * @return 정규화된 새 배열(입력은 그대로 둔다)
     */
    fun blend(vectors: List<FloatArray>, weights: FloatArray): FloatArray {
        if (vectors.isEmpty()) return FloatArray(0)
        var len = Int.MAX_VALUE
        for (v in vectors) len = minOf(len, v.size)
        if (len <= 0 || len == Int.MAX_VALUE) return FloatArray(0)
        val out = FloatArray(len)
        for (i in vectors.indices) {
            val w = weights.getOrElse(i) { 0f }
            if (w == 0f) continue
            val v = vectors[i]
            for (j in 0 until len) out[j] += v[j] * w
        }
        return l2(out)
    }

    /** 한 프레임 각도에 맞춘 블렌드 — 가우시안 가중 평균. */
    fun blendForYaw(yaw: Float, slotYaws: FloatArray, vectors: List<FloatArray>): FloatArray =
        blend(vectors, weights(yaw, slotYaws))

    /** 최인접 각도 70% + 전체 평균 30% (시트에 각도 차이가 큰 사진이 섞였을 때의 대안). */
    fun dominant(
        yaw: Float,
        slotYaws: FloatArray,
        vectors: List<FloatArray>,
        nearestShare: Float = NEAREST_SHARE,
    ): FloatArray {
        if (vectors.isEmpty()) return FloatArray(0)
        var best = 0
        var bestD = Float.MAX_VALUE
        for (i in slotYaws.indices) {
            val d = kotlin.math.abs(slotYaws[i] - yaw)
            if (d < bestD) {
                bestD = d
                best = i
            }
        }
        if (vectors.size == 1) return l2(vectors[0].copyOf())
        val len = vectors.minOf { it.size }
        if (len <= 0) return FloatArray(0)
        val mean = FloatArray(len)
        for (v in vectors) for (j in 0 until len) mean[j] += v[j] / vectors.size
        val near = vectors[best]
        val out = FloatArray(len)
        val share = nearestShare.coerceIn(0f, 1f)
        for (j in 0 until len) out[j] = near[j] * share + mean[j] * (1f - share)
        return l2(out)
    }

    /**
     * 프레임 간 부드럽게 잇기(EMA) — 각도가 조금씩 바뀔 때 임베딩이 튀지 않게 한다.
     * @param prev 직전 블렌드(없으면 현재 값을 그대로 정규화)
     */
    fun ema(prev: FloatArray?, cur: FloatArray, alpha: Float = EMA_ALPHA): FloatArray {
        if (cur.isEmpty()) return FloatArray(0)
        if (prev == null || prev.size != cur.size || prev.isEmpty()) return l2(cur.copyOf())
        val a = alpha.coerceIn(0.05f, 1f)
        val out = FloatArray(cur.size)
        for (i in cur.indices) out[i] = prev[i] * (1f - a) + cur[i] * a
        return l2(out)
    }

    /** 제자리 L2 정규화(0 벡터는 건드리지 않는다). */
    fun l2(v: FloatArray): FloatArray {
        var norm = 0.0
        for (x in v) norm += x.toDouble() * x
        if (norm <= 1e-12) return v
        val n = sqrt(norm).toFloat()
        for (i in v.indices) v[i] = v[i] / n
        return v
    }

    fun cosine(a: FloatArray, b: FloatArray): Double {
        var dot = 0.0
        var na = 0.0
        var nb = 0.0
        val len = minOf(a.size, b.size)
        for (i in 0 until len) {
            dot += a[i].toDouble() * b[i]
            na += a[i].toDouble() * a[i]
            nb += b[i].toDouble() * b[i]
        }
        if (na <= 1e-12 || nb <= 1e-12) return 0.0
        return dot / (sqrt(na) * sqrt(nb))
    }
}
