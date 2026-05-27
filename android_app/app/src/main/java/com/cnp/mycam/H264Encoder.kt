package com.cnp.mycam

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import androidx.camera.core.ImageProxy
import java.nio.ByteBuffer

class H264Encoder(
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    private val bitRate: Int,
    private val chunkStore: H264ChunkStore,
) {
    private val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    private val bufferInfo = MediaCodec.BufferInfo()
    private val colorFormat: Int
    private var started = false
    private var released = false
    private var presentationTimeUs = 0L
    private var codecConfig: ByteArray? = null
    private val rowBuffer = ByteArray(maxOf(width, height))
    private var encodedFrames = 0
    private var lastFpsLogAtNs = 0L

    init {
        colorFormat = selectColorFormat(codec.codecInfo)
        Log.i(TAG, "CPU-buffer H.264 encoder: ${codec.name}, ${width}x${height}@${fps}, bitrate=$bitRate, colorFormat=$colorFormat")
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat)
            setInteger(MediaFormat.KEY_BIT_RATE, bitRate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
            setInteger(MediaFormat.KEY_PRIORITY, 0)
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            setInteger(MediaFormat.KEY_LATENCY, 0)
            setInteger("max-bframes", 0)
        }
        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
    }

    fun start() {
        if (started || released) return
        codec.start()
        started = true
    }

    fun stop() {
        if (released) return
        try {
            if (started) {
                codec.stop()
            }
        } finally {
            codec.release()
            started = false
            released = true
        }
    }

    fun encode(image: ImageProxy) {
        if (!started || released) return

        val inputIndex = codec.dequeueInputBuffer(0)
        if (inputIndex >= 0) {
            val inputBuffer = codec.getInputBuffer(inputIndex)
            if (inputBuffer != null) {
                inputBuffer.clear()
                when (colorFormat) {
                    MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar -> writeI420(image, inputBuffer)
                    else -> writeNv12(image, inputBuffer)
                }
                codec.queueInputBuffer(inputIndex, 0, width * height * 3 / 2, presentationTimeUs, 0)
                presentationTimeUs += 1_000_000L / fps
            }
        }

        drainEncoder()
    }

    fun requestKeyFrame() {
        if (!started || released) return
        try {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            codec.setParameters(params)
        } catch (_: Exception) {
        }
    }

    private fun drainEncoder() {
        while (true) {
            val outputIndex = codec.dequeueOutputBuffer(bufferInfo, 0)
            if (outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER) {
                return
            }
            if (outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                codecConfig = codecConfigFromOutputFormat()
                continue
            }
            if (outputIndex < 0) {
                continue
            }

            val outputBuffer = codec.getOutputBuffer(outputIndex)
            if (outputBuffer != null && bufferInfo.size > 0) {
                val data = ByteArray(bufferInfo.size)
                outputBuffer.position(bufferInfo.offset)
                outputBuffer.limit(bufferInfo.offset + bufferInfo.size)
                outputBuffer.get(data)

                val normalized = ensureAnnexB(data)
                if ((bufferInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                    codecConfig = normalized
                    chunkStore.setCodecConfig(normalized)
                } else {
                    val isKeyFrame = containsNalType(normalized, 5)
                    val config = codecConfig
                    val capturedAtElapsedMs = frameCapturedAtElapsedMs()
                    if (isKeyFrame && config != null) {
                        chunkStore.offer(config + normalized, isKeyFrame = true, capturedAtElapsedMs = capturedAtElapsedMs)
                    } else {
                        chunkStore.offer(normalized, isKeyFrame = isKeyFrame, capturedAtElapsedMs = capturedAtElapsedMs)
                    }
                    logEncodedFrameRate()
                }
            }
            codec.releaseOutputBuffer(outputIndex, false)
        }
    }

    private fun selectColorFormat(codecInfo: MediaCodecInfo): Int {
        val capabilities = codecInfo.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_AVC)
        val formats = capabilities.colorFormats.toSet()
        return when {
            formats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar) ->
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
            formats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar) ->
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar
            else -> throw IllegalStateException("No supported H.264 YUV420 input format: $formats")
        }
    }

    private fun writeI420(image: ImageProxy, output: ByteBuffer) {
        copyLumaPlane(image.planes[0], width, height, output)
        copyPlane(image.planes[1], width / 2, height / 2, output, 1)
        copyPlane(image.planes[2], width / 2, height / 2, output, 1)
    }

    private fun frameCapturedAtElapsedMs(): Long {
        val nowMs = SystemClock.elapsedRealtime()
        val presentationMonotonicMs = bufferInfo.presentationTimeUs / 1_000L
        val monotonicToElapsedOffsetMs = nowMs - (System.nanoTime() / 1_000_000L)
        val presentationElapsedMs = presentationMonotonicMs + monotonicToElapsedOffsetMs
        return if (presentationMonotonicMs > 0 &&
            presentationElapsedMs <= nowMs + 1_000 &&
            nowMs - presentationElapsedMs <= 10_000
        ) {
            presentationElapsedMs
        } else {
            nowMs
        }
    }

    private fun writeNv12(image: ImageProxy, output: ByteBuffer) {
        copyLumaPlane(image.planes[0], width, height, output)

        val uPlane = image.planes[1]
        val vPlane = image.planes[2]
        val uBuffer = uPlane.buffer
        val vBuffer = vPlane.buffer

        for (row in 0 until height / 2) {
            for (col in 0 until width / 2) {
                val u = uBuffer.get(row * uPlane.rowStride + col * uPlane.pixelStride)
                val v = vBuffer.get(row * vPlane.rowStride + col * vPlane.pixelStride)
                output.put(u)
                output.put(v)
            }
        }
    }

    private fun copyPlane(
        plane: ImageProxy.PlaneProxy,
        planeWidth: Int,
        planeHeight: Int,
        output: ByteBuffer,
        outputPixelStride: Int,
    ) {
        val buffer = plane.buffer
        for (row in 0 until planeHeight) {
            for (col in 0 until planeWidth) {
                output.put(buffer.get(row * plane.rowStride + col * plane.pixelStride))
                if (outputPixelStride > 1) {
                    repeat(outputPixelStride - 1) { output.put(0) }
                }
            }
        }
    }

    private fun copyLumaPlane(
        plane: ImageProxy.PlaneProxy,
        planeWidth: Int,
        planeHeight: Int,
        output: ByteBuffer,
    ) {
        val buffer = plane.buffer
        if (plane.pixelStride == 1 && plane.rowStride == planeWidth) {
            val duplicate = buffer.duplicate()
            duplicate.position(0)
            duplicate.limit(planeWidth * planeHeight)
            output.put(duplicate)
            return
        }

        for (row in 0 until planeHeight) {
            val rowStart = row * plane.rowStride
            if (plane.pixelStride == 1) {
                buffer.position(rowStart)
                buffer.get(rowBuffer, 0, planeWidth)
                output.put(rowBuffer, 0, planeWidth)
            } else {
                for (col in 0 until planeWidth) {
                    output.put(buffer.get(rowStart + col * plane.pixelStride))
                }
            }
        }
    }

    private fun ensureAnnexB(data: ByteArray): ByteArray {
        if (data.size >= 4 && data[0] == 0.toByte() && data[1] == 0.toByte()) {
            if (data[2] == 1.toByte() || (data[2] == 0.toByte() && data[3] == 1.toByte())) {
                return data
            }
        }
        return byteArrayOf(0, 0, 0, 1) + data
    }

    private fun containsNalType(data: ByteArray, type: Int): Boolean {
        var offset = 0
        while (offset < data.size - 4) {
            val startCodeLength = when {
                offset + 4 < data.size &&
                    data[offset] == 0.toByte() &&
                    data[offset + 1] == 0.toByte() &&
                    data[offset + 2] == 0.toByte() &&
                    data[offset + 3] == 1.toByte() -> 4
                offset + 3 < data.size &&
                    data[offset] == 0.toByte() &&
                    data[offset + 1] == 0.toByte() &&
                    data[offset + 2] == 1.toByte() -> 3
                else -> 0
            }
            if (startCodeLength > 0) {
                val nalOffset = offset + startCodeLength
                if (nalOffset < data.size && (data[nalOffset].toInt() and 0x1f) == type) {
                    return true
                }
                offset = nalOffset + 1
            } else {
                offset++
            }
        }
        return false
    }

    private fun codecConfigFromOutputFormat(): ByteArray? {
        val format = codec.outputFormat
        val sps = format.getByteBuffer("csd-0")?.toByteArray()
        val pps = format.getByteBuffer("csd-1")?.toByteArray()
        val config = listOfNotNull(sps, pps)
            .takeIf { it.isNotEmpty() }
            ?.fold(ByteArray(0)) { acc, bytes -> acc + ensureAnnexB(bytes) }
        if (config != null) {
            chunkStore.setCodecConfig(config)
            Log.i(TAG, "CPU-buffer H.264 codec config captured: ${config.size} bytes")
        }
        return config
    }

    private fun ByteBuffer.toByteArray(): ByteArray {
        val duplicate = duplicate()
        val bytes = ByteArray(duplicate.remaining())
        duplicate.get(bytes)
        return bytes
    }

    private fun logEncodedFrameRate() {
        encodedFrames++
        val now = System.nanoTime()
        if (lastFpsLogAtNs == 0L) {
            lastFpsLogAtNs = now
            return
        }
        if (encodedFrames % 60 == 0) {
            val seconds = (now - lastFpsLogAtNs) / 1_000_000_000.0
            if (seconds > 0.0) {
                Log.i(TAG, "CPU-buffer H.264 encoded fps=${"%.1f".format(60 / seconds)}")
            }
            lastFpsLogAtNs = now
        }
    }

    companion object {
        private const val TAG = "MyCamEncoder"
    }
}
