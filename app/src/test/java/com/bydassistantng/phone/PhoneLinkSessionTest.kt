package com.bydassistantng.phone

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.net.InetAddress

/** Who may reach the page the car serves to a phone, and what each request does. */
class PhoneLinkSessionTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val phone = InetAddress.getByName("192.168.43.21")
    private val stranger = InetAddress.getByName("192.168.43.77")

    private class Seen : PhoneLinkSession.Events {
        var connected = 0
        var locked = 0
        val keys = mutableListOf<String>()
        var saveKeys = true
        val progress = mutableListOf<Int>()
        var apk: Pair<File, String>? = null
        var now = PhoneStatus("waiting")
        var installed = listOf(
            PhoneApp("org.example.notes", "Notes \"2\"", "1.4", removable = true, system = false, own = false, fresh = true),
            PhoneApp("com.byd.maps", "Maps", "", removable = false, system = true, own = false, fresh = false),
        )
        val uninstalled = mutableListOf<String>()
        val onPassengerScreen = mutableListOf<String>()
        var hold: java.util.concurrent.CountDownLatch? = null

        override fun onPhoneConnected() {
            connected++
        }

        override fun onLocked() {
            locked++
        }

        override fun onKey(key: String): Boolean {
            keys += key
            return saveKeys
        }

        override fun onUploadProgress(name: String, percent: Int) {
            progress += percent
        }

        override fun onApk(file: File, name: String) {
            apk = file to name
        }

        override fun status() = now

        override fun apps() = installed

        override fun icon(packageName: String): ByteArray? = if (packageName == "org.example.notes") byteArrayOf(1, 2, 3) else null

        override fun uninstall(packageName: String): PhoneStatus {
            hold?.await()
            uninstalled += packageName
            return PhoneStatus("removed")
        }

        val places = mutableListOf<Triple<String, String, Boolean>>()
        var placeAnswer = PhoneStatus("going")

        override fun onPlace(text: String, name: String, save: Boolean): PhoneStatus {
            hold?.await()
            places += Triple(text, name, save)
            return placeAnswer
        }

        override fun passenger(packageName: String): PhoneStatus {
            onPassengerScreen += packageName
            return PhoneStatus("none", "This car has no passenger screen.")
        }
    }

    private val seen = Seen()

    private fun keySession() = PhoneLinkSession(PhoneLinkKind.KEY, "<html>key page</html>", seen, code = CODE)

    private fun apkSession(max: Long = 1_000_000, free: Long = Long.MAX_VALUE) = PhoneLinkSession(
        PhoneLinkKind.APK, "<html>apk page</html>", seen, uploadDirectory = folder.root, maxApkBytes = max, freeBytes = { free }, code = CODE,
    )

    private fun placeSession() = PhoneLinkSession(PhoneLinkKind.PLACE, "<html>place page</html>", seen, code = CODE)

    private fun HttpResponse.state() = Json.parseToJsonElement(text()).jsonObject["state"]?.jsonPrimitive?.content

    @Test
    fun aPlaceIsHandedOnAsItWasPasted() {
        val session = placeSession()
        val go = session.handle(request("POST", "/place", """{"text":" https://maps.app.goo.gl/x \n","name":"","save":"false"}""".toByteArray()))
        assertEquals(200, go.status)
        assertEquals("going", go.state())
        seen.placeAnswer = PhoneStatus("saved")
        assertEquals("saved", session.handle(request("POST", "/place", """{"text":"شارع الحمرا","name":"Joe","save":"true"}""".toByteArray())).state())
        assertEquals(listOf(Triple("https://maps.app.goo.gl/x", "", false), Triple("شارع الحمرا", "Joe", true)), seen.places)
        // Why it did not work goes back to the phone.
        seen.placeAnswer = PhoneStatus("failed", "No place in that.")
        assertTrue(session.handle(request("POST", "/place", """{"text":"x"}""".toByteArray())).text().contains("No place in that."))
    }

    @Test
    fun aPlaceNeedsTheCodeAndAPageOfItsOwn() {
        val body = """{"text":"Beirut","save":"false"}""".toByteArray()
        assertEquals(403, placeSession().handle(request("POST", "/place", body, code = null)).status)
        assertEquals(403, placeSession().handle(request("POST", "/place", body, code = "000000")).status)
        for (other in listOf(keySession(), apkSession())) assertEquals(404, other.handle(request("POST", "/place", body)).status)
        val session = placeSession()
        for (path in listOf("/key", "/apk", "/uninstall", "/passenger")) assertEquals(path, 404, session.handle(request("POST", path, body)).status)
        assertEquals(404, session.handle(request("GET", "/apps")).status)
        assertEquals(400, session.handle(request("POST", "/place", ByteArray(0))).status)
        assertEquals(400, session.handle(request("POST", "/place", "Beirut".toByteArray())).status)
        assertEquals(400, session.handle(request("POST", "/place", """{"text":"  "}""".toByteArray())).status)
        assertEquals(400, session.handle(request("POST", "/place", body, length = PhoneLinkSession.MAX_PLACE_BYTES + 1)).status)
        assertTrue(seen.places.isEmpty())
    }

    /** A request as the page sends it: with the session's code, unless [code] says otherwise (null for none at all). */
    private fun request(
        method: String,
        path: String,
        body: ByteArray = ByteArray(0),
        from: InetAddress = phone,
        query: Map<String, String> = emptyMap(),
        length: Long = body.size.toLong(),
        code: String? = CODE,
    ) = HttpRequest(
        method, path, query, if (code == null) emptyMap() else mapOf(PhoneLinkSession.CODE_HEADER to code), length, ByteArrayInputStream(body), from,
    )

    /** What the page's script does to a key before it posts it. */
    private fun sealed(key: String, pad: ByteArray): ByteArray =
        key.toByteArray().mapIndexed { i, b -> "%02x".format((b.toInt() xor pad[i].toInt()) and 0xFF) }.joinToString("").toByteArray()

    private fun HttpResponse.text() = String(body)
    private fun HttpResponse.ok() = Json.parseToJsonElement(text()).jsonObject.getValue("ok").jsonPrimitive.content == "true"
    private fun HttpResponse.error() = Json.parseToJsonElement(text()).jsonObject["error"]?.jsonPrimitive?.content

    @Test
    fun thePageIsAtThePlainAddressAndDoesNothingWithoutTheCode() {
        val session = keySession()
        // The address is the car and the port, nothing after it: anyone on the network gets the page, which is only words.
        val page = session.handle(request("GET", "/", code = null))
        assertEquals(200, page.status)
        assertEquals("<html>key page</html>", page.text())
        assertEquals(0, seen.connected)
        // But nothing the page can do is done without the code.
        val status = session.handle(request("GET", "/status", code = null))
        assertEquals(403, status.status)
        assertEquals("code", status.error())
        assertEquals(403, session.handle(request("POST", "/key", sealed("sk-or-v1-stolen", session.pad!!), code = null)).status)
        assertTrue(seen.keys.isEmpty())
        assertEquals(0, seen.connected)
        // With it, the phone is in.
        assertEquals(200, session.handle(request("GET", "/status")).status)
        assertEquals(1, seen.connected)
        // There is nothing else at the address, the old kind of path included.
        for (path in listOf("/other", "/$CODE/", "/index.html", "/key/", "//")) {
            assertEquals(path, 404, session.handle(request("GET", path)).status)
        }
    }

    @Test
    fun anAddressFromOutsideTheLocalNetworkGetsNothingEvenWithTheCode() {
        val session = keySession()
        val outside = InetAddress.getByName("203.0.113.9")
        assertEquals(404, session.handle(request("GET", "/", from = outside)).status)
        assertEquals(404, session.handle(request("GET", "/status", from = outside)).status)
        assertEquals(0, seen.connected)
        // The car itself, and anything on the local network, is let in.
        assertTrue(LanAddress.isLocal(InetAddress.getByName("127.0.0.1")))
        assertTrue(LanAddress.isLocal(InetAddress.getByName("172.20.10.3")))
        assertFalse(LanAddress.isLocal(outside))
    }

    @Test
    fun theFirstDeviceWithTheCodeHasTheSessionAndASecondIsTurnedAway() {
        val session = keySession()
        assertEquals(200, session.handle(request("GET", "/status")).status)
        // Someone who overheard the code on the network comes too late.
        val late = session.handle(request("GET", "/status", from = stranger))
        assertEquals(403, late.status)
        assertEquals("other", late.error())
        val pad = session.pad!!
        assertEquals(403, session.handle(request("POST", "/key", sealed("sk-or-v1-stolen", pad), from = stranger)).status)
        assertTrue(seen.keys.isEmpty())
        assertEquals(200, session.handle(request("GET", "/status")).status)
        assertEquals(1, seen.connected)
        // Being turned away for coming second is not a wrong code: it does not count towards closing the session.
        repeat(10) { session.handle(request("GET", "/status", from = stranger)) }
        assertEquals(0, seen.locked)
    }

    @Test
    fun wrongCodesAreCountedAndTheFifthEndsTheSessionForEveryone() {
        val session = keySession()
        // No code at all is a page that has not been given one yet, not a guess.
        repeat(20) { assertEquals(403, session.handle(request("GET", "/status", code = null)).status) }
        // Guesses, of any shape, from anyone.
        for (guess in listOf("000000", "42424", "4242420", "abcdef")) {
            val answer = session.handle(request("GET", "/status", from = stranger, code = guess))
            assertEquals(guess, 403, answer.status)
            assertEquals("code", answer.error())
        }
        assertEquals(0, seen.locked)
        // The phone in the car is not shut out by four of them.
        assertEquals(200, session.handle(request("GET", "/status")).status)
        // The fifth is the last.
        val fifth = session.handle(request("GET", "/status", from = stranger, code = "111111"))
        assertEquals(410, fifth.status)
        assertEquals("locked", fifth.error())
        assertEquals(1, seen.locked)
        // From then on nothing is taken, the right code included, and the car is told once only.
        assertEquals(410, session.handle(request("GET", "/status")).status)
        assertEquals(410, session.handle(request("POST", "/key", sealed("AIzaSy-too-late", session.pad!!))).status)
        assertEquals(410, session.handle(request("GET", "/status", from = stranger, code = "222222")).status)
        assertTrue(seen.keys.isEmpty())
        assertEquals(1, seen.locked)
        assertEquals(PhoneLinkSession.MAX_WRONG_CODES, 5)
    }

    @Test
    fun thePageIsServedWithNothingElseAllowedIntoIt() {
        val page = keySession().handle(request("GET", "/"))
        assertEquals("<html>key page</html>", page.text())
        assertTrue(page.contentType.startsWith("text/html"))
        assertTrue(page.headers.getValue("Content-Security-Policy").contains("default-src 'none'"))
    }

    @Test
    fun aKeyComesBackOutOfWhatThePagePostedAndIsTakenOnce() {
        val session = keySession()
        val pad = session.pad!!
        // As long as a real key, and put together here: text with the exact shape of a key does not belong in a repository.
        val key = "sk-or-v1-" + "0123456789abcdef".repeat(4)
        val posted = sealed(key, pad)
        // What crosses the network is not the key.
        assertFalse(String(posted).contains("sk-or"))
        val answer = session.handle(request("POST", "/key", posted))
        assertEquals(200, answer.status)
        assertTrue(answer.ok())
        assertEquals(listOf(key), seen.keys)
        // One key for one code.
        assertEquals(410, session.handle(request("POST", "/key", posted)).status)
        assertEquals(1, seen.keys.size)
    }

    @Test
    fun whatIsNotAKeyFromThePageIsRefusedAndAKeyThatCouldNotBeSavedCanBeSentAgain() {
        val session = keySession()
        val pad = session.pad!!
        assertEquals(400, session.handle(request("POST", "/key", "sk-or-v1-in-the-clear".toByteArray())).status)
        assertEquals(400, session.handle(request("POST", "/key")).status)
        assertEquals(400, session.handle(request("POST", "/key", ByteArray(4_000) { 'a'.code.toByte() })).status)
        assertTrue(seen.keys.isEmpty())

        seen.saveKeys = false
        val failed = session.handle(request("POST", "/key", sealed("AIzaSy-not-saved", pad)))
        assertEquals(500, failed.status)
        assertFalse(failed.ok())
        seen.saveKeys = true
        assertTrue(session.handle(request("POST", "/key", sealed("AIzaSy-saved", pad))).ok())
    }

    @Test
    fun eachKindOfSessionOnlyTakesWhatItIsFor() {
        assertEquals(404, keySession().handle(request("POST", "/apk", ByteArray(10))).status)
        val apk = apkSession()
        assertNull(apk.pad)
        assertEquals(404, apk.handle(request("POST", "/key", "00".toByteArray())).status)
        assertEquals(404, apk.handle(request("PUT", "/")).status)
        assertEquals(404, apk.handle(request("GET", "/other")).status)
    }

    @Test
    fun anApkIsKeptWholeAndHandedOverWithItsName() {
        val session = apkSession()
        val bytes = ByteArray(300_000) { (it * 31).toByte() }
        val answer = session.handle(request("POST", "/apk", bytes, query = mapOf("name" to "My App 1.2.apk")))
        assertEquals(200, answer.status)
        assertTrue(answer.ok())
        val (file, name) = seen.apk!!
        assertEquals("My App 1.2.apk", name)
        assertEquals(File(folder.root, "upload.apk"), file)
        assertArrayEquals(bytes, file.readBytes())
        assertFalse(File(folder.root, "upload.apk.part").exists())
        // The car's screen is told how far it is, once for each percent and up to the end.
        assertEquals(100, seen.progress.last())
        assertEquals(seen.progress.sorted(), seen.progress)
        assertEquals(seen.progress.distinct(), seen.progress)
        // The next one takes its place.
        assertTrue(session.handle(request("POST", "/apk", ByteArray(10), query = mapOf("name" to "b.apk"))).ok())
        assertEquals(10, File(folder.root, "upload.apk").length())
    }

    @Test
    fun aFileTooLargeForTheCarIsRefusedBeforeAnyOfItIsRead() {
        val tooBig = apkSession(max = 1_000).handle(request("POST", "/apk", ByteArray(2_000)))
        assertEquals(413, tooBig.status)
        assertTrue(tooBig.text().contains("too_big"))
        // Room for the file is not enough: the install needs some too.
        val noRoom = apkSession(free = 5_000 + PhoneLinkSession.SPARE_BYTES - 1).handle(request("POST", "/apk", ByteArray(5_000)))
        assertEquals(413, noRoom.status)
        assertEquals(411, apkSession().handle(request("POST", "/apk")).status)
        assertNull(seen.apk)
        assertTrue(folder.root.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun anUploadThatStopsShortLeavesNothingBehind() {
        val session = apkSession()
        // The phone said 1000 bytes and sent 400.
        val answer = session.handle(request("POST", "/apk", ByteArray(400), length = 1_000))
        assertEquals(400, answer.status)
        assertNull(seen.apk)
        assertTrue(folder.root.listFiles().orEmpty().isEmpty())
        // And the session is not left believing an upload is still going on.
        assertTrue(session.handle(request("POST", "/apk", ByteArray(10))).ok())
    }

    @Test
    fun thePageIsToldHowThingsStand() {
        val session = apkSession()
        seen.now = PhoneStatus("failed", "It was not installed: \"quoted\" <b>", 40)
        val status = Json.parseToJsonElement(session.handle(request("GET", "/status")).text()).jsonObject
        assertEquals("failed", status.getValue("state").jsonPrimitive.content)
        assertEquals("It was not installed: \"quoted\" <b>", status.getValue("detail").jsonPrimitive.content)
        assertEquals("40", status.getValue("percent").jsonPrimitive.content)
    }

    @Test
    fun aFileNameFromThePhoneIsCutDownToWhatCanBeShown() {
        assertEquals("app.apk", PhoneLinkSession.displayName(null))
        assertEquals("app.apk", PhoneLinkSession.displayName("   "))
        assertEquals("evil.apk", PhoneLinkSession.displayName("../../data/evil.apk"))
        assertEquals("evil.apk", PhoneLinkSession.displayName("C:\\Users\\me\\evil.apk"))
        assertEquals("ab.apk", PhoneLinkSession.displayName("a\u0000\nb.apk"))
        assertEquals(80, PhoneLinkSession.displayName("x".repeat(300)).length)
    }

    @Test
    fun thePageIsGivenTheAppsOnTheCarAndTheirIcons() {
        val session = apkSession()
        val answer = session.handle(request("GET", "/apps"))
        assertEquals(200, answer.status)
        val apps = Json.parseToJsonElement(answer.text()).jsonObject.getValue("apps") as kotlinx.serialization.json.JsonArray
        assertEquals(2, apps.size)
        val first = apps[0].jsonObject
        assertEquals("org.example.notes", first.getValue("p").jsonPrimitive.content)
        // A name is whatever its maker wrote: it arrives as it is.
        assertEquals("Notes \"2\"", first.getValue("l").jsonPrimitive.content)
        assertEquals("1.4", first.getValue("v").jsonPrimitive.content)
        assertEquals("true", first.getValue("r").jsonPrimitive.content)
        assertEquals("true", first.getValue("n").jsonPrimitive.content)
        assertEquals("true", apps[1].jsonObject.getValue("s").jsonPrimitive.content)
        assertEquals("false", apps[1].jsonObject.getValue("r").jsonPrimitive.content)

        val icon = session.handle(request("GET", "/icon", query = mapOf("p" to "org.example.notes")))
        assertEquals(200, icon.status)
        assertEquals("image/png", icon.contentType)
        assertArrayEquals(byteArrayOf(1, 2, 3), icon.body)
        assertEquals(404, session.handle(request("GET", "/icon", query = mapOf("p" to "org.example.gone"))).status)
        assertEquals(404, session.handle(request("GET", "/icon")).status)
        // The one picture the page may show is one its script fetched with the code.
        assertTrue(session.handle(request("GET", "/")).headers.getValue("Content-Security-Policy").contains("img-src blob:"))
    }

    @Test
    fun anAppIsUninstalledOrEnabledOnThePassengerScreenOnlyWithTheCode() {
        val session = apkSession()
        val which = mapOf("p" to "org.example.notes")
        // Not without the code, not from a second device, and not by a link (a GET).
        assertEquals(403, session.handle(request("POST", "/uninstall", query = which, code = null)).status)
        assertEquals(403, session.handle(request("GET", "/apps", code = null)).status)
        assertEquals(403, session.handle(request("GET", "/icon", query = which, code = null)).status)
        assertEquals(200, session.handle(request("GET", "/status")).status)
        assertEquals(403, session.handle(request("POST", "/uninstall", query = which, from = stranger)).status)
        assertEquals(403, session.handle(request("POST", "/passenger", query = which, from = stranger)).status)
        assertEquals(404, session.handle(request("GET", "/uninstall", query = which)).status)
        assertEquals(404, session.handle(request("GET", "/passenger", query = which)).status)
        assertTrue(seen.uninstalled.isEmpty())
        assertTrue(seen.onPassengerScreen.isEmpty())

        val removed = session.handle(request("POST", "/uninstall", query = which))
        assertEquals(200, removed.status)
        assertEquals("removed", Json.parseToJsonElement(removed.text()).jsonObject.getValue("state").jsonPrimitive.content)
        assertEquals(listOf("org.example.notes"), seen.uninstalled)

        // What the car said of the passenger screen goes back to the page word for word.
        val passenger = Json.parseToJsonElement(session.handle(request("POST", "/passenger", query = which)).text()).jsonObject
        assertEquals("none", passenger.getValue("state").jsonPrimitive.content)
        assertEquals("This car has no passenger screen.", passenger.getValue("detail").jsonPrimitive.content)
        assertEquals(listOf("org.example.notes"), seen.onPassengerScreen)

        // Which app has to be said, and has to be short enough to be a package's name.
        assertEquals(400, session.handle(request("POST", "/uninstall")).status)
        assertEquals(400, session.handle(request("POST", "/uninstall", query = mapOf("p" to ""))).status)
        assertEquals(400, session.handle(request("POST", "/passenger", query = mapOf("p" to "a".repeat(300)))).status)
        assertEquals(1, seen.uninstalled.size)
    }

    @Test
    fun oneThingAtATimeIsAskedOfTheApps() {
        val session = apkSession()
        val hold = java.util.concurrent.CountDownLatch(1)
        seen.hold = hold
        val first = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val running = first.submit<Int> { session.handle(request("POST", "/uninstall", query = mapOf("p" to "org.example.notes"))).status }
            // The first is still at it (it waits for the latch) when the second comes.
            val deadline = System.currentTimeMillis() + 5_000
            var busy = 0
            while (System.currentTimeMillis() < deadline) {
                busy = session.handle(request("POST", "/passenger", query = mapOf("p" to "org.example.notes"))).status
                if (busy == 409) break
                Thread.sleep(10)
            }
            assertEquals(409, busy)
            hold.countDown()
            assertEquals(200, running.get(5, java.util.concurrent.TimeUnit.SECONDS))
            // And once it is done, the next is taken.
            assertEquals(200, session.handle(request("POST", "/passenger", query = mapOf("p" to "org.example.notes"))).status)
        } finally {
            hold.countDown()
            first.shutdownNow()
        }
    }

    @Test
    fun aKeySessionKnowsNothingOfApps() {
        val session = keySession()
        for (path in listOf("/apps", "/icon")) assertEquals(404, session.handle(request("GET", path, query = mapOf("p" to "org.example.notes"))).status)
        for (path in listOf("/uninstall", "/passenger")) assertEquals(404, session.handle(request("POST", path, query = mapOf("p" to "org.example.notes"))).status)
        assertTrue(seen.uninstalled.isEmpty())
    }

    @Test
    fun aCodeIsSixDigitsAndEachSessionMakesItsOwn() {
        val codes = (1..200).map { PhoneLinkSession.newCode() }
        assertTrue(codes.all { it.length == 6 && it.all(Char::isDigit) })
        // Out of a million, two hundred are nearly all different.
        assertTrue(codes.toSet().size > 150)
        // A code that begins with zeros keeps them.
        val zeros = object : java.security.SecureRandom() {
            override fun nextInt(bound: Int) = 0
        }
        assertEquals("000000", PhoneLinkSession.newCode(zeros))

        // What the QR code carries after the address: the code, and for a key its pad, which no two sessions share.
        val a = PhoneLinkSession(PhoneLinkKind.KEY, "", seen)
        val b = PhoneLinkSession(PhoneLinkKind.KEY, "", seen)
        assertFalse(a.pad!!.contentEquals(b.pad!!))
        assertEquals(a.code + "." + OneTimePad.encode(a.pad!!), a.fragment)
        val apk = apkSession()
        assertEquals(CODE, apk.fragment)
    }

    private companion object {
        const val CODE = "424242"
    }
}
