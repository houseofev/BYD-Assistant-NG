package com.bydassistantng.timer

import android.content.Context
import com.bydassistantng.R
import com.bydassistantng.gemini.GeminiFunctionCall
import com.bydassistantng.gemini.GeminiFunctionDeclaration
import com.bydassistantng.gemini.GeminiSchema
import com.bydassistantng.gemini.mediaActionText
import com.bydassistantng.media.MediaControlTool
import com.bydassistantng.util.AppLanguage
import com.bydassistantng.vehicle.CommandLookup
import com.bydassistantng.vehicle.VehicleCommand
import com.bydassistantng.vehicle.VehicleCommandRegistry
import com.bydassistantng.vehicle.VehicleParameter
import com.bydassistantng.vehicle.labelFor
import com.bydassistantng.vehicle.setting
import com.bydassistantng.vehicle.valuesText
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

private fun GeminiFunctionCall.text(name: String): String = (args[name] as? JsonPrimitive)?.content?.trim().orEmpty()

private fun GeminiFunctionCall.wholeNumber(name: String): Long? = text(name).toDoubleOrNull()?.takeIf { it == Math.rint(it) && Math.abs(it) < 1e9 }?.toLong()

private fun error(message: String): JsonObject = buildJsonObject {
    put("status", "error")
    put("error", message)
}

private fun AssistantTimers.describe(): JsonObject = buildJsonObject {
    put("status", "ok")
    putJsonArray("timers") {
        running.value.forEach { timer ->
            add(
                buildJsonObject {
                    put("timer", timer.id)
                    put("for", timer.label)
                    put("seconds_left", (remainingMs(timer) + 999) / 1000)
                },
            )
        }
    }
}

/** What a timer is to do, checked when it is set: a timer that could only fail later is refused at once, while the user is there to hear it. */
sealed interface TimerRequest {
    data class Ok(val lengthMs: Long, val work: Work) : TimerRequest

    data class Refused(val why: String) : TimerRequest

    sealed interface Work {
        data class Ring(val word: String) : Work
        data class Media(val action: String) : Work
        data class Car(val command: VehicleCommand, val function: String, val value: String) : Work
    }
}

/**
 * The function the model calls for the part of a request that is for later. "Turn the defrost on and turn it off in 20
 * seconds" is two calls: the defrost's own function now, and this one for the rest.
 */
object SetTimerTool {
    const val FUNCTION_NAME = "set_timer"
    private const val RING = "ring"
    const val MAX_SECONDS = 3 * 60 * 60L
    private const val MAX_WORD_LENGTH = 40

    /**
     * What is not done on a timer, because it moves: the glass, the blind, the boot lid and the screen. By the time a
     * timer runs out nobody may be looking, and a hand or a head can be in the way. They move only when asked for.
     */
    internal val MOVING = setOf("window", "sunshade", "trunk", "screen")

    /** The functions that may be put on a timer, those of the car only with [carLink] (vehicle control on). */
    internal fun functions(carLink: Boolean): List<String> =
        listOf(RING, MediaControlTool.FUNCTION_NAME) + VehicleCommandRegistry.functionNames(carLink).filterNot { it in MOVING }

    fun declarationFor(carLink: Boolean): GeminiFunctionDeclaration = GeminiFunctionDeclaration(
        name = FUNCTION_NAME,
        description = "Do one thing after a delay, or just ring when the time is up. Use it whenever the user wants something in a while: " +
            "\"pause the music in half an hour\", \"set a timer for 5 minutes\"" +
            (if (carLink) ", \"turn the defrost on and turn it off in 20 seconds\"" else "") + ". What is to happen now you call now, with " +
            "its own function; only the later part goes here" +
            (if (carLink) " (so that last one is ac with frontDefrost on, and then this with 20, ac, frontDefrost, off)" else "") +
            ". One call for each later thing. Once set, it runs by itself, also after the conversation has ended, for as long as the car " +
            "stays on. It takes a delay only: not a time of day, and not \"when something happens\".",
        parameters = GeminiSchema(
            type = "OBJECT",
            properties = mapOf(
                "in_seconds" to GeminiSchema(type = "INTEGER", description = "How long from now, in seconds: 1 to $MAX_SECONDS."),
                "what" to GeminiSchema(type = "STRING", enum = functions(carLink), description = "The function to call then, or $RING to only ring."),
                "setting" to GeminiSchema(type = "STRING", description = "The setting of that function, exactly as it lists them. Leave out where it has none."),
                "value" to GeminiSchema(type = "STRING", description = "The value for it, exactly as it lists them; for ${MediaControlTool.FUNCTION_NAME} the action."),
                "label" to GeminiSchema(type = "STRING", description = "For $RING: what it is for, in a word or two of the user's own, such as \"eggs\"."),
            ),
            required = listOf("in_seconds", "what"),
        ),
    )

    internal fun read(call: GeminiFunctionCall, carLink: Boolean): TimerRequest {
        val seconds = call.wholeNumber("in_seconds") ?: return TimerRequest.Refused("in_seconds must be a whole number of seconds.")
        if (seconds < 1) return TimerRequest.Refused("in_seconds must be at least 1. What is to happen now is called with its own function.")
        if (seconds > MAX_SECONDS) return TimerRequest.Refused("The longest timer is ${MAX_SECONDS / 3600} hours.")
        val lengthMs = seconds * 1000

        val what = call.text("what")
        if (what == RING) return TimerRequest.Ok(lengthMs, TimerRequest.Work.Ring(word(call.text("label"))))
        if (what == MediaControlTool.FUNCTION_NAME) {
            val action = call.text("value").lowercase()
            if (action !in MediaControlTool.actions) return TimerRequest.Refused("value must be one of: ${MediaControlTool.actions.joinToString(", ")}.")
            return TimerRequest.Ok(lengthMs, TimerRequest.Work.Media(action))
        }
        if (what in MOVING) {
            return TimerRequest.Refused(
                "Not set. Windows, the sunshade, the trunk and the screen move, so they are not put on a timer: somebody could be in the way. " +
                    "Tell the user they can ask for it when the time comes.",
            )
        }
        val command = when (val found = VehicleCommandRegistry.resolve(what, call.text("setting"), carLink)) {
            is CommandLookup.Found -> found.command
            CommandLookup.UnknownFunction -> return TimerRequest.Refused("what must be one of: ${functions(carLink).joinToString(", ")}.")
            is CommandLookup.UnknownSetting -> return TimerRequest.Refused("$what needs one of these settings: ${found.settings.joinToString(", ")}.")
        }
        if (what !in functions(carLink)) return TimerRequest.Refused("Vehicle control is switched off in Settings, so $what cannot be used.")
        val value = call.text("value")
        VehicleCommandRegistry.resolveValue(command, value) ?: return TimerRequest.Refused("value must be one of: ${command.valuesText()}.")
        return TimerRequest.Ok(lengthMs, TimerRequest.Work.Car(command, what, value))
    }

    /** What the user called the timer, as it is shown: one short line. */
    internal fun word(text: String): String =
        text.map { if (it.isISOControl() || it.isWhitespace()) ' ' else it }.joinToString("").trim().replace(Regex(" +"), " ").take(MAX_WORD_LENGTH).trim()

    fun handle(context: Context, call: GeminiFunctionCall, timers: AssistantTimers, carLink: Boolean, onSet: (label: String) -> Unit = {}): JsonObject {
        val request = when (val read = read(call, carLink)) {
            is TimerRequest.Refused -> return error(read.why)
            is TimerRequest.Ok -> read
        }
        val label = labelFor(context, request.work)
        val timed = when (val work = request.work) {
            is TimerRequest.Work.Ring -> null
            is TimerRequest.Work.Media -> TimedCall(MediaControlTool.FUNCTION_NAME, mapOf("action" to work.action))
            is TimerRequest.Work.Car -> TimedCall(work.function, mapOf("setting" to work.command.setting, "value" to work.value))
        }
        val timer = timers.set(request.lengthMs, label, timed)
            ?: return error("There are ${AssistantTimers.MAX_RUNNING} timers running already, which is the most there can be.")
        onSet(label)
        return buildJsonObject {
            put("status", "ok")
            put("timer", timer.id)
            put("runs_in_seconds", request.lengthMs / 1000)
            put("note", "Set, not done yet: it happens by itself when the time is up. Say so briefly.")
        }
    }

    private fun labelFor(context: Context, work: TimerRequest.Work): String = when (work) {
        is TimerRequest.Work.Ring -> work.word.ifEmpty { AppLanguage.string(context, R.string.timer_name) }
        is TimerRequest.Work.Media -> AppLanguage.string(context, R.string.banner_media, mediaActionText(context, work.action))
        is TimerRequest.Work.Car -> {
            val name = work.command.labelFor(AppLanguage.locale(context).language)
            val value = when {
                work.value.equals("on", ignoreCase = true) -> AppLanguage.string(context, R.string.timer_value_on)
                work.value.equals("off", ignoreCase = true) -> AppLanguage.string(context, R.string.timer_value_off)
                // A number says itself in every language. The other words are the model's own English ones, and are left out.
                work.command.parameter is VehicleParameter.Range -> work.value
                else -> null
            }
            if (value == null) name else "$name: $value"
        }
    }
}

/** The function for the timers there are: what is running, how long is left, and stopping one. */
object RunningTimersTool {
    const val FUNCTION_NAME = "running_timers"
    private const val LIST = "list"
    private const val CANCEL = "cancel"
    private const val CANCEL_ALL = "cancel_all"

    val declaration = GeminiFunctionDeclaration(
        name = FUNCTION_NAME,
        description = "The timers set with ${SetTimerTool.FUNCTION_NAME} that are still running: list them (\"how long is left?\", \"which timers " +
            "are on?\"), cancel one, or cancel them all. To change one, cancel it and set it again.",
        parameters = GeminiSchema(
            type = "OBJECT",
            properties = mapOf(
                "action" to GeminiSchema(type = "STRING", enum = listOf(LIST, CANCEL, CANCEL_ALL)),
                "timer" to GeminiSchema(type = "INTEGER", description = "For $CANCEL: the timer's number. May be left out when only one is running."),
            ),
            required = listOf("action"),
        ),
    )

    fun handle(call: GeminiFunctionCall, timers: AssistantTimers): JsonObject = when (call.text("action")) {
        LIST -> timers.describe()
        CANCEL -> {
            val asked = call.wholeNumber("timer")
            val running = timers.running.value
            val id = if (call.text("timer").isEmpty()) running.singleOrNull()?.id else asked?.toInt()
            when {
                running.isEmpty() -> error("No timer is running.")
                id == null -> JsonObject(timers.describe() + mapOf("status" to JsonPrimitive("error"), "error" to JsonPrimitive("Say which timer, by its number.")))
                timers.cancel(id) -> timers.describe()
                else -> JsonObject(timers.describe() + mapOf("status" to JsonPrimitive("error"), "error" to JsonPrimitive("Timer $id is not running.")))
            }
        }
        CANCEL_ALL -> buildJsonObject {
            put("status", "ok")
            put("cancelled", timers.cancelAll())
        }
        else -> error("action must be one of: $LIST, $CANCEL, $CANCEL_ALL.")
    }
}
