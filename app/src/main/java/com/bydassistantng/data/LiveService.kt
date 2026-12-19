package com.bydassistantng.data

/**
 * Which service carries the live conversation: Google's own Live API with a Gemini key ([GEMINI], the default), or
 * OpenRouter's realtime API with an OpenRouter key and a choice of live voice models ([OPENROUTER]). Each has its own key
 * (see [SecureCredentials]); the conversation itself is the same either way.
 */
enum class LiveService { GEMINI, OPENROUTER }

object OpenRouterDefaults {
    /** The model an OpenRouter user starts on: the same Gemini Live model the app uses when it talks to Google itself. */
    const val MODEL_ID = "google/gemini-3.8-live"
}
