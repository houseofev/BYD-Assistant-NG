package com.bydassistantng.phone

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException

/** One request as the server read it. [body] holds exactly [contentLength] bytes and is read by whoever answers. */
internal class HttpRequest(
    val method: String,
    /** The path alone, without the query. */
    val path: String,
    val query: Map<String, String>,
    /** By name in small letters. */
    val headers: Map<String, String>,
    val contentLength: Long,
    val body: InputStream,
    val remote: InetAddress,
)

internal class HttpResponse(
    val status: Int,
    val contentType: String,
    val body: ByteArray,
    val headers: Map<String, String> = emptyMap(),
) {
    companion object {
        fun text(status: Int, text: String) = HttpResponse(status, "text/plain; charset=utf-8", text.toByteArray())
        fun json(status: Int, json: String) = HttpResponse(status, "application/json; charset=utf-8", json.toByteArray())
        fun html(html: String) = HttpResponse(200, "text/html; charset=utf-8", html.toByteArray())
        fun redirect(to: String) = HttpResponse(301, "text/plain; charset=utf-8", ByteArray(0), mapOf("Location" to to))
    }
}

/**
 * The few lines of HTTP the phone pages need, on a plain socket: one request for each connection, a body only with a
 * `Content-Length`, nothing kept alive. It is here rather than a library because the app serves two small pages for a few
 * minutes at a time and nothing else, and because every line of it can then be read for what a stranger on the network
 * could make it do: read at most [MAX_HEAD_BYTES] of headers, refuse a body longer than [maxBodyBytes] before reading any
 * of it, give up on a connection that goes quiet, and hand everything else to [handle], which decides who may ask what.
 *
 * It listens on every interface, on the port it is given (0 for one the system picks): which interface a phone will come in
 * on is not something a head unit can be asked reliably (its Wi-Fi, a hotspot of its own). Who is let in is [handle]'s to say.
 */
internal class LanHttpServer(
    private val maxBodyBytes: Long,
    private val log: (String) -> Unit = {},
    port: Int = 0,
    private val handle: (HttpRequest) -> HttpResponse,
) : Closeable {
    // The port is taken again at once when a page is shown a second time, though a connection of the first is still winding down.
    private val serverSocket = ServerSocket().also { socket ->
        try {
            socket.reuseAddress = true
            socket.bind(InetSocketAddress(port), 16)
        } catch (e: IOException) {
            // The port is taken: nothing of this server is left behind, and whoever asked may try another.
            socket.close()
            throw e
        }
    }
    private val workers: ExecutorService = Executors.newFixedThreadPool(WORKERS) { task ->
        Thread(task, "phone-link-http").apply { isDaemon = true }
    }

    val port: Int get() = serverSocket.localPort

    fun start() {
        Thread({ acceptLoop() }, "phone-link-accept").apply { isDaemon = true }.start()
    }

    private fun acceptLoop() {
        while (!serverSocket.isClosed) {
            val client = try {
                serverSocket.accept()
            } catch (_: IOException) {
                break
            }
            try {
                workers.execute { client.use(::serve) }
            } catch (_: RejectedExecutionException) {
                runCatching { client.close() }
            }
        }
    }

    private fun serve(client: Socket) {
        try {
            client.soTimeout = READ_TIMEOUT_MS
            val input = BufferedInputStream(client.getInputStream(), 64 * 1024)
            val head = readHead(input)
            if (head == null) {
                write(client, HttpResponse.text(400, "Bad request"))
                return
            }
            val lines = head.split("\r\n")
            val requestLine = lines.first().split(' ')
            if (requestLine.size != 3 || !requestLine[2].startsWith("HTTP/1.")) {
                write(client, HttpResponse.text(400, "Bad request"))
                return
            }
            val headers = lines.drop(1).mapNotNull { line ->
                val colon = line.indexOf(':')
                if (colon <= 0) null else line.substring(0, colon).trim().lowercase() to line.substring(colon + 1).trim()
            }.toMap()
            if (headers["transfer-encoding"]?.contains("chunked", ignoreCase = true) == true) {
                write(client, HttpResponse.text(411, "Length required"))
                return
            }
            val length = headers["content-length"]?.toLongOrNull() ?: 0L
            if (length < 0 || length > maxBodyBytes) {
                write(client, HttpResponse.text(413, "Too large"))
                return
            }
            // A client that waits to be told before it sends a large body (curl does) is told.
            if (headers["expect"].equals("100-continue", ignoreCase = true)) {
                client.getOutputStream().apply {
                    write("HTTP/1.1 100 Continue\r\n\r\n".toByteArray(Charsets.ISO_8859_1))
                    flush()
                }
            }
            val target = requestLine[1]
            val path = target.substringBefore('?')
            val query = target.substringAfter('?', "").split('&').filter { it.isNotEmpty() }.associate { pair ->
                decode(pair.substringBefore('=')) to decode(pair.substringAfter('=', ""))
            }
            val request = HttpRequest(requestLine[0].uppercase(), path, query, headers, length, Limited(input, length), client.inetAddress)
            val response = try {
                handle(request)
            } catch (e: IOException) {
                // The phone went away in the middle of what it was sending.
                log("A request ended early: ${e.javaClass.simpleName}")
                return
            } catch (e: Exception) {
                log("A request failed: ${e.javaClass.simpleName}")
                HttpResponse.text(500, "Error")
            }
            write(client, response)
        } catch (_: IOException) {
            // Nothing to tell a client that has gone.
        }
    }

    /** Everything up to the blank line that ends the headers, or null when it is too long or the connection ends first. */
    private fun readHead(input: InputStream): String? {
        val head = ByteArrayOutputStream(1024)
        var matched = 0
        while (head.size() < MAX_HEAD_BYTES) {
            val byte = input.read()
            if (byte < 0) return null
            head.write(byte)
            matched = if (byte == END[matched].code) matched + 1 else if (byte == END[0].code) 1 else 0
            if (matched == END.length) return head.toString(Charsets.ISO_8859_1.name()).dropLast(END.length)
        }
        return null
    }

    private fun write(client: Socket, response: HttpResponse) {
        val head = buildString {
            append("HTTP/1.1 ${response.status} ${REASONS[response.status] ?: "Status"}\r\n")
            append("Content-Type: ${response.contentType}\r\n")
            append("Content-Length: ${response.body.size}\r\n")
            // Nothing the car says here is for keeping or for anything else to embed.
            append("Cache-Control: no-store\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("Referrer-Policy: no-referrer\r\n")
            append("Connection: close\r\n")
            response.headers.forEach { (name, value) -> append("$name: $value\r\n") }
            append("\r\n")
        }
        client.getOutputStream().apply {
            write(head.toByteArray(Charsets.ISO_8859_1))
            write(response.body)
            flush()
        }
    }

    private fun decode(text: String): String = try {
        URLDecoder.decode(text, "UTF-8")
    } catch (_: IllegalArgumentException) {
        text
    }

    override fun close() {
        runCatching { serverSocket.close() }
        workers.shutdownNow()
    }

    /** No more than [left] bytes of [source]: the body of this request and not what might follow it. */
    private class Limited(private val source: InputStream, private var left: Long) : InputStream() {
        override fun read(): Int {
            if (left <= 0) return -1
            val byte = source.read()
            if (byte >= 0) left--
            return byte
        }

        override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
            if (left <= 0) return -1
            val read = source.read(buffer, offset, minOf(length.toLong(), left).toInt())
            if (read > 0) left -= read
            return read
        }
    }

    private companion object {
        const val WORKERS = 6
        const val READ_TIMEOUT_MS = 30_000
        const val MAX_HEAD_BYTES = 16 * 1024
        const val END = "\r\n\r\n"
        val REASONS = mapOf(
            200 to "OK", 301 to "Moved Permanently", 400 to "Bad Request", 403 to "Forbidden", 404 to "Not Found",
            409 to "Conflict", 410 to "Gone", 411 to "Length Required", 413 to "Payload Too Large", 500 to "Internal Server Error",
        )
    }
}
