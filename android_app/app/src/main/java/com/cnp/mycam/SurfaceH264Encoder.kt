package com.cnp.mycam

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.util.concurrent.atomic.AtomicBoolean

class SurfaceH264Encoder(
    private val width: Int,
    private val height: Int,
    private val fps: Int,
    private val bitRate: Int,
    private val chunkStore: H264ChunkStore,
) {
    private val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
    private val bufferInfo = MediaCodec.BufferInfo()
    private val running = AtomicBoolean(false)
    private var drainThread: Thread? = null
    private var codecConfig: ByteArray? = null
    private var encodedFrames = 0
    private var lastFpsLogAtNs = 0L

    val inputSurface: Surface

    init {
        Log.i(TAG, "Surface H.264 encoder: ${codec.name}, ${width}x${height}@${fps}, bitrate=$bitRate")
        val format = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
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
        inputSurface = codec.createInputSurface()
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        codec.start()
        drainThread = Thread({ drainLoop() }, "MyCam-SurfaceH264Drain").also { it.start() }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        drainThread?.interrupt()
        try {
            drainThread?.join(500)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        try {
            inputSurface.release()
        } catch (_: Throwable) {
        }
        try {
            codec.stop()
        } catch (_: Throwable) {
        }
        codec.release()
    }

    fun requestKeyFrame() {
        if (!running.get()) return
        try {
            val params = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            codec.setParameters(params)
        } catch (_: Throwable) {
        }
    }

    private fun drainLoop() {
        while (running.get()) {
            val outputIndex = try {
                codec.dequeueOutputBuffer(bufferInfo, 10_000)
            } catch (_: Throwable) {
                break
            }

            when {
                outputIndex == MediaCodec.INFO_TRY_AGAIN_LATER -> continue
                outputIndex == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                    codecConfig = codecConfigFromOutputFormat()
                    continue
                }
                outputIndex < 0 -> continue
            }

            try {
                val outputBuffer = codec.getOutputBuffer(outputIndex)
                if (outputBuffer != null && bufferInfo.size > 0) {
                    val data = ByteArray(bufferInfo.size)
                    outputBuffer.position(bufferInfo.offset)
                    outputBuffer.limit(bufferInfo.offset + bufferInfo.size)
                    outputBuffer.get(data)

                    val normalized = normalizeNalUnits(data)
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
            } finally {
                codec.releaseOutputBuffer(outputIndex, false)
            }
        }
    }

    private fun normalizeNalUnits(data: ByteArray): ByteArray {
        if (hasStartCode(data)) return data

        var scanOffset = 0
        var outputSize = 0
        var nalCount = 0
        while (scanOffset + 4 <= data.size) {
            val length = readInt(data, scanOffset)
            scanOffset += 4
            if (length <= 0 || scanOffset + length > data.size) {
                return byteArrayOf(0, 0, 0, 1) + data
            }
            outputSize += 4 + length
            scanOffset += length
            nalCount++
        }
        if (nalCount == 0 || scanOffset != data.size) {
            return byteArrayOf(0, 0, 0, 1) + data
        }

        val output = ByteArray(outputSize)
        var offset = 0
        var outputOffset = 0
        while (offset + 4 <= data.size) {
            val length = readInt(data, offset)
            offset += 4
            output[outputOffset++] = 0
            output[outputOffset++] = 0
            output[outputOffset++] = 0
            output[outputOffset++] = 1
            System.arraycopy(data, offset, output, outputOffset, length)
            outputOffset += length
            offset += length
        }
        return output
    }

    private fun codecConfigFromOutputFormat(): ByteArray? {
        val format = codec.outputFormat
        val sps = format.getByteBuffer("csd-0")?.toByteArray()
        val pps = format.getByteBuffer("csd-1")?.toByteArray()
        val config = listOfNotNull(sps, pps)
            .takeIf { it.isNotEmpty() }
            ?.fold(ByteArray(0)) { acc, bytes -> acc + normalizeNalUnits(bytes) }
        if (config != null) {
            chunkStore.setCodecConfig(config)
            Log.i(TAG, "Surface H.264 codec config captured: ${config.size} bytes")
        }
        return config
    }

    private fun java.nio.ByteBuffer.toByteArray(): ByteArray {
        val duplicate = duplicate()
        val bytes = ByteArray(duplicate.remaining())
        duplicate.get(bytes)
        return bytes
    }

    private fun hasStartCode(data: ByteArray): Boolean {
        return data.size >= 4 &&
            data[0] == 0.toByte() &&
            data[1] == 0.toByte() &&
            (data[2] == 1.toByte() || (data[2] == 0.toByte() && data[3] == 1.toByte()))
    }

    private fun readInt(data: ByteArray, offset: Int): Int {
        return ((data[offset].toInt() and 0xff) shl 24) or
            ((data[offset + 1].toInt() and 0xff) shl 16) or
            ((data[offset + 2].toInt() and 0xff) shl 8) or
            (data[offset + 3].toInt() and 0xff)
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
                Log.i(TAG, "Surface H.264 encoded fps=${"%.1f".format(60 / seconds)}")
            }
            lastFpsLogAtNs = now
        }
    }

    companion object {
        private const val TAG = "MyCamEncoder"
    }
}
