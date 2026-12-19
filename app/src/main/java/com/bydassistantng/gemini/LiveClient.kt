package com.bydassistantng.gemini

import com.bydassistantng.data.LiveService
import kotlinx.coroutines.flow.SharedFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * One live voice session with a server: what [LiveConversationController] needs of it, whichever service is behind it.
 * [GeminiLiveClient] speaks Google's Live API; [OpenRouterLiveClient] speaks OpenRouter's realtime API. Both take the
 * session as the app builds it (Gemini's content and tool types) and report it as the same [LiveEvent]s, so the
 * conversation itself does not know which one it is talking to.
 */
interface LiveClient {
    val eventFlow: SharedFlow<LiveEvent>

    /** True from the moment the server confirms the setup until the socket fails, closes or is closed. */
    val isOpen: Boolean

    /** Why the last [connectAndSetup] failed, or null if it succeeded or merely timed out. */
    val lastSetupFailure: FailureKind?
    val lastSetupTimedOut: Boolean

    /** Opens a connection to the server's host ahead of a session, so the session's own socket starts sooner. */
    fun preconnect()

    /** Opens the session and waits until the server is ready for audio, or [timeoutMs] have passed. */
    suspend fun connectAndSetup(
        apiKey: String,
        model: String,
        systemInstruction: GeminiContent,
        tools: List<GeminiTool>?,
        voiceName: String?,
        timeoutMs: Long,
    ): Boolean

    /** Microphone audio: 16-bit mono PCM at 16 kHz. */
    fun sendAudioChunk(pcm: ByteArray)

    /** A message in text, as if said: the model answers it by voice. */
    fun sendText(text: String)
    fun sendToolResponses(responses: List<LiveFunctionResponse>)
    fun close()
}

/**
 * The client of the service the user chose, behind the one [LiveClient] the conversation holds. [use] is called with the
 * setting when a session is about to be opened; a session still open on the other service is closed first.
 */
@Singleton
class LiveClientSwitch @Inject constructor(
    private val gemini: GeminiLiveClient,
    private val openRouter: OpenRouterLiveClient,
) : LiveClient {
    @Volatile var service: LiveService = LiveService.GEMINI
        private set

    private val active: LiveClient
        get() = if (service == LiveService.OPENROUTER) openRouter else gemini

    fun use(service: LiveService) {
        if (service == this.service) return
        active.close()
        this.service = service
    }

    override val eventFlow: SharedFlow<LiveEvent> get() = active.eventFlow
    override val isOpen: Boolean get() = active.isOpen
    override val lastSetupFailure: FailureKind? get() = active.lastSetupFailure
    override val lastSetupTimedOut: Boolean get() = active.lastSetupTimedOut

    override fun preconnect() = active.preconnect()

    override suspend fun connectAndSetup(
        apiKey: String,
        model: String,
        systemInstruction: GeminiContent,
        tools: List<GeminiTool>?,
        voiceName: String?,
        timeoutMs: Long,
    ): Boolean = active.connectAndSetup(apiKey, model, systemInstruction, tools, voiceName, timeoutMs)

    override fun sendAudioChunk(pcm: ByteArray) = active.sendAudioChunk(pcm)
    override fun sendText(text: String) = active.sendText(text)
    override fun sendToolResponses(responses: List<LiveFunctionResponse>) = active.sendToolResponses(responses)
    override fun close() = active.close()
}
