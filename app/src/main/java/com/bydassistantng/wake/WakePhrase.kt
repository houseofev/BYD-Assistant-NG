package com.bydassistantng.wake

import java.text.Normalizer
import java.util.Locale

/**
 * The wake phrase: what the user typed, and the sounds the car listens for.
 *
 * The engine ([WakeWordEngine]) does not listen for letters but for sounds, written the way the CMU pronouncing
 * dictionary writes them ("HH AY1" is "hi": an H, then the vowel of "eye" with the stress on it). So a phrase is
 * turned into sounds once, when it is typed, and the sounds are what is kept and listened for:
 *  - a word the dictionary has is read as the dictionary says;
 *  - a single letter, and a word with no vowel in it ("BYD", "GPT"), is read letter by letter, which is how such a
 *    word is said;
 *  - any other word is sounded out by a few rules of English spelling. That is a guess, and the settings say so.
 *
 * Only Latin letters can be read this way: the dictionary is English, and so is the half of the engine's model that
 * is used here.
 */
object WakePhrase {
    const val DEFAULT = "Hi BYD"

    /** The sounds of [DEFAULT], so that the default needs no dictionary to be looked into. */
    const val DEFAULT_SOUNDS = "HH AY1 B IY1 W AY1 D IY1"

    const val MAX_LENGTH = 40
    const val MAX_WORDS = 6

    /** With fewer sounds than this, ordinary speech sets it off: "hi" alone is two, "okay" three. */
    const val MIN_SOUNDS = 5

    /** The name the engine gives back when it hears the phrase. */
    private const val KEYWORD_NAME = "WAKE"

    enum class Problem { EMPTY, NOT_LATIN, TOO_LONG, TOO_SHORT }

    sealed interface Reading {
        /**
         * [phrase] is the phrase as it is kept and shown, [sounds] what the engine is given. [spelled] are the words
         * read letter by letter and [guessed] the ones sounded out by rule, for the settings to say so.
         */
        data class Ok(val phrase: String, val sounds: List<String>, val spelled: List<String>, val guessed: List<String>) : Reading {
            val soundsText: String get() = sounds.joinToString(" ")
        }

        data class Refused(val problem: Problem) : Reading
    }

    /** The phrase without the spaces around it and with one space between its words. */
    fun tidy(text: String): String = text.trim().replace(Regex("\\s+"), " ")

    /**
     * The words of [text] as the dictionary has them: in capitals, of letters and apostrophes. Dots, hyphens and
     * underscores part letters ("B.Y.D" is three words), a digit is a word of its own, and the marks of a sentence are
     * dropped. null when something is in it that is not a Latin letter (a letter with an accent counts as the letter).
     */
    fun words(text: String): List<String>? {
        val plain = Normalizer.normalize(text, Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "").uppercase(Locale.ROOT)
        val spaced = buildString {
            for (c in plain) {
                when {
                    c in 'A'..'Z' || c == '\'' -> append(c)
                    c == '’' -> append('\'')
                    c in '0'..'9' -> append(' ').append(c).append(' ')
                    c.isWhitespace() || c in ".-_,!?;:\"" -> append(' ')
                    else -> return null
                }
            }
        }
        return spaced.split(' ').map { it.trim('\'') }.filter { it.isNotEmpty() }
    }

    /**
     * Reads [text] into sounds. [dictionary] is asked once, for the words that are more than a letter, and answers
     * with the ones it has.
     */
    fun read(text: String, dictionary: (Set<String>) -> Map<String, List<String>>): Reading {
        val phrase = tidy(text)
        if (phrase.isEmpty()) return Reading.Refused(Problem.EMPTY)
        if (phrase.length > MAX_LENGTH) return Reading.Refused(Problem.TOO_LONG)
        val words = words(phrase) ?: return Reading.Refused(Problem.NOT_LATIN)
        if (words.isEmpty()) return Reading.Refused(Problem.EMPTY)
        if (words.size > MAX_WORDS) return Reading.Refused(Problem.TOO_LONG)

        val known = dictionary(words.filter { it.length > 1 }.toSet())
        val sounds = mutableListOf<String>()
        val spelled = mutableListOf<String>()
        val guessed = mutableListOf<String>()
        for (word in words) {
            val fromDictionary = known[word]
            when {
                word.length == 1 -> sounds += NAMES.getValue(word[0])
                fromDictionary != null -> sounds += fromDictionary
                word.none { it in VOWELS } -> {
                    for (letter in word) NAMES[letter]?.let { sounds += it }
                    spelled += word
                }
                else -> {
                    sounds += soundOut(word)
                    guessed += word
                }
            }
        }
        if (sounds.size < MIN_SOUNDS) return Reading.Refused(Problem.TOO_SHORT)
        return Reading.Ok(phrase, sounds, spelled.distinct(), guessed.distinct())
    }

    /** The line the engine reads a keyword from: its sounds, then the name it reports. */
    fun keywordLine(sounds: String): String = "${sounds.trim()} @$KEYWORD_NAME"

    /** Whether [sounds] is a list of the engine's sounds and nothing else: what is kept in the settings goes into the engine's file. */
    fun areSounds(sounds: String): Boolean {
        val parts = sounds.trim().split(' ')
        return parts.size in MIN_SOUNDS..MAX_SOUNDS && parts.all { it in ALL_SOUNDS }
    }

    private const val MAX_SOUNDS = 60
    private const val VOWELS = "AEIOU"

    private fun sounds(text: String): List<String> = text.split(' ')

    /** How each letter is called, which is how an abbreviation is said. */
    internal val NAMES: Map<Char, List<String>> = mapOf(
        'A' to "EY1", 'B' to "B IY1", 'C' to "S IY1", 'D' to "D IY1", 'E' to "IY1", 'F' to "EH1 F", 'G' to "JH IY1",
        'H' to "EY1 CH", 'I' to "AY1", 'J' to "JH EY1", 'K' to "K EY1", 'L' to "EH1 L", 'M' to "EH1 M", 'N' to "EH1 N",
        'O' to "OW1", 'P' to "P IY1", 'Q' to "K Y UW1", 'R' to "AA1 R", 'S' to "EH1 S", 'T' to "T IY1", 'U' to "Y UW1",
        'V' to "V IY1", 'W' to "D AH1 B AH0 L Y UW0", 'X' to "EH1 K S", 'Y' to "W AY1", 'Z' to "Z IY1",
        '0' to "Z IH1 R OW0", '1' to "W AH1 N", '2' to "T UW1", '3' to "TH R IY1", '4' to "F AO1 R", '5' to "F AY1 V",
        '6' to "S IH1 K S", '7' to "S EH1 V AH0 N", '8' to "EY1 T", '9' to "N AY1 N",
    ).mapValues { sounds(it.value) }

    private val CONSONANTS = setOf(
        "B", "CH", "D", "DH", "F", "G", "HH", "JH", "K", "L", "M", "N", "NG", "P", "R", "S", "SH", "T", "TH", "V", "W", "Y", "Z", "ZH",
    )
    private val VOWEL_SOUNDS = listOf("AA", "AE", "AH", "AO", "AW", "AY", "EH", "ER", "EY", "IH", "IY", "OW", "OY", "UH", "UW")

    /** Every sound the engine's model knows of English: the consonants, and each vowel with its three stresses. */
    internal val ALL_SOUNDS: Set<String> = CONSONANTS + VOWEL_SOUNDS.flatMap { vowel -> listOf("${vowel}0", "${vowel}1", "${vowel}2") }

    // Groups of letters that are one sound, the longest first. A vowel is written without its stress here.
    private val GROUPS: List<Pair<String, String>> = listOf(
        "TCH" to "CH", "SCH" to "SH", "IGH" to "AY",
        "SH" to "SH", "CH" to "CH", "TH" to "TH", "PH" to "F", "WH" to "W", "CK" to "K", "NG" to "NG", "QU" to "K W", "GH" to "G",
        "EE" to "IY", "EA" to "IY", "OO" to "UW", "AI" to "EY", "AY" to "EY", "EI" to "EY", "EY" to "EY", "OA" to "OW",
        "OW" to "OW", "OU" to "AW", "OI" to "OY", "OY" to "OY", "AU" to "AO", "AW" to "AO", "IE" to "IY", "UE" to "UW",
        "AA" to "AA", "AR" to "AA R", "OR" to "AO R", "ER" to "ER", "IR" to "ER", "UR" to "ER",
    )
    private val SINGLE: Map<Char, String> = mapOf(
        'A' to "AE", 'B' to "B", 'C' to "K", 'D' to "D", 'E' to "EH", 'F' to "F", 'G' to "G", 'H' to "HH", 'I' to "IH", 'J' to "JH",
        'K' to "K", 'L' to "L", 'M' to "M", 'N' to "N", 'O' to "AA", 'P' to "P", 'Q' to "K", 'R' to "R", 'S' to "S", 'T' to "T",
        'U' to "AH", 'V' to "V", 'W' to "W", 'X' to "K S", 'Y' to "Y", 'Z' to "Z",
    )

    /**
     * A word the dictionary does not have, sounded out by the commonest rules of English spelling: good enough for a
     * made-up name ("Atto", "Bixby"), often wrong for a word of another language. The first vowel carries the stress.
     */
    internal fun soundOut(word: String): List<String> {
        val out = mutableListOf<String>()
        var i = 0
        while (i < word.length) {
            val rest = word.substring(i)
            val last = i == word.length - 1
            val next = word.getOrNull(i + 1)
            val group = GROUPS.firstOrNull { (letters, _) ->
                // "AR", "OR" and the like are one sound only before a consonant or at the end: "ARA" is not "AA R" + "A".
                rest.startsWith(letters) && !(letters.length == 2 && letters[1] == 'R' && (word.getOrNull(i + 2) ?: ' ') in VOWELS)
            }
            when {
                // A letter written twice is said once.
                next == word[i] && word[i] !in VOWELS -> i++
                group != null -> {
                    out += sounds(group.second)
                    i += group.first.length
                }
                // An E at the end is silent after a consonant ("Jane"), unless it is the word's only vowel ("be").
                word[i] == 'E' && last && out.any { it in VOWEL_SOUNDS } && out.lastOrNull() in CONSONANTS -> i++
                word[i] == 'C' && next != null && next in "EIY" -> {
                    out += "S"
                    i++
                }
                word[i] == 'Y' && (i > 0) -> {
                    out += if (last) "IY" else "IH"
                    i++
                }
                word[i] == 'I' && next != null && next in VOWELS -> {
                    out += "IY"
                    i++
                }
                word[i] == 'O' && last -> {
                    out += "OW"
                    i++
                }
                word[i] == 'U' && last -> {
                    out += "UW"
                    i++
                }
                word[i] == 'A' && last && out.isNotEmpty() -> {
                    out += "AH"
                    i++
                }
                else -> {
                    SINGLE[word[i]]?.let { out += sounds(it) }
                    i++
                }
            }
        }
        var stressed = false
        return out.map { sound ->
            if (sound !in VOWEL_SOUNDS) {
                sound
            } else if (!stressed) {
                stressed = true
                "${sound}1"
            } else {
                "${sound}0"
            }
        }
    }
}

/** The pronouncing dictionary, as a list of lines "WORD SOUND SOUND …" (the CMU dictionary's own form). */
object WakeLexicon {
    /** The sounds of each of [words] that [lines] has. Stops reading once all of them are found. */
    fun find(words: Set<String>, lines: Sequence<String>): Map<String, List<String>> {
        if (words.isEmpty()) return emptyMap()
        val found = HashMap<String, List<String>>()
        for (line in lines) {
            val space = line.indexOf(' ')
            if (space <= 0) continue
            val word = line.substring(0, space)
            if (word in words && word !in found) {
                val sounds = line.substring(space + 1).trim().split(' ').filter { it.isNotEmpty() }
                // A line of the dictionary that is not sounds the engine knows is as good as a missing word.
                if (sounds.isNotEmpty() && sounds.all { it in WakePhrase.ALL_SOUNDS }) found[word] = sounds
                if (found.size == words.size) break
            }
        }
        return found
    }
}

/** How easily the phrase is taken as heard: the engine's threshold, which is how sure it has to be. */
enum class WakeSensitivity(val threshold: Float) {
    LOW(0.35f),
    MEDIUM(0.25f),
    HIGH(0.10f),
    ;

    companion object {
        val DEFAULT = MEDIUM

        fun of(index: Int): WakeSensitivity = entries.getOrElse(index) { DEFAULT }
    }
}
