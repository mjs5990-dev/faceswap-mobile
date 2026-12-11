package kr.moon.faceswap.media

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.net.Uri
import kr.moon.faceswap.core.Resample
import kr.moon.faceswap.core.VideoMeta

class PosterFrame(val argb: IntArray, val width: Int, val height: Int)

/** 영상 파일에서 화면에 보여 줄 정보와 대표 프레임을 읽는다. */
object VideoProbe {

    fun read(context: Context, uri: Uri): VideoMeta? {
        var width = 0
        var height = 0
        var rotation = 0
        var durationUs = 0L
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(context, uri)
            durationUs = (mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) * 1000L
            rotation = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            width = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            height = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
        } catch (t: Throwable) {
            return null
        } finally {
            try {
                mmr.release()
            } catch (ignored: Throwable) {
            }
        }

        val extractor = MediaExtractor()
        var fps = 30f
        var hasAudio = false
        var sampleRate = 0
        var channels = 0
        try {
            extractor.setDataSource(context, uri, null)
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/")) {
                    if (width <= 0) width = fmt.getIntOr(MediaFormat.KEY_WIDTH, 0)
                    if (height <= 0) height = fmt.getIntOr(MediaFormat.KEY_HEIGHT, 0)
                    fps = fmt.getFloatOr(MediaFormat.KEY_FRAME_RATE, 30f).coerceIn(1f, 120f)
                    if (durationUs <= 0L) {
                        durationUs = fmt.getLongOr(MediaFormat.KEY_DURATION, 0L)
                    }
                } else if (mime.startsWith("audio/")) {
                    hasAudio = true
                    sampleRate = fmt.getIntOr(MediaFormat.KEY_SAMPLE_RATE, 0)
                    channels = fmt.getIntOr(MediaFormat.KEY_CHANNEL_COUNT, 0)
                }
            }
        } catch (t: Throwable) {
            return null
        } finally {
            try {
                extractor.release()
            } catch (ignored: Throwable) {
            }
        }
        if (width <= 0 || height <= 0) return null
        return VideoMeta(
            width = width,
            height = height,
            rotationDeg = ((rotation % 360) + 360) % 360,
            durationUs = durationUs,
            fps = fps,
            hasAudio = hasAudio,
            audioSampleRate = sampleRate,
            audioChannels = channels,
        )
    }

    /** 영상 중간(또는 지정 시각)의 대표 프레임 — 미리보기용. 화면 방향(회전 반영)으로 돌려 준다. */
    fun posterFrame(context: Context, uri: Uri, atUs: Long? = null, maxSide: Int = 720): PosterFrame? {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(context, uri)
            val durationMs = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            val at = atUs ?: (durationMs * 500L)
            val bmp = mmr.getFrameAtTime(at.coerceAtLeast(0L), MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                ?: mmr.getFrameAtTime(0L)
                ?: return null
            val (tw, th) = Resample.fitWithin(bmp.width, bmp.height, maxSide)
            val scaled = if (tw == bmp.width && th == bmp.height) bmp else Bitmap.createScaledBitmap(bmp, tw, th, true)
            val argb = IntArray(tw * th)
            scaled.getPixels(argb, 0, tw, 0, 0, tw, th)
            if (scaled !== bmp) scaled.recycle()
            bmp.recycle()
            PosterFrame(argb, tw, th)
        } catch (t: Throwable) {
            null
        } finally {
            try {
                mmr.release()
            } catch (ignored: Throwable) {
            }
        }
    }
}

internal fun MediaFormat.getIntOr(key: String, fallback: Int): Int {
    if (!containsKey(key)) return fallback
    return try {
        getInteger(key)
    } catch (t: Throwable) {
        try {
            getFloat(key).toInt()
        } catch (t2: Throwable) {
            fallback
        }
    }
}

internal fun MediaFormat.getLongOr(key: String, fallback: Long): Long {
    if (!containsKey(key)) return fallback
    return try {
        getLong(key)
    } catch (t: Throwable) {
        try {
            getInteger(key).toLong()
        } catch (t2: Throwable) {
            fallback
        }
    }
}

internal fun MediaFormat.getFloatOr(key: String, fallback: Float): Float {
    if (!containsKey(key)) return fallback
    return try {
        getFloat(key)
    } catch (t: Throwable) {
        try {
            getInteger(key).toFloat()
        } catch (t2: Throwable) {
            fallback
        }
    }
}
