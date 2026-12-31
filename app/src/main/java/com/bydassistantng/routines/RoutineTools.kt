package com.bydassistantng.routines

import android.content.Context
import com.bydassistantng.R
import com.bydassistantng.data.PreferencesRepository
import com.bydassistantng.gemini.GeminiFunctionCall
import com.bydassistantng.gemini.GeminiFunctionDeclaration
import com.bydassistantng.gemini.GeminiSchema
import com.bydassistantng.gemini.SettingsPaths
import com.bydassistantng.timer.SetTimerTool
import com.bydassistantng.util.AppLanguage
import com.bydassistantng.vehicle.VehicleCommandRegistry
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

private fun JsonElement?.text(): String = (this as? JsonPrimitive)?.content?.trim().orEmpty()

private fun JsonElement?.wholeNumber(): Int? = text().toDoubleOrNull()?.takeIf { it == Math.rint(it) && Math.abs(it) < 1e9 }?.toInt()

private fun error(message: String): JsonObject = buildJsonObject {
    put("status", "error")
    put("error", message)
}

/** The function that runs one of the user's routines by its name. */
object RunRoutineTool {
    const val FUNCTION_NAME = "run_routine"

    /** [names] are the routines there are as the conversation starts; one saved during it is run by its name as well. */
    fun declarationFor(names: List<String>): GeminiFunctionDeclaration = GeminiFunctionDeclaration(
        name = FUNCTION_NAME,
        description = "Run one of the user's routines: several things done together under a name of their own. Call it when the user says a " +
            "routine's name, alone or in a sentence, in these or close words or another language, instead of calling the single functions. " +
            (if (names.isEmpty()) "There are none yet." else "The routines: ${names.joinToString(", ") { "\"$it\"" }}."),
        parameters = GeminiSchema(
            type = "OBJECT",
            properties = mapOf("name" to GeminiSchema(type = "STRING", description = "The routine's name.")),
            required = listOf("name"),
        ),
    )

    suspend fun handle(call: GeminiFunctionCall, preferences: PreferencesRepository, runner: RoutineRunner, onRunning: suspend (String) -> Unit): JsonObject {
        val routines = preferences.routines.first()
        val routine = Routines.find(routines, call.args["name"].text()) ?: return error(
            if (routines.isEmpty()) "The user has no routines yet." else "There is no such routine. The routines: ${routines.joinToString(", ") { "\"${it.name}\"" }}.",
        )
        onRunning(routine.name)
        val run = runner.runAsked(routine)
        return buildJsonObject {
            put("status", if (run.failed.size == run.results.size) "error" else "ok")
            put("done", run.results.size - run.failed.size)
            if (run.failed.isNotEmpty()) putJsonArray("not_done") { run.failed.forEach { add(it.label) } }
        }
    }
}

/** The function that saves a routine the user describes: "when I say cool it down, put the A/C on 19 and the seat ventilation on high". */
object SaveRoutineTool {
    const val FUNCTION_NAME = "save_routine"
    private val WHEN = mapOf("never" to null, "always" to EntryRule.Kind.ALWAYS, "hot_outside" to EntryRule.Kind.HOT, "cold_outside" to EntryRule.Kind.COLD)

    val declaration: GeminiFunctionDeclaration
        get() = GeminiFunctionDeclaration(
            name = FUNCTION_NAME,
            description = "Save a routine: several things to be done together from now on, whenever the user says its name. Use it when the user " +
                "asks to make, save or change a routine, or says \"when I say …, do …\" or \"when I get in, do …\". It only saves: nothing is done now. " +
                "Ask for the name if none was given. Say back briefly what was saved. To change a routine, save it whole again with replace true.",
            parameters = GeminiSchema(
                type = "OBJECT",
                properties = mapOf(
                    "name" to GeminiSchema(type = "STRING", description = "What the user will say to run it, such as \"cool it down\"."),
                    "steps" to GeminiSchema(
                        type = "ARRAY",
                        description = "What it does, in order: up to ${Routines.MAX_STEPS} steps.",
                        items = GeminiSchema(
                            type = "OBJECT",
                            properties = mapOf(
                                "what" to GeminiSchema(type = "STRING", enum = VehicleCommandRegistry.functionNames() + Routines.OTHER_FUNCTIONS, description = "The function."),
                                "setting" to GeminiSchema(type = "STRING", description = "For a control of the car: its setting, exactly as that function lists them."),
                                "value" to GeminiSchema(
                                    type = "STRING",
                                    description = "The value, as that function lists them; for media_control the action, for open_app the app's name, for navigate_to the place.",
                                ),
                                "after_seconds" to GeminiSchema(type = "INTEGER", description = "How long after the start; leave out for at once. Not for windows, the sunshade, the trunk or the screen."),
                            ),
                            required = listOf("what", "value"),
                        ),
                    ),
                    "when_getting_in" to GeminiSchema(
                        type = "STRING",
                        enum = WHEN.keys.toList(),
                        description = "Whether it also runs by itself when the driver gets in. never unless the user asked for that.",
                    ),
                    "outside_celsius" to GeminiSchema(type = "INTEGER", description = "For hot_outside: at this or above. For cold_outside: at this or below."),
                    "replace" to GeminiSchema(type = "BOOLEAN", description = "True only when the user wants the routine of that name changed."),
                ),
                required = listOf("name", "steps"),
            ),
        )

    sealed interface Request {
        data class Ok(val routine: Routine, val replace: Boolean) : Request
        data class Refused(val why: String) : Request
    }

    internal fun read(call: GeminiFunctionCall): Request {
        val steps = (call.args["steps"] as? JsonArray)?.map { item ->
            val step = item as? JsonObject ?: return Request.Refused("Each step is an object with what, setting and value.")
            val after = if (step["after_seconds"].text().isEmpty()) 0 else step["after_seconds"].wholeNumber() ?: return Request.Refused("after_seconds must be a whole number.")
            RoutineStep(step["what"].text(), step["setting"].text(), step["value"].text(), after)
        } ?: return Request.Refused("steps must be a list.")
        val word = call.args["when_getting_in"].text().ifEmpty { "never" }
        if (word !in WHEN) return Request.Refused("when_getting_in must be one of: ${WHEN.keys.joinToString(", ")}.")
        val rule = WHEN[word]?.let { kind ->
            val celsius = call.args["outside_celsius"].wholeNumber()
            if (kind != EntryRule.Kind.ALWAYS && celsius == null) return Request.Refused("Say from which outside temperature: outside_celsius.")
            EntryRule(kind, celsius ?: 0)
        }
        return Request.Ok(Routine(call.args["name"].text(), steps, rule), (call.args["replace"] as? JsonPrimitive)?.booleanOrNull == true)
    }

    /** [problem] in words the model can act on or pass on. */
    internal fun explain(problem: RoutineProblem): String = when (problem) {
        RoutineProblem.NoName -> "The routine needs a name: ask the user for one."
        RoutineProblem.NoSteps -> "The routine needs at least one step."
        RoutineProblem.TooManySteps -> "A routine has at most ${Routines.MAX_STEPS} steps."
        RoutineProblem.Full -> "There are ${Routines.MAX_ROUTINES} routines already, which is the most there can be. One can be deleted in Settings."
        RoutineProblem.NameTaken -> "There is a routine with that name already. Ask the user whether to replace it, and call again with replace true only if they agree."
        is RoutineProblem.Unknown -> "The step ${problem.step.function} ${problem.step.setting} \"${problem.step.value}\" is not possible. Use: ${problem.use}."
        is RoutineProblem.Moves -> "Windows, the sunshade, the trunk and the screen move, and somebody could be in the way: they cannot be in a routine that runs by " +
            "itself, nor wait. They can be in one the user asks for by name. Tell the user."
        is RoutineProblem.CannotWait -> "Only the car's controls and the music can wait, up to ${SetTimerTool.MAX_SECONDS / 3600} hours."
    }

    suspend fun handle(context: Context, call: GeminiFunctionCall, preferences: PreferencesRepository, onSaved: suspend (String) -> Unit): JsonObject {
        val request = when (val read = read(call)) {
            is Request.Refused -> return error(read.why)
            is Request.Ok -> read
        }
        return when (val result = preferences.saveRoutine(request.routine, replacing = request.routine.name.takeIf { request.replace })) {
            is SaveRoutineResult.Refused -> error(explain(result.problem))
            is SaveRoutineResult.Saved -> {
                val saved = Routines.find(result.routines, request.routine.name)?.name ?: request.routine.name
                onSaved(AppLanguage.string(context, R.string.routine_saved, saved))
                buildJsonObject {
                    put("status", "ok")
                    put("saved_as", saved)
                    put("note", "Saved, and nothing was done yet. The user can see, change or delete it in ${SettingsPaths.routines(context)}.")
                }
            }
        }
    }
}
