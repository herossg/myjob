package com.cnp.mycam

class FrameStore {
    @Volatile
    private var latestJpeg: ByteArray? = null

    fun update(jpeg: ByteArray) {
        latestJpeg = jpeg
    }

    fun clear() {
        latestJpeg = null
    }

    fun latest(): ByteArray? = latestJpeg
}
