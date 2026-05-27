package com.cnp.mycam

import android.os.SystemClock
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.LinkedBlockingQueue

class H264ChunkStore {
    private val subscribers = CopyOnWriteArraySet<Subscription>()
    private val sequence = AtomicLong(0)

    @Volatile
    private var codecConfig: ByteArray? = null

    @Volatile
    private var latestFrameInfo: H264FrameInfo? = null

    fun offer(chunk: ByteArray, isKeyFrame: Boolean, capturedAtElapsedMs: Long = SystemClock.elapsedRealtime()) {
        val encodedAtElapsedMs = SystemClock.elapsedRealtime()
        val frame = H264FrameChunk(
            data = chunk,
            sequence = sequence.incrementAndGet(),
            capturedAtElapsedMs = capturedAtElapsedMs.coerceAtMost(encodedAtElapsedMs),
            encodedAtElapsedMs = encodedAtElapsedMs,
            encodedAtUnixMs = System.currentTimeMillis(),
            sizeBytes = chunk.size,
        )
        latestFrameInfo = H264FrameInfo(
            sequence = frame.sequence,
            capturedAtElapsedMs = frame.capturedAtElapsedMs,
            encodedAtElapsedMs = frame.encodedAtElapsedMs,
            encodedAtUnixMs = frame.encodedAtUnixMs,
            sizeBytes = frame.sizeBytes,
        )
        subscribers.forEach { subscriber ->
            subscriber.offer(frame, isKeyFrame, codecConfig)
        }
    }

    fun setCodecConfig(config: ByteArray) {
        codecConfig = config
    }

    fun openSubscription(): Subscription {
        return Subscription().also { subscribers.add(it) }
    }

    fun closeSubscription(subscription: Subscription) {
        subscribers.remove(subscription)
    }

    fun resetForNewClient() {
        subscribers.forEach { it.reset() }
    }

    fun latestStats(): H264FrameStats? {
        val info = latestFrameInfo ?: return null
        val now = SystemClock.elapsedRealtime()
        return H264FrameStats(
            sequence = info.sequence,
            capturedAtElapsedMs = info.capturedAtElapsedMs,
            encodedAtElapsedMs = info.encodedAtElapsedMs,
            encodedAtUnixMs = info.encodedAtUnixMs,
            ageMs = (now - info.capturedAtElapsedMs).coerceAtLeast(0),
            encodeDelayMs = (info.encodedAtElapsedMs - info.capturedAtElapsedMs).coerceAtLeast(0),
            sizeBytes = info.sizeBytes,
        )
    }

    class Subscription {
        private val queue = LinkedBlockingQueue<H264FrameChunk>(1)

        @Volatile
        private var waitingForFirstFrame = true

        fun offer(chunk: H264FrameChunk, isKeyFrame: Boolean, codecConfig: ByteArray?) {
            if (waitingForFirstFrame) {
                val initialChunk = when {
                    codecConfig != null -> chunk.copy(data = codecConfig + chunk.data)
                    isKeyFrame -> chunk
                    else -> return
                }
                queue.clear()
                replace(initialChunk)
                waitingForFirstFrame = false
                return
            }

            replace(chunk)
        }

        fun reset() {
            queue.clear()
            waitingForFirstFrame = true
        }

        fun take(): H264FrameChunk = queue.take()

        private fun replace(chunk: H264FrameChunk) {
            while (!queue.offer(chunk)) {
                queue.poll()
            }
        }
    }

    private data class H264FrameInfo(
        val sequence: Long,
        val capturedAtElapsedMs: Long,
        val encodedAtElapsedMs: Long,
        val encodedAtUnixMs: Long,
        val sizeBytes: Int,
    )
}

data class H264FrameChunk(
    val data: ByteArray,
    val sequence: Long,
    val capturedAtElapsedMs: Long,
    val encodedAtElapsedMs: Long,
    val encodedAtUnixMs: Long,
    val sizeBytes: Int,
)

data class H264FrameStats(
    val sequence: Long,
    val capturedAtElapsedMs: Long,
    val encodedAtElapsedMs: Long,
    val encodedAtUnixMs: Long,
    val ageMs: Long,
    val encodeDelayMs: Long,
    val sizeBytes: Int,
)
