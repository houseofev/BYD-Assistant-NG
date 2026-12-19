package com.bydassistantng.gemini

import com.bydassistantng.audio.Pcm16kTo24k
import com.bydassistantng.util.AppLogger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "OpenRouterLiveClient"

/**
 * The live conversation over OpenRouter's realtime API, for someone who chose that service: the same job as
 * [GeminiLiveClient], one session at a time on a plain OkHttp WebSocket. The key travels in the `Authorization` header
 * (never in the address), and the model is the one chosen from OpenRouter's list of live models.
 *
 * This class is the socket; what is sent and what the server's events mean is [OpenRouterRealtime] and
 * [OpenRouterSession]. The microphone's 16 kHz audio is brought to 24 kHz on the way out ([Pcm16kTo24k]); replies come
 * at 24 kHz, as Gemini's own do, so nothing changes on the playing side.
 */
@Singleton
class OpenRouterLiveClient @Inject constructor() : LiveClient {
    // Changed by the tests alone, which talk to a server of their own and have no Android log to write to.
    internal var socketUrl = OpenRouterRealtime.SOCKET_URL
    internal var hostUrl = OpenRouterRealtime.HOST_URL
    internal var log: (String) -> Unit = { AppLogger.log(TAG, it) }
    internal var logError: (String, Throwable?) -> Unit = { message, error -> AppLogger.logError(TAG, message, error) }

    private val httpClient = OkHttpClient.Builder()
        .pingInterval(15, TimeUnit.SECONDS)
        .build()

    // The one protocol a WebSocket upgrade uses, so that a connection opened ahead is one the session's socket can take.
    private val preconnectClient by lazy { httpClient.newBuilder().protocols(listOf(Protocol.HTTP_1_1)).build() }

    private var webSocket: WebSocket? = null
    private var session: OpenRouterSession? = null
    private val upsampler = Pcm16kTo24k()

    // A reply's audio arrives in a burst, faster than it is played: room for it, so that none is dropped on the way in.
    private val events = MutableSharedFlow<LiveEvent>(extraBufferCapacity = 256)
    override val eventFlow: SharedFlow<LiveEvent> = events.asSharedFlow()

    // Bumped on every connect and close, so that a closed socket's late callbacks cannot reach the session after it.
    private val generation = AtomicInteger(0)

    @Volatile override var isOpen = false
        private set

    @Volatile override var lastSetupFailure: FailureKind? = null
        private set

    @Volatile override var lastSetupTimedOut = false
        private set

    /** Leaves a connection to OpenRouter in the pool, so that the next session skips the lookup and the TLS handshake. Carries no key. */
    override fun preconnect() {
        val request = Request.Builder().url(hostUrl).head().build()
        preconnectClient.newCall(request).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = Unit
            override fun onResponse(call: Call, response: Response) = response.close()
        })
    }

    override suspend fun connectAndSetup(
        apiKey: String,
        model: String,
        systemInstruction: GeminiContent,
        tools: List<GeminiTool>?,
        voiceName: String?,
        timeoutMs: Long,
    ): Boolean {
        close()
        lastSetupFailure = null
        lastSetupTimedOut = false
        val ready = CompletableDeferred<Boolean>()
        val myGeneration = generation.incrementAndGet()
        fun isCurrent() = generation.get() == myGeneration
        val startedAt = System.nanoTime()
        fun elapsedMs() = (System.nanoTime() - startedAt) / 1_000_000

        val instructions = systemInstruction.parts.mapNotNull { it.text }.joinToString("\n")
        val mySession = OpenRouterSession(model, instructions, tools, voiceName)
        session = mySession
        synchronized(upsampler) { upsampler.reset() }

        val request = Request.Builder()
            .url("$socketUrl?model=" + URLEncoder.encode(model, "UTF-8"))
            .header("Authorization", "Bearer $apiKey")
            .build()
        webSocket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(ws: WebSocket, response: Response) {
                if (!isCurrent()) return
                val functions = tools?.sumOf { it.functionDeclarations?.size ?: 0 } ?: 0
                log("Socket open, sending the session settings (model=$model, tools=$functions, voice=${voiceName ?: "default"}) [connected in ${elapsedMs()}ms]")
                deliver(ws, mySession.open(), ready, ::elapsedMs)
            }

            override fun onMessage(ws: WebSocket, text: String) {
                if (isCurrent()) deliver(ws, mySession.onServerMessage(text), ready, ::elapsedMs)
            }

            // OkHttp drops binary frames unless they are taken here; a server may send its JSON in either kind.
            override fun onMessage(ws: WebSocket, bytes: ByteString) {
                if (isCurrent()) deliver(ws, mySession.onServerMessage(bytes.utf8()), ready, ::elapsedMs)
            }

            override fun onFailure(ws: WebSocket, t: Throwable, response: Response?) {
                if (!isCurrent()) return
                logError("Socket failure (http=${response?.code})", t)
                val kind = OpenRouterRealtime.failureForHttp(response?.code) ?: ConnectionFailures.classify(t)
                if (!ready.isCompleted) lastSetupFailure = kind
                isOpen = false
                ready.complete(false)
                events.tryEmit(LiveEvent.Failed(t.message ?: "WebSocket failure", kind))
            }

            override fun onClosing(ws: WebSocket, code: Int, reason: String) {
                ws.close(1000, null)
            }

            override fun onClosed(ws: WebSocket, code: Int, reason: String) {
                if (!isCurrent()) return
                log("Socket closed: code=$code reason=$reason")
                val kind = OpenRouterRealtime.failureForClose(code, reason)
                if (!ready.isCompleted && code != 1000) lastSetupFailure = kind ?: FailureKind.OTHER
                isOpen = false
                ready.complete(false)
                // Out of credit or of access is said; anything else is a session that ended, and the conversation opens another.
                events.tryEmit(if (kind != null) LiveEvent.Failed(reason, kind) else LiveEvent.Closed)
            }
        })

        val outcome = withTimeoutOrNull(timeoutMs) { ready.await() }
        val result = outcome ?: false
        if (outcome == null && isCurrent()) lastSetupTimedOut = true
        if (isCurrent()) isOpen = result
        if (!result) log("The session was not set up within ${timeoutMs}ms (failure=$lastSetupFailure, timedOut=$lastSetupTimedOut)")
        return result
    }

    /** Does what the session asks after a message: sends, reports, and settles whether the setup worked. */
    private fun deliver(ws: WebSocket, outs: List<OpenRouterSession.Out>, ready: CompletableDeferred<Boolean>, elapsedMs: () -> Long) {
        for (out in outs) {
            when (out) {
                is OpenRouterSession.Out.Send -> send(ws, out.frame)
                is OpenRouterSession.Out.Emit -> events.tryEmit(out.event)
                OpenRouterSession.Out.Ready -> {
                    log("The server took the session settings [ready in ${elapsedMs()}ms]")
                    ready.complete(true)
                }
                is OpenRouterSession.Out.Refused -> {
                    log("The server refused the session: ${out.reason}")
                    if (!ready.isCompleted) lastSetupFailure = out.kind
                    ready.complete(false)
                }
                is OpenRouterSession.Out.Note -> log(out.text)
            }
        }
    }

    private fun send(ws: WebSocket, frame: JsonObject) {
        ws.send(frame.toString())
    }

    override fun sendAudioChunk(pcm: ByteArray) {
        val ws = webSocket ?: return
        // One stream, whichever thread a chunk comes from (the microphone's, or the one handing over held speech).
        synchronized(upsampler) {
            send(ws, OpenRouterRealtime.audioAppend(upsampler.convert(pcm).toByteString().base64()))
        }
    }

    override fun sendText(text: String) {
        val ws = webSocket ?: return
        session?.userText(text)?.forEach { send(ws, it) }
    }

    override fun sendToolResponses(responses: List<LiveFunctionResponse>) {
        val ws = webSocket ?: return
        session?.toolResponses(responses)?.forEach { send(ws, it) }
    }

    override fun close() {
        generation.incrementAndGet()
        isOpen = false
        webSocket?.close(1000, "done")
        webSocket = null
        session = null
    }
}
