package com.cnp.mycam

import android.util.Log
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicBoolean

class MjpegServer(
    private val frameStore: FrameStore,
    private val rawFrameStore: FrameStore,
    private val phonePreviewFrameStore: FrameStore,
    private val h264ChunkStore: H264ChunkStore,
    private val onH264ClientConnected: () -> Unit,
    private val onControlRequest: (String) -> Boolean,
    private val onStatusRequest: () -> String,
    private val port: Int = 8080,
) {
    private val running = AtomicBoolean(false)
    private val executor = Executors.newCachedThreadPool()
    private val h264Clients = Collections.synchronizedSet(mutableSetOf<Socket>())
    private var serverSocket: ServerSocket? = null

    fun start() {
        if (!running.compareAndSet(false, true)) return

        executor.execute {
            while (running.get()) {
                val boundSocket = try {
                    ServerSocket().apply {
                        reuseAddress = true
                        bind(java.net.InetSocketAddress(port))
                    }
                } catch (error: Exception) {
                    Log.e(TAG, "Failed to bind HTTP server on port $port", error)
                    sleepQuietly(500)
                    continue
                }

                serverSocket = boundSocket
                Log.i(TAG, "HTTP server listening on port $port")
                try {
                    while (running.get() && !boundSocket.isClosed) {
                        val client = try {
                            boundSocket.accept()
                        } catch (_: SocketException) {
                            break
                        } catch (error: Exception) {
                            Log.w(TAG, "Accept failed", error)
                            continue
                        }

                        try {
                            executor.execute { handleClientSafely(client) }
                        } catch (_: RejectedExecutionException) {
                            closeQuietly(client)
                        }
                    }
                } finally {
                    closeQuietly(boundSocket)
                    if (serverSocket === boundSocket) {
                        serverSocket = null
                    }
                }
            }
        }
    }

    fun stop() {
        running.set(false)
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        executor.shutdownNow()
    }

    fun disconnectH264Clients() {
        val clients = synchronized(h264Clients) {
            h264Clients.toList()
        }
        clients.forEach { closeQuietly(it) }
        h264Clients.clear()
    }

    private fun handleClientSafely(client: Socket) {
        try {
            handleClient(client)
        } catch (_: SocketException) {
            closeQuietly(client)
        } catch (_: IOException) {
            closeQuietly(client)
        } catch (_: InterruptedException) {
            closeQuietly(client)
            Thread.currentThread().interrupt()
        } catch (error: Exception) {
            Log.e(TAG, "Client handler failed", error)
            closeQuietly(client)
        }
    }

    private fun handleClient(socket: Socket) {
        socket.use { client ->
            client.tcpNoDelay = true
            val requestLine = client.getInputStream()
                .bufferedReader()
                .readLine()
                .orEmpty()

            when {
                requestLine.contains("GET /h264 ") -> streamH264(client)
                requestLine.contains("GET /h264frames ") -> streamH264Frames(client)
                requestLine.contains("GET /mjpeg ") -> streamMjpeg(client)
                requestLine.contains("GET /snapshot.jpg ") -> sendSnapshot(client)
                requestLine.contains("GET /debug/raw.jpg ") -> sendJpeg(client, rawFrameStore.latest())
                requestLine.contains("GET /debug/phone-preview.jpg ") -> sendJpeg(client, phonePreviewFrameStore.latest())
                requestLine.contains("GET /control/") -> sendControlResult(client, onControlRequest(requestLine))
                requestLine.contains("GET /status ") -> sendStatus(client)
                requestLine.contains("GET /health ") -> sendHealth(client)
                else -> sendIndex(client)
            }
        }
    }

    private fun sendHealth(socket: Socket) {
        val body = "OK".toByteArray()
        val out = BufferedOutputStream(socket.getOutputStream())
        out.write(httpHeader(
            "HTTP/1.1 200 OK",
            "Content-Type: text/plain; charset=utf-8",
            "Content-Length: ${body.size}",
            "Connection: close",
        ))
        out.write(body)
        out.flush()
    }

    private fun sendStatus(socket: Socket) {
        val body = onStatusRequest().toByteArray()
        val out = BufferedOutputStream(socket.getOutputStream())
        out.write(httpHeader(
            "HTTP/1.1 200 OK",
            "Content-Type: application/json; charset=utf-8",
            "Content-Length: ${body.size}",
            "Cache-Control: no-cache",
            "Connection: close",
        ))
        out.write(body)
        out.flush()
    }

    private fun sendIndex(socket: Socket) {
        val body = """
            <!doctype html>
            <html>
            <head><title>MyCam</title></head>
            <body style="font-family:sans-serif">
            <h1>MyCam</h1>
            <p>H.264 stream: <code>/h264</code></p>
            <p>H.264 framed stream: <code>/h264frames</code></p>
            <p>Debug raw frame: <code>/debug/raw.jpg</code></p>
            <p>Debug phone preview: <code>/debug/phone-preview.jpg</code></p>
            <p>Control zoom: <code>/control/zoom?delta=0.2</code></p>
            <p>Control focus: <code>/control/focus?x=0.5&amp;y=0.5</code></p>
            <p>Control auto focus: <code>/control/autofocus</code></p>
            <p>Status: <code>/status</code></p>
            <p>Health: <code>/health</code></p>
            </body>
            </html>
        """.trimIndent().toByteArray()

        val out = BufferedOutputStream(socket.getOutputStream())
        out.write(httpHeader(
            "HTTP/1.1 200 OK",
            "Content-Type: text/html; charset=utf-8",
            "Content-Length: ${body.size}",
            "Connection: close",
        ))
        out.write(body)
        out.flush()
    }

    private fun sendControlResult(socket: Socket, ok: Boolean) {
        val body = (if (ok) "OK" else "FAIL").toByteArray()
        val out = BufferedOutputStream(socket.getOutputStream())
        out.write(httpHeader(
            if (ok) "HTTP/1.1 200 OK" else "HTTP/1.1 400 Bad Request",
            "Content-Type: text/plain; charset=utf-8",
            "Content-Length: ${body.size}",
            "Connection: close",
        ))
        out.write(body)
        out.flush()
    }

    private fun sendSnapshot(socket: Socket) {
        sendJpeg(socket, frameStore.latest())
    }

    private fun sendJpeg(socket: Socket, jpeg: ByteArray?) {
        val out = BufferedOutputStream(socket.getOutputStream())
        if (jpeg == null) {
            out.write(httpHeader("HTTP/1.1 503 Service Unavailable", "Connection: close"))
        } else {
            out.write(httpHeader(
                "HTTP/1.1 200 OK",
                "Content-Type: image/jpeg",
                "Content-Length: ${jpeg.size}",
                "Connection: close",
            ))
            out.write(jpeg)
        }
        out.flush()
    }

    private fun streamMjpeg(socket: Socket) {
        val out = BufferedOutputStream(socket.getOutputStream())
        try {
            out.write(httpHeader(
                "HTTP/1.1 200 OK",
                "Content-Type: multipart/x-mixed-replace; boundary=frame",
                "Cache-Control: no-cache",
                "Connection: close",
            ))

            var lastFrame: ByteArray? = null
            while (running.get() && !socket.isClosed) {
                val jpeg = frameStore.latest()
                if (jpeg != null && jpeg !== lastFrame) {
                    out.write("--frame\r\n".toByteArray())
                    out.write("Content-Type: image/jpeg\r\n".toByteArray())
                    out.write("Content-Length: ${jpeg.size}\r\n\r\n".toByteArray())
                    out.write(jpeg)
                    out.write("\r\n".toByteArray())
                    out.flush()
                    lastFrame = jpeg
                }
                Thread.sleep(15)
            }
        } catch (_: SocketException) {
        } catch (_: IOException) {
        }
    }

    private fun streamH264(socket: Socket) {
        socket.tcpNoDelay = true
        val out = BufferedOutputStream(socket.getOutputStream())
        val subscription = h264ChunkStore.openSubscription()
        try {
            h264Clients.add(socket)
            onH264ClientConnected()
            out.write(httpHeader(
                "HTTP/1.1 200 OK",
                "Content-Type: video/H264",
                "Cache-Control: no-cache",
                "Connection: close",
            ))

            while (running.get() && !socket.isClosed) {
                val chunk = subscription.take()
                out.write(chunk.data)
                out.flush()
            }
        } catch (_: SocketException) {
        } catch (_: IOException) {
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            h264Clients.remove(socket)
            h264ChunkStore.closeSubscription(subscription)
        }
    }

    private fun streamH264Frames(socket: Socket) {
        socket.tcpNoDelay = true
        val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
        val subscription = h264ChunkStore.openSubscription()
        try {
            h264Clients.add(socket)
            onH264ClientConnected()
            out.write(httpHeader(
                "HTTP/1.1 200 OK",
                "Content-Type: application/vnd.phonewebcam.h264frames",
                "Cache-Control: no-cache",
                "Connection: close",
            ))

            while (running.get() && !socket.isClosed) {
                val chunk = subscription.take()
                out.writeInt(chunk.data.size)
                out.write(chunk.data)
                out.flush()
            }
        } catch (_: SocketException) {
        } catch (_: IOException) {
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        } finally {
            h264Clients.remove(socket)
            h264ChunkStore.closeSubscription(subscription)
        }
    }

    private fun httpHeader(vararg lines: String): ByteArray {
        return (lines.joinToString("\r\n") + "\r\n\r\n").toByteArray()
    }

    private fun closeQuietly(socket: Socket) {
        try {
            socket.close()
        } catch (_: IOException) {
        }
    }

    private fun closeQuietly(socket: ServerSocket) {
        try {
            socket.close()
        } catch (_: IOException) {
        }
    }

    private fun sleepQuietly(milliseconds: Long) {
        try {
            Thread.sleep(milliseconds)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
    }

    companion object {
        private const val TAG = "MyCamHttpServer"
    }
}
