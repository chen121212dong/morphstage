package io.github.morphstage.app.runtime

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

data class TestHttpRequest(
    val method: String,
    val path: String,
    val headers: Map<String, String>,
    val body: String,
)

data class TestHttpResponse(
    val code: Int = 200,
    val reason: String = "OK",
    val headers: Map<String, String> = emptyMap(),
    val body: ByteArray = ByteArray(0),
)

/** Minimal loopback HTTP/1.1 server for unit tests (no keep-alive, deterministic shutdown). */
class TestHttpServer(private val handler: (TestHttpRequest) -> TestHttpResponse) : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    private val running = AtomicBoolean(true)
    private val sockets = CopyOnWriteArrayList<Socket>()
    val requests = CopyOnWriteArrayList<TestHttpRequest>()
    val port: Int get() = server.localPort
    fun url(path: String = "/"): String = "http://127.0.0.1:$port$path"

    private val thread = Thread {
        while (running.get()) {
            val socket = try { server.accept() } catch (_: Throwable) { break }
            sockets.add(socket)
            try {
                socket.use { handle(it) }
            } catch (_: Throwable) { }
        }
    }.apply { isDaemon = true; start() }

    private fun handle(socket: Socket) {
        val input = BufferedInputStream(socket.getInputStream())
        val requestLine = readLine(input) ?: return
        val parts = requestLine.split(" ")
        if (parts.size < 2) return
        val headers = LinkedHashMap<String, String>()
        while (true) {
            val line = readLine(input) ?: break
            if (line.isEmpty()) break
            val idx = line.indexOf(':')
            if (idx > 0) headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
        }
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        val body = ByteArray(length)
        var read = 0
        while (read < length) {
            val n = input.read(body, read, length - read)
            if (n < 0) break
            read += n
        }
        val req = TestHttpRequest(parts[0], parts[1], headers, body.decodeToString())
        requests.add(req)
        val resp = handler(req)
        val out = ByteArrayOutputStream()
        out.write("HTTP/1.1 ${resp.code} ${resp.reason}\r\n".toByteArray())
        val allHeaders = LinkedHashMap(resp.headers)
        allHeaders["Content-Length"] = resp.body.size.toString()
        allHeaders["Connection"] = "close"
        allHeaders.forEach { (k, v) -> out.write("$k: $v\r\n".toByteArray()) }
        out.write("\r\n".toByteArray())
        out.write(resp.body)
        socket.getOutputStream().write(out.toByteArray())
        socket.getOutputStream().flush()
    }

    private fun readLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString("UTF-8")
            if (b == '\n'.code) return buf.toString("UTF-8").trimEnd('\r')
            buf.write(b)
        }
    }

    override fun close() {
        running.set(false)
        runCatching { server.close() }
        sockets.forEach { runCatching { it.close() } }
        thread.join(1000)
    }
}

/** Minimal raw WebSocket server for handshake + one server-to-client text frame. */
class TestWebSocketServer(private val frameToSend: String) : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
    val port: Int get() = server.localPort
    val requestLine = java.util.concurrent.atomic.AtomicReference<String>()
    val handshakeCount = java.util.concurrent.atomic.AtomicInteger(0)
    val headers = java.util.concurrent.ConcurrentHashMap<String, String>()
    val clientFrames = CopyOnWriteArrayList<String>()

    private val thread = Thread {
        try {
            val socket = server.accept()
            handshakeCount.incrementAndGet()
            socket.use { s ->
                val input = BufferedInputStream(s.getInputStream())
                val line = readLine(input) ?: return@use
                requestLine.set(line)
                while (true) {
                    val h = readLine(input) ?: break
                    if (h.isEmpty()) break
                    val idx = h.indexOf(':')
                    if (idx > 0) headers[h.substring(0, idx).trim().lowercase()] = h.substring(idx + 1).trim()
                }
                val key = headers["sec-websocket-key"] ?: return@use
                val accept = java.util.Base64.getEncoder().encodeToString(
                    java.security.MessageDigest.getInstance("SHA-1")
                        .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray())
                )
                val out = s.getOutputStream()
                out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: $accept\r\n\r\n").toByteArray())
                out.flush()
                sendTextFrame(out, frameToSend)
                // Read client frames for a short while (ping/pong/close).
                s.soTimeout = 1500
                try {
                    while (true) {
                        val first = input.read()
                        if (first < 0) break
                        val second = input.read()
                        if (second < 0) break
                        val opcode = first and 0x0f
                        var len = second and 0x7f
                        if (len == 126) {
                            len = (input.read() shl 8) or input.read()
                        } else if (len == 127) {
                            len = 0; repeat(8) { len = (len shl 8) or input.read() }
                        }
                        val mask = ByteArray(4); readFully(input, mask)
                        val payload = ByteArray(len); readFully(input, payload)
                        for (i in 0 until len) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
                        if (opcode == 0x1) clientFrames.add(payload.decodeToString())
                        if (opcode == 0x8) break
                    }
                } catch (_: Throwable) { }
            }
        } catch (_: Throwable) { }
    }.apply { isDaemon = true; start() }

    private fun readFully(input: InputStream, buf: ByteArray) {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) break
            off += n
        }
    }

    private fun sendTextFrame(out: java.io.OutputStream, text: String) {
        val payload = text.toByteArray()
        out.write(0x81)
        if (payload.size < 126) {
            out.write(payload.size)
        } else {
            out.write(126); out.write((payload.size shr 8) and 0xff); out.write(payload.size and 0xff)
        }
        out.write(payload)
        out.flush()
    }

    private fun readLine(input: InputStream): String? {
        val buf = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b < 0) return if (buf.size() == 0) null else buf.toString("UTF-8")
            if (b == '\n'.code) return buf.toString("UTF-8").trimEnd('\r')
            buf.write(b)
        }
    }

    override fun close() {
        runCatching { server.close() }
        thread.join(1000)
    }
}
