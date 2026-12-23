package com.ayan.objectremover.inpaint

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import kotlin.coroutines.coroutineContext
import kotlin.math.roundToInt

data class VideoInfo(
    val uri: Uri,
    val width: Int,
    val height: Int,
    val durationMs: Long,
    val frameRate: Int,
    val totalFrames: Int
)

/**
 * Frame-by-frame on-device video object remover.
 * Decodes frames, runs the selected [InpaintingEngine] with a fixed mask (ideal for
 * arrows, text, watermarks, and logos in short clips), re-encodes H.264 MP4 with exact
 * presentation timestamps, and copies the original audio track via [MediaMuxer].
 */
class VideoObjectRemover(private val context: Context) {

    suspend fun inspectVideo(uri: Uri): VideoInfo? = withContext(Dispatchers.IO) {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            val rawW = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
                ?.toIntOrNull() ?: 0
            val rawH = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
                ?.toIntOrNull() ?: 0
            val rotation = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                ?.toIntOrNull() ?: 0

            val (w, h) = if (rotation == 90 || rotation == 270) rawH to rawW else rawW to rawH
            if (w <= 0 || h <= 0 || durationMs <= 0L) return@withContext null

            val frameCountMeta = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_FRAME_COUNT)
                    ?.toIntOrNull()
            } else null

            val fps = if (frameCountMeta != null && durationMs > 0) {
                ((frameCountMeta * 1000f) / durationMs).roundToInt().coerceIn(15, 60)
            } else {
                30
            }
            val totalFrames = frameCountMeta ?: ((durationMs / 1000f) * fps).roundToInt().coerceAtLeast(1)

            VideoInfo(
                uri = uri,
                width = w,
                height = h,
                durationMs = durationMs,
                frameRate = fps,
                totalFrames = totalFrames
            )
        } catch (_: Exception) {
            null
        } finally {
            retriever.release()
        }
    }

    suspend fun extractPreviewFrame(uri: Uri, timeMs: Long): Bitmap? = withContext(Dispatchers.IO) {
        val retriever = MediaMetadataRetriever()
        try {
            retriever.setDataSource(context, uri)
            val frame = retriever.getFrameAtTime(
                timeMs * 1000L,
                MediaMetadataRetriever.OPTION_CLOSEST_SYNC
            ) ?: retriever.getFrameAtTime(timeMs * 1000L)
            frame?.copy(Bitmap.Config.ARGB_8888, false)
        } catch (_: Exception) {
            null
        } finally {
            retriever.release()
        }
    }

    suspend fun processVideo(
        videoInfo: VideoInfo,
        maskBitmap: Bitmap,
        engine: InpaintingEngine,
        outputFile: File,
        onProgress: (currentFrame: Int, totalFrames: Int) -> Unit
    ): Result<File> = withContext(Dispatchers.Default) {
        runCatching {
            val encodeW = ((maskBitmap.width.coerceAtMost(1280)) / 2) * 2
            val encodeH = ((maskBitmap.height.coerceAtMost(1280)) / 2) * 2
            val scaledMask = if (maskBitmap.width != encodeW || maskBitmap.height != encodeH) {
                Bitmap.createScaledBitmap(maskBitmap, encodeW, encodeH, false)
            } else {
                maskBitmap
            }

            val retriever = MediaMetadataRetriever()
            retriever.setDataSource(context, videoInfo.uri)

            val tempVideoFile = File(outputFile.parentFile, "tmp_video_${System.currentTimeMillis()}.mp4")
            val fps = videoInfo.frameRate.coerceIn(15, 30)
            val totalOutFrames = ((videoInfo.durationMs / 1000f) * fps).roundToInt().coerceAtLeast(1)
            val frameDurationUs = 1_000_000L / fps

            val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, encodeW, encodeH).apply {
                setInteger(
                    MediaFormat.KEY_COLOR_FORMAT,
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
                )
                setInteger(MediaFormat.KEY_BIT_RATE, (encodeW * encodeH * 4).coerceIn(2_000_000, 10_000_000))
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }

            val encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            encoder.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            encoder.start()

            val muxer = MediaMuxer(tempVideoFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            var videoTrackIndex = -1
            var muxerStarted = false
            val bufferInfo = MediaCodec.BufferInfo()
            val argbPixels = IntArray(encodeW * encodeH)

            try {
                for (frameIdx in 0 until totalOutFrames) {
                    coroutineContext.ensureActive()
                    onProgress(frameIdx + 1, totalOutFrames)

                    val ptsUs = frameIdx * frameDurationUs
                    val rawFrame = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P &&
                        totalOutFrames == videoInfo.totalFrames
                    ) {
                        retriever.getFrameAtIndex(frameIdx)
                    } else {
                        retriever.getFrameAtTime(ptsUs, MediaMetadataRetriever.OPTION_CLOSEST)
                    } ?: continue

                    val frameScaled = if (rawFrame.width != encodeW || rawFrame.height != encodeH) {
                        Bitmap.createScaledBitmap(rawFrame, encodeW, encodeH, true)
                    } else {
                        rawFrame
                    }

                    val argbFrame = if (frameScaled.config != Bitmap.Config.ARGB_8888) {
                        frameScaled.copy(Bitmap.Config.ARGB_8888, false)
                    } else {
                        frameScaled
                    }

                    val inpainted = engine.inpaint(argbFrame, scaledMask)

                    if (argbFrame !== frameScaled) argbFrame.recycle()
                    if (frameScaled !== rawFrame) frameScaled.recycle()
                    rawFrame.recycle()

                    val inputIdx = encoder.dequeueInputBuffer(50_000L)
                    if (inputIdx >= 0) {
                        val image = encoder.getInputImage(inputIdx)
                        if (image != null) {
                            fillYuv420ImageFromBitmap(inpainted, image, argbPixels)
                            val cap = encoder.getInputBuffer(inputIdx)?.capacity() ?: (encodeW * encodeH * 3 / 2)
                            encoder.queueInputBuffer(inputIdx, 0, cap, ptsUs, 0)
                        } else {
                            encoder.queueInputBuffer(inputIdx, 0, 0, ptsUs, 0)
                        }
                    }
                    inpainted.recycle()

                    val drained = drainEncoder(encoder, muxer, bufferInfo, videoTrackIndex, muxerStarted, endOfStream = false)
                    videoTrackIndex = drained.first
                    muxerStarted = drained.second
                }

                // Signal end of stream
                val eosIdx = encoder.dequeueInputBuffer(50_000L)
                if (eosIdx >= 0) {
                    encoder.queueInputBuffer(
                        eosIdx,
                        0,
                        0,
                        totalOutFrames * frameDurationUs,
                        MediaCodec.BUFFER_FLAG_END_OF_STREAM
                    )
                }
                drainEncoder(encoder, muxer, bufferInfo, videoTrackIndex, muxerStarted, endOfStream = true)
            } finally {
                retriever.release()
                if (scaledMask !== maskBitmap) scaledMask.recycle()
                runCatching { encoder.stop() }
                runCatching { encoder.release() }
                if (muxerStarted) runCatching { muxer.stop() }
                runCatching { muxer.release() }
            }

            // Mux processed video with original audio track
            muxVideoWithOriginalAudio(tempVideoFile, videoInfo.uri, outputFile)
            tempVideoFile.delete()
            outputFile
        }
    }

    private fun drainEncoder(
        encoder: MediaCodec,
        muxer: MediaMuxer,
        bufferInfo: MediaCodec.BufferInfo,
        initialTrackIndex: Int,
        initialMuxerStarted: Boolean,
        endOfStream: Boolean
    ): Pair<Int, Boolean> {
        var trackIndex = initialTrackIndex
        var muxerStarted = initialMuxerStarted

        while (true) {
            val outIdx = encoder.dequeueOutputBuffer(bufferInfo, if (endOfStream) 10_000L else 0L)
            when {
                outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> {
                    if (!endOfStream) break
                }
                outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    if (!muxerStarted) {
                        trackIndex = muxer.addTrack(encoder.outputFormat)
                        muxer.start()
                        muxerStarted = true
                    }
                }
                outIdx >= 0 -> {
                    val encodedData = encoder.getOutputBuffer(outIdx)
                    if (encodedData != null && (bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                        if (bufferInfo.size > 0 && muxerStarted) {
                            encodedData.position(bufferInfo.offset)
                            encodedData.limit(bufferInfo.offset + bufferInfo.size)
                            muxer.writeSampleData(trackIndex, encodedData, bufferInfo)
                        }
                    }
                    encoder.releaseOutputBuffer(outIdx, false)
                    if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
                        break
                    }
                }
            }
        }
        return trackIndex to muxerStarted
    }

    private fun muxVideoWithOriginalAudio(
        encodedVideoFile: File,
        originalUri: Uri,
        finalOutputFile: File
    ) {
        val videoExtractor = MediaExtractor().apply { setDataSource(encodedVideoFile.absolutePath) }
        val audioExtractor = MediaExtractor().apply { setDataSource(context, originalUri, null) }
        val muxer = MediaMuxer(finalOutputFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)

        try {
            var srcVideoTrack = -1
            for (i in 0 until videoExtractor.trackCount) {
                val fmt = videoExtractor.getTrackFormat(i)
                if (fmt.getString(MediaFormat.KEY_MIME)?.startsWith("video/") == true) {
                    srcVideoTrack = i
                    break
                }
            }

            var srcAudioTrack = -1
            for (i in 0 until audioExtractor.trackCount) {
                val fmt = audioExtractor.getTrackFormat(i)
                if (fmt.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                    srcAudioTrack = i
                    break
                }
            }

            val dstVideoTrack = if (srcVideoTrack >= 0) {
                videoExtractor.selectTrack(srcVideoTrack)
                muxer.addTrack(videoExtractor.getTrackFormat(srcVideoTrack))
            } else -1

            val dstAudioTrack = if (srcAudioTrack >= 0) {
                audioExtractor.selectTrack(srcAudioTrack)
                muxer.addTrack(audioExtractor.getTrackFormat(srcAudioTrack))
            } else -1

            muxer.start()
            val buf = ByteBuffer.allocate(512 * 1024)
            val info = MediaCodec.BufferInfo()

            if (dstVideoTrack >= 0) {
                while (true) {
                    val sampleSize = videoExtractor.readSampleData(buf, 0)
                    if (sampleSize < 0) break
                    info.offset = 0
                    info.size = sampleSize
                    info.presentationTimeUs = videoExtractor.sampleTime
                    info.flags = videoExtractor.sampleFlags
                    muxer.writeSampleData(dstVideoTrack, buf, info)
                    videoExtractor.advance()
                }
            }

            if (dstAudioTrack >= 0) {
                while (true) {
                    val sampleSize = audioExtractor.readSampleData(buf, 0)
                    if (sampleSize < 0) break
                    info.offset = 0
                    info.size = sampleSize
                    info.presentationTimeUs = audioExtractor.sampleTime
                    info.flags = audioExtractor.sampleFlags
                    muxer.writeSampleData(dstAudioTrack, buf, info)
                    audioExtractor.advance()
                }
            }
        } finally {
            runCatching { muxer.stop() }
            runCatching { muxer.release() }
            videoExtractor.release()
            audioExtractor.release()
        }
    }

    private fun fillYuv420ImageFromBitmap(bitmap: Bitmap, image: Image, argb: IntArray) {
        val w = bitmap.width
        val h = bitmap.height
        bitmap.getPixels(argb, 0, w, 0, 0, w, h)

        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer

        val yRowStride = yPlane.rowStride
        val yPixelStride = yPlane.pixelStride
        val uRowStride = uPlane.rowStride
        val uPixelStride = uPlane.pixelStride
        val vRowStride = vPlane.rowStride
        val vPixelStride = vPlane.pixelStride

        for (y in 0 until h) {
            val rowOffset = y * w
            val yBase = y * yRowStride
            for (x in 0 until w) {
                val c = argb[rowOffset + x]
                val r = Color.red(c)
                val g = Color.green(c)
                val b = Color.blue(c)

                val yVal = (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).coerceIn(0, 255)
                yBuf.put(yBase + x * yPixelStride, yVal.toByte())

                if ((y and 1) == 0 && (x and 1) == 0) {
                    val uVal = (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).coerceIn(0, 255)
                    val vVal = (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).coerceIn(0, 255)
                    val uvRow = y shr 1
                    val uvCol = x shr 1
                    uBuf.put(uvRow * uRowStride + uvCol * uPixelStride, uVal.toByte())
                    vBuf.put(uvRow * vRowStride + uvCol * vPixelStride, vVal.toByte())
                }
            }
        }
    }
}
