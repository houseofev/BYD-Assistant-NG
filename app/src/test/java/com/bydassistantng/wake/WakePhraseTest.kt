package com.bydassistantng.wake

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** How a typed wake phrase becomes the sounds the car listens for, with the dictionary that ships in the app. */
class WakePhraseTest {
    // The tests run in the app module's folder, where the model's files are.
    private val lexicon = File("src/main/assets/wake/lexicon.txt")
    private val tokens = File("src/main/assets/wake/tokens.txt")

    private var asked = 0
    private val dictionary: (Set<String>) -> Map<String, List<String>> = { words ->
        asked++
        lexicon.useLines { WakeLexicon.find(words, it) }
    }

    private fun sounds(text: String): String = (WakePhrase.read(text, dictionary) as WakePhrase.Reading.Ok).soundsText
    private fun problem(text: String): WakePhrase.Problem = (WakePhrase.read(text, dictionary) as WakePhrase.Reading.Refused).problem

    @Test
    fun theDefaultPhraseIsReadAsTheSoundsKeptForIt() {
        val reading = WakePhrase.read(WakePhrase.DEFAULT, dictionary) as WakePhrase.Reading.Ok
        assertEquals(WakePhrase.DEFAULT_SOUNDS, reading.soundsText)
        assertEquals("Hi BYD", reading.phrase)
        // "BYD" is no word: it is said letter by letter, and the settings say so.
        assertEquals(listOf("BYD"), reading.spelled)
        assertTrue(reading.guessed.isEmpty())
        assertTrue(WakePhrase.areSounds(WakePhrase.DEFAULT_SOUNDS))
    }

    @Test
    fun howItIsTypedDoesNotChangeHowItSounds() {
        for (typed in listOf("hi byd", "HI BYD", "  Hi   BYD  ", "Hi B.Y.D.", "Hi B-Y-D", "hi b y d", "Hi, BYD!")) {
            assertEquals(typed, WakePhrase.DEFAULT_SOUNDS, sounds(typed))
        }
        // The phrase is kept as it was typed, tidied, and that is what the settings show.
        assertEquals("Hi BYD", (WakePhrase.read("  Hi   BYD ", dictionary) as WakePhrase.Reading.Ok).phrase)
        // A letter with an accent is the letter.
        assertEquals(sounds("hello car"), sounds("Héllo cár"))
    }

    @Test
    fun wordsOfTheDictionaryAreReadAsItSays() {
        assertEquals("HH AH0 L OW1 K AA1 R", sounds("Hello car"))
        assertEquals("HH EY1 JH AA1 R V AH0 S", sounds("Hey Jarvis"))
        assertEquals("OW2 K EY1 AH0 S IH1 S T AH0 N T", sounds("okay assistant"))
        // One look into the dictionary for a phrase, however many words it has.
        asked = 0
        sounds("hey there my car")
        assertEquals(1, asked)
    }

    @Test
    fun lettersAndDigitsAreSaidByTheirNames() {
        assertEquals("B IY1 W AY1 D IY1 S EH1 V AH0 N", sounds("BYD 7"))
        assertEquals("JH IY1 P IY1 T IY1 K AA1 R", sounds("GPT car"))
        // A single letter is its name, also "A" and "I", which are words too.
        assertEquals("EY1 AY1 K AA1 R", sounds("A I car"))
    }

    @Test
    fun aWordTheDictionaryDoesNotHaveIsSoundedOutAndSaidToBeAGuess() {
        val reading = WakePhrase.read("hey zorblat", dictionary) as WakePhrase.Reading.Ok
        assertEquals(listOf("ZORBLAT"), reading.guessed)
        assertTrue(reading.spelled.isEmpty())
        assertEquals("HH EY1 Z AO1 R B L AE0 T", reading.soundsText)
        assertTrue(WakePhrase.areSounds(reading.soundsText))

        assertEquals("AE1 T OW0", WakePhrase.soundOut("ATTO").joinToString(" "))
        assertEquals("N IY1 OW0", WakePhrase.soundOut("NIO").joinToString(" "))
        assertEquals("B IH1 K S B IY0", WakePhrase.soundOut("BIXBY").joinToString(" "))
        assertEquals("SH AE1 Z AE0 M", WakePhrase.soundOut("SHAZAM").joinToString(" "))
        assertEquals("JH EY1 N", WakePhrase.soundOut("JAYNE").joinToString(" "))
        // Whatever the letters, what comes out is sounds the engine knows, with one stress.
        for (word in listOf("QWXZ", "AEIOU", "YYYY", "STRENGTHS", "XYLOPHONIQUE", "E", "RHYTHMO")) {
            val out = WakePhrase.soundOut(word)
            assertTrue(word, out.all { it in WakePhrase.ALL_SOUNDS })
            assertTrue(word, out.count { it.endsWith("1") } <= 1)
        }
    }

    @Test
    fun whatCannotBeListenedForIsRefusedWithTheReason() {
        assertEquals(WakePhrase.Problem.EMPTY, problem(""))
        assertEquals(WakePhrase.Problem.EMPTY, problem("   "))
        assertEquals(WakePhrase.Problem.EMPTY, problem("... !"))
        // The dictionary and the model are English: other alphabets cannot be read.
        assertEquals(WakePhrase.Problem.NOT_LATIN, problem("مرحبا"))
        assertEquals(WakePhrase.Problem.NOT_LATIN, problem("Привет BYD"))
        assertEquals(WakePhrase.Problem.NOT_LATIN, problem("hi @byd"))
        // Too little to tell from ordinary talk.
        assertEquals(WakePhrase.Problem.TOO_SHORT, problem("Hi"))
        assertEquals(WakePhrase.Problem.TOO_SHORT, problem("okay"))
        assertEquals(WakePhrase.Problem.TOO_SHORT, problem("hey you"))
        assertEquals(WakePhrase.Problem.TOO_LONG, problem("a".repeat(WakePhrase.MAX_LENGTH + 1)))
        assertEquals(WakePhrase.Problem.TOO_LONG, problem("a b c d e f g"))
    }

    @Test
    fun onlySoundsGoIntoTheEnginesFile() {
        assertEquals("HH AY1 B IY1 W AY1 D IY1 @WAKE", WakePhrase.keywordLine(" ${WakePhrase.DEFAULT_SOUNDS} "))
        for (bad in listOf("", "HH AY1", "hh ay1 b iy1 w ay1 d iy1", "HH AY1 B IY1 W AY1 D IY1 :9 #0.01", "HH AY1 B IY1\nW AY1 D IY1", "HH AY1 B IY1 W AY1 @X", "HH AY3 B IY1 W AY1 D IY1")) {
            assertFalse(bad, WakePhrase.areSounds(bad))
        }
        assertFalse(WakePhrase.areSounds(List(100) { "AA1" }.joinToString(" ")))
    }

    @Test
    fun everySoundTheAppCanProduceIsOneTheModelKnows() {
        val known = tokens.readLines().mapNotNull { it.split(' ').firstOrNull()?.takeIf(String::isNotEmpty) }.toSet()
        assertTrue((WakePhrase.ALL_SOUNDS - known).toString(), known.containsAll(WakePhrase.ALL_SOUNDS))
        assertTrue(WakePhrase.NAMES.values.flatten().all { it in WakePhrase.ALL_SOUNDS })
        assertEquals(36, WakePhrase.NAMES.size)
        // And the dictionary speaks of no sound the app does not know: a line that did would be dropped as a missing word.
        val unknown = lexicon.useLines { lines -> lines.flatMap { it.split(' ').drop(1) }.filter { it.isNotEmpty() && it !in WakePhrase.ALL_SOUNDS }.toSet() }
        assertTrue(unknown.toString(), unknown.isEmpty())
    }

    @Test
    fun theDictionaryIsReadOnlyAsFarAsNeeded() {
        var read = 0
        val lines = sequenceOf("AARDVARK AA1 R D V AA2 R K", "CAR K AA1 R", "CAR K AE1 R", "ODD AA1 D ZZ", "ZEBRA Z IY1 B R AH0").onEach { read++ }
        assertEquals(mapOf("CAR" to listOf("K", "AA1", "R")), WakeLexicon.find(setOf("CAR"), lines))
        // It stopped at the word it was after, and the first way of saying a word is the one that counts.
        assertEquals(2, read)
        // A line with something that is no sound is as good as no line.
        assertTrue(WakeLexicon.find(setOf("ODD"), sequenceOf("ODD AA1 D ZZ")).isEmpty())
        assertTrue(WakeLexicon.find(emptySet(), lines).isEmpty())
    }

    @Test
    fun theThreeSensitivitiesGoFromHardToEasy() {
        assertTrue(WakeSensitivity.LOW.threshold > WakeSensitivity.MEDIUM.threshold)
        assertTrue(WakeSensitivity.MEDIUM.threshold > WakeSensitivity.HIGH.threshold)
        assertEquals(WakeSensitivity.MEDIUM, WakeSensitivity.DEFAULT)
        assertEquals(WakeSensitivity.HIGH, WakeSensitivity.of(2))
        // A number from an older or damaged setting is the default.
        assertEquals(WakeSensitivity.MEDIUM, WakeSensitivity.of(7))
        assertEquals(WakeSensitivity.MEDIUM, WakeSensitivity.of(-1))
    }
}
