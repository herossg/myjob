package com.cnp.mycam

import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.LinkedBlockingQueue

class H264ChunkStore {
    private val subscribers = CopyOnWriteArraySet<Subscription>()

    @Volatile
    private var codecConfig: ByteArray? = null

    fun offer(chunk: ByteArray, isKeyFrame: Boolean) {
        subscribers.forEach { subscriber ->
            subscriber.offer(chunk, isKeyFrame, codecConfig)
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

    class Subscription {
        private val queue = LinkedBlockingQueue<ByteArray>(1)

        @Volatile
        private var waitingForFirstFrame = true

        fun offer(chunk: ByteArray, isKeyFrame: Boolean, codecConfig: ByteArray?) {
            if (waitingForFirstFrame) {
                val initialChunk = when {
                    codecConfig != null -> codecConfig + chunk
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

        fun take(): ByteArray = queue.take()

        private fun replace(chunk: ByteArray) {
            while (!queue.offer(chunk)) {
                queue.poll()
            }
        }
    }
}
