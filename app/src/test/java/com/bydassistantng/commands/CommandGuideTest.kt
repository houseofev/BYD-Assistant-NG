package com.bydassistantng.commands

import com.bydassistantng.audio.SoundEffect
import com.bydassistantng.gemini.assistantTools
import com.bydassistantng.routines.CommandLabels
import com.bydassistantng.routines.Routines
import com.bydassistantng.vehicle.ReadCarTool
import com.bydassistantng.vehicle.VehicleCommandRegistry
import com.bydassistantng.vehicle.VehicleParameter
import com.bydassistantng.vehicle.family
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The list of what can be said stays in step with what the assistant can really do. */
class CommandGuideTest {
    private val everything = assistantTools(
        vehicleControlEnabled = true, conversation = true, webSearch = true, exteriorSpeaker = true, soundEffects = listOf(SoundEffect("doorbell", "a doorbell")),
        memoryTools = true, driveModes = true, clusterScreen = true, timers = true, routines = emptyList(),
    ).flatMap { it.functionDeclarations.orEmpty() }.map { it.name }.toSet()

    @Test
    fun everyFunctionOfTheAssistantIsListedAndNothingElseIs() {
        val general = CommandGuide.entries.flatMap { it.functions }.toSet()
        val car = VehicleCommandRegistry.functionNames().toSet()
        assertEquals("a function the page of commands does not list (see CommandGuide)", emptySet<String>(), everything - general - car - CommandGuide.NOT_LISTED)
        assertEquals("listed, but the assistant has no such function", emptySet<String>(), general - everything)
        assertTrue(everything.containsAll(CommandGuide.NOT_LISTED))
    }

    @Test
    fun everyReadingOfTheCarIsListedOnce() {
        val listed = CommandGuide.entries.flatMap { it.reading }
        assertEquals(ReadCarTool.What.entries.toSet(), listed.toSet())
        assertEquals(listed.size, listed.toSet().size)
    }

    @Test
    fun everyControlOfTheCarIsListed() {
        assertEquals(VehicleCommandRegistry.known.map { it.id }.toSet(), CommandGuide.controls().values.flatten().map { it.command.id }.toSet())
    }

    @Test
    fun everyFamilyAndEveryValueHasAWordInTheAppsLanguages() {
        val words = VehicleCommandRegistry.known.mapNotNull { it.parameter as? VehicleParameter.FixedEnum }.flatMap { it.options.keys }.toSet()
        assertEquals(emptySet<String>(), words - CommandLabels.WORDS.keys)
        assertEquals((VehicleCommandRegistry.known.map { it.family } + Routines.OTHER_FUNCTIONS).toSet(), CommandLabels.FAMILIES.keys)
    }
}
