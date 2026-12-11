package kr.moon.faceswap

import android.graphics.Bitmap
import kr.moon.faceswap.core.VideoMeta

/**
 * 테스트·검수용 도형 이미지(사진·영상 프레임 대신).
 * 핵심 픽셀 생성은 순수 Kotlin(IntArray)이라 Robolectric 없이도 돌고, UI 테스트는 Bitmap 으로 감싼다.
 */
object TestArt {

    val SKIN = 0xFFE8BA94.toInt()
    val SKIN_DARK = 0xFFC69876.toInt()
    val HAIR = 0xFF2E262C.toInt()

    fun facePhotoArgb(w: Int = 360, h: Int = 460): IntArray {
        val px = IntArray(w * h) { 0xFF465A82.toInt() }
        fillEllipse(px, w, h, w * 0.18f, h * 0.12f, w * 0.82f, h * 0.78f, HAIR)
        fillEllipse(px, w, h, w * 0.24f, h * 0.22f, w * 0.76f, h * 0.76f, SKIN)
        fillEllipse(px, w, h, w * 0.34f, h * 0.38f, w * 0.46f, h * 0.50f, 0xFFFFFFFF.toInt())
        fillEllipse(px, w, h, w * 0.54f, h * 0.38f, w * 0.66f, h * 0.50f, 0xFFFFFFFF.toInt())
        fillEllipse(px, w, h, w * 0.378f, h * 0.418f, w * 0.422f, h * 0.462f, 0xFF281E1E.toInt())
        fillEllipse(px, w, h, w * 0.578f, h * 0.418f, w * 0.622f, h * 0.462f, 0xFF281E1E.toInt())
        fillEllipse(px, w, h, w * 0.42f, h * 0.57f, w * 0.58f, h * 0.62f, SKIN_DARK)
        fillEllipse(px, w, h, w * 0.10f, h * 0.82f, w * 0.90f, h * 1.02f, 0xFF5A8CC8.toInt())
        return px
    }

    fun videoFrameArgb(w: Int = 480, h: Int = 640): IntArray {
        val px = IntArray(w * h)
        for (y in 0 until h) {
            val t = y.toFloat() / h
            val r = (150 + (60 - 150) * t).toInt()
            val g = (170 + (70 - 170) * t).toInt()
            val b = (190 + (90 - 190) * t).toInt()
            val c = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            for (x in 0 until w) px[y * w + x] = c
        }
        fillEllipse(px, w, h, w * 0.30f, h * 0.14f, w * 0.70f, h * 0.56f, HAIR)
        fillEllipse(px, w, h, w * 0.34f, h * 0.20f, w * 0.66f, h * 0.54f, 0xFFBE9678.toInt())
        fillEllipse(px, w, h, w * 0.40f, h * 0.30f, w * 0.46f, h * 0.36f, 0xFFFFFFFF.toInt())
        fillEllipse(px, w, h, w * 0.54f, h * 0.30f, w * 0.60f, h * 0.36f, 0xFFFFFFFF.toInt())
        fillEllipse(px, w, h, w * 0.418f, h * 0.318f, w * 0.442f, h * 0.342f, 0xFF322828.toInt())
        fillEllipse(px, w, h, w * 0.558f, h * 0.318f, w * 0.582f, h * 0.342f, 0xFF322828.toInt())
        fillEllipse(px, w, h, w * 0.20f, h * 0.62f, w * 0.80f, h * 1.0f, 0xFF46506E.toInt())
        return px
    }

    /** 픽셀 배열 위에 타원을 채운다(알파 무시, 불투명). */
    fun fillEllipse(px: IntArray, w: Int, h: Int, left: Float, top: Float, right: Float, bottom: Float, color: Int) {
        val rx = (right - left) / 2f
        val ry = (bottom - top) / 2f
        if (rx <= 0f || ry <= 0f) return
        val cx = left + rx
        val cy = top + ry
        for (y in maxOf(0, (cy - ry).toInt()) until minOf(h, (cy + ry).toInt() + 1)) {
            for (x in maxOf(0, (cx - rx).toInt()) until minOf(w, (cx + rx).toInt() + 1)) {
                val nx = (x + 0.5f - cx) / rx
                val ny = (y + 0.5f - cy) / ry
                if (nx * nx + ny * ny <= 1f) px[y * w + x] = color
            }
        }
    }

    fun bitmap(argb: IntArray, w: Int, h: Int): Bitmap =
        Bitmap.createBitmap(argb, w, h, Bitmap.Config.ARGB_8888)

    fun facePhoto(w: Int = 360, h: Int = 460): Bitmap = bitmap(facePhotoArgb(w, h), w, h)

    fun videoFrame(w: Int = 480, h: Int = 640): Bitmap = bitmap(videoFrameArgb(w, h), w, h)

    fun argbOf(bitmap: Bitmap): IntArray {
        val out = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(out, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        return out
    }

    fun meta(
        w: Int = 480,
        h: Int = 640,
        rotation: Int = 0,
        durationUs: Long = 12_400_000L,
        fps: Float = 30f,
        audio: Boolean = true,
        name: String = "제주_바닷가.mp4",
    ): VideoMeta = VideoMeta(
        width = w,
        height = h,
        rotationDeg = rotation,
        durationUs = durationUs,
        fps = fps,
        hasAudio = audio,
        fileName = name,
        audioSampleRate = 44_100,
        audioChannels = 2,
    )
}
