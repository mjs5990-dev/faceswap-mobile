package kr.moon.faceswap.media

import android.content.Context
import android.graphics.Rect
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import kr.moon.faceswap.ai.FrameSwapper
import kr.moon.faceswap.core.MuxPlan
import kr.moon.faceswap.core.OutputSpecs
import kr.moon.faceswap.core.Quality
import kr.moon.faceswap.core.SwapOptions
import kr.moon.faceswap.core.Timeline
import kr.moon.faceswap.core.VideoMeta
import java.io.File
import java.nio.ByteBuffer

class FaceSwapCancelled : RuntimeException("합성이 취소되었습니다")

class FaceSwapResult(
    val file: File,
    val frames: Int,
    val width: Int,
    val height: Int,
    val audioCopied: Boolean,
    val detectedFrames: Int,
    val paintedFrames: Int,
    /** 디코더에서 읽은 원본 프레임 수(샘플링 전). */
    val decodedFrames: Int = 0,
    /** 출력 프레임레이트(15/24/30 등). */
    val outputFps: Int = 0,
)

/**
 * 폰 안에서만 도는 합성 파이프라인.
 *
 * 원본 영상 → MediaCodec 디코더(YUV420) → ARGB 프레임 → ML Kit 얼굴 추적 →
 * 사진 얼굴 조각을 위치·크기·기울기에 맞춰 알파 합성(색감 보정) → YUV420 → H.264 인코더
 * → MediaMuxer(원본 오디오 트랙 그대로 복사) → MP4.
 *
 * 네트워크를 전혀 쓰지 않으며, 원본 해상도가 커도 출력 크기로 바로 샘플링해 메모리를 아낀다.
 */
class FaceSwapEncoder(
    private val swapper: FrameSwapper,
    private val options: SwapOptions,
    private val quality: Quality,
    /** 출력 fps 상한 — 속도 프리셋(빠름 15fps / 균형 24fps / 고화질 30fps). */
    private val outputFpsCap: Int = OutputSpecs.MAX_FPS,
) {

    private var yuvReuse: YuvFrame? = null

    fun encode(
        context: Context,
        uri: Uri,
        outFile: File,
        meta: VideoMeta,
        onProgress: (Int, String) -> Unit = { _, _ -> },
        isCancelled: () -> Boolean = { false },
    ): FaceSwapResult {
        val fps = OutputSpecs.fps(meta, outputFpsCap)
        val (outW, outH) = OutputSpecs.size(meta, quality)
        val total = Timeline.totalFrames(meta.durationUs, fps).coerceAtLeast(1)

        val extractor = MediaExtractor()
        val audioSource = MediaExtractor()
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var videoTrackIndex = -1
        var audioTrackIndex = -1

        val working = IntArray(outW * outH)
        val pending = IntArray(outW * outH)
        var pendingCount = 0
        var lastFrameValid = false
        var decoded = 0
        var swapped = 0
        var emitted = 0
        val startedAt = System.currentTimeMillis()
        var detected = 0
        var paintedFrames = 0
        var audioCopied = false
        var emptyFrames = 0
        var lastGcFrame = 0

        if (outFile.exists()) outFile.delete()
        outFile.parentFile?.mkdirs()

        try {
            extractor.setDataSource(context, uri, null)
            val videoTrack = findTrack(extractor, "video/") ?: throw IllegalStateException("영상 트랙을 찾지 못했습니다")
            extractor.selectTrack(videoTrack)
            val videoFormat = extractor.getTrackFormat(videoTrack)

            val audioTrack = if (MuxPlan.shouldCopyAudio(meta)) findTrack(extractor, "audio/") else -1
            val audioFormat = if (audioTrack >= 0) {
                audioSource.setDataSource(context, uri, null)
                audioSource.selectTrack(audioTrack)
                audioSource.getTrackFormat(audioTrack)
            } else {
                null
            }

            val dec = MediaCodec.createDecoderByType(videoFormat.getString(MediaFormat.KEY_MIME)!!)
            videoFormat.setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
            )
            dec.configure(videoFormat, null, null, 0)
            dec.start()
            decoder = dec

            val encFormat = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, outW, outH).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
                )
                setInteger(MediaFormat.KEY_BIT_RATE, OutputSpecs.bitrate(outW, outH, fps))
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
            }
            val enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            enc.configure(encFormat, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            enc.start()
            encoder = enc

            val mux = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            if (MuxPlan.needsOrientationHint(meta.rotationDeg)) {
                mux.setOrientationHint(MuxPlan.orientationHint(meta.rotationDeg))
            }
            muxer = mux

            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var decoderEos = false
            var encoderEos = false
            var eosQueued = false

            onProgress(0, "프레임 분석 준비 중")

            while (!encoderEos) {
                if (isCancelled()) throw FaceSwapCancelled()

                var progressed = false

                // 1) 대기 중인 프레임을 인코더에 넣는다.
                while (pendingCount > 0 && !encoderEos) {
                    val queued = queueFrame(
                        enc, pending, outW, outH, Timeline.ptsUs(emitted, fps),
                        emitted == 0,
                    )
                    if (!queued) break
                    emitted++
                    pendingCount--
                    progressed = true
                    val pct = Timeline.percent(emitted, total)
                    val left = Timeline.remainingSeconds(emitted, total, System.currentTimeMillis() - startedAt)
                    val eta = if (pct in 1..99) " · 남은 시간 약 ${Timeline.durationLabel(left)}" else ""
                    onProgress(pct, "AI 합성 중 $pct%$eta")
                }

                // 2) 디코더에서 다음 프레임을 얻는다.
                if (pendingCount == 0 && !decoderEos) {
                    if (!inputDone) {
                        val inIndex = dec.dequeueInputBuffer(2_000)
                        if (inIndex >= 0) {
                            val buffer = dec.getInputBuffer(inIndex)!!
                            val size = extractor.readSampleData(buffer, 0)
                            if (size < 0) {
                                dec.queueInputBuffer(inIndex, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                                inputDone = true
                            } else {
                                dec.queueInputBuffer(inIndex, 0, size, extractor.sampleTime, 0)
                                extractor.advance()
                            }
                            progressed = true
                        }
                    }
                    while (true) {
                        val outIndex = dec.dequeueOutputBuffer(info, 0)
                        if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) break
                        if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) continue
                        if (outIndex < 0) continue
                        val image = try {
                            dec.getOutputImage(outIndex)
                        } catch (t: Throwable) {
                            null
                        }
                        if (image == null) {
                            emptyFrames++
                        } else {
                            val planes = planesOf(image, outW, outH)
                            YuvArgb.toArgb(planes, outW, outH, working)
                            decoded++
                            // 이 원본 프레임이 출력 타임라인의 어느 프레임을 채우는가.
                            // 15fps 샘플링이면 30fps 원본의 절반은 0 → AI 추론을 아예 건너뛴다.
                            val ready = Timeline.readyCount(info.presentationTimeUs, fps, total, emitted)
                            if (ready > 0) {
                                // AI 합성 (검출 → 정렬 → inswapper → 페더링 합성)
                                val stats = swapper.swap(working, outW, outH)
                                detected += stats.faces
                                if (stats.painted > 0) paintedFrames++
                                swapped++
                                working.copyInto(pending)
                                lastFrameValid = true
                                pendingCount = ready
                            }
                            // 메모리 압박이 심한 폰에서 몇 시간씩 도는 경우를 대비한 가벼운 정리(90프레임마다 한 번만 본다).
                            if (decoded - lastGcFrame >= 90 && heapUsedRatio() > 0.9) {
                                lastGcFrame = decoded
                                System.gc()
                            }
                        }
                        dec.releaseOutputBuffer(outIndex, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            decoderEos = true
                            break
                        }
                        progressed = true
                    }
                }

                // 3) 디코더가 끝났으면 남은 프레임을 마지막 화면으로 채운다.
                if (decoderEos && pendingCount == 0 && emitted < total) {
                    if (!lastFrameValid) {
                        throw IllegalStateException(
                            if (emptyFrames > 0) {
                                "폰 코덱이 영상 프레임을 이미지(YUV)로 넘겨주지 않았습니다 " +
                                    "(${emptyFrames}프레임) — 이 영상은 지원되지 않습니다. MP4(H.264)로 변환해 주세요."
                            } else {
                                "영상 프레임을 읽지 못했습니다"
                            },
                        )
                    }
                    pendingCount = total - emitted
                    progressed = true
                }

                // 4) 인코더 출력 드레인
                while (true) {
                    val outIndex = enc.dequeueOutputBuffer(info, 0)
                    if (outIndex == MediaCodec.INFO_TRY_AGAIN_LATER) break
                    if (outIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        if (!muxerStarted) {
                            videoTrackIndex = mux.addTrack(enc.outputFormat)
                            if (audioFormat != null) {
                                audioTrackIndex = mux.addTrack(audioFormat)
                            }
                            mux.start()
                            muxerStarted = true
                        }
                        continue
                    }
                    if (outIndex < 0) continue
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0) {
                        info.size = 0
                    }
                    val outBuffer = enc.getOutputBuffer(outIndex)
                    if (outBuffer != null && info.size > 0 && muxerStarted) {
                        outBuffer.position(info.offset)
                        outBuffer.limit(info.offset + info.size)
                        mux.writeSampleData(videoTrackIndex, outBuffer, info)
                    }
                    enc.releaseOutputBuffer(outIndex, false)
                    progressed = true
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                        encoderEos = true
                        break
                    }
                }

                // 5) 다 넣었으면 인코더에 EOS
                if (!eosQueued && emitted >= total && pendingCount == 0) {
                    val inIndex = enc.dequeueInputBuffer(2_000)
                    if (inIndex >= 0) {
                        enc.queueInputBuffer(
                            inIndex, 0, 0,
                            Timeline.ptsUs(total, fps),
                            MediaCodec.BUFFER_FLAG_END_OF_STREAM,
                        )
                        eosQueued = true
                        progressed = true
                    }
                }

                if (!progressed) Thread.sleep(2)
            }

            onProgress(96, "오디오 트랙 복사 중")

            // 원본 오디오를 그대로 옮긴다(재인코딩 없음).
            if (audioTrack >= 0 && audioTrackIndex >= 0 && muxerStarted) {
                audioCopied = copyAudio(audioSource, audioTrack, audioTrackIndex, mux, meta.durationUs, isCancelled)
            }

            onProgress(100, "저장 완료")
            if (outFile.length() <= 0L) throw IllegalStateException("빈 파일이 만들어졌습니다")
            return FaceSwapResult(
                file = outFile,
                frames = emitted,
                width = outW,
                height = outH,
                audioCopied = audioCopied,
                detectedFrames = detected,
                paintedFrames = paintedFrames,
                decodedFrames = decoded,
                outputFps = fps,
            )
        } catch (t: Throwable) {
            if (outFile.exists()) outFile.delete()
            throw t
        } finally {
            try {
                decoder?.stop()
            } catch (ignored: Throwable) {
            }
            try {
                decoder?.release()
            } catch (ignored: Throwable) {
            }
            try {
                encoder?.stop()
            } catch (ignored: Throwable) {
            }
            try {
                encoder?.release()
            } catch (ignored: Throwable) {
            }
            if (muxerStarted) {
                try {
                    muxer?.stop()
                } catch (ignored: Throwable) {
                }
            }
            try {
                muxer?.release()
            } catch (ignored: Throwable) {
            }
            try {
                extractor.release()
            } catch (ignored: Throwable) {
            }
            try {
                audioSource.release()
            } catch (ignored: Throwable) {
            }
        }
    }

    // ---------- 내부 ----------

    private fun queueFrame(
        enc: MediaCodec,
        argb: IntArray,
        width: Int,
        height: Int,
        ptsUs: Long,
        keyFrame: Boolean,
    ): Boolean {
        val inIndex = enc.dequeueInputBuffer(2_000)
        if (inIndex < 0) return false
        val yuv = YuvArgb.fromArgb(argb, width, height, yuvReuse)
        yuvReuse = yuv
        var filled = false
        // Image 로 주는 코덱이 대부분이지만, 드물게 버퍼가 모자라거나 형식이 달라 던지는 기기가 있다.
        // 그때는 예전 방식(byte 배열)으로 넘어가 앱이 죽지 않게 한다.
        try {
            val image = enc.getInputImage(inIndex)
            if (image != null) {
                val planes = image.planes
                if (planes.size >= 3) {
                    val cw = (width + 1) / 2
                    val ch = (height + 1) / 2
                    YuvArgb.writePlane(planes[0].buffer, width, height, planes[0].rowStride, planes[0].pixelStride, yuv.y, width)
                    YuvArgb.writePlane(planes[1].buffer, cw, ch, planes[1].rowStride, planes[1].pixelStride, yuv.u, cw)
                    YuvArgb.writePlane(planes[2].buffer, cw, ch, planes[2].rowStride, planes[2].pixelStride, yuv.v, cw)
                    filled = true
                }
            }
        } catch (t: Throwable) {
            filled = false
        }
        if (!filled) {
            val buffer: ByteBuffer = enc.getInputBuffer(inIndex) ?: throw IllegalStateException("인코더 입력 버퍼 없음")
            buffer.clear()
            buffer.position(0)
            buffer.put(yuv.y)
            buffer.put(yuv.u)
            buffer.put(yuv.v)
            buffer.position(0)
        }
        enc.queueInputBuffer(
            inIndex, 0, width * height * 3 / 2, ptsUs,
            if (keyFrame) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0,
        )
        return true
    }

    private fun copyAudio(
        source: MediaExtractor,
        sourceTrack: Int,
        outTrack: Int,
        mux: MediaMuxer,
        maxDurationUs: Long,
        isCancelled: () -> Boolean,
    ): Boolean {
        if (sourceTrack < 0) return false
        val format = source.getTrackFormat(sourceTrack)
        val maxSize = format.getIntOr(MediaFormat.KEY_MAX_INPUT_SIZE, 256 * 1024).coerceAtLeast(64 * 1024)
        val buffer = ByteBuffer.allocate(maxSize)
        val info = MediaCodec.BufferInfo()
        source.seekTo(0, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
        var wrote = false
        while (true) {
            if (isCancelled()) throw FaceSwapCancelled()
            buffer.clear()
            val size = source.readSampleData(buffer, 0)
            if (size < 0) break
            val pts = source.sampleTime
            if (!MuxPlan.keepSample(pts, maxDurationUs)) break
            info.offset = 0
            info.size = size
            info.presentationTimeUs = pts
            info.flags = source.sampleFlags
            mux.writeSampleData(outTrack, buffer, info)
            wrote = true
            source.advance()
        }
        return wrote
    }

    /** 현재 JVM 힙 사용률(0~1). */
    private fun heapUsedRatio(): Double {
        val rt = Runtime.getRuntime()
        val max = rt.maxMemory()
        if (max <= 0L) return 0.0
        return (rt.totalMemory() - rt.freeMemory()).toDouble() / max
    }

    private fun findTrack(extractor: MediaExtractor, prefix: String): Int {
        for (i in 0 until extractor.trackCount) {
            val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (mime.startsWith(prefix)) return i
        }
        return -1
    }

    private fun planesOf(image: Image, outW: Int, outH: Int): YuvPlanes {
        val p = image.planes
        if (p.size < 3) {
            throw IllegalStateException(
                "이 폰의 디코더가 YUV420 형식이 아닌 프레임(${p.size}평면 ${image.width}×${image.height} → ${outW}×${outH})을 줍니다",
            )
        }
        val crop: Rect = image.cropRect
        val width = crop.width().takeIf { it > 0 } ?: image.width
        val height = crop.height().takeIf { it > 0 } ?: image.height
        return YuvPlanes(
            y = p[0].buffer,
            yRowStride = p[0].rowStride,
            yPixelStride = p[0].pixelStride,
            u = p[1].buffer,
            uRowStride = p[1].rowStride,
            uPixelStride = p[1].pixelStride,
            v = p[2].buffer,
            vRowStride = p[2].rowStride,
            vPixelStride = p[2].pixelStride,
            width = width,
            height = height,
            cropLeft = crop.left,
            cropTop = crop.top,
        )
    }
}
