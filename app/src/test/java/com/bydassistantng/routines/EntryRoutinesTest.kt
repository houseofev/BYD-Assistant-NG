package com.bydassistantng.routines

import com.bydassistantng.vehicle.DriverPresence
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** When the routines run by themselves: once for a wake, with the driver in the seat and the door shut, and never on a guess. */
class EntryRoutinesTest {
    private val job = Job()
    private var clock = 1_000_000L
    private var sleeper: Pair<Long, CompletableDeferred<Unit>>? = null

    private val step = listOf(RoutineStep("ac", "temperature", "19"))
    private val hot = Routine("Hot", step, EntryRule(EntryRule.Kind.HOT, 30))
    private val cold = Routine("Cold", step, EntryRule(EntryRule.Kind.COLD, 5))
    private val always = Routine("Always", step, EntryRule(EntryRule.Kind.ALWAYS))
    private val onlyAsked = Routine("Asked", step)

    private var routines = listOf(hot, cold, always, onlyAsked)
    private var control = true
    private var seen: DriverPresence.State? = away
    private var outside: () -> Int? = { 33 }
    private var asked = 0
    private var temperatureAsked = 0
    private val ran = mutableListOf<String>()

    private val entry = EntryRoutines(
        scope = CoroutineScope(job + Dispatchers.Unconfined),
        routines = { routines },
        carControl = { control },
        presence = { asked++; seen },
        outsideCelsius = { temperatureAsked++; outside() },
        run = { ran += it.name },
        now = { clock },
        sleep = { ms -> CompletableDeferred<Unit>().also { sleeper = (clock + ms) to it }.await() },
        log = { },
    )

    private fun advance(ms: Long) {
        val end = clock + ms
        while (true) {
            val (at, waiting) = sleeper?.takeIf { it.first <= end } ?: break
            sleeper = null
            clock = at
            waiting.complete(Unit)
        }
        clock = end
    }

    @After
    fun stop() = job.cancel()

    @Test
    fun itRunsOnceTheDriverIsInAndTheDoorIsShut() {
        entry.onWake()
        advance(60_000)
        assertEquals(emptyList<String>(), ran)
        seen = doorOpen
        advance(10_000)
        assertEquals(emptyList<String>(), ran)
        seen = ready
        advance(5_000)
        // Hot outside: not the cold one, and not the one that is only for asking.
        assertEquals(listOf("Hot", "Always"), ran)
        // The driver gets out and in again: the same wake.
        seen = doorOpen
        advance(60_000)
        seen = ready
        advance(60_000)
        entry.onWake().also { advance(1_000) }
        assertEquals(listOf("Hot", "Always", "Hot", "Always"), ran)
    }

    @Test
    fun aWakeAnnouncedTwiceIsOne() {
        seen = ready
        entry.onWake()
        clock += 5_000
        entry.onWake()
        advance(60_000)
        assertEquals(listOf("Hot", "Always"), ran)
    }

    @Test
    fun aFlickerOfTheSeatIsNotADriver() {
        entry.onWake()
        advance(EntryRoutines.IDLE_POLL_MS - 1)
        seen = ready
        advance(1)
        assertEquals(2, asked)
        // One good reading, then the door again: it has to be read twice in a row.
        seen = doorOpen
        advance(EntryRoutines.POLL_MS)
        seen = ready
        advance(EntryRoutines.POLL_MS)
        assertEquals(emptyList<String>(), ran)
        advance(EntryRoutines.POLL_MS)
        assertEquals(listOf("Hot", "Always"), ran)
    }

    @Test
    fun aCarThatDoesNotAnswerIsNoDriver() {
        seen = null
        entry.onWake()
        advance(60_000)
        assertTrue(asked > 10)
        assertEquals(emptyList<String>(), ran)
    }

    @Test
    fun aTemperatureThatIsNotReadIsNotGuessed() {
        seen = ready
        outside = { null }
        entry.onWake()
        advance(60_000)
        assertEquals(EntryRoutines.TEMPERATURE_TRIES, temperatureAsked)
        assertEquals(listOf("Always"), ran)
    }

    @Test
    fun aTemperatureThatComesLateIsWaitedFor() {
        seen = ready
        outside = { if (temperatureAsked < 3) null else 2 }
        entry.onWake()
        advance(60_000)
        assertEquals(listOf("Cold", "Always"), ran)
    }

    @Test
    fun theCarIsNotAskedWithoutAReason() {
        routines = listOf(onlyAsked)
        entry.onWake()
        advance(60_000)
        assertEquals(0, asked)
        clock += EntryRoutines.SAME_WAKE_MS
        routines = listOf(always)
        control = false
        entry.onWake()
        advance(60_000)
        assertEquals(0, asked)
        clock += EntryRoutines.SAME_WAKE_MS
        control = true
        seen = ready
        entry.onWake()
        advance(5_000)
        assertEquals(listOf("Always"), ran)
        assertEquals(0, temperatureAsked)
    }

    @Test
    fun itGivesUpWhenNobodyComes() {
        entry.onWake()
        advance(EntryRoutines.WINDOW_MS + 10_000)
        val read = asked
        seen = ready
        advance(EntryRoutines.WINDOW_MS)
        assertEquals(read, asked)
        assertEquals(emptyList<String>(), ran)
    }

    private companion object {
        val away = DriverPresence.State(DriverPresence.SEAT_EMPTY, DriverPresence.DOOR_SHUT)
        val doorOpen = DriverPresence.State(DriverPresence.SEAT_OCCUPIED, DriverPresence.DOOR_OPEN)
        val ready = DriverPresence.State(DriverPresence.SEAT_OCCUPIED, DriverPresence.DOOR_SHUT)
    }
}
