package com.bydassistantng.phone

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger

/** The car's small web server, over real sockets on this machine: what a browser gets, and what a stranger cannot make it do. */
class LanHttpServerTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val client = OkHttpClient()
    private val handled = AtomicInteger(0)
    private var server: LanHttpServer? = null

    private fun serve(maxBody: Long = 1_000_000, handle: (HttpRequest) -> HttpResponse): String {
        val started = LanHttpServer(maxBody) { request ->
            handled.incrementAndGet()
            handle(request)
        }.also { it.start() }
        server = started
        return "http://127.0.0.1:${started.port}"
    }

    @After
    fun stop() {
        server?.close()
    }

    /** What the server answers to [request] sent exactly as written: the status line, then everything else. */
    private fun raw(base: String, request: String): String = Socket("127.0.0.1", base.substringAfterLast(':').toInt()).use { socket ->
        socket.soTimeout = 5_000
        socket.getOutputStream().apply {
            write(request.toByteArray(Charsets.ISO_8859_1))
            flush()
        }
        String(socket.getInputStream().readBytes(), Charsets.ISO_8859_1)
    }

    @Test
    fun aPageIsServedWithNothingKeptAndTheConnectionClosed() {
        val base = serve { request ->
            assertEquals("GET", request.method)
            assertEquals("/abc/", request.path)
            assertEquals(mapOf("name" to "My App.apk", "x" to ""), request.query)
            assertTrue(request.remote.isLoopbackAddress)
            HttpResponse.html("<html>مرحبا</html>")
        }
        client.newCall(Request.Builder().url("$base/abc/?name=My%20App.apk&x").build()).execute().use { response ->
            assertEquals(200, response.code)
            assertEquals("<html>مرحبا</html>", response.body.string())
            assertEquals("text/html; charset=utf-8", response.header("Content-Type"))
            assertEquals("no-store", response.header("Cache-Control"))
            assertEquals("nosniff", response.header("X-Content-Type-Options"))
            assertEquals("close", response.header("Connection"))
        }
    }

    @Test
    fun aBodyArrivesWholeHoweverLarge() {
        val bytes = ByteArray(700_000) { (it * 7).toByte() }
        var received = ByteArray(0)
        val base = serve { request ->
            assertEquals("POST", request.method)
            assertEquals(bytes.size.toLong(), request.contentLength)
            received = request.body.readBytes()
            HttpResponse.json(200, """{"ok":true}""")
        }
        client.newCall(Request.Builder().url("$base/up").post(bytes.toRequestBody("application/octet-stream".toMediaType())).build()).execute().use { response ->
            assertEquals("""{"ok":true}""", response.body.string())
        }
        assertArrayEquals(bytes, received)
    }

    @Test
    fun aBodyLongerThanAllowedIsRefusedWithoutBeingReadOrHandled() {
        val base = serve(maxBody = 100) { HttpResponse.text(200, "taken") }
        val answer = raw(base, "POST /up HTTP/1.1\r\nHost: car\r\nContent-Length: 101\r\n\r\n")
        assertTrue(answer, answer.startsWith("HTTP/1.1 413 "))
        assertEquals(0, handled.get())
        assertTrue(raw(base, "POST /up HTTP/1.1\r\nHost: car\r\nContent-Length: -5\r\n\r\n").startsWith("HTTP/1.1 413 "))
        // A body with no length to check is not taken at all.
        assertTrue(raw(base, "POST /up HTTP/1.1\r\nHost: car\r\nTransfer-Encoding: chunked\r\n\r\n5\r\nhello\r\n0\r\n\r\n").startsWith("HTTP/1.1 411 "))
        assertEquals(0, handled.get())
    }

    @Test
    fun whatIsNotARequestIsTurnedAwayAndTheServerGoesOn() {
        val base = serve { HttpResponse.text(200, "fine") }
        assertTrue(raw(base, "hello\r\n\r\n").startsWith("HTTP/1.1 400 "))
        assertTrue(raw(base, "GET / SPDY/9\r\n\r\n").startsWith("HTTP/1.1 400 "))
        // Headers without end: cut off at a limit, not read for ever.
        assertTrue(raw(base, "GET / HTTP/1.1\r\n" + "X-Filler: ${"a".repeat(1000)}\r\n".repeat(20)).startsWith("HTTP/1.1 400 "))
        assertEquals(0, handled.get())
        client.newCall(Request.Builder().url("$base/").build()).execute().use { assertEquals("fine", it.body.string()) }
    }

    @Test
    fun aFailureInsideIsAnErrorToTheClientAndNotTheEndOfTheServer() {
        val base = serve { request -> if (request.path == "/bad") error("broken") else HttpResponse.text(200, "fine") }
        client.newCall(Request.Builder().url("$base/bad").build()).execute().use { assertEquals(500, it.code) }
        client.newCall(Request.Builder().url("$base/good").build()).execute().use { assertEquals("fine", it.body.string()) }
    }

    @Test
    fun aClientThatAsksFirstIsToldToGoOn() {
        var body = ""
        val base = serve { request ->
            body = String(request.body.readBytes())
            HttpResponse.text(200, "ok")
        }
        val answer = raw(base, "POST /up HTTP/1.1\r\nHost: car\r\nContent-Length: 5\r\nExpect: 100-continue\r\n\r\nhello")
        assertTrue(answer, answer.startsWith("HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 200 OK"))
        assertEquals("hello", body)
    }

    @Test
    fun aServerListensOnThePortItIsGivenAndATakenPortIsAnError() {
        val port = serve { HttpResponse.text(200, "first") }.substringAfterLast(':').toInt()
        // A page's port is fixed, because it is in an address people type. Two servers cannot have it at once...
        try {
            LanHttpServer(1_000, port = port) { HttpResponse.text(200, "second") }.close()
            fail("the port was taken twice")
        } catch (expected: IOException) {
            // ...which is what tells the app to fall back to a free one.
        }
        // ...but the next showing of the page gets it back as soon as the first has gone.
        server?.close()
        val again = LanHttpServer(1_000, port = port) { HttpResponse.text(200, "again") }.also { it.start() }
        server = again
        assertEquals(port, again.port)
        client.newCall(Request.Builder().url("http://127.0.0.1:$port/").build()).execute().use { assertEquals("again", it.body.string()) }
    }

    /** The whole way: the server, a session, and what a phone's browser would send. */
    @Test
    fun aPhoneGetsThePageSendsAKeyAndAnApkThroughTheRealThing() {
        val seen = object : PhoneLinkSession.Events {
            var key: String? = null
            var apk: File? = null

            override fun onKey(key: String): Boolean {
                this.key = key
                return true
            }

            override fun onApk(file: File, name: String) {
                apk = file
            }
        }
        val keys = PhoneLinkSession(PhoneLinkKind.KEY, "<html>k</html>", seen)
        val base = serve(handle = keys::handle)
        // The address is the car and the port, nothing after it.
        client.newCall(Request.Builder().url(base).build()).execute().use { assertEquals("<html>k</html>", it.body.string()) }
        client.newCall(Request.Builder().url("$base/nothere/").build()).execute().use { assertEquals(404, it.code) }
        val key = "sk-or-v1-abcdef0123456789"
        val pad = keys.pad!!
        val hidden = key.toByteArray().mapIndexed { i, b -> "%02x".format((b.toInt() xor pad[i].toInt()) and 0xFF) }.joinToString("")
        // Without the code the key is not taken; with it, in the header the page sends it in, it is.
        client.newCall(Request.Builder().url("$base/key").post(hidden.toRequestBody("text/plain".toMediaType())).build()).execute().use {
            assertEquals(403, it.code)
        }
        assertNull(seen.key)
        client.newCall(
            Request.Builder().url("$base/key").header("X-Car-Code", keys.code).post(hidden.toRequestBody("text/plain".toMediaType())).build(),
        ).execute().use { assertEquals(200, it.code) }
        assertEquals(key, seen.key)
        server?.close()

        val apks = PhoneLinkSession(PhoneLinkKind.APK, "<html>a</html>", seen, uploadDirectory = folder.root, maxApkBytes = 10_000_000)
        val second = serve(maxBody = 10_000_000, handle = apks::handle)
        val bytes = ByteArray(2_500_000) { (it % 251).toByte() }
        client.newCall(
            Request.Builder().url("$second/apk?name=app.apk").header("X-Car-Code", apks.code)
                .post(bytes.toRequestBody("application/octet-stream".toMediaType())).build(),
        ).execute().use { assertEquals(200, it.code) }
        assertArrayEquals(bytes, seen.apk!!.readBytes())
        client.newCall(Request.Builder().url("$second/status").header("X-Car-Code", apks.code).build()).execute().use {
            assertTrue(it.body.string().contains("\"state\":\"waiting\""))
        }
        assertFalse(File(folder.root, "upload.apk.part").exists())
    }
}
