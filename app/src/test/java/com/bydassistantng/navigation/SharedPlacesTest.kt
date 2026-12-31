package com.bydassistantng.navigation

import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** What is pasted from a phone's maps app, and where a short link leads. */
class SharedPlacesTest {
    private fun place(text: String): SharedPlace = (SharedPlaces.read(text) as SharedPlaces.Reading.Place).place

    @Test
    fun aGoogleLinkGoesToThePinAndNotToWhereTheMapWasLooking() {
        assertEquals(
            SharedPlace("33.8980,35.4827", "Raouche Rocks"),
            place("https://www.google.com/maps/place/Raouche+Rocks,+Beirut/@33.8901,35.4700,15z/data=!3m1!4b1!4m6!3m5!1s0x0:0x1!8m2!3d33.8980!4d35.4827!16s"),
        )
        assertEquals("33.8938,35.5018", place("https://maps.google.com/?q=33.8938,35.5018").destination)
        assertEquals("33.8938,35.5018", place("https://www.google.com/maps/search/?api=1&query=33.8938%2C35.5018&query_place_id=x").destination)
        assertEquals("Beirut Airport", place("https://www.google.com/maps/dir/?api=1&destination=Beirut+Airport&travelmode=driving").destination)
        assertEquals("Hamra Street, Beirut", place("https://www.google.com.lb/maps/place/Hamra+Street,+Beirut/").destination)
        assertEquals("33.89,35.47", place("https://www.google.com/maps/@33.89,35.47,15z").destination)
        assertEquals("مطار بيروت", place("https://www.google.com/maps/place/%D9%85%D8%B7%D8%A7%D8%B1+%D8%A8%D9%8A%D8%B1%D9%88%D8%AA/").destination)
    }

    @Test
    fun appleWazeAndGeoLinksAreRead() {
        assertEquals(SharedPlace("33.8938,35.5018", "Cafe Younes"), place("https://maps.apple.com/?ll=33.8938,35.5018&name=Cafe+Younes"))
        assertEquals("1 Main St, Zahle", place("https://maps.apple.com/?address=1%20Main%20St,%20Zahle").destination)
        assertEquals("33.8938,35.5018", place("https://waze.com/ul?ll=33.8938%2C35.5018&navigate=yes").destination)
        assertEquals("33.8938,35.5018", place("geo:33.8938,35.5018?z=15").destination)
        assertEquals(SharedPlace("33.8938,35.5018", "Home"), place("geo:0,0?q=33.8938,35.5018(Home)"))
        assertEquals(SharedPlaces.Reading.None, SharedPlaces.read("geo:0,0"))
    }

    @Test
    fun wordsBesideALinkAreItsName() {
        assertEquals(SharedPlace("33.8938,35.5018", "Joe's Bakery"), place("Joe's Bakery\nSome street\nhttps://maps.google.com/?q=33.8938,35.5018"))
        assertEquals(
            SharedPlaces.Reading.Short("https://maps.app.goo.gl/AbC123", "Joe's Bakery"),
            SharedPlaces.read("Joe's Bakery https://maps.app.goo.gl/AbC123"),
        )
    }

    @Test
    fun aBracketAroundALinkIsNotPartOfIt() {
        assertEquals("33.8938,35.5018", place("Meet here (https://maps.google.com/?q=33.8938,35.5018).").destination)
    }

    @Test
    fun anythingWithoutALinkIsAnAddress() {
        assertEquals(SharedPlace("Hamra Street 12, Beirut"), place("  Hamra Street 12,\n Beirut "))
        assertEquals(SharedPlace("33.8938, 35.5018"), place("33.8938, 35.5018"))
        assertEquals(SharedPlaces.Reading.None, SharedPlaces.read(" \n "))
    }

    @Test
    fun aLinkToAnywhereElseIsNoPlace() {
        for (link in listOf(
            "https://example.com/maps/place/Beirut", "https://google.com.evil.example/maps?q=1.0,2.0", "https://maps.app.goo.gl.evil.example/x",
            "http://192.168.1.1/?q=1.0,2.0", "https://evilgoogle.com/maps?q=1.0,2.0", "https://user@example.com/?q=1.0,2.0",
        )) assertEquals(link, SharedPlaces.Reading.None, SharedPlaces.read(link))
        assertTrue(SharedPlaces.isMapHost("maps.google.co.uk"))
        assertFalse(SharedPlaces.isMapHost("mail.google.com"))
    }

    @Test
    fun googlesConsentPageIsSeenThrough() {
        assertEquals("33.8938,35.5018", place("https://consent.google.com/ml?continue=https://www.google.com/maps?q%3D33.8938,35.5018&gl=DE").destination)
        assertEquals(SharedPlaces.Reading.None, SharedPlaces.read("https://consent.google.com/ml?continue=https://example.com/?q%3D1.0,2.0"))
    }

    // ── short links ──

    private val client = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false).build()

    private fun resolve(server: MockWebServer, name: String = "", allowed: (String) -> Boolean = { true }) =
        ShortLinks(client, allowed) { }.resolve(SharedPlaces.Reading.Short(server.url("/AbC").toString(), name))

    private fun to(where: String) = MockResponse.Builder().code(302).addHeader("Location", where).build()

    @Test
    fun aShortLinkIsFollowedToItsPlace() = MockWebServer().use { server ->
        server.start()
        server.enqueue(to("/again"))
        server.enqueue(to("https://www.google.com/maps/place/Joe/data=!3d33.8980!4d35.4827"))
        assertEquals(ShortLinks.Outcome.Found(SharedPlace("33.8980,35.4827", "Joe's Bakery")), resolve(server, "Joe's Bakery"))
        assertEquals(2, server.requestCount)
    }

    @Test
    fun itStopsWhereItShould() {
        MockWebServer().use { server ->
            server.start()
            // Off to somebody else's site: not opened.
            server.enqueue(to("https://example.com/?q=1.0,2.0"))
            val here = server.hostName
            assertEquals(ShortLinks.Outcome.NoPlace, resolve(server) { it == here })
            assertEquals(1, server.requestCount)
            // A page and no redirect.
            server.enqueue(MockResponse.Builder().code(200).body("<html>").build())
            assertEquals(ShortLinks.Outcome.NoPlace, resolve(server))
            // Round and round.
            repeat(9) { server.enqueue(to("/AbC")) }
            assertEquals(ShortLinks.Outcome.NoPlace, resolve(server))
            assertEquals(7, server.requestCount)
        }
        val gone = MockWebServer().apply { start() }
        val url = gone.url("/AbC").toString()
        gone.close()
        assertEquals(ShortLinks.Outcome.Offline, ShortLinks(client, { true }) { }.resolve(SharedPlaces.Reading.Short(url, "")))
    }
}
