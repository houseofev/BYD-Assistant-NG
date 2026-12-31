package com.bydassistantng.navigation

import java.net.URI
import java.net.URLDecoder

/** A place sent from a phone: where it is, in the form a maps app takes, and what it is called when the link says so. */
data class SharedPlace(val destination: String, val name: String = "")

/**
 * Reads what a person copies out of a maps app on a phone: a link of Google Maps, Apple Maps or Waze, a `geo:` link,
 * coordinates, or just an address. Often there are words around the link ("Joe's Bakery https://maps.app.goo.gl/…").
 */
object SharedPlaces {
    const val MAX_CHARS = 2_000

    sealed interface Reading {
        data class Place(val place: SharedPlace) : Reading

        /** A short link: where it leads has to be asked of the maps service (see [ShortLinks]). [name] is what was written beside it. */
        data class Short(val url: String, val name: String) : Reading

        /** Nothing in it, or a link that is no place. */
        data object None : Reading
    }

    private val LINK = Regex("""(?i)\b(?:https?://|geo:)\S+""")
    private val AT = Regex("""/@(-?\d{1,2}\.\d+),(-?\d{1,3}\.\d+)""")

    // The pin itself, in the part of a Google link that is for its own use. "@" is only where the map was looking.
    private val PIN = Regex("""!3d(-?\d{1,2}\.\d+)!4d(-?\d{1,3}\.\d+)""")
    private val PLACE_PATH = Regex("""/maps/place/([^/]+)""")
    private val SEARCH_PATH = Regex("""/maps/search/([^/?]+)""")
    private val DIR_PATH = Regex("""/maps/dir/(?:[^/]*/)*?([^/@]+)/(?:@|data=|$)""")

    fun read(text: String): Reading {
        val said = text.take(MAX_CHARS).trim()
        if (said.isEmpty()) return Reading.None
        val link = LINK.find(said)?.value?.trimEnd('.', ',', '>', '"', '\'')
            // A bracket the link was written in is not part of it; one of its own ("geo:…(Home)") is.
            ?.let { if (it.endsWith(')') && '(' !in it) it.trimEnd(')') else it }
            ?: return Reading.Place(SharedPlace(oneLine(said)))
        // Words beside the link: the place's name, on the first line of what a maps app shares.
        val beside = said.replace(link, "\n").lines().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty().take(FavoritePlaces.MAX_NAME_CHARS)
        if (link.startsWith("geo:", ignoreCase = true)) return geo(link, beside)
        val uri = parse(link) ?: return Reading.None
        val host = uri.host?.lowercase() ?: return Reading.None
        if (!isMapHost(host)) return Reading.None
        if (isShort(host, uri.path.orEmpty())) return Reading.Short(link, beside)
        return fromLink(uri, host, beside)
    }

    /** What a link that is not a short one says. */
    private fun fromLink(uri: URI, host: String, beside: String): Reading {
        val query = query(uri.rawQuery)
        // Google asks for consent on the way in some countries; where it was going is in the link.
        query["continue"]?.takeIf { host.startsWith("consent.") }?.let { inner ->
            val target = parse(inner)
            return if (target?.host != null && isMapHost(target.host.lowercase()) && !target.host.startsWith("consent.")) fromLink(target, target.host.lowercase(), beside) else Reading.None
        }
        val whole = uri.toString()
        val path = uri.rawPath.orEmpty()
        val named = (PLACE_PATH.find(path)?.groupValues?.get(1)?.let(::decode) ?: query["name"]).orEmpty().let(::oneLine)
        val name = beside.ifEmpty { named.substringBefore(',') }.take(FavoritePlaces.MAX_NAME_CHARS)
        fun at(match: MatchResult?) = match?.let { place("${it.groupValues[1]},${it.groupValues[2]}", name) }

        at(PIN.findAll(whole).lastOrNull())?.let { return it }
        for (key in listOf("destination", "daddr", "coordinate", "ll", "query", "q", "address")) {
            val value = query[key]?.removePrefix("loc:")?.let(::oneLine)?.takeIf { it.isNotEmpty() } ?: continue
            return place(value, name) ?: continue
        }
        if (named.isNotEmpty()) return place(named, name) ?: Reading.None
        SEARCH_PATH.find(path)?.groupValues?.get(1)?.let { place(oneLine(decode(it)), name) }?.let { return it }
        DIR_PATH.find(path)?.groupValues?.get(1)?.let { place(oneLine(decode(it)), name) }?.let { return it }
        return at(AT.find(whole)) ?: Reading.None
    }

    private fun geo(link: String, beside: String): Reading {
        val body = link.substring(4)
        val at = body.substringBefore('?').substringBefore(';')
        val q = query(body.substringAfter('?', ""))["q"]?.let(::oneLine).orEmpty()
        // "geo:0,0?q=33.8,35.5(Joe's)": the label is in brackets, and 0,0 stands for nowhere.
        val label = Regex("""\((.+)\)\s*$""").find(q)?.groupValues?.get(1).orEmpty()
        val asked = q.substringBefore('(').trim()
        val name = beside.ifEmpty { label }
        if (asked.isNotEmpty()) return place(asked, name) ?: Reading.None
        return if (at == "0,0" || !FavoritePlaces.isCoordinates(at)) Reading.None else Reading.Place(SharedPlace(at, name))
    }

    private fun place(destination: String, name: String): Reading.Place? =
        destination.take(FavoritePlaces.MAX_DESTINATION_CHARS).trim().takeIf { it.isNotEmpty() }?.let { Reading.Place(SharedPlace(it, name)) }

    /** Only the maps services: the car is not made to open just any address somebody pastes. */
    internal fun isMapHost(host: String): Boolean =
        host == "maps.app.goo.gl" || host == "goo.gl" || host == "maps.apple.com" || host == "maps.apple" ||
            host == "waze.com" || host == "www.waze.com" || host == "ul.waze.com" ||
            Regex("""(?:(?:www|maps|consent)\.)?google\.(?:com|[a-z]{2}|com?\.[a-z]{2})""").matches(host)

    private fun isShort(host: String, path: String): Boolean = host == "maps.app.goo.gl" || host == "maps.apple" || (host == "goo.gl" && path.startsWith("/maps"))

    private fun parse(link: String): URI? = runCatching { URI(link.replace("|", "%7C").replace(" ", "%20")) }.getOrNull()?.takeIf { it.scheme.equals("https", true) || it.scheme.equals("http", true) }

    private fun decode(text: String): String = runCatching { URLDecoder.decode(text, "UTF-8") }.getOrDefault(text)

    private fun query(raw: String?): Map<String, String> = raw.orEmpty().split('&').filter { '=' in it }.associate { it.substringBefore('=') to decode(it.substringAfter('=')) }

    private fun oneLine(text: String): String = text.map { if (it.isISOControl() || it.isWhitespace()) ' ' else it }.joinToString("").trim().replace(Regex(" +"), " ")
}
