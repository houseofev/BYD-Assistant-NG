package com.bydassistantng.gemini

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.decodeBase64
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * The OpenRouter client's own socket code, against a server on this machine that answers as OpenRouter did on real
 * sessions. Nothing here goes to the internet (that is [OpenRouterLiveSmokeTest], which has to be asked for).
 */
class OpenRouterLiveClientTest {
    private val server = MockWebServer()
    private val client = OpenRouterLiveClient().apply {
        log = {}
        logError = { _, _ -> }
    }
    private val fromClient = LinkedBlockingQueue<JsonObject>()
    private val events = LinkedBlockingQueue<LiveEvent>()
    private var collecting: Job? = null

    @Volatile private var serverSide: WebSocket? = null

    private val instruction = GeminiContent(parts = listOf(GeminiPart(text = "Be brief.")))
    private val tools = listOf(GeminiTool(functionDeclarations = listOf(GeminiFunctionDeclaration("window", "Opens or closes a window."))))

    @Before
    fun start() {
        server.start()
        client.socketUrl = server.url("/api/alpha/realtime").toString()
    }

    @After
    fun stop() {
        collecting?.cancel()
        client.close()
        server.close()
    }

    /** The server's end of a socket: it closes when the client does, so that the server can be shut down after a test. */
    private open class ServerEnd : WebSocketListener() {
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(1000, null)
        }
    }

    /** A server that takes the settings as OpenRouter does: it answers the first `session.update` with `session.updated`. */
    private fun acceptSessions() {
        server.enqueue(
            MockResponse.Builder().webSocketUpgrade(
                object : ServerEnd() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        serverSide = webSocket
                        webSocket.send("""{"type":"session.created","session":{"id":"s"}}""")
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val frame = Json.parseToJsonElement(text).jsonObject
                        fromClient += frame
                        if (frame.type() == "session.update") webSocket.send("""{"type":"session.updated","session":{"id":"s"}}""")
                    }
                },
            ).build(),
        )
    }

    private fun connect(model: String = "google/gemini-3.8-live", key: String = "sk-or-test"): Boolean =
        runBlocking { client.connectAndSetup(key, model, instruction, tools, null, 5_000) }

    private fun listen() {
        // Unconfined: the collector is subscribed before this returns, so nothing the server sends next is missed.
        collecting = CoroutineScope(Dispatchers.Unconfined).launch { client.eventFlow.collect { events += it } }
    }

    private fun JsonObject.type() = getValue("type").jsonPrimitive.content
    private fun nextFrame(): JsonObject = fromClient.poll(5, TimeUnit.SECONDS) ?: error("the client sent nothing")
    private fun nextEvent(): LiveEvent = events.poll(5, TimeUnit.SECONDS) ?: error("no event came")
    private fun serverSends(text: String) = assertTrue(serverSide!!.send(text))

    @Test
    fun theKeyGoesInAHeaderTheModelInTheAddressAndTheSettingsFirst() {
        acceptSessions()
        assertTrue(connect(key = "sk-or-secret"))
        assertTrue(client.isOpen)
        val request = server.takeRequest()
        assertEquals("Bearer sk-or-secret", request.headers["Authorization"])
        assertEquals("google/gemini-3.8-live", request.url.queryParameter("model"))
        // The key is nowhere in the address, where logs and proxies would see it.
        assertFalse(request.url.toString().contains("sk-or-secret"))
        val first = nextFrame()
        assertEquals("session.update", first.type())
        assertEquals("Be brief.", first.getValue("session").jsonObject.getValue("instructions").jsonPrimitive.content)
    }

    @Test
    fun whatTheServerSendsReachesTheConversationInOrder() {
        acceptSessions()
        assertTrue(connect())
        listen()
        serverSends("""{"type":"response.created","response":{"id":"r"}}""")
        serverSends("""{"type":"response.output_audio_transcript.delta","delta":"Hello."}""")
        serverSends("""{"type":"response.output_audio.delta","delta":"AAAA"}""")
        serverSends("""{"type":"openrouter.session.cost"}""")
        serverSends("""{"type":"response.done","response":{"id":"r","status":"completed","output":[]}}""")
        assertEquals(LiveEvent.OutputTranscript("Hello."), nextEvent())
        assertEquals(LiveEvent.Audio("AAAA"), nextEvent())
        assertEquals(LiveEvent.TurnComplete, nextEvent())
    }

    @Test
    fun theMicrophonesAudioGoesUpAt24k() {
        acceptSessions()
        assertTrue(connect())
        assertEquals("session.update", nextFrame().type())
        // 20 ms at 16 kHz: 320 samples in, one and a half times as many out (the last waits for the sample after it).
        client.sendAudioChunk(ByteArray(640))
        val append = nextFrame()
        assertEquals("input_audio_buffer.append", append.type())
        val audio = append.getValue("audio").jsonPrimitive.content.decodeBase64()!!
        assertTrue("was ${audio.size} bytes", audio.size in 956..960)
    }

    @Test
    fun aFunctionsResultGoesBackAndOnlyAModelThatWaitsIsAskedToGoOn() {
        for ((model, expected) in listOf(
            "google/gemini-3.8-live" to listOf("conversation.item.create"),
            "openai/gpt-realtime-2.1" to listOf("conversation.item.create", "response.create"),
        )) {
            fromClient.clear()
            events.clear()
            acceptSessions()
            assertTrue(connect(model))
            assertEquals("session.update", nextFrame().type())
            listen()
            serverSends("""{"type":"response.created","response":{"id":"r"}}""")
            serverSends("""{"type":"response.function_call_arguments.done","call_id":"c1","name":"window","arguments":"{\"value\":\"open\"}"}""")
            serverSends("""{"type":"response.done","response":{"id":"r","status":"completed"}}""")
            val call = (nextEvent() as LiveEvent.ToolCall).calls.single()
            assertEquals(LiveEvent.TurnComplete, nextEvent())
            client.sendToolResponses(listOf(LiveFunctionResponse(call.id, call.name, buildJsonObject { put("status", "ok") })))
            val sent = expected.map { nextFrame().type() }
            assertEquals(model, expected, sent)
            // Nothing more: a second request to go on would make the model answer twice.
            assertEquals(null, fromClient.poll(300, TimeUnit.MILLISECONDS))
            collecting?.cancel()
        }
    }

    @Test
    fun aGreetingInTextIsSentAsAMessageToAnswer() {
        acceptSessions()
        assertTrue(connect())
        assertEquals("session.update", nextFrame().type())
        client.sendText("Good morning.")
        assertEquals("conversation.item.create", nextFrame().type())
        assertEquals("response.create", nextFrame().type())
    }

    @Test
    fun aKeyThatIsRefusedOrMayNotUseLiveVoiceIsToldApart() {
        for ((code, kind) in listOf(401 to FailureKind.API_KEY_REJECTED, 403 to FailureKind.NO_LIVE_ACCESS, 402 to FailureKind.NO_CREDIT, 429 to FailureKind.BUSY)) {
            server.enqueue(MockResponse.Builder().code(code).body("""{"error":{"code":$code}}""").build())
            assertFalse(connect())
            assertEquals("HTTP $code", kind, client.lastSetupFailure)
            assertFalse(client.lastSetupTimedOut)
            assertFalse(client.isOpen)
        }
    }

    @Test
    fun aSetupTheServerRefusesFailsAtOnceAndOneItNeverAnswersTimesOut() {
        // Refused: an error for the settings with nothing left to give up.
        server.enqueue(
            MockResponse.Builder().webSocketUpgrade(
                object : ServerEnd() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        webSocket.send("""{"type":"error","error":{"code":"invalid_session","message":"no"}}""")
                    }
                },
            ).build(),
        )
        assertFalse(connect())
        assertEquals(FailureKind.SERVER_REJECTED, client.lastSetupFailure)

        // Never answered.
        server.enqueue(MockResponse.Builder().webSocketUpgrade(ServerEnd()).build())
        assertFalse(runBlocking { client.connectAndSetup("k", "m", instruction, tools, null, 400) })
        assertTrue(client.lastSetupTimedOut)
    }

    @Test
    fun runningOutOfCreditMidConversationIsSaidAndAnOrdinaryCloseIsNot() {
        acceptSessions()
        assertTrue(connect())
        listen()
        serverSide!!.close(1008, "budget_exhausted")
        val failed = nextEvent() as LiveEvent.Failed
        assertEquals(FailureKind.NO_CREDIT, failed.kind)
        assertFalse(client.isOpen)
        collecting?.cancel()
        events.clear()

        acceptSessions()
        assertTrue(connect())
        listen()
        serverSide!!.close(1000, "idle_timeout")
        assertEquals(LiveEvent.Closed, nextEvent())
    }
}
