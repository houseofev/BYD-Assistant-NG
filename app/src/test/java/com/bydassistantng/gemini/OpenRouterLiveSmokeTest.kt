package com.bydassistantng.gemini

import com.bydassistantng.data.OpenRouterDefaults
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okio.ByteString.Companion.decodeBase64
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * A real conversation with OpenRouter, through the app's own client: it has to be asked for, because it needs a key and
 * spends a little of its credit (a cent or two). It is skipped unless `OPENROUTER_API_KEY` is set:
 *
 *     OPENROUTER_API_KEY=sk-or-... ./gradlew testDebugUnitTest --tests "*OpenRouterLiveSmokeTest*"
 *
 * `OPENROUTER_LIVE_MODEL` picks another model than the default. What it checks is what cannot be checked without the
 * real server: that the session is set up, that a request is answered by a function call with the right arguments, that
 * the result is followed by a spoken reply, and that speech sent as microphone audio is heard and answered.
 */
class OpenRouterLiveSmokeTest {
    private val key = System.getenv("OPENROUTER_API_KEY").orEmpty()
    private val model = System.getenv("OPENROUTER_LIVE_MODEL")?.takeIf { it.isNotBlank() } ?: OpenRouterDefaults.MODEL_ID
    private val notes = mutableListOf<String>()
    private val client = OpenRouterLiveClient().apply {
        log = { notes += it }
        logError = { message, error -> notes += "$message: $error" }
    }
    private val events = LinkedBlockingQueue<LiveEvent>()

    private val instruction = GeminiContent(
        parts = listOf(
            GeminiPart(
                text = "You are a concise voice assistant built into a car's head unit. Keep replies to one short sentence. " +
                    "When the user asks you to control something in the car, call the matching function.",
            ),
        ),
    )
    private val tools = listOf(
        GeminiTool(
            functionDeclarations = listOf(
                GeminiFunctionDeclaration(
                    name = "window",
                    description = "Opens or closes one of the car's windows.",
                    parameters = GeminiSchema(
                        type = "OBJECT",
                        properties = mapOf(
                            "setting" to GeminiSchema(type = "STRING", enum = listOf("driver", "passenger"), description = "Which window"),
                            "value" to GeminiSchema(type = "STRING", enum = listOf("open", "close")),
                        ),
                        required = listOf("setting", "value"),
                    ),
                ),
            ),
        ),
    )

    /** What comes until the turn completes: the calls made, and the reply's audio (24 kHz PCM). */
    private class Turn(val calls: List<GeminiFunctionCall>, val audio: ByteArray, val said: String)

    private fun awaitTurn(what: String): Turn {
        val calls = mutableListOf<GeminiFunctionCall>()
        val audio = ByteArrayOutputStream()
        val said = StringBuilder()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30)
        while (true) {
            val event = events.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
                ?: error("Nothing came for 30 s while waiting for $what. The client noted: $notes")
            when (event) {
                is LiveEvent.Audio -> audio.write(event.pcmBase64.decodeBase64()!!.toByteArray())
                is LiveEvent.OutputTranscript -> said.append(event.text)
                is LiveEvent.ToolCall -> calls += event.calls
                LiveEvent.TurnComplete -> return Turn(calls, audio.toByteArray(), said.toString())
                is LiveEvent.Failed -> error("The session failed while waiting for $what: ${event.reason} (${event.kind})")
                LiveEvent.Closed -> error("The session closed while waiting for $what. The client noted: $notes")
                else -> Unit
            }
        }
    }

    /** 24 kHz to 16 kHz, the microphone's rate, so that the client's own conversion back up is part of what is checked. */
    private fun to16k(pcm24k: ByteArray): ByteArray {
        val samples = pcm24k.size / 2
        fun sample(i: Int) = (pcm24k[i * 2].toInt() and 0xFF) or (pcm24k[i * 2 + 1].toInt() shl 8)
        val out = ByteArray(samples * 2 / 3 * 2)
        for (j in 0 until out.size / 2) {
            val at = j * 3
            val value = if (at % 2 == 0) sample(at / 2) else (sample(at / 2) + sample(minOf(at / 2 + 1, samples - 1))) / 2
            out[j * 2] = value.toByte()
            out[j * 2 + 1] = (value shr 8).toByte()
        }
        return out
    }

    @Test
    fun aRealSessionCallsAFunctionSpeaksAndHearsSpeech() {
        assumeTrue("Set OPENROUTER_API_KEY to run this against OpenRouter itself", key.isNotBlank())
        try {
            val ready = runBlocking { client.connectAndSetup(key, model, instruction, tools, null, 15_000) }
            assertTrue("The session was not set up (${client.lastSetupFailure}). The client noted: $notes", ready)
            CoroutineScope(Dispatchers.Unconfined).launch { client.eventFlow.collect { events += it } }

            // 1. A request in text is answered with a function call, handed over when its turn completes.
            client.sendText("Open the driver's window.")
            val asked = awaitTurn("the function call")
            val call = asked.calls.singleOrNull() ?: error("Expected one function call, got ${asked.calls} (said: \"${asked.said}\")")
            assertEquals("window", call.name)
            assertEquals("driver", call.args.getValue("setting").jsonPrimitive.content)
            assertEquals("open", call.args.getValue("value").jsonPrimitive.content)

            // 2. Its result is followed by a spoken reply.
            client.sendToolResponses(
                listOf(
                    LiveFunctionResponse(
                        call.id,
                        call.name,
                        buildJsonObject {
                            put("status", "ok")
                            put("note", "The driver's window is opening.")
                        },
                    ),
                ),
            )
            val confirmed = awaitTurn("the spoken confirmation")
            assertTrue("No audio in the confirmation (said: \"${confirmed.said}\")", confirmed.audio.size > 24_000)
            println("[$model] after the function: \"${confirmed.said}\" (${confirmed.audio.size / 48} ms of audio)")

            // 3. Speech sent as microphone audio is heard and answered: the model's own sentence, played back to it at the
            //    microphone's rate in 20 ms chunks, then the silence that tells the server the user has finished.
            val speech = to16k(confirmed.audio)
            speech.asList().chunked(640).forEach { chunk ->
                client.sendAudioChunk(chunk.toByteArray())
                Thread.sleep(10)
            }
            repeat(100) {
                client.sendAudioChunk(ByteArray(640))
                Thread.sleep(10)
            }
            val heard = awaitTurn("the reply to speech")
            assertTrue("No audio in the reply to speech (said: \"${heard.said}\", calls: ${heard.calls})", heard.audio.size > 9_600 || heard.calls.isNotEmpty())
            println("[$model] after speech: \"${heard.said}\" (${heard.audio.size / 48} ms of audio, ${heard.calls.size} call(s))")
        } finally {
            client.close()
        }
    }
}
