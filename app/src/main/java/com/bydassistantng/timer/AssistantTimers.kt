package com.bydassistantng.timer

import android.content.Context
import android.os.SystemClock
import com.bydassistantng.audio.Earcons
import com.bydassistantng.data.PreferencesRepository
import com.bydassistantng.gemini.GeminiFunctionCall
import com.bydassistantng.gemini.VehicleFunctionDispatcher
import com.bydassistantng.util.AdbHelper
import com.bydassistantng.util.AppLogger
import com.bydassistantng.vehicle.ShellHelperVehicleController
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "Timers"

/** The function call a timer makes when it runs out: one the assistant could have made at once. */
data class TimedCall(val function: String, val args: Map<String, String>)

/** A timer that is running. */
data class AssistantTimer(
    val id: Int,
    /** What it is for, in the app's language: "Windshield defrost: off", or the user's own word for one that only rings. */
    val label: String,
    /** What it does when it runs out; null when it only rings. */
    val call: TimedCall?,
    val lengthMs: Long,
    /** When it runs out, on the clock that goes on while the head unit sleeps. */
    val dueAtMs: Long,
)

/** What became of a timer that ran out. */
data class TimerEnd(val timer: AssistantTimer, val outcome: Outcome) {
    enum class Outcome {
        /** The car, or the music, did what was asked. */
        DONE,

        /** It only had to ring, and rang. */
        RANG,

        /** The car did not take it, or vehicle control has been switched off meanwhile. */
        FAILED,

        /** The head unit slept through the moment. Doing it now would come out of nowhere, so it was not done. */
        MISSED,
    }
}

/**
 * The timers the user has asked the assistant for: "turn the defrost off in 20 seconds", "set a timer for 5 minutes".
 *
 * A timer belongs to the app and not to the conversation it was set in, which has usually ended by the time it runs out.
 * What it then does goes the same way as a command spoken at that moment ([VehicleFunctionDispatcher]), through the
 * same checks: vehicle control switched off meanwhile means the car is not touched.
 *
 * Timers are kept in memory alone. The app is stopped when the car is switched off, and a command left over from the
 * last drive is not to be sent on the next one. For the same reason one whose moment passed while the head unit slept
 * is dropped rather than done late.
 */
@Singleton
class AssistantTimers internal constructor(
    private val scope: CoroutineScope,
    private val now: () -> Long,
    private val sleep: suspend (Long) -> Unit,
    /** Gets the link to the car ready shortly before it is needed, so that a timer is not late by the time that takes. */
    private val prepare: suspend () -> Unit,
    private val run: suspend (TimedCall) -> Boolean,
    private val ring: suspend () -> Unit,
    private val log: (String) -> Unit,
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        preferences: PreferencesRepository,
        car: ShellHelperVehicleController,
        earcons: Earcons,
    ) : this(
        scope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        now = SystemClock::elapsedRealtime,
        sleep = { delay(it) },
        prepare = { if (preferences.vehicleControlEnabled.first() && !AdbHelper.isRefused) car.warmUp() },
        run = { call ->
            // Asked for in its own right: the same command said a moment ago does not make this one a repeat of it.
            VehicleFunctionDispatcher.newUserTurn()
            val args = JsonObject(call.args.mapValues { JsonPrimitive(it.value) })
            val answer = VehicleFunctionDispatcher.dispatch(
                GeminiFunctionCall(name = call.function, args = args), preferences.vehicleControlEnabled.first(), car, context,
            ) { }
            AppLogger.log(TAG, "${call.function}${call.args} -> $answer")
            (answer["status"] as? JsonPrimitive)?.content == "ok"
        },
        ring = { earcons.playTimer() },
        log = { AppLogger.log(TAG, it) },
    )

    private val lock = Any()
    private val jobs = HashMap<Int, Job>()
    private var nextId = 1

    // The model sometimes makes the same call again and again without waiting for the answer (see VehicleRepeatGuard).
    private var lastSet: AssistantTimer? = null
    private var lastSetAtMs = 0L

    private val _running = MutableStateFlow<List<AssistantTimer>>(emptyList())

    /** The timers that are running, the one that runs out first at the front. */
    val running: StateFlow<List<AssistantTimer>> = _running.asStateFlow()

    private val _ended = MutableSharedFlow<TimerEnd>(extraBufferCapacity = MAX_RUNNING)

    /** Each timer that ran out, as it does, for the banner to say so. */
    val ended: SharedFlow<TimerEnd> = _ended.asSharedFlow()

    fun remainingMs(timer: AssistantTimer): Long = (timer.dueAtMs - now()).coerceAtLeast(0)

    /** The user has asked for something new: the same timer once more is then a second one, and no repeat. */
    fun newUserTurn() = synchronized(lock) { lastSet = null }

    /**
     * Starts a timer of [lengthMs] that makes [call], or only rings when that is null. Returns null when there are
     * [MAX_RUNNING] already. The same call made again at once gets the timer it has already set.
     */
    fun set(lengthMs: Long, label: String, call: TimedCall?): AssistantTimer? {
        val timer = synchronized(lock) {
            val setAt = now()
            lastSet?.let { last ->
                if (last.call == call && last.label == label && last.lengthMs == lengthMs && setAt - lastSetAtMs in 0..REPEAT_WINDOW_MS) {
                    lastSetAtMs = setAt
                    return last
                }
            }
            if (_running.value.size >= MAX_RUNNING) return null
            val timer = AssistantTimer(nextId++, label, call, lengthMs, setAt + lengthMs)
            lastSet = timer
            lastSetAtMs = setAt
            _running.value = (_running.value + timer).sortedBy { it.dueAtMs }
            timer
        }
        log("Timer ${timer.id} set for ${lengthMs / 1000} s: ${call?.let { "${it.function}${it.args}" } ?: "ring"}")
        val job = scope.launch { wait(timer) }
        synchronized(lock) { if (_running.value.any { it.id == timer.id }) jobs[timer.id] = job }
        return timer
    }

    /** Stops the timer [id]. False when there is none: it has run out, or was stopped before. */
    fun cancel(id: Int): Boolean {
        if (!take(id)) return false
        synchronized(lock) { jobs.remove(id) }?.cancel()
        log("Timer $id cancelled")
        return true
    }

    /** Stops every timer, and says how many there were. */
    fun cancelAll(): Int = running.value.count { cancel(it.id) }

    /** Takes the timer out of the running ones. Only one caller gets true: either it is cancelled or it runs, never both. */
    private fun take(id: Int): Boolean = synchronized(lock) {
        val left = _running.value.filterNot { it.id == id }
        val was = left.size != _running.value.size
        _running.value = left
        was
    }

    private suspend fun wait(timer: AssistantTimer) {
        if (timer.call != null) {
            sleepUntil(timer.dueAtMs - PREPARE_AHEAD_MS)
            if (now() - timer.dueAtMs <= TOO_LATE_MS) quietly { prepare() }
        }
        sleepUntil(timer.dueAtMs)
        if (!take(timer.id)) return
        synchronized(lock) { jobs.remove(timer.id) }

        val lateMs = now() - timer.dueAtMs
        val outcome = when {
            lateMs > TOO_LATE_MS -> TimerEnd.Outcome.MISSED
            timer.call == null -> TimerEnd.Outcome.RANG
            quietly { run(timer.call) } == true -> TimerEnd.Outcome.DONE
            else -> TimerEnd.Outcome.FAILED
        }
        log("Timer ${timer.id} ran out${if (lateMs > 1_000) " ${lateMs / 1000} s late" else ""}: $outcome")
        _ended.tryEmit(TimerEnd(timer, outcome))
        if (outcome == TimerEnd.Outcome.RANG) quietly { ring() }
    }

    /** Sleeps in steps and looks at the clock again: a sleep does not count the time the head unit itself is asleep. */
    private suspend fun sleepUntil(atMs: Long) {
        while (true) {
            val left = atMs - now()
            if (left <= 0) return
            sleep(minOf(left, LONGEST_SLEEP_MS))
        }
    }

    private suspend fun <T> quietly(block: suspend () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        log("A timer's work failed: ${e.javaClass.simpleName}: ${e.message}")
        null
    }

    companion object {
        const val MAX_RUNNING = 10

        /** The link to the car takes a second or two to come up when it has been idle. */
        const val PREPARE_AHEAD_MS = 5_000L

        /** Later than this the moment has passed. */
        const val TOO_LATE_MS = 30_000L

        /** How soon after the head unit wakes a timer notices that its moment has come, or gone. */
        private const val LONGEST_SLEEP_MS = 5_000L
        private const val REPEAT_WINDOW_MS = 15_000L
    }
}
