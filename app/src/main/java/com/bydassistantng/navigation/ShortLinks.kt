package com.bydassistantng.navigation

import com.bydassistantng.util.AppLogger
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "ShortLinks"

/**
 * Finds out where a short maps link leads ("https://maps.app.goo.gl/…"), which only the maps service knows. The car follows
 * its redirects itself, a few at most and only from one maps service to another ([SharedPlaces.isMapHost]), and reads
 * nothing of any page: where the next one is stands in the answer's head.
 */
@Singleton
class ShortLinks internal constructor(
    private val client: OkHttpClient,
    private val allowed: (host: String) -> Boolean,
    private val log: (String) -> Unit,
) {
    @Inject
    constructor() : this(
        OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).callTimeout(8, TimeUnit.SECONDS).build(),
        SharedPlaces::isMapHost,
        { AppLogger.log(TAG, it) },
    )

    sealed interface Outcome {
        data class Found(val place: SharedPlace) : Outcome

        /** No connection, or the service did not answer. */
        data object Offline : Outcome

        /** It leads to nothing that is a place. */
        data object NoPlace : Outcome
    }

    /** Blocks; not for the main thread. */
    fun resolve(short: SharedPlaces.Reading.Short): Outcome {
        var next = short.url.toHttpUrlOrNull() ?: return Outcome.NoPlace
        repeat(MAX_HOPS) {
            if (!allowed(next.host)) return Outcome.NoPlace
            val location = try {
                client.newCall(Request.Builder().url(next).header("User-Agent", "Mozilla/5.0").build()).execute().use { answer ->
                    if (answer.code in 300..399) answer.header("Location") else null
                }
            } catch (e: IOException) {
                log("The maps service could not be asked: ${e.javaClass.simpleName}")
                return Outcome.Offline
            }
            next = location?.let { next.resolve(it) } ?: return Outcome.NoPlace
            when (val reading = SharedPlaces.read(next.toString())) {
                is SharedPlaces.Reading.Place -> return Outcome.Found(reading.place.copy(name = short.name.ifEmpty { reading.place.name }))
                is SharedPlaces.Reading.Short, SharedPlaces.Reading.None -> Unit
            }
        }
        return Outcome.NoPlace
    }

    private companion object {
        const val MAX_HOPS = 5
    }
}
