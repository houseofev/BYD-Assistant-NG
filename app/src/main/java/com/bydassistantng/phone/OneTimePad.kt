package com.bydassistantng.phone

import okio.ByteString.Companion.decodeHex
import okio.ByteString.Companion.toByteString
import java.security.SecureRandom

/**
 * What keeps an API key typed on the phone from crossing the Wi-Fi in the clear. The page the car serves is plain HTTP
 * (a phone will not take a certificate from a car), so anyone on the same network could read what is posted to it.
 *
 * The car therefore makes up [LENGTH] random bytes for each key it asks for and puts them in the *fragment* of the
 * address in the QR code, the part after `#`, which a browser keeps to itself and never sends. The page combines the key
 * with those bytes (exclusive-or, byte by byte) before it posts it, and the car undoes it with the same bytes. A pad that
 * is random, as long as the message and used once tells a listener nothing about the key; and it needs no cipher written
 * twice, once in Kotlin and once in the page's script, which a browser has no built-in one for on a plain HTTP page.
 *
 * It protects against listening, not against someone who can change what the phone is sent: nothing on plain HTTP can.
 */
internal object OneTimePad {
    /** Longer than any key in use (OpenRouter's are 73 characters, Gemini's 39), and a multiple of three, so its text has no padding. */
    const val LENGTH = 126

    fun newPad(random: SecureRandom = SecureRandom()): ByteArray = ByteArray(LENGTH).also(random::nextBytes)

    /** The pad as it travels in the address: URL-safe base64. */
    fun encode(pad: ByteArray): String = pad.toByteString().base64Url()

    /**
     * The text that the page posted as [hex], with [pad] taken off again; null when it is not what the page sends (not
     * hexadecimal, empty, longer than the pad) or does not come out as plain printable text, which is what a key is and
     * what a wrong pad almost never gives.
     */
    fun reveal(hex: String, pad: ByteArray): String? {
        val sent = try {
            hex.trim().decodeHex().toByteArray()
        } catch (_: IllegalArgumentException) {
            return null
        }
        if (sent.isEmpty() || sent.size > pad.size) return null
        val plain = ByteArray(sent.size) { (sent[it].toInt() xor pad[it].toInt()).toByte() }
        if (plain.any { it < 0x21 || it > 0x7E }) return null
        return String(plain, Charsets.US_ASCII)
    }
}
