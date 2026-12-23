package io.github.gcbond.openhc.diagnostics

import java.io.Closeable
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.TimeUnit

/** 只在选定无线地址上接收一次浏览器请求。重定向中的随机值由浏览器回传，验证响应确实到达。 */
internal class PhoneLinkCheck : Closeable {
    private val listener = ServerSocket()
    @Volatile private var client: Socket? = null

    override fun close() {
        try { listener.close() } finally { client?.close() }
    }

    fun test(address: InetAddress, ready: (String) -> Unit): Boolean {
        val challenge = UUID.randomUUID().toString()
        val start = System.nanoTime()
        fun remaining() = 60_000 - TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start).toInt()
        try {
            listener.bind(InetSocketAddress(address, 0), 2)
            ready("http://${address.hostAddress}:${listener.localPort}/")
            var peer: InetAddress? = null
            while (remaining() > 0 && !listener.isClosed) {
                listener.soTimeout = remaining().coerceAtLeast(1)
                val socket = try { listener.accept() } catch (_: java.net.SocketTimeoutException) { break }
                client = socket
                try {
                    if (listener.isClosed) break
                    socket.soTimeout = 2000
                    val input = socket.getInputStream()
                    val buffer = ByteArray(4096)
                    var count = 0
                    while (count < buffer.size && remaining() > 0) {
                        val n = input.read(buffer, count, buffer.size - count)
                        if (n < 0) break
                        count += n
                        if (String(buffer, 0, count, Charsets.US_ASCII).contains("\r\n\r\n")) break
                    }
                    val request = String(buffer, 0, count, Charsets.US_ASCII)
                    if (!request.contains("\r\n\r\n") || remaining() <= 0) continue
                    val line = request.substringBefore("\r\n")
                    val answer = line.startsWith("GET /$challenge HTTP/1.") && peer == socket.inetAddress
                    val status = when {
                        answer -> "200 OK"
                        line.startsWith("GET / HTTP/1.") -> {
                            peer = socket.inetAddress
                            "302 Found\r\nLocation: /$challenge"
                        }
                        else -> "404 Not Found"
                    }
                    val body = if (answer) "OpenHC Wi-Fi OK" else ""
                    socket.getOutputStream().write(
                        ("HTTP/1.1 $status\r\nConnection: close\r\nCache-Control: no-store\r\n" +
                            "Content-Type: text/plain\r\nContent-Length: ${body.length}\r\n\r\n$body").toByteArray(),
                    )
                    if (answer) return true
                } catch (_: IOException) {
                    // 浏览器预连接或提前关掉的连接不算成功。
                } finally {
                    socket.close()
                    client = null
                }
            }
            return false
        } finally {
            close()
        }
    }
}
