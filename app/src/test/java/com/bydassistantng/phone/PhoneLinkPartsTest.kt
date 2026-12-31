package com.bydassistantng.phone

import com.google.zxing.common.BitMatrix
import com.google.zxing.qrcode.decoder.Decoder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.security.SecureRandom

/** The smaller parts of the pairing with a phone: the pad that hides a key, the car's address, the pages and the code. */
class PhoneLinkPartsTest {
    private fun sealed(text: String, pad: ByteArray): String =
        text.toByteArray().mapIndexed { i, b -> "%02x".format((b.toInt() xor pad[i].toInt()) and 0xFF) }.joinToString("")

    // ── The pad ─────────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun aKeyComesBackWithThePadItWasHiddenWithAndNotWithAnother() {
        val pad = OneTimePad.newPad()
        // Put together here, so that no text with the exact shape of a key is in the repository.
        val key = "AIza" + "SyA-1234567890_abcdefghijklmnopqrstu"
        assertEquals(key, OneTimePad.reveal(sealed(key, pad), pad))
        assertEquals(key, OneTimePad.reveal("  " + sealed(key, pad).uppercase() + "\n", pad))
        // With the wrong pad what comes out is noise, which is not taken for a key.
        val wrong = (1..50).count { OneTimePad.reveal(sealed(key, pad), OneTimePad.newPad()) != null }
        assertEquals(0, wrong)
    }

    @Test
    fun whatThePageWouldNeverSendIsNotAKey() {
        val pad = OneTimePad.newPad()
        assertNull(OneTimePad.reveal("", pad))
        assertNull(OneTimePad.reveal("sk-or-v1-plain", pad))
        assertNull(OneTimePad.reveal("abc", pad))
        assertNull(OneTimePad.reveal(sealed("x".repeat(OneTimePad.LENGTH + 1), pad + pad), pad))
        // A key with a space or a line break in it is a paste gone wrong.
        assertNull(OneTimePad.reveal(sealed("sk-or v1", pad), pad))
        assertEquals("x".repeat(OneTimePad.LENGTH), OneTimePad.reveal(sealed("x".repeat(OneTimePad.LENGTH), pad), pad))
    }

    @Test
    fun aPadIsNewEachTimeAndTravelsAsPlainAddressText() {
        val a = OneTimePad.newPad()
        val b = OneTimePad.newPad()
        assertEquals(OneTimePad.LENGTH, a.size)
        assertFalse(a.contentEquals(b))
        val text = OneTimePad.encode(a)
        // Nothing an address would have to escape, and no padding.
        assertTrue(text, text.all { it.isLetterOrDigit() || it == '-' || it == '_' })
        assertEquals(168, text.length)
        // The same bytes for the same seed: it is the random source that makes it new, nothing else.
        assertTrue(OneTimePad.newPad(SecureRandom()).size == OneTimePad.LENGTH)
    }

    // ── The car's address ───────────────────────────────────────────────────────────────────────────────────

    private fun candidate(name: String, address: String) = LanAddress.Candidate(name, InetAddress.getByName(address))

    @Test
    fun theCarsWifiAddressIsTheOneAPhoneIsSentTo() {
        val picked = LanAddress.pick(
            listOf(
                candidate("rmnet_data0", "10.74.12.9"),
                candidate("eth0", "192.168.5.2"),
                candidate("wlan0", "192.168.43.37"),
                candidate("wlan0", "fe80::1"),
            ),
        )
        assertEquals("192.168.43.37", picked?.address?.hostAddress)
    }

    @Test
    fun aHotspotOfTheCarsOwnCountsAndMobileDataNeverDoes() {
        assertEquals("192.168.43.1", LanAddress.pick(listOf(candidate("rmnet0", "10.1.2.3"), candidate("swlan0", "192.168.43.1")))?.address?.hostAddress)
        assertEquals("172.20.10.4", LanAddress.pick(listOf(candidate("wlan1", "172.20.10.4")))?.address?.hostAddress)
        assertNull(LanAddress.pick(listOf(candidate("rmnet_data1", "10.9.8.7"), candidate("ccmni0", "10.5.5.5"), candidate("lo", "127.0.0.1"))))
        // A public address is not a network the phone is on with the car.
        assertNull(LanAddress.pick(listOf(candidate("wlan0", "8.8.8.8"))))
        assertNull(LanAddress.pick(emptyList()))
    }

    // ── The pages ───────────────────────────────────────────────────────────────────────────────────────────

    private val layout = PhonePages.Layout("en", rightToLeft = false, appName = "BYD Assistant NG")

    private fun keyText(title: String = "Gemini API key", done: String = "Saved on the car.") =
        PhonePages.KeyText(title, "Type the key.", "API key", "Send to the car", done, "Enter a key.", "Too long.", "Scan again.", "Not taken.")

    @Test
    fun theKeyPageNeverPostsTheKeyAsItWasTyped() {
        val page = PhonePages.keyPage(layout, keyText())
        assertTrue(page.contains("<title>Gemini API key</title>"))
        // The code and the pad are read from the part of the address that is not sent, and taken out of the address bar.
        assertTrue(page.contains("location.hash"))
        assertTrue(page.contains("history.replaceState(null, '', location.pathname)"))
        // Without both nothing is posted; with them the key is combined with the pad and the code goes in a header.
        assertTrue(page.contains("if (!code || !secret.length) stop();"))
        assertTrue(page.contains("bytes[i] ^ secret[i]"))
        assertTrue(page.contains("ask('key'"))
        assertTrue(page.contains("'X-Car-Code': code"))
        assertFalse(page.contains("body: field.value"))
        // Nothing is fetched from anywhere else.
        assertFalse(page.contains("http://"))
        assertFalse(page.contains("https://"))
    }

    @Test
    fun wordsFromTheAppCannotBreakOutOfThePage() {
        val page = PhonePages.keyPage(layout, keyText(title = "<script>alert(1)</script> & \"q\"", done = "</script><script>alert(2)</script>"))
        assertFalse(page.contains("<script>alert(1)"))
        assertTrue(page.contains("&lt;script&gt;alert(1)&lt;/script&gt; &amp; &quot;q&quot;"))
        // In the script's own words too: the closing tag is not there to end the script early.
        assertFalse(page.contains("</script><script>alert(2)"))
        assertEquals(1, Regex("<script>").findAll(page).count())
        assertEquals("&lt;a href=&#39;x&#39;&gt;", PhonePages.escape("<a href='x'>"))
    }

    @Test
    fun anArabicPageIsLaidOutFromTheRight() {
        val arabic = PhonePages.apkPage(
            PhonePages.Layout("ar", rightToLeft = true, appName = "BYD Assistant NG"),
            PhonePages.ApkText(
                "تثبيت تطبيق", "اختر ملف APK.", "اختر ملف APK", "جارٍ الإرسال…", "جارٍ التثبيت…", "تم.", "أكّد.", "آخر", "كبير", "امسح", "فشل",
                codeLabel = "الرمز", codeContinue = "متابعة", wrongCode = "الرمز غير صحيح", apps = appsText(),
            ),
        )
        assertTrue(arabic.contains("<html lang=\"ar\" dir=\"rtl\">"))
        assertTrue(arabic.contains("تثبيت تطبيق"))
        assertTrue(arabic.contains("type=\"file\""))
        assertTrue(arabic.contains("'apk?name=' + encodeURIComponent(apk.name)"))
        assertTrue(arabic.contains("ask('status')"))
        // Opened from an address typed by hand, the page asks for the code on the car's screen: digits, sent with the file too.
        assertTrue(arabic.contains("<form id=\"gate\""))
        assertTrue(arabic.contains("inputmode=\"numeric\""))
        assertTrue(arabic.contains("الرمز غير صحيح"))
        assertTrue(arabic.contains("request.setRequestHeader('X-Car-Code', code)"))
        assertTrue(PhonePages.keyPage(layout, keyText()).contains("dir=\"ltr\">"))
    }

    private fun placeText(title: String = "Send a place to the car", empty: String = "Paste a link first.") = PhonePages.PlaceText(
        title, "Paste a link.", "Link or address", "Name", "Go there now", "Save", "Working", "Going", "Saved", empty, "Needs a name", "Scan again.",
        "Not done.", "Code", "Continue", "Wrong code",
    )

    @Test
    fun thePlacePageHasItsTwoButtonsAndNoWordOfItCanBreakOut() {
        val page = PhonePages.placePage(layout, placeText())
        for (id in listOf("gate", "code", "place", "where", "go", "called", "keep", "message")) assertEquals(id, 1, Regex("id=\"$id\"").findAll(page).count())
        assertTrue(page.contains("Go there now"))
        assertFalse(page.contains("id=\"sheet\""))
        val odd = PhonePages.placePage(layout, placeText(title = "<b>x</b>", empty = "</script><script>alert(1)</script>"))
        assertFalse(odd.contains("<b>x</b>"))
        assertEquals(Regex("<script").findAll(page).count(), Regex("<script").findAll(odd).count())
    }

    private fun appsText(title: String = "Apps on the car", passenger: String = "Enable app on passenger screen - When Applicable") =
        PhonePages.AppsText(
            title = title, tabUser = "Installed by you ({n})", tabAll = "All ({n})", loading = "Looking…", empty = "Nothing yet.",
            chipNew = "New", chipSystem = "System", version = "Version {v}", system = "It came with the car.", own = "The assistant itself.",
            passenger = passenger, passengerWorking = "Enabling…", passengerDone = "{app} is on the passenger screen.",
            uninstall = "Uninstall", uninstalling = "Uninstalling…", uninstallAsk = "Uninstall {app}?", uninstallBody = "Its data goes too.",
            uninstalled = "{app} was uninstalled.", uninstallHanded = "Confirm on the car for {app}.", cancel = "Cancel", close = "Close",
        )

    private fun apkText(apps: PhonePages.AppsText = appsText()) = PhonePages.ApkText(
        "Install an app", "Choose an APK.", "Choose an APK file", "Sending…", "Installing…", "Installed.", "Confirm on the car.", "Another",
        "Too big.", "Scan again.", "Not taken.", codeLabel = "Code", codeContinue = "Continue", wrongCode = "Wrong code.", apps = apps,
    )

    @Test
    fun theAppsOnTheCarAreAWallOfTilesInASheetOverThePage() {
        val page = PhonePages.apkPage(layout, apkText())
        // The button that brings the sheet up, the sheet itself, its two tabs and its tiles.
        assertTrue(page.contains("<button id=\"appsOpen\" type=\"button\" class=\"quiet\">Apps on the car</button>"))
        assertTrue(page.contains("<section id=\"sheet\" class=\"sheet\" hidden role=\"dialog\""))
        assertTrue(page.contains("id=\"tabMine\""))
        assertTrue(page.contains("id=\"tabAll\""))
        assertTrue(page.contains("id=\"tiles\" class=\"tiles\""))
        // The tabs carry their counts, and the first is what the user installed.
        assertTrue(page.contains("T.apps.tabUser.replace('{n}', mine.length)"))
        assertTrue(page.contains("\"tabUser\":\"Installed by you ({n})\""))
        // Flat, square, and the same colour for the same app every time.
        assertTrue(page.contains(".sheet .tile::before { content: ''; display: block; padding-top: 100%; }"))
        assertTrue(page.contains("border-radius: 0; background: var(--c, #0050ef)"))
        assertTrue(page.contains("tile.style.setProperty('--c', tint(a.p))"))
        // The list, the icons and what is asked of an app all go with the code.
        assertTrue(page.contains("ask('apps')"))
        assertTrue(page.contains("ask('icon?p=' + encodeURIComponent(p))"))
        assertTrue(page.contains("ask(path + '?p=' + encodeURIComponent(a.p), { method: 'POST' })"))
        assertTrue(page.contains("change('uninstall', a, actRemove"))
        assertTrue(page.contains("change('passenger', a, actPassenger"))
        // An uninstall is asked about once more before it is sent.
        assertTrue(page.contains("if (!sure) { sure = true;"))
        // Still nothing from anywhere but the car.
        assertFalse(page.contains("http://"))
        assertFalse(page.contains("https://"))
        // The key page has none of it.
        assertFalse(PhonePages.keyPage(layout, keyText()).contains("id=\"sheet\""))
    }

    /** The names a page's script declares at its top: its functions, and what it keeps in `const` and `let`. */
    private fun declared(page: String): List<String> {
        val script = page.substringAfter("<script>").substringBefore("</script>")
        return script.lines().flatMap { line ->
            when {
                line.startsWith("function ") || line.startsWith("async function ") -> listOf(line.substringAfter("function ").substringBefore("("))
                // The page's words are one line of JSON, which declares only `T`.
                line.startsWith("const T = ") -> listOf("T")
                line.startsWith("const ") || line.startsWith("let ") ->
                    Regex("""(?:^|,\s*)(\w+)\s*=[^=]""").findAll(line.substringAfter(" ")).map { it.groupValues[1] }.toList()
                else -> emptyList()
            }
        }
    }

    @Test
    fun noNameIsDeclaredTwiceInAPagesScript() {
        // A browser refuses the whole script for one name declared twice, and the page is then a page that does nothing.
        for (page in listOf(PhonePages.apkPage(layout, apkText()), PhonePages.keyPage(layout, keyText()), PhonePages.placePage(layout, placeText()))) {
            val names = declared(page)
            assertTrue(names.containsAll(listOf("T", "message", "say", "code", "ask", "forget")))
            assertEquals(names.groupingBy { it }.eachCount().filterValues { it > 1 }.keys.toString(), names.size, names.toSet().size)
        }
        val apk = declared(PhonePages.apkPage(layout, apkText()))
        assertTrue(apk.containsAll(listOf("pick", "choose", "sheet", "tiles", "apps", "sheetOpen", "draw", "load", "change", "show", "shut")))
    }

    @Test
    fun thePassengerButtonSaysWhatItWasAskedToSay() {
        val page = PhonePages.apkPage(layout, apkText())
        assertTrue(page.contains("<button id=\"actPassenger\" type=\"button\" class=\"quiet\">Enable app on passenger screen - When Applicable</button>"))
        // It is offered for what the user installed, like the uninstall, and for nothing else.
        assertTrue(page.contains("actPassenger.hidden = !a.r; actRemove.hidden = !a.r;"))
        // Words from the app cannot break out of the sheet either.
        val odd = PhonePages.apkPage(layout, apkText(appsText(title = "<b>Apps</b>", passenger = "</script><script>alert(3)</script>")))
        assertFalse(odd.contains("<b>Apps</b>"))
        assertFalse(odd.contains("</script><script>alert(3)"))
        assertEquals(1, Regex("<script>").findAll(odd).count())
    }

    // ── The code ────────────────────────────────────────────────────────────────────────────────────────────

    private fun read(code: QrMatrix): String {
        val bits = BitMatrix(code.size)
        for (y in 0 until code.size) for (x in 0 until code.size) if (code[x, y]) bits.set(x, y)
        return Decoder().decode(bits).text
    }

    @Test
    fun theCodeReadsBackAsTheAddressItWasMadeFromFragmentIncluded() {
        val forKey = "http://192.168.43.37:8765/#424242." + OneTimePad.encode(OneTimePad.newPad())
        val code = QrCode.encode(forKey)
        assertEquals(forKey, read(code))
        // Not so dense that a phone has trouble with it on a car's screen: version 13 at most (69 squares a side).
        assertTrue("was ${code.size}", code.size <= 69)

        val forApk = "http://192.168.43.37:8767/#424242"
        val small = QrCode.encode(forApk)
        assertEquals(forApk, read(small))
        assertTrue(small.size < code.size)
    }

    // ── The install ─────────────────────────────────────────────────────────────────────────────────────────

    @Test
    fun theInstallIsForTheMainUserAndItsAnswerIsReadAsTheSystemGivesIt() {
        // A plain install would also put the app into the car's second Android user.
        assertEquals(listOf("-r", "--user", "0"), PhoneApkInstaller.INSTALL_OPTIONS.toList())
        assertNull(PhoneApkInstaller.installResult("Success\n"))
        assertEquals("INSTALL_FAILED_NO_MATCHING_ABIS", PhoneApkInstaller.installResult("Failure [INSTALL_FAILED_NO_MATCHING_ABIS: Failed to extract native libraries, res=-113]"))
        assertEquals("INSTALL_FAILED_UPDATE_INCOMPATIBLE", PhoneApkInstaller.installResult("Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE: signatures do not match]"))
        assertEquals("no answer", PhoneApkInstaller.installResult("  "))
        assertEquals("cat: no such file", PhoneApkInstaller.installResult("cat: no such file\n"))
    }
}
