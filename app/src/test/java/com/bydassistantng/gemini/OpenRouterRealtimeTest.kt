package com.bydassistantng.gemini

import com.bydassistantng.gemini.OpenRouterSession.Out
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The OpenRouter realtime protocol as the app speaks it. The server's side of each exchange below is what real
 * sessions sent (Gemini 3.8 Live and GPT-Realtime 2.1, December 2026), cut down to the fields that are read.
 */
class OpenRouterRealtimeTest {
    private val gemini = "google/gemini-3.8-live"
    private val gpt = "openai/gpt-realtime-2.1"

    private val windowTool = GeminiTool(
        functionDeclarations = listOf(
            GeminiFunctionDeclaration(
                name = "window",
                description = "Opens or closes a window.",
                parameters = GeminiSchema(
                    type = "OBJECT",
                    properties = mapOf(
                        "setting" to GeminiSchema(type = "STRING", enum = listOf("driver", "passenger"), description = "Which window"),
                        "value" to GeminiSchema(type = "STRING"),
                    ),
                    required = listOf("setting", "value"),
                ),
            ),
            GeminiFunctionDeclaration(name = "end_conversation", description = "Ends the conversation."),
        ),
    )

    private fun session(model: String = gemini, voice: String? = null) =
        OpenRouterSession(model, "Be brief.", listOf(windowTool), voice)

    private fun OpenRouterSession.ready() = apply {
        open()
        assertEquals(listOf(Out.Ready), onServerMessage("""{"type":"session.updated","session":{}}"""))
    }

    private fun List<Out>.events() = filterIsInstance<Out.Emit>().map { it.event }
    private fun List<Out>.sent() = filterIsInstance<Out.Send>().map { it.frame }
    private fun JsonObject.type() = getValue("type").jsonPrimitive.content
    private fun JsonObject.session() = getValue("session").jsonObject

    @Test
    fun theSettingsAreSentFirstAndAskForAudioBothWaysAt24k() {
        val out = session(voice = "Kore").open()
        val update = out.sent().single()
        assertEquals("session.update", update.type())
        val s = update.session()
        assertEquals("realtime", s.getValue("type").jsonPrimitive.content)
        assertEquals("Be brief.", s.getValue("instructions").jsonPrimitive.content)
        assertEquals(listOf("audio"), s.getValue("output_modalities").jsonArray.map { it.jsonPrimitive.content })
        val audio = s.getValue("audio").jsonObject
        val input = audio.getValue("input").jsonObject
        assertEquals("audio/pcm", input.getValue("format").jsonObject.getValue("type").jsonPrimitive.content)
        assertEquals(24_000, input.getValue("format").jsonObject.getValue("rate").jsonPrimitive.content.toInt())
        assertEquals("server_vad", input.getValue("turn_detection").jsonObject.getValue("type").jsonPrimitive.content)
        val output = audio.getValue("output").jsonObject
        assertEquals(24_000, output.getValue("format").jsonObject.getValue("rate").jsonPrimitive.content.toInt())
        assertEquals("Kore", output.getValue("voice").jsonPrimitive.content)
        assertEquals("auto", s.getValue("tool_choice").jsonPrimitive.content)
    }

    @Test
    fun noVoiceAndNoTranscriptAreAskedForUnlessWanted() {
        val input = session().open().sent().single().session().getValue("audio").jsonObject
        assertFalse(input.getValue("output").jsonObject.containsKey("voice"))
        // Gemini and GPT refuse the whole setup if the user's transcript is asked for; xAI and ElevenLabs give it.
        assertFalse(input.getValue("input").jsonObject.containsKey("transcription"))
        val grok = session("x-ai/grok-voice").open().sent().single().session().getValue("audio").jsonObject
        assertEquals(JsonObject(emptyMap()), grok.getValue("input").jsonObject.getValue("transcription"))
    }

    @Test
    fun theAppsFunctionsAreWrittenTheOpenAiWay() {
        val tools = OpenRouterRealtime.functionTools(listOf(windowTool, GeminiTool(googleSearch = JsonObject(emptyMap()))))
        // Google Search is not a function: asked for here it would end the session, so it is left out.
        assertEquals(2, tools.size)
        val window = tools[0].jsonObject
        assertEquals("function", window.getValue("type").jsonPrimitive.content)
        assertEquals("window", window.getValue("name").jsonPrimitive.content)
        val parameters = window.getValue("parameters").jsonObject
        // Gemini's capitals become JSON Schema's small letters, all the way down.
        assertEquals("object", parameters.getValue("type").jsonPrimitive.content)
        val setting = parameters.getValue("properties").jsonObject.getValue("setting").jsonObject
        assertEquals("string", setting.getValue("type").jsonPrimitive.content)
        assertEquals(listOf("driver", "passenger"), setting.getValue("enum").jsonArray.map { it.jsonPrimitive.content })
        assertEquals("Which window", setting.getValue("description").jsonPrimitive.content)
        assertEquals(listOf("setting", "value"), parameters.getValue("required").jsonArray.map { it.jsonPrimitive.content })
        // A function with no arguments still gets a schema: an object with nothing in it.
        val end = tools[1].jsonObject.getValue("parameters").jsonObject
        assertEquals("object", end.getValue("type").jsonPrimitive.content)
        assertEquals(JsonObject(emptyMap()), end.getValue("properties"))
    }

    @Test
    fun theSessionIsReadyOnceTheServerHasTakenTheSettings() {
        val session = session()
        session.open()
        assertEquals(emptyList<Out>(), session.onServerMessage("""{"type":"session.created","session":{"id":"s1"}}"""))
        assertEquals(emptyList<Out>(), session.onServerMessage("""{"type":"openrouter.session.started"}"""))
        assertEquals(listOf(Out.Ready), session.onServerMessage("""{"type":"session.updated","session":{"id":"s1"}}"""))
        // Said once.
        assertEquals(emptyList<Out>(), session.onServerMessage("""{"type":"session.updated","session":{"id":"s1"}}"""))
    }

    @Test
    fun aRefusedSettingIsDroppedAndTheRestSentAgain() {
        // The refusal Gemini gave on a real session when the user's transcript was asked for.
        val refusal = """{"type":"error","error":{"type":"invalid_request_error","code":"unsupported_option","message":"session.audio.input.transcription is not supported on this realtime endpoint; the event was not applied and the session is still open.","retryable":false,"param":"session.audio.input.transcription","event_id":null}}"""
        val session = session("x-ai/grok-voice", voice = "Kore")
        session.open()
        val again = session.onServerMessage(refusal)
        val resent = again.sent().single().session().getValue("audio").jsonObject
        assertFalse(resent.getValue("input").jsonObject.containsKey("transcription"))
        // The voice was not what was refused: it stays.
        assertEquals("Kore", resent.getValue("output").jsonObject.getValue("voice").jsonPrimitive.content)
        assertEquals(listOf(Out.Ready), session.onServerMessage("""{"type":"session.updated"}"""))
    }

    @Test
    fun aRefusedVoiceIsDroppedTooAndThenThereIsNothingLeftToGiveUp() {
        val session = session(gemini, voice = "Kore")
        session.open()
        val voiceRefused = """{"type":"error","error":{"code":"unsupported_option","message":"no such voice","param":"session.audio.output.voice"}}"""
        val resent = session.onServerMessage(voiceRefused).sent().single().session().getValue("audio").jsonObject
        assertFalse(resent.getValue("output").jsonObject.containsKey("voice"))
        val refused = session.onServerMessage("""{"type":"error","error":{"code":"unsupported_option","message":"session.tools is not supported","param":"session.tools"}}""")
        assertEquals(FailureKind.SERVER_REJECTED, (refused.single() as Out.Refused).kind)
    }

    @Test
    fun anIgnoredSettingDoesNotStopTheSetupAndAnErrorAfterItIsOnlyNoted() {
        val session = session()
        session.open()
        val ignored = session.onServerMessage("""{"type":"error","error":{"code":"session_option_ignored","message":"ignored","param":"session.audio.input.format"}}""")
        assertTrue(ignored.single() is Out.Note)
        assertEquals(listOf(Out.Ready), session.onServerMessage("""{"type":"session.updated"}"""))
        assertTrue(session.onServerMessage("""{"type":"error","error":{"code":"unsupported_event","message":"not here"}}""").single() is Out.Note)
    }

    @Test
    fun aReplysSoundAndWordsAreReportedUnderEitherOfTheirNames() {
        val session = session().ready()
        session.onServerMessage("""{"type":"response.created","response":{"id":"resp_2"}}""")
        assertEquals(listOf(LiveEvent.Audio("AAAA")), session.onServerMessage("""{"type":"response.output_audio.delta","delta":"AAAA"}""").events())
        assertEquals(listOf(LiveEvent.Audio("BBBB")), session.onServerMessage("""{"type":"response.audio.delta","delta":"BBBB"}""").events())
        assertEquals(
            listOf(LiveEvent.OutputTranscript("I've opened the ")),
            session.onServerMessage("""{"type":"response.output_audio_transcript.delta","delta":"I've opened the "}""").events(),
        )
        assertEquals(
            listOf(LiveEvent.OutputTranscript("driver's window.")),
            session.onServerMessage("""{"type":"response.audio_transcript.delta","delta":"driver's window."}""").events(),
        )
        assertEquals(emptyList<LiveEvent>(), session.onServerMessage("""{"type":"response.output_audio.done"}""").events())
        assertEquals(
            listOf(LiveEvent.TurnComplete),
            session.onServerMessage("""{"type":"response.done","response":{"id":"resp_2","status":"completed","output":[]}}""").events(),
        )
        assertEquals(
            listOf(LiveEvent.InputTranscript("open the window")),
            session.onServerMessage("""{"type":"conversation.item.input_audio_transcription.completed","transcript":"open the window"}""").events(),
        )
    }

    /** What Gemini 3.8 Live sent for "Open the driver's window." */
    private fun geminiCall(session: OpenRouterSession): List<LiveEvent> = listOf(
        """{"type":"response.created","response":{"id":"resp_1"}}""",
        """{"type":"response.output_item.added","item":{"type":"function_call","name":"window","call_id":"call_93","status":"in_progress","arguments":"{\"value\":\"open\",\"setting\":\"driver\"}"}}""",
        """{"type":"response.function_call_arguments.done","call_id":"call_93","name":"window","arguments":"{\"value\":\"open\",\"setting\":\"driver\"}","item_id":"item_1","response_id":"resp_1"}""",
        """{"type":"response.output_item.done","item":{"type":"function_call","name":"window","call_id":"call_93","status":"completed","arguments":"{\"value\":\"open\",\"setting\":\"driver\"}"}}""",
        """{"type":"response.done","response":{"id":"resp_1","status":"completed","output":[{"type":"function_call","name":"window","call_id":"call_93","arguments":"{\"value\":\"open\",\"setting\":\"driver\"}"}]}}""",
        """{"type":"openrouter.session.cost"}""",
    ).flatMap { session.onServerMessage(it).events() }

    private val ok = buildJsonObject { put("status", "ok") }

    @Test
    fun aFunctionCallIsHandedOverOnceWhenItsResponseHasCompleted() {
        val session = session().ready()
        val events = geminiCall(session)
        // The call is announced three times over and listed once more in the finished response: it is made once.
        val call = (events[0] as LiveEvent.ToolCall).calls.single()
        assertEquals("window", call.name)
        assertEquals("call_93", call.id)
        assertEquals("open", call.args.getValue("value").jsonPrimitive.content)
        assertEquals("driver", call.args.getValue("setting").jsonPrimitive.content)
        // The call's turn completes after it, as it does on Gemini's own API: the spoken reply is still to come.
        assertEquals(listOf(LiveEvent.TurnComplete), events.drop(1))
    }

    @Test
    fun geminiGoesOnByItselfAfterAResultAndTheOthersAreAsked() {
        val google = session(gemini).ready()
        geminiCall(google)
        val result = google.toolResponses(listOf(LiveFunctionResponse(id = "call_93", name = "window", response = ok))).single()
        assertEquals("conversation.item.create", result.type())
        val item = result.getValue("item").jsonObject
        assertEquals("function_call_output", item.getValue("type").jsonPrimitive.content)
        assertEquals("call_93", item.getValue("call_id").jsonPrimitive.content)
        // The result travels as a JSON text.
        assertEquals("""{"status":"ok"}""", item.getValue("output").jsonPrimitive.content)

        val openAi = session(gpt).ready()
        geminiCall(openAi)
        val frames = openAi.toolResponses(listOf(LiveFunctionResponse(id = "call_93", name = "window", response = ok)))
        assertEquals(listOf("conversation.item.create", "response.create"), frames.map { it.type() })
    }

    @Test
    fun gptSpeaksAndCallsInOneResponseAndTheCallComesAfterTheWords() {
        val session = session(gpt).ready()
        val events = listOf(
            """{"type":"response.created","response":{"id":"resp_E"}}""",
            """{"type":"response.output_item.added","item":{"type":"message","status":"in_progress"}}""",
            """{"type":"response.output_audio_transcript.delta","delta":"Okay, opening the driver's window now."}""",
            """{"type":"response.output_audio.delta","delta":"AAAA"}""",
            // Announced with its name before its arguments have been written.
            """{"type":"response.output_item.added","item":{"type":"function_call","name":"window","call_id":"call_KO","status":"in_progress","arguments":""}}""",
            """{"type":"response.function_call_arguments.delta","delta":"{\"setting\""}""",
            """{"type":"response.output_audio.done"}""",
            """{"type":"response.function_call_arguments.done","call_id":"call_KO","name":"window","arguments":"{\"setting\":\"driver\",\"value\":\"open\"}","response_id":"resp_E"}""",
            """{"type":"response.done","response":{"id":"resp_E","status":"completed","output":[{"type":"message"},{"type":"function_call","name":"window","call_id":"call_KO","arguments":"{\"setting\":\"driver\",\"value\":\"open\"}"}]}}""",
        ).flatMap { session.onServerMessage(it).events() }
        assertEquals(4, events.size)
        assertTrue(events[0] is LiveEvent.OutputTranscript)
        assertTrue(events[1] is LiveEvent.Audio)
        assertEquals("driver", (events[2] as LiveEvent.ToolCall).calls.single().args.getValue("setting").jsonPrimitive.content)
        assertEquals(LiveEvent.TurnComplete, events[3])
    }

    @Test
    fun twoCallsOfOneResponseComeTogetherAndTheModelIsAskedToGoOnOnlyAfterBothResults() {
        val session = session(gpt).ready()
        val events = listOf(
            """{"type":"response.created","response":{"id":"r"}}""",
            """{"type":"response.function_call_arguments.done","call_id":"a","name":"window","arguments":"{\"setting\":\"driver\",\"value\":\"open\"}"}""",
            """{"type":"response.function_call_arguments.done","call_id":"b","name":"window","arguments":"{\"setting\":\"passenger\",\"value\":\"open\"}"}""",
            """{"type":"response.done","response":{"id":"r","status":"completed"}}""",
        ).flatMap { session.onServerMessage(it).events() }
        assertEquals(listOf("a", "b"), (events[0] as LiveEvent.ToolCall).calls.map { it.id })
        assertEquals(listOf("conversation.item.create"), session.toolResponses(listOf(LiveFunctionResponse("a", "window", ok))).map { it.type() })
        assertEquals(
            listOf("conversation.item.create", "response.create"),
            session.toolResponses(listOf(LiveFunctionResponse("b", "window", ok))).map { it.type() },
        )
    }

    @Test
    fun aCallOfAReplyTheUserTalkedOverIsDropped() {
        val session = session(gpt).ready()
        val events = listOf(
            """{"type":"response.created","response":{"id":"r"}}""",
            """{"type":"response.function_call_arguments.done","call_id":"a","name":"window","arguments":"{}"}""",
            """{"type":"input_audio_buffer.speech_started"}""",
            """{"type":"response.done","response":{"id":"r","status":"cancelled"}}""",
        ).flatMap { session.onServerMessage(it).events() }
        // No window opens after "no, wait": the interruption is reported once, then the end of that turn.
        assertEquals(listOf(LiveEvent.Interrupted, LiveEvent.TurnComplete), events)
    }

    @Test
    fun aCancelledReplyIsAnInterruptionEvenIfNoSpeechWasAnnounced() {
        val session = session().ready()
        session.onServerMessage("""{"type":"response.created","response":{"id":"r"}}""")
        assertEquals(
            listOf(LiveEvent.Interrupted, LiveEvent.TurnComplete),
            session.onServerMessage("""{"type":"response.done","response":{"id":"r","status":"cancelled"}}""").events(),
        )
    }

    @Test
    fun theUserStartingToSpeakIsOnlyNewsWhileTheModelIsAnswering() {
        val session = session().ready()
        assertEquals(emptyList<LiveEvent>(), session.onServerMessage("""{"type":"input_audio_buffer.speech_started"}""").events())
        session.onServerMessage("""{"type":"response.created","response":{"id":"r"}}""")
        assertEquals(listOf(LiveEvent.Interrupted), session.onServerMessage("""{"type":"input_audio_buffer.speech_started"}""").events())
        assertEquals(emptyList<LiveEvent>(), session.onServerMessage("""{"type":"input_audio_buffer.speech_started"}""").events())
    }

    @Test
    fun whatCannotBeReadOrIsNotKnownIsLeftAlone() {
        val session = session().ready()
        assertTrue(session.onServerMessage("not json").single() is Out.Note)
        assertEquals(emptyList<Out>(), session.onServerMessage("""{"type":"openrouter.keepalive"}"""))
        assertEquals(emptyList<Out>(), session.onServerMessage("""{"type":"something.new","delta":"x"}"""))
    }

    @Test
    fun aMessageInTextIsAnItemAndARequestToAnswer() {
        val frames = session().userText("Good morning.")
        assertEquals(listOf("conversation.item.create", "response.create"), frames.map { it.type() })
        val item = frames[0].getValue("item").jsonObject
        assertEquals("user", item.getValue("role").jsonPrimitive.content)
        val part = (item.getValue("content") as JsonArray).single().jsonObject
        assertEquals("input_text", part.getValue("type").jsonPrimitive.content)
        assertEquals("Good morning.", part.getValue("text").jsonPrimitive.content)
    }

    @Test
    fun audioGoesUpAsAnAppendWithItsBase64() {
        val frame = OpenRouterRealtime.audioAppend("QUJD")
        assertEquals("input_audio_buffer.append", frame.type())
        assertEquals(JsonPrimitive("QUJD"), frame.getValue("audio"))
    }

    @Test
    fun aRefusedConnectionSaysWhatTheUserCanDoAboutIt() {
        assertEquals(FailureKind.API_KEY_REJECTED, OpenRouterRealtime.failureForHttp(401))
        assertEquals(FailureKind.NO_CREDIT, OpenRouterRealtime.failureForHttp(402))
        assertEquals(FailureKind.NO_LIVE_ACCESS, OpenRouterRealtime.failureForHttp(403))
        assertEquals(FailureKind.BUSY, OpenRouterRealtime.failureForHttp(429))
        assertEquals(FailureKind.SERVER_REJECTED, OpenRouterRealtime.failureForHttp(404))
        assertNull(OpenRouterRealtime.failureForHttp(502))
        assertNull(OpenRouterRealtime.failureForHttp(null))
    }

    @Test
    fun aSessionThatEndedByItselfIsNotAFailureAndOneThatRanOutOfCreditIs() {
        assertNull(OpenRouterRealtime.failureForClose(1000, "idle_timeout"))
        assertNull(OpenRouterRealtime.failureForClose(1000, "max_session_duration"))
        assertNull(OpenRouterRealtime.failureForClose(1012, "server_restart"))
        assertEquals(FailureKind.NO_CREDIT, OpenRouterRealtime.failureForClose(1008, "budget_exhausted"))
        assertEquals(FailureKind.NO_LIVE_ACCESS, OpenRouterRealtime.failureForClose(1008, "access_revoked"))
        assertEquals(FailureKind.BUSY, OpenRouterRealtime.failureForClose(1008, "rate_limited"))
        assertEquals(FailureKind.SERVER_REJECTED, OpenRouterRealtime.failureForClose(1008, "client_frame_rejected"))
    }

    @Test
    fun onlyGooglesModelsCarryOnByThemselvesAndKnowGeminisVoices() {
        assertTrue(OpenRouterRealtime.continuesAfterToolResult("google/gemini-live-duplex-1"))
        assertFalse(OpenRouterRealtime.continuesAfterToolResult("x-ai/grok-voice"))
        assertTrue(OpenRouterRealtime.takesGeminiVoices(gemini))
        assertFalse(OpenRouterRealtime.takesGeminiVoices(gpt))
    }
}
