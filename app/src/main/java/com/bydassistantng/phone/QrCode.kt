package com.bydassistantng.phone

import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import com.google.zxing.qrcode.encoder.Encoder

/** A QR code as its squares: [size] by [size], dark or light, without the blank border a reader needs around it. */
class QrMatrix(val size: Int, private val dark: BooleanArray) {
    operator fun get(x: Int, y: Int): Boolean = dark[y * size + x]
}

internal object QrCode {
    /**
     * The code for [text]. Medium error correction: the code is shown on a clean screen at arm's length, so it needs no more,
     * and less would make a longer address (the one with a key's pad in it) a denser code than a phone camera likes.
     */
    fun encode(text: String): QrMatrix {
        val matrix = Encoder.encode(text, ErrorCorrectionLevel.M).matrix
        val size = matrix.width
        return QrMatrix(size, BooleanArray(size * size) { matrix.get(it % size, it / size).toInt() == 1 })
    }
}
