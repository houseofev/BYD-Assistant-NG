package com.bydassistantng.gemini

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/** A live model as OpenRouter lists it: the id a session is opened with, and the name the screens show. */
data class LiveModel(val id: String, val name: String)

object OpenRouterModels {
    private val json = Json { ignoreUnknownKeys = true }

    /**
     * The models of OpenRouter's list of realtime models (`GET /api/alpha/realtime/models`) that this app can hold a
     * conversation with, by name. The list has more in it than that (speech-to-text and text-to-speech models, and models
     * that speak a protocol of their own), so a model is kept only if all of these are true, each read from the list
     * itself and not from a table of names kept here:
     *
     * - it has an endpoint that speaks the events this app speaks (`event_schema` is `openai_realtime`);
     * - it listens (an `audio` input) and it answers aloud (an `audio` output);
     * - that audio output takes `tools`: without function calls the assistant could talk but not operate the car,
     *   open an app or navigate.
     */
    fun usable(listJson: String): List<LiveModel> {
        val root = try {
            json.parseToJsonElement(listJson)
        } catch (_: Exception) {
            return emptyList()
        }
        val entries = (root as? JsonObject)?.get("data") as? JsonArray ?: return emptyList()
        return entries.mapNotNull { entry ->
            val model = entry as? JsonObject ?: return@mapNotNull null
            val id = model.text("id")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val speaksOurEvents = model.objects("endpoints").any { it.text("event_schema") == EVENT_SCHEMA }
            val listens = model.objects("input_modalities").any { it.text("type") == "audio" }
            val audioOut = model.objects("output_modalities").firstOrNull { it.text("type") == "audio" }
            val callsFunctions = (audioOut?.get("supported_parameters") as? JsonObject)?.containsKey("tools") == true
            if (speaksOurEvents && listens && callsFunctions) LiveModel(id, model.text("name")?.takeIf { it.isNotBlank() } ?: id) else null
        }.sortedBy { it.name.lowercase() }
    }

    private fun JsonObject.text(name: String): String? = (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.content
    private fun JsonObject.objects(name: String): List<JsonObject> = (this[name] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()

    private const val EVENT_SCHEMA = "openai_realtime"
}

/** What asking OpenRouter for its live models came to. */
sealed interface LiveModelsResult {
    data class Loaded(val models: List<LiveModel>) : LiveModelsResult
    data class Failed(val kind: FailureKind) : LiveModelsResult
}

/** Asks OpenRouter which live models the user's key may use. The list is per key, so there is none without one. */
@Singleton
class OpenRouterCatalog @Inject constructor() {
    // Changed by the tests alone.
    internal var modelsUrl = OpenRouterRealtime.MODELS_URL

    private val httpClient = OkHttpClient.Builder().callTimeout(20, TimeUnit.SECONDS).build()

    suspend fun liveModels(apiKey: String): LiveModelsResult = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(modelsUrl).header("Authorization", "Bearer $apiKey").build()
        try {
            httpClient.newCall(request).execute().use { response ->
                if (response.isSuccessful) {
                    LiveModelsResult.Loaded(OpenRouterModels.usable(response.body.string()))
                } else {
                    LiveModelsResult.Failed(OpenRouterRealtime.failureForHttp(response.code) ?: FailureKind.OTHER)
                }
            }
        } catch (e: IOException) {
            LiveModelsResult.Failed(ConnectionFailures.classify(e))
        }
    }
}
