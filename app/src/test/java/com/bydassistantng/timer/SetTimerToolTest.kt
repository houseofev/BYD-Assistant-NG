package com.bydassistantng.timer

import com.bydassistantng.data.AssistantLanguage
import com.bydassistantng.gemini.GeminiFunctionCall
import com.bydassistantng.gemini.assistantTools
import com.bydassistantng.gemini.voiceAssistantSystemPrompt
import com.bydassistantng.vehicle.VehicleCommandRegistry
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What the assistant may put on a timer, and how its call is read. */
class SetTimerToolTest {
    private fun read(vararg args: Pair<String, String>, carLink: Boolean = true) =
        SetTimerTool.read(GeminiFunctionCall(SetTimerTool.FUNCTION_NAME, JsonObject(args.associate { it.first to JsonPrimitive(it.second) })), carLink)

    private fun refused(vararg args: Pair<String, String>, carLink: Boolean = true) = (read(*args, carLink = carLink) as TimerRequest.Refused).why

    @Test
    fun theDefrostOffInTwentySecondsIsRead() {
        val request = read("in_seconds" to "20", "what" to "ac", "setting" to "frontDefrost", "value" to "off") as TimerRequest.Ok
        assertEquals(20_000, request.lengthMs)
        val work = request.work as TimerRequest.Work.Car
        assertEquals("ac.frontDefrost", work.command.id)
        assertEquals("off", work.value)
    }

    @Test
    fun musicAndAPlainTimerNeedNoCar() {
        val pause = read("in_seconds" to "1800", "what" to "media_control", "value" to "Pause", carLink = false) as TimerRequest.Ok
        assertEquals(TimerRequest.Work.Media("pause"), pause.work)
        assertEquals(TimerRequest.Work.Ring("the eggs"), (read("in_seconds" to "300", "what" to "ring", "label" to " the\n eggs ") as TimerRequest.Ok).work)
        assertEquals(TimerRequest.Work.Ring(""), (read("in_seconds" to "300.0", "what" to "ring") as TimerRequest.Ok).work)
        assertEquals(40, SetTimerTool.word("x".repeat(200)).length)
    }

    @Test
    fun whatMovesIsNeverPutOnATimer() {
        for ((what, setting, value) in listOf(
            Triple("window", "driver", "close"), Triple("window", "driver.position", "100"), Triple("sunshade", "", "0"),
            Triple("trunk", "", "open"), Triple("screen", "", "vertical"),
        )) {
            assertTrue(what, refused("in_seconds" to "20", "what" to what, "setting" to setting, "value" to value).contains("move"))
        }
        // They are functions of the car, so that this test notices one that is renamed.
        assertTrue(VehicleCommandRegistry.functionNames().containsAll(SetTimerTool.MOVING))
        assertTrue(SetTimerTool.functions(carLink = true).none { it in SetTimerTool.MOVING })
    }

    @Test
    fun aCallThatCouldOnlyFailLaterIsRefusedAtOnce() {
        val ok = arrayOf("what" to "ac", "setting" to "frontDefrost", "value" to "off")
        assertTrue(refused(*ok).contains("in_seconds"))
        assertTrue(refused("in_seconds" to "soon", *ok).contains("in_seconds"))
        assertTrue(refused("in_seconds" to "1.5", *ok).contains("in_seconds"))
        assertTrue(refused("in_seconds" to "0", *ok).contains("at least 1"))
        assertTrue(refused("in_seconds" to "-20", *ok).contains("at least 1"))
        assertTrue(refused("in_seconds" to "${SetTimerTool.MAX_SECONDS + 1}", *ok).contains("3 hours"))
        assertTrue(refused("in_seconds" to "20", "what" to "ac", "setting" to "frontDefrost", "value" to "maybe").contains("on"))
        assertTrue(refused("in_seconds" to "20", "what" to "ac", "value" to "off").contains("frontDefrost"))
        assertTrue(refused("in_seconds" to "20", "what" to "engine", "value" to "off").contains("ac"))
        assertTrue(refused("in_seconds" to "20", "what" to "media_control", "value" to "explode").contains("pause"))
    }

    @Test
    fun withVehicleControlOffTheCarIsNotOffered() {
        assertTrue("ac" in SetTimerTool.functions(carLink = true))
        assertFalse("ac" in SetTimerTool.functions(carLink = false))
        assertTrue(refused("in_seconds" to "20", "what" to "ac", "setting" to "frontDefrost", "value" to "off", carLink = false).contains("switched off"))
        // The media volume is a plain Android call, and stays.
        assertTrue("audio" in SetTimerTool.functions(carLink = false))
        assertFalse(SetTimerTool.declarationFor(carLink = false).description.contains("defrost"))
    }

    @Test
    fun timersAreOfferedInAConversationOnly() {
        fun names(conversation: Boolean, timers: Boolean) =
            assistantTools(vehicleControlEnabled = true, conversation = conversation, timers = timers).flatMap { it.functionDeclarations.orEmpty() }.map { it.name }
        val both = listOf(SetTimerTool.FUNCTION_NAME, RunningTimersTool.FUNCTION_NAME)
        assertTrue(names(conversation = true, timers = true).containsAll(both))
        assertTrue(names(conversation = false, timers = true).none { it in both })
        assertTrue(names(conversation = true, timers = false).none { it in both })
        val told = voiceAssistantSystemPrompt(AssistantLanguage.AUTO, conversation = true, timers = true)
        assertTrue(told.contains("call set_timer for that part"))
        assertFalse(voiceAssistantSystemPrompt(AssistantLanguage.AUTO, conversation = true).contains("set_timer"))
    }
}
