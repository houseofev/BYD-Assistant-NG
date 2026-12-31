package com.bydassistantng.routines

import android.content.Context
import com.bydassistantng.apps.AppLauncherTool
import com.bydassistantng.data.PreferencesRepository
import com.bydassistantng.gemini.GeminiFunctionCall
import com.bydassistantng.gemini.VehicleFunctionDispatcher
import com.bydassistantng.media.MediaControlTool
import com.bydassistantng.navigation.NavigationTool
import com.bydassistantng.timer.AssistantTimers
import com.bydassistantng.timer.TimedCall
import com.bydassistantng.util.AppLogger
import com.bydassistantng.vehicle.ShellHelperVehicleController
import com.bydassistantng.vehicle.VehicleRepeatGuard
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "Routines"

/** What became of one step. */
data class StepResult(val step: RoutineStep, val label: String, val outcome: Outcome) {
    enum class Outcome { DONE, WAITING, FAILED }
}

/** A routine that has been run, for the banner to say so. */
data class RoutineRun(val routine: Routine, val results: List<StepResult>, val byItself: Boolean) {
    val failed: List<StepResult> get() = results.filter { it.outcome == StepResult.Outcome.FAILED }
}

/** The function call a step stands for: the one the assistant would have made. */
internal fun RoutineStep.toCall(): TimedCall = TimedCall(
    function,
    when (function) {
        MediaControlTool.FUNCTION_NAME -> mapOf("action" to value)
        AppLauncherTool.FUNCTION_NAME -> mapOf("name" to value)
        NavigationTool.FUNCTION_NAME -> mapOf("destination" to value)
        else -> mapOf("setting" to setting, "value" to value)
    },
)

/**
 * Runs a routine: its steps one after the other, the same way as if each had been asked for ([VehicleFunctionDispatcher]),
 * with the same checks. A step that is for later becomes a timer ([AssistantTimers]), to be seen and stopped like any
 * other. A step that fails does not keep the others from being done.
 */
@Singleton
class RoutineRunner internal constructor(
    private val dispatch: suspend (TimedCall) -> Boolean,
    private val later: (seconds: Int, label: String, call: TimedCall) -> Boolean,
    private val label: (RoutineStep) -> String,
    private val log: (String) -> Unit,
    private val now: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        preferences: PreferencesRepository,
        car: ShellHelperVehicleController,
        timers: AssistantTimers,
    ) : this(
        dispatch = { call ->
            // Each step is asked for in its own right: the same command given a moment ago does not make it a repeat.
            VehicleFunctionDispatcher.newUserTurn()
            val answer = VehicleFunctionDispatcher.dispatch(
                GeminiFunctionCall(call.function, JsonObject(call.args.mapValues { JsonPrimitive(it.value) })),
                preferences.vehicleControlEnabled.first(), car, context,
            ) { }
            AppLogger.log(TAG, "${call.function} -> ${answer["status"] ?: answer}")
            (answer["status"] as? JsonPrimitive)?.content == "ok"
        },
        later = { seconds, label, call -> timers.set(seconds * 1000L, label, call) != null },
        label = { CommandLabels.of(context, it) },
        log = { AppLogger.log(TAG, it) },
    )

    private val one = Mutex()
    private val _running = MutableStateFlow<String?>(null)

    /** The name of the routine that is being run just now. */
    val running: StateFlow<String?> = _running.asStateFlow()

    private val _done = MutableSharedFlow<RoutineRun>(extraBufferCapacity = 4)
    val done: SharedFlow<RoutineRun> = _done.asSharedFlow()

    private val asking = Mutex()

    @Volatile
    private var lastAsked: Pair<RoutineRun, Long>? = null

    /**
     * Runs [routine] because the assistant called for it. The Live model sometimes makes one call many times over (see
     * [com.bydassistantng.vehicle.VehicleRepeatGuard]): the same routine again, with nothing said by the user in between, is
     * answered with how it went the first time and not run again.
     */
    suspend fun runAsked(routine: Routine): RoutineRun = asking.withLock {
        lastAsked?.takeIf { (run, at) -> run.routine == routine && now() - at in 0..VehicleRepeatGuard.WINDOW_MS }?.let { (run, _) ->
            lastAsked = run to now()
            log("The same routine was called for again: not run twice")
            return run
        }
        run(routine).also { lastAsked = it to now() }
    }

    /** The user said something new: asking for the same routine again is meant. */
    fun newUserTurn() {
        lastAsked = null
    }

    /** Runs [routine] to its end; [byItself] when nobody asked for it just now, in which case nothing in it may move anything. */
    suspend fun run(routine: Routine, byItself: Boolean = false): RoutineRun = one.withLock {
        _running.value = routine.name
        try {
            log("Running a routine of ${routine.steps.size} steps${if (byItself) " by itself" else ""}")
            val results = routine.steps.map { step ->
                val name = label(step)
                val outcome = when {
                    // Checked when it was saved, and once more here: what is stored may have come from an older version.
                    Routines.moves(step) && (byItself || step.afterSeconds > 0) -> StepResult.Outcome.FAILED
                    step.afterSeconds > 0 -> if (later(step.afterSeconds, name, step.toCall())) StepResult.Outcome.WAITING else StepResult.Outcome.FAILED
                    else -> if (attempt(step)) StepResult.Outcome.DONE else StepResult.Outcome.FAILED
                }
                StepResult(step, name, outcome)
            }
            RoutineRun(routine, results, byItself).also {
                log("The routine is done: ${it.results.size - it.failed.size} of ${it.results.size} steps")
                _done.tryEmit(it)
            }
        } finally {
            _running.value = null
        }
    }

    private suspend fun attempt(step: RoutineStep): Boolean = try {
        dispatch(step.toCall())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log("A step failed: ${e.javaClass.simpleName}")
        false
    }
}
