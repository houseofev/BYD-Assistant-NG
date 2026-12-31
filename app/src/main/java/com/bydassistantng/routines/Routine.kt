package com.bydassistantng.routines

import com.bydassistantng.apps.AppLauncherTool
import com.bydassistantng.media.MediaControlTool
import com.bydassistantng.navigation.NavigationTool
import com.bydassistantng.timer.SetTimerTool
import com.bydassistantng.vehicle.CommandLookup
import com.bydassistantng.vehicle.VehicleCommand
import com.bydassistantng.vehicle.VehicleCommandRegistry
import com.bydassistantng.vehicle.VehicleParameter
import com.bydassistantng.vehicle.setting
import com.bydassistantng.vehicle.valuesText
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json

/** One thing a routine does: a function the assistant could call, and how long after the start it is done. */
@Serializable
data class RoutineStep(
    /** The function's name: a control of the car (`ac`, `seat`, …), the music, opening an app or going somewhere. */
    val function: String,
    /** The control's setting; empty for the functions that have none. */
    val setting: String = "",
    /** The value for it, the music's action, the app's name or the destination. */
    val value: String = "",
    val afterSeconds: Int = 0,
)

/** When a routine runs by itself: as the driver gets in, always or only when it is hot or cold outside. */
@Serializable
data class EntryRule(val kind: Kind, val celsius: Int = 0) {
    @Serializable
    enum class Kind {
        ALWAYS,

        /** At [celsius] or above, outside the car. */
        HOT,

        /** At [celsius] or below. */
        COLD,
    }

    val needsTemperature: Boolean get() = kind != Kind.ALWAYS

    /** Whether it applies at [outside] degrees Celsius. A temperature that could not be read (null) is not guessed at. */
    fun applies(outside: Int?): Boolean = when (kind) {
        Kind.ALWAYS -> true
        Kind.HOT -> outside != null && outside >= celsius
        Kind.COLD -> outside != null && outside <= celsius
    }
}

/** Several things done with one phrase or one touch, under a name of the user's own. */
@Serializable
data class Routine(val name: String, val steps: List<RoutineStep>, val entry: EntryRule? = null)

/** Why a routine, or a step of one, cannot be kept as it is. */
sealed interface RoutineProblem {
    data object NoName : RoutineProblem
    data object NoSteps : RoutineProblem
    data object TooManySteps : RoutineProblem

    /** There are [Routines.MAX_ROUTINES] already. */
    data object Full : RoutineProblem

    /** Another routine has that name. */
    data object NameTaken : RoutineProblem

    /** Not a function a routine can use, or a setting or value it does not have; [use] is what there is instead. */
    data class Unknown(val step: RoutineStep, val use: String) : RoutineProblem

    /** Something that moves, in a routine that runs by itself or after a while, when nobody may be looking. */
    data class Moves(val step: RoutineStep) : RoutineProblem

    /** Only the car's controls and the music can wait. */
    data class CannotWait(val step: RoutineStep) : RoutineProblem
}

sealed interface SaveRoutineResult {
    data class Saved(val routines: List<Routine>) : SaveRoutineResult
    data class Refused(val problem: RoutineProblem) : SaveRoutineResult
}

/** The rules of the routines: what may be in one, how many there may be, which name is which, and how they are stored. */
object Routines {
    const val MAX_ROUTINES = 10
    const val MAX_STEPS = 12
    const val MAX_NAME_CHARS = 40
    private const val MAX_VALUE_CHARS = 200
    const val MAX_AFTER_SECONDS = SetTimerTool.MAX_SECONDS.toInt()

    /** The outside temperatures a rule may name. */
    val CELSIUS = -20..50

    /** The functions besides the car's own controls that a routine can use. */
    val OTHER_FUNCTIONS = listOf(MediaControlTool.FUNCTION_NAME, AppLauncherTool.FUNCTION_NAME, NavigationTool.FUNCTION_NAME)

    private val json = Json { ignoreUnknownKeys = true }
    private val serializer = ListSerializer(Routine.serializer())

    /** The stored list; nothing (or something unreadable) is no routines. */
    fun decode(raw: String?): List<Routine> = raw?.let { runCatching { json.decodeFromString(serializer, it) }.getOrNull() }.orEmpty()

    fun encode(routines: List<Routine>): String = json.encodeToString(serializer, routines)

    fun sameName(a: String, b: String): Boolean = a.trim().equals(b.trim(), ignoreCase = true)

    fun find(routines: List<Routine>, name: String?): Routine? = name?.takeIf { it.isNotBlank() }?.let { wanted -> routines.firstOrNull { sameName(it.name, wanted) } }

    /** Whether [step] moves something: a window, the sunshade, the trunk, the screen (see [SetTimerTool.MOVING]). */
    fun moves(step: RoutineStep): Boolean = step.function in SetTimerTool.MOVING

    fun commandOf(step: RoutineStep): VehicleCommand? =
        (VehicleCommandRegistry.resolve(step.function, step.setting, carLink = true) as? CommandLookup.Found)?.command

    /**
     * What is wrong with [step], or null. [byItself] is whether the routine also runs without being asked for. A control this
     * car is known not to have is refused like any other that does not exist; one that turns out so later fails when it is run.
     */
    fun problemWith(step: RoutineStep, byItself: Boolean): RoutineProblem? {
        when (step.function) {
            MediaControlTool.FUNCTION_NAME ->
                if (step.value !in MediaControlTool.actions) return RoutineProblem.Unknown(step, MediaControlTool.actions.joinToString(", "))
            AppLauncherTool.FUNCTION_NAME, NavigationTool.FUNCTION_NAME -> {
                if (step.value.isBlank()) return RoutineProblem.Unknown(step, "a name")
                if (step.afterSeconds > 0) return RoutineProblem.CannotWait(step)
            }
            else -> {
                val command = when (val found = VehicleCommandRegistry.resolve(step.function, step.setting, carLink = true)) {
                    is CommandLookup.Found -> found.command
                    CommandLookup.UnknownFunction ->
                        return RoutineProblem.Unknown(step, (VehicleCommandRegistry.functionNames() + OTHER_FUNCTIONS).joinToString(", "))
                    is CommandLookup.UnknownSetting -> return RoutineProblem.Unknown(step, found.settings.joinToString(", "))
                }
                VehicleCommandRegistry.resolveValue(command, step.value) ?: return RoutineProblem.Unknown(step, command.valuesText())
            }
        }
        if (step.afterSeconds !in 0..MAX_AFTER_SECONDS) return RoutineProblem.CannotWait(step)
        if (moves(step) && (byItself || step.afterSeconds > 0)) return RoutineProblem.Moves(step)
        return null
    }

    private fun clean(routine: Routine): Routine = Routine(
        name = routine.name.map { if (it.isISOControl()) ' ' else it }.joinToString("").trim().replace(Regex(" +"), " ").take(MAX_NAME_CHARS).trim(),
        steps = routine.steps.map { step ->
            val command = if (step.function in OTHER_FUNCTIONS) null else commandOf(step)
            // The setting's own spelling, so that a step always reads the same whoever wrote it, and the value that will really
            // be sent: a number beyond what the control takes is brought to its end (as when it is asked for in a conversation).
            val value = when (val parameter = command?.parameter) {
                null -> step.value.trim().take(MAX_VALUE_CHARS)
                is VehicleParameter.Range -> VehicleCommandRegistry.resolveValue(command, step.value)?.toString() ?: step.value.trim()
                is VehicleParameter.FixedEnum -> parameter.options.keys.firstOrNull { it.equals(step.value.trim(), ignoreCase = true) } ?: step.value.trim()
            }
            step.copy(setting = if (step.function in OTHER_FUNCTIONS) "" else command?.setting ?: step.setting.trim(), value = value)
        },
        entry = routine.entry?.let { it.copy(celsius = if (it.needsTemperature) it.celsius.coerceIn(CELSIUS) else 0) },
    )

    /** [routine] saved: added, or put where the one named [replacing] was. */
    fun save(routines: List<Routine>, routine: Routine, replacing: String? = null): SaveRoutineResult {
        val clean = clean(routine)
        fun refuse(problem: RoutineProblem) = SaveRoutineResult.Refused(problem)
        if (clean.name.isEmpty()) return refuse(RoutineProblem.NoName)
        if (clean.steps.isEmpty()) return refuse(RoutineProblem.NoSteps)
        if (clean.steps.size > MAX_STEPS) return refuse(RoutineProblem.TooManySteps)
        clean.steps.firstNotNullOfOrNull { problemWith(it, byItself = clean.entry != null) }?.let { return refuse(it) }
        // The Live model sometimes makes one call many times over: what is there already, exactly so, is saved.
        if (clean in routines) return SaveRoutineResult.Saved(routines)
        val index = replacing?.let { old -> routines.indexOfFirst { sameName(it.name, old) } } ?: -1
        if (routines.withIndex().any { (i, it) -> i != index && sameName(it.name, clean.name) }) return refuse(RoutineProblem.NameTaken)
        if (index < 0 && routines.size >= MAX_ROUTINES) return refuse(RoutineProblem.Full)
        val updated = routines.toMutableList()
        if (index >= 0) updated[index] = clean else updated += clean
        return SaveRoutineResult.Saved(updated)
    }

    fun delete(routines: List<Routine>, name: String): List<Routine> = routines.filterNot { sameName(it.name, name) }
}
