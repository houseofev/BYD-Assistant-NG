package com.bydassistantng.gemini

import org.junit.Assert.assertEquals
import org.junit.Test

/** The list below is cut from what `GET /api/alpha/realtime/models` returned in December 2026: one model of each kind. */
class OpenRouterModelsTest {
    private val audioIn = """{"type":"audio","supported_inputs":{"formats":{"type":"enum","values":["audio/pcm"]}}}"""
    private val textIn = """{"type":"text","supported_inputs":{"max_context_length":{"value":131072,"unit":"token"}}}"""

    private fun audioOut(tools: Boolean) =
        """{"type":"audio","supported_parameters":{"instructions":{"type":"unknown"},"audio":{"type":"object"}""" +
            (if (tools) ""","tools":{"type":"array"},"tool_choice":{"type":"enum","values":["auto","none"]}""" else "") +
            """},"streaming":true}"""

    private fun model(id: String, name: String, inputs: String, outputs: String, vararg schemas: String) =
        """{"id":"$id","name":"$name","description":"…","created":1789709703,"input_modalities":[$inputs],"output_modalities":[$outputs],""" +
            """"endpoints":[${schemas.joinToString(",") { """{"provider_slug":"p","protocol":"x","event_schema":"$it"}""" }}]}"""

    private val list = """{"data":[""" + listOf(
        // Speaks a protocol of its own.
        model("openai/gpt-live-1.2", "OpenAI: GPT-Live 1.2", "$audioIn,$textIn", audioOut(tools = false), "gpt_live"),
        // Talks, but cannot call a function.
        model("meta/muse-realtime-voice-1.0", "Meta: Muse Realtime Voice 1.0", audioIn, audioOut(tools = false), "openai_realtime"),
        // Writes down what it hears and says nothing.
        model("elevenlabs/scribe-v3-live", "ElevenLabs: Scribe v3 Live", audioIn, """{"type":"transcription"}""", "elevenlabs_scribe"),
        // Reads a text aloud and does not listen.
        model("inworld-ai/inworld-tts-2", "Inworld AI: Inworld TTS-2", textIn, audioOut(tools = false), "inworld_tts"),
        model("x-ai/grok-voice", "xAI: Grok Voice", "$audioIn,$textIn", audioOut(tools = true) + """,{"type":"text"}""", "openai_realtime"),
        model("google/gemini-3.8-live", "Google: Gemini 3.8 Live", "$audioIn,$textIn", audioOut(tools = true), "openai_realtime"),
        // Two providers; one that speaks the app's events is enough.
        model("openai/gpt-realtime-2.1", "OpenAI: GPT Realtime 2.1", "$audioIn,$textIn", audioOut(tools = true), "azure_other", "openai_realtime"),
    ).joinToString(",") + "]}"

    @Test
    fun onlyTheModelsTheAssistantCanTalkAndActWithAreKeptByName() {
        assertEquals(
            listOf(
                LiveModel("google/gemini-3.8-live", "Google: Gemini 3.8 Live"),
                LiveModel("openai/gpt-realtime-2.1", "OpenAI: GPT Realtime 2.1"),
                LiveModel("x-ai/grok-voice", "xAI: Grok Voice"),
            ),
            OpenRouterModels.usable(list),
        )
    }

    @Test
    fun aModelWithNoNameGoesByItsIdAndOneWithNoIdIsLeftOut() {
        val unnamed = """{"data":[""" +
            model("fish-audio/realtime-1-mini", "", "$audioIn,$textIn", audioOut(tools = true), "openai_realtime") + "," +
            """{"name":"No id","input_modalities":[$audioIn],"output_modalities":[${audioOut(tools = true)}],"endpoints":[{"event_schema":"openai_realtime"}]}""" +
            "]}"
        assertEquals(listOf(LiveModel("fish-audio/realtime-1-mini", "fish-audio/realtime-1-mini")), OpenRouterModels.usable(unnamed))
    }

    @Test
    fun anAnswerThatIsNotAListGivesNoModels() {
        assertEquals(emptyList<LiveModel>(), OpenRouterModels.usable(""))
        assertEquals(emptyList<LiveModel>(), OpenRouterModels.usable("<html>502</html>"))
        assertEquals(emptyList<LiveModel>(), OpenRouterModels.usable("""{"error":{"message":"Realtime requires an API key.","code":401}}"""))
        assertEquals(emptyList<LiveModel>(), OpenRouterModels.usable("""{"data":[]}"""))
    }
}
