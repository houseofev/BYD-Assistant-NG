package com.bydassistantng.gemini

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject

/**
 * The wire format of OpenRouter's realtime API (`wss://openrouter.ai/api/alpha/realtime?model=...`, in alpha): the
 * OpenAI Realtime events, which OpenRouter relays to OpenAI and translates for the other providers (Gemini Live among
 * them). This file is the messages only, with nothing of Android or of sockets in it, so it can be tested as it is:
 * [OpenRouterRealtime] builds what the app sends, [OpenRouterSession] follows one session's events and turns them into
 * the [LiveEvent]s the conversation understands. [OpenRouterLiveClient] is the socket around them.
 *
 * What is written here about how the server behaves was observed on real sessions (Gemini 3.8 Live and GPT-Realtime 2.1)
 * as well as read in OpenRouter's documentation; where the two differed, the note says which is which.
 */
object OpenRouterRealtime {
    const val SOCKET_URL = "wss://openrouter.ai/api/alpha/realtime"
    const val MODELS_URL = "https://openrouter.ai/api/alpha/realtime/models"
    const val HOST_URL = "https://openrouter.ai/"

    /** Both ways. Every live model takes 24 kHz in (some take nothing else) and they all answer in it. */
    const val AUDIO_RATE = 24_000

    /**
     * Google's Live models carry on by themselves once a function's result is in; every other model waits to be asked
     * with `response.create` (OpenRouter's documentation, and seen on both families).
     */
    fun continuesAfterToolResult(model: String): Boolean = model.startsWith("google/")

    /**
     * The models that will also send back what the user said, when asked without naming a transcription model (xAI and
     * ElevenLabs, by the documentation). The others refuse the whole setup if it is asked for; a refusal is retried
     * without it either way (see [OpenRouterSession]).
     */
    fun transcribesCaller(model: String): Boolean = model.startsWith("x-ai/") || model.startsWith("elevenlabs/")

    /** The voice setting lists Gemini's voices, which only Google's models know; any other model keeps its own voice. */
    fun takesGeminiVoices(model: String): Boolean = model.startsWith("google/")

    /** The session as the app wants it: sent first, before any audio (Gemini Live takes its settings only once). */
    fun sessionUpdate(instructions: String, tools: List<GeminiTool>?, voice: String?, callerTranscript: Boolean): JsonObject = buildJsonObject {
        put("type", "session.update")
        putJsonObject("session") {
            put("type", "realtime")
            put("instructions", instructions)
            putJsonArray("output_modalities") { add(JsonPrimitive("audio")) }
            putJsonObject("audio") {
                putJsonObject("input") {
                    putJsonObject("format") {
                        put("type", "audio/pcm")
                        put("rate", AUDIO_RATE)
                    }
                    // The server decides when the user has finished, as Gemini's own API does: the app sends silence after
                    // the last word so that it can.
                    putJsonObject("turn_detection") { put("type", "server_vad") }
                    if (callerTranscript) putJsonObject("transcription") {}
                }
                putJsonObject("output") {
                    putJsonObject("format") {
                        put("type", "audio/pcm")
                        put("rate", AUDIO_RATE)
                    }
                    if (voice != null) put("voice", voice)
                }
            }
            val functions = functionTools(tools)
            if (functions.isNotEmpty()) {
                put("tools", functions)
                put("tool_choice", "auto")
            }
        }
    }

    /**
     * The app's functions, written the OpenAI way. Only functions go: a tool the provider would run itself (Google
     * Search) ends an OpenRouter session, so it is left out here whatever the caller passed.
     */
    fun functionTools(tools: List<GeminiTool>?): JsonArray = buildJsonArray {
        tools.orEmpty().flatMap { it.functionDeclarations.orEmpty() }.forEach { function ->
            add(
                buildJsonObject {
                    put("type", "function")
                    put("name", function.name)
                    put("description", function.description)
                    put("parameters", function.parameters?.let(::jsonSchema) ?: NO_PARAMETERS)
                },
            )
        }
    }

    /** Gemini writes a schema's types in capitals (`OBJECT`, `STRING`); JSON Schema, which this API takes, in small letters. */
    fun jsonSchema(schema: GeminiSchema): JsonObject = buildJsonObject {
        put("type", schema.type.lowercase())
        schema.description?.let { put("description", it) }
        schema.enum?.let { values -> putJsonArray("enum") { values.forEach { add(JsonPrimitive(it)) } } }
        schema.properties?.let { properties ->
            putJsonObject("properties") { properties.forEach { (name, property) -> put(name, jsonSchema(property)) } }
        }
        schema.items?.let { put("items", jsonSchema(it)) }
        schema.required?.let { names -> putJsonArray("required") { names.forEach { add(JsonPrimitive(it)) } } }
    }

    private val NO_PARAMETERS: JsonObject = buildJsonObject {
        put("type", "object")
        putJsonObject("properties") {}
    }

    fun audioAppend(pcmBase64: String): JsonObject = buildJsonObject {
        put("type", "input_audio_buffer.append")
        put("audio", pcmBase64)
    }

    /** A message in text, as if the user had said it. */
    fun userText(text: String): JsonObject = buildJsonObject {
        put("type", "conversation.item.create")
        putJsonObject("item") {
            put("type", "message")
            put("role", "user")
            putJsonArray("content") {
                add(
                    buildJsonObject {
                        put("type", "input_text")
                        put("text", text)
                    },
                )
            }
        }
    }

    /** What a function answered, for the call the model made as [callId]. The result travels as a JSON text. */
    fun functionOutput(callId: String, result: JsonObject): JsonObject = buildJsonObject {
        put("type", "conversation.item.create")
        putJsonObject("item") {
            put("type", "function_call_output")
            put("call_id", callId)
            put("output", result.toString())
        }
    }

    val RESPONSE_CREATE: JsonObject = buildJsonObject { put("type", "response.create") }

    /** What an HTTP answer to the connection attempt means, where OpenRouter gives it a meaning of its own; null otherwise. */
    fun failureForHttp(code: Int?): FailureKind? = when (code) {
        401 -> FailureKind.API_KEY_REJECTED
        402 -> FailureKind.NO_CREDIT
        // The key is good but may not use realtime (no access yet, or a workspace rule that realtime cannot honour).
        403 -> FailureKind.NO_LIVE_ACCESS
        429 -> FailureKind.BUSY
        400, 404 -> FailureKind.SERVER_REJECTED
        else -> null
    }

    /**
     * Why OpenRouter closed a session, when it is something the user has to know about; null for the closes a conversation
     * simply reconnects after (the 30-minute and the idle limits, a restart on their side, a provider that dropped out).
     */
    fun failureForClose(code: Int, reason: String): FailureKind? = when {
        reason.contains("budget_exhausted", ignoreCase = true) -> FailureKind.NO_CREDIT
        reason.contains("access_revoked", ignoreCase = true) -> FailureKind.NO_LIVE_ACCESS
        reason.contains("rate_limited", ignoreCase = true) || reason.contains("session_limit_reached", ignoreCase = true) -> FailureKind.BUSY
        // A frame of ours that the server would not take: nothing a new session would change.
        reason.contains("client_frame_rejected", ignoreCase = true) -> FailureKind.SERVER_REJECTED
        else -> null
    }
}

/**
 * One session's events, in the order the server sends them, and what the app owes it in return. Not a socket: it is
 * given each message and answers with what to send, what to report and whether the session is ready, so the whole
 * exchange can be played through in a test.
 *
 * How a function call goes, as seen on real sessions: the model's response carries the call (GPT-Realtime speaks a
 * sentence in the same response first; Gemini only calls) and ends with `response.done`. The calls are handed to the
 * app then, all of one response together and only if it completed: a response the user talked over ends as `cancelled`,
 * and its calls are dropped, so a window does not open after "no, wait". The results go back as items; Gemini then
 * answers by itself, the others after `response.create` ([OpenRouterRealtime.continuesAfterToolResult]).
 */
internal class OpenRouterSession(
    private val model: String,
    private val instructions: String,
    private val tools: List<GeminiTool>?,
    voice: String?,
) {
    sealed interface Out {
        /** Send this to the server. */
        data class Send(val frame: JsonObject) : Out

        /** Report this to the conversation. */
        data class Emit(val event: LiveEvent) : Out

        /** The server has taken the session's settings: audio may go. */
        data object Ready : Out

        /** The server will not have this session: the setup has failed, and why. */
        data class Refused(val kind: FailureKind, val reason: String) : Out

        /** For the log. */
        data class Note(val text: String) : Out
    }

    private var voice: String? = voice
    private var callerTranscript = OpenRouterRealtime.transcribesCaller(model)
    private var ready = false
    private var responseActive = false
    private var interruptionReported = false

    // The calls of the response in progress, in the order they came, by call id.
    private val calls = LinkedHashMap<String, GeminiFunctionCall>()

    // Calls handed to the app whose results have not come back yet.
    private val unanswered = HashSet<String>()

    private fun update() = OpenRouterRealtime.sessionUpdate(instructions, tools, voice, callerTranscript)

    /** The socket is open: the settings go first. */
    @Synchronized
    fun open(): List<Out> = listOf(Out.Send(update()))

    @Synchronized
    fun onServerMessage(text: String): List<Out> {
        val message = try {
            JSON.parseToJsonElement(text) as? JsonObject
        } catch (_: Exception) {
            null
        } ?: return listOf(Out.Note("A message from the server could not be read"))
        return when (val type = message.text("type")) {
            "session.updated" -> if (ready) emptyList() else listOf(Out.Ready).also { ready = true }
            "error" -> onError(message["error"] as? JsonObject)
            "response.created" -> {
                responseActive = true
                interruptionReported = false
                calls.clear()
                emptyList()
            }
            // The second name of each pair is the one the API used before it left beta; some providers still send it.
            "response.output_audio.delta", "response.audio.delta" ->
                message.text("delta")?.takeIf { it.isNotEmpty() }?.let { listOf(Out.Emit(LiveEvent.Audio(it))) }.orEmpty()
            "response.output_audio_transcript.delta", "response.audio_transcript.delta" ->
                message.text("delta")?.takeIf { it.isNotEmpty() }?.let { listOf(Out.Emit(LiveEvent.OutputTranscript(it))) }.orEmpty()
            "conversation.item.input_audio_transcription.completed" ->
                message.text("transcript")?.takeIf { it.isNotBlank() }?.let { listOf(Out.Emit(LiveEvent.InputTranscript(it))) }.orEmpty()
            "response.function_call_arguments.done" -> {
                noteCall(message.text("call_id"), message.text("name"), message.text("arguments"))
                emptyList()
            }
            "response.output_item.added", "response.output_item.done" -> {
                noteCallItem(message["item"] as? JsonObject, complete = type == "response.output_item.done")
                emptyList()
            }
            "response.done" -> onResponseDone(message["response"] as? JsonObject)
            // The user started speaking. Only news while the model is answering: that reply is over.
            "input_audio_buffer.speech_started" ->
                if (responseActive && !interruptionReported) {
                    interruptionReported = true
                    listOf(Out.Emit(LiveEvent.Interrupted))
                } else {
                    emptyList()
                }
            "openrouter.tool_call.cancelled" -> listOf(Out.Note("The server cancelled a function call it had made"))
            else -> emptyList()
        }
    }

    private fun onError(error: JsonObject?): List<Out> {
        val code = error?.text("code").orEmpty()
        val reason = error?.text("message") ?: "The server reported an error"
        val param = error?.text("param").orEmpty()
        if (ready) return listOf(Out.Note("Server error ($code): $reason"))
        return when (code) {
            // A setting the model does not have was left out and the rest applied: the session goes on.
            "session_option_ignored" -> listOf(Out.Note("The server ignored a setting ($param)"))
            // The settings were refused as a whole because of one of them. The two the app can do without are dropped,
            // the one the server names first, and the settings sent again; with neither left there is nothing to give up.
            "unsupported_option", "unpriced_option", "unknown_parameter" -> {
                val dropped = when {
                    callerTranscript && (param.contains("transcription") || voice == null || !param.contains("voice")) -> {
                        callerTranscript = false
                        "the user's transcript"
                    }
                    voice != null -> {
                        voice = null
                        "the voice"
                    }
                    else -> null
                }
                if (dropped == null) {
                    listOf(Out.Refused(FailureKind.SERVER_REJECTED, reason))
                } else {
                    listOf(Out.Note("The server refused the settings ($param) — sending them again without $dropped"), Out.Send(update()))
                }
            }
            else -> listOf(Out.Refused(FailureKind.SERVER_REJECTED, reason))
        }
    }

    private fun noteCallItem(item: JsonObject?, complete: Boolean) {
        if (item == null || item.text("type") != "function_call") return
        // An item that is only announced has its name already but, on some models, not all of its arguments.
        noteCall(item.text("call_id"), item.text("name"), if (complete) item.text("arguments") else null)
    }

    private fun noteCall(callId: String?, name: String?, arguments: String?) {
        if (callId.isNullOrEmpty()) return
        val known = calls[callId]
        val callName = name?.takeIf { it.isNotEmpty() } ?: known?.name ?: return
        val args = arguments?.let(::parseArguments) ?: known?.args ?: JsonObject(emptyMap())
        calls[callId] = GeminiFunctionCall(name = callName, args = args, id = callId)
    }

    private fun parseArguments(arguments: String): JsonObject? = try {
        JSON.parseToJsonElement(arguments.ifBlank { "{}" }) as? JsonObject
    } catch (_: Exception) {
        null
    }

    private fun onResponseDone(response: JsonObject?): List<Out> {
        responseActive = false
        // The finished response lists its calls too: a call whose own event was missed is still made.
        (response?.get("output") as? JsonArray)?.forEach { noteCallItem(it as? JsonObject, complete = true) }
        val out = mutableListOf<Out>()
        when (val status = response?.text("status")) {
            "cancelled" -> {
                if (calls.isNotEmpty()) out += Out.Note("Dropped ${calls.size} function call(s) of a reply the user talked over")
                calls.clear()
                if (!interruptionReported) out += Out.Emit(LiveEvent.Interrupted)
            }
            "failed", "incomplete" -> {
                calls.clear()
                out += Out.Note("The reply ended as $status")
            }
            else -> if (calls.isNotEmpty()) {
                unanswered += calls.keys
                out += Out.Emit(LiveEvent.ToolCall(calls.values.toList()))
                calls.clear()
            }
        }
        interruptionReported = false
        out += Out.Emit(LiveEvent.TurnComplete)
        return out
    }

    /** What to send for the results of the calls the app was handed: each result, then the request to go on where one is needed. */
    @Synchronized
    fun toolResponses(responses: List<LiveFunctionResponse>): List<JsonObject> {
        val frames = responses.mapNotNull { response ->
            val callId = response.id ?: return@mapNotNull null
            unanswered -= callId
            OpenRouterRealtime.functionOutput(callId, response.response)
        }
        if (frames.isEmpty()) return frames
        // Asked once, after the last result of the response, and not while the model is already answering something newer.
        val askToGoOn = !OpenRouterRealtime.continuesAfterToolResult(model) && unanswered.isEmpty() && !responseActive
        return if (askToGoOn) frames + OpenRouterRealtime.RESPONSE_CREATE else frames
    }

    /** A message in text for the model to answer by voice. */
    fun userText(text: String): List<JsonObject> = listOf(OpenRouterRealtime.userText(text), OpenRouterRealtime.RESPONSE_CREATE)

    private fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private companion object {
        val JSON = Json { ignoreUnknownKeys = true }
    }
}
