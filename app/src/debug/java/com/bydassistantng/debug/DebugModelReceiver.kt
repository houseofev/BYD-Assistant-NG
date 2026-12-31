package com.bydassistantng.debug

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.bydassistantng.data.AssistantLanguage
import com.bydassistantng.data.PreferencesRepository
import com.bydassistantng.data.SecureCredentials
import com.bydassistantng.gemini.GeminiClient
import com.bydassistantng.gemini.GeminiContent
import com.bydassistantng.gemini.GeminiError
import com.bydassistantng.gemini.GeminiPart
import com.bydassistantng.gemini.GeminiRequest
import com.bydassistantng.gemini.GeminiResult
import com.bydassistantng.gemini.LiveEvent
import com.bydassistantng.gemini.LiveFunctionResponse
import com.bydassistantng.data.LiveService
import com.bydassistantng.gemini.GeminiFunctionCall
import com.bydassistantng.gemini.OpenRouterLiveClient
import com.bydassistantng.gemini.assistantTools
import com.bydassistantng.gemini.voiceAssistantSystemPrompt
import com.bydassistantng.util.AppLogger
import com.bydassistantng.vehicle.EnergyStatus
import com.bydassistantng.vehicle.OpeningsStatus
import com.bydassistantng.vehicle.ReadCarTool
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.android.EntryPointAccessors
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** The classic (request/response) path's model, as in ConversationController. */
private const val CLASSIC_MODEL = "gemini-3.6-flash"

@EntryPoint
@InstallIn(SingletonComponent::class)
internal interface ModelCheckEntryPoint {
    fun credentials(): SecureCredentials
    fun openRouter(): OpenRouterLiveClient
    fun preferences(): PreferencesRepository
}

/**
 * DEBUG BUILDS ONLY. Sends each utterance as text to the same model, with the same system prompt and the same tool
 * declarations the assistant uses with the vehicle link armed, and logs which function it called ("ModelCheck: …").
 * Nothing is dispatched: it only shows how the model reads the declarations.
 *
 * With `--ez live true` it asks the live model chosen for OpenRouter instead, in one session with that service's saved key: that also
 * shows whether the service takes the declarations at all.
 *
 * `adb shell am broadcast -a com.bydassistantng.debug.MODEL_CHECK -n <pkg>/com.bydassistantng.debug.DebugModelReceiver --es utterances '["turn on the driver seat heating"]'`
 */
class DebugModelReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val utterances = runCatching {
            Json.parseToJsonElement(intent.getStringExtra("utterances") ?: "[]").jsonArray.map { it.jsonPrimitive.content }
        }.getOrNull() ?: return
        val app = context.applicationContext
        if (intent.getBooleanExtra("live", false)) {
            Thread { runBlocking { checkLive(app, utterances) } }.start()
            return
        }
        // No goAsync(): a receiver left pending for a minute is killed as unresponsive, and this runs for minutes.
        // The app process stays alive as the host of the accessibility service.
        Thread {
            val key = runBlocking { EntryPointAccessors.fromApplication(app, ModelCheckEntryPoint::class.java).credentials().getApiKey() }
            if (key.isNullOrBlank()) {
                AppLogger.log("ModelCheck", "no API key configured")
                return@Thread
            }
            val client = GeminiClient()
            val tools = assistantTools(vehicleControlEnabled = true, conversation = true)
            val system = GeminiContent(parts = listOf(GeminiPart(text = voiceAssistantSystemPrompt(AssistantLanguage.AUTO, conversation = true))))
            for (text in utterances) {
                val request = GeminiRequest(
                    contents = listOf(GeminiContent(role = "user", parts = listOf(GeminiPart(text = text)))),
                    systemInstruction = system,
                    tools = tools,
                )
                // The key's rate limit is small: one request every few seconds, and a pause-and-retry when it is hit.
                var outcome = runBlocking { client.generateContent(key, CLASSIC_MODEL, request) }
                var retries = 0
                while (outcome is GeminiResult.Failure && outcome.error == GeminiError.RATE_LIMITED && retries < 3) {
                    retries++
                    Thread.sleep(40_000)
                    outcome = runBlocking { client.generateContent(key, CLASSIC_MODEL, request) }
                }
                val answer = when (val result = outcome) {
                    is GeminiResult.Failure -> "FAILED ${result.error} ${result.serverMessage ?: result.detail?.take(200)}"
                    is GeminiResult.Success -> result.content.parts.joinToString(" | ") { part ->
                        part.functionCall?.let { "${it.name}(${it.args})" } ?: ("text: " + part.text.orEmpty().take(120))
                    }
                }
                AppLogger.log("ModelCheck", "\"$text\" -> $answer")
                Thread.sleep(12_000)
            }
        }.start()
    }

    private fun pretend(call: GeminiFunctionCall): JsonObject = when (ReadCarTool.what(call).takeIf { call.name == ReadCarTool.FUNCTION_NAME }) {
        ReadCarTool.What.BATTERY_AND_RANGE -> EnergyStatus.report(EnergyStatus(electricRangeKm = 212))
        ReadCarTool.What.DOORS_AND_WINDOWS -> OpeningsStatus.report(OpeningsStatus(mapOf(OpeningsStatus.DRIVER_DOOR to false), mapOf("rear_left" to 40)))
        else -> buildJsonObject { put("status", "ok") }
    }

    private suspend fun checkLive(app: Context, utterances: List<String>) = coroutineScope {
        val entry = EntryPointAccessors.fromApplication(app, ModelCheckEntryPoint::class.java)
        val key = entry.credentials().getApiKey(LiveService.OPENROUTER)
        if (key.isNullOrBlank()) return@coroutineScope AppLogger.log("ModelCheck", "no OpenRouter key saved")
        val client = entry.openRouter()
        val tools = assistantTools(vehicleControlEnabled = true, conversation = true, timers = true, routines = listOf("Cool it down", "Good night"))
        val system = GeminiContent(parts = listOf(GeminiPart(text = voiceAssistantSystemPrompt(AssistantLanguage.AUTO, conversation = true, timers = true))))
        val model = entry.preferences().openRouterModel.first()
        val ready = client.connectAndSetup(key, model, system, tools, null, 20_000)
        AppLogger.log("ModelCheck", "live session with $model: ${if (ready) "accepted" else "REFUSED ${client.lastSetupFailure}"}")
        if (!ready) return@coroutineScope
        for (text in utterances) {
            val heard = StringBuilder()
            val quiet = Channel<Unit>(Channel.CONFLATED)
            val listening = launch(start = CoroutineStart.UNDISPATCHED) {
                client.eventFlow.collect { event ->
                    when (event) {
                        is LiveEvent.ToolCall -> {
                            event.calls.forEach { AppLogger.log("ModelCheck", "\"$text\" -> ${it.name}(${it.args})") }
                            // Nothing is done: the model is only told that it was. A reading is answered as by a car that does not
                            // report it, which the model must say and not make up for.
                            client.sendToolResponses(event.calls.map { LiveFunctionResponse(it.id, it.name, pretend(it)) })
                        }
                        is LiveEvent.OutputTranscript -> heard.append(event.text)
                        is LiveEvent.Failed -> AppLogger.log("ModelCheck", "failed: ${event.reason}")
                        else -> Unit
                    }
                    quiet.trySend(Unit)
                }
            }
            client.sendText(text)
            // Until nothing has come for a while: an answer after a call is a turn of its own.
            withTimeoutOrNull(12_000) { quiet.receive() }
            while (withTimeoutOrNull(3_500) { quiet.receive() } != null) Unit
            listening.cancel()
            AppLogger.log("ModelCheck", "\"$text\" said: $heard")
        }
        client.close()
    }
}
