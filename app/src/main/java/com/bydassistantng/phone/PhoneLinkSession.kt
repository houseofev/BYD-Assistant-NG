package com.bydassistantng.phone

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.security.MessageDigest
import java.security.SecureRandom
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject

/** What a session is for: the phone sends the car an API key, or APKs to install (and looks after the apps that are there). */
enum class PhoneLinkKind {
    KEY,
    APK,

    /** The phone sends a place to go to, or to keep as a favorite. */
    PLACE,
}

/** An app on the car, as the page of an APK session lists it. */
internal data class PhoneApp(
    val packageName: String,
    val label: String,
    val version: String,
    /** The user installed it: the page offers to uninstall it, and to enable it on the passenger screen. */
    val removable: Boolean,
    /** It came with the car. */
    val system: Boolean,
    /** It is the assistant itself. */
    val own: Boolean,
    /** It arrived while this session has been up. */
    val fresh: Boolean,
)

/** What the page is told when it asks how things stand on the car. */
internal data class PhoneStatus(val state: String, val detail: String = "", val percent: Int = -1) {
    fun json(): String = buildJsonObject {
        put("state", state)
        put("detail", detail)
        put("percent", percent)
    }.toString()
}

/**
 * One pairing of a phone with the car, from the QR code being shown until it is taken down: who may ask, and what each
 * request does. It knows nothing of sockets or of Android (it is given requests and answers them), so everything that
 * decides whether a stranger gets in can be tested as it is.
 *
 * The page's address is the car's address and a port, nothing more, so that it can be read off the screen and typed.
 * What lets a phone in is the [code] of this session, six digits made anew each time: the QR code carries it after the
 * `#` of the address, where the page reads it by itself, and the car's screen shows it for a phone whose owner typed
 * the address by hand, which the page then asks for it.
 *
 * Who gets in:
 *  - only an address on the local network ([LanAddress.isLocal]): the server listens on every interface, and the mobile
 *    data side is not one a phone in the car comes in on;
 *  - the page itself, to anyone there: it holds nothing but its words. Everything the page can *do* (ask how things
 *    stand, send a key, send an APK, see the apps on the car, uninstall one or enable it on the passenger screen)
 *    needs the code with it;
 *  - not after [MAX_WRONG_CODES] wrong codes: the session is then over for everyone, and the car shows a new code only
 *    when it is asked to, so the six digits cannot be tried one after another;
 *  - only the first device that came with the code: a second one is refused, so a code that was overheard on the
 *    network (the page is plain HTTP) is of no use once the phone in the car has used it.
 */
internal class PhoneLinkSession(
    val kind: PhoneLinkKind,
    private val page: String,
    private val events: Events,
    private val uploadDirectory: File? = null,
    private val maxApkBytes: Long = 0,
    private val freeBytes: () -> Long = { Long.MAX_VALUE },
    val code: String = newCode(),
    /** Only a key is secret on its way up: an APK is not, and has no pad. */
    val pad: ByteArray? = if (kind == PhoneLinkKind.KEY) OneTimePad.newPad() else null,
) {
    interface Events {
        /** The phone has opened the page. */
        fun onPhoneConnected() {}

        /** A key arrived. True when it was saved. */
        fun onKey(key: String): Boolean = false

        fun onUploadProgress(name: String, percent: Int) {}

        /** An APK arrived whole, as [file]; [name] is what the phone called it. Returns at once: the install goes on by itself. */
        fun onApk(file: File, name: String) {}

        /** How things stand, for the page. */
        fun status(): PhoneStatus = PhoneStatus("waiting")

        /** The apps on the car, in the order the page shows them. */
        fun apps(): List<PhoneApp> = emptyList()

        /** The icon of the app [packageName] as a PNG; null when there is none. */
        fun icon(packageName: String): ByteArray? = null

        /** Uninstalls [packageName] and says how that went: `removed`, `handed` (the car's screen asks) or `failed` with why. */
        fun uninstall(packageName: String): PhoneStatus = PhoneStatus("failed")

        /** Enables [packageName] on the passenger screen: `enabled`, `none` (the car has no such screen) or `failed` with why. */
        fun passenger(packageName: String): PhoneStatus = PhoneStatus("failed")

        /** A place arrived: [text] is a maps link or an address. `going`, `saved` (under [name], when [save]) or `failed` with why. */
        fun onPlace(text: String, name: String, save: Boolean): PhoneStatus = PhoneStatus("failed")

        /** Too many wrong codes: nothing more is taken, and the page should come down. */
        fun onLocked() {}
    }

    private var client: InetAddress? = null
    private var wrongCodes = 0
    private var locked = false
    @Volatile private var keyTaken = false
    private val uploading = java.util.concurrent.atomic.AtomicBoolean(false)
    private val changing = java.util.concurrent.atomic.AtomicBoolean(false)

    /** What follows `#` in the address the QR code holds: the code, and for a key its pad after a dot. Never sent by a browser. */
    val fragment: String get() = code + pad?.let { "." + OneTimePad.encode(it) }.orEmpty()

    fun handle(request: HttpRequest): HttpResponse {
        if (!LanAddress.isLocal(request.remote)) return NOT_FOUND
        if (request.method == "GET" && request.path == "/") return HttpResponse(200, "text/html; charset=utf-8", page.toByteArray(), PAGE_HEADERS)
        val what = request.path.removePrefix("/")
        val wanted = when {
            request.method == "GET" && what == "status" -> true
            request.method == "POST" && what == "key" -> kind == PhoneLinkKind.KEY
            request.method == "POST" && what == "apk" -> kind == PhoneLinkKind.APK
            request.method == "POST" && what == "place" -> kind == PhoneLinkKind.PLACE
            request.method == "GET" && (what == "apps" || what == "icon") -> kind == PhoneLinkKind.APK
            request.method == "POST" && (what == "uninstall" || what == "passenger") -> kind == PhoneLinkKind.APK
            else -> false
        }
        if (!wanted) return NOT_FOUND
        admit(request)?.let { return it }
        return when (what) {
            "status" -> HttpResponse.json(200, events.status().json())
            "key" -> takeKey(request)
            "apk" -> takeApk(request)
            "place" -> takePlace(request)
            "apps" -> HttpResponse.json(200, appsJson(events.apps()))
            "icon" -> named(request)?.let(events::icon)?.let { HttpResponse(200, "image/png", it) } ?: NOT_FOUND
            "uninstall" -> change(request, events::uninstall)
            else -> change(request, events::passenger)
        }
    }

    /** The package a request is about: the `p` of its query, when it could be a package's name at all. */
    private fun named(request: HttpRequest): String? = request.query["p"]?.takeIf { it.isNotEmpty() && it.length <= MAX_PACKAGE_NAME }

    /** Something that changes the apps on the car: one at a time, and what the car did is the answer. */
    private fun change(request: HttpRequest, act: (String) -> PhoneStatus): HttpResponse {
        val name = named(request) ?: return HttpResponse.json(400, ok(false))
        if (!changing.compareAndSet(false, true)) return HttpResponse.json(409, ok(false, "busy"))
        return try {
            HttpResponse.json(200, act(name).json())
        } finally {
            changing.set(false)
        }
    }

    private fun appsJson(apps: List<PhoneApp>): String = buildJsonObject {
        putJsonArray("apps") {
            for (app in apps) {
                add(
                    buildJsonObject {
                        put("p", app.packageName)
                        put("l", app.label)
                        put("v", app.version)
                        put("r", app.removable)
                        put("s", app.system)
                        put("o", app.own)
                        put("n", app.fresh)
                    },
                )
            }
        }
    }.toString()

    /**
     * Whether this request may do what it asks: null when it may, else the refusal. It needs the session's code; the
     * first device to bring it is the session's and any other is turned away; and wrong codes are counted, from
     * whoever they come, until the session is closed to everyone.
     */
    private fun admit(request: HttpRequest): HttpResponse? {
        var connected = false
        var lockedNow = false
        val refusal: HttpResponse? = synchronized(this) {
            val given = request.headers[CODE_HEADER].orEmpty()
            when {
                locked -> refused(410, "locked")
                given.isEmpty() -> refused(403, "code")
                // Compared in a time that does not depend on how many digits were right.
                !MessageDigest.isEqual(given.toByteArray(), code.toByteArray()) -> {
                    wrongCodes++
                    if (wrongCodes >= MAX_WRONG_CODES) {
                        locked = true
                        lockedNow = true
                    }
                    refused(if (locked) 410 else 403, if (locked) "locked" else "code")
                }
                client != null && client != request.remote -> refused(403, "other")
                else -> {
                    if (client == null) {
                        client = request.remote
                        connected = true
                    }
                    null
                }
            }
        }
        if (connected) events.onPhoneConnected()
        if (lockedNow) events.onLocked()
        return refusal
    }

    private fun refused(status: Int, why: String) = HttpResponse.json(status, ok(false, why))

    private fun takeKey(request: HttpRequest): HttpResponse {
        val secret = pad ?: return NOT_FOUND
        // One key for one code: a second one would be someone else's, or a page left open.
        if (keyTaken) return HttpResponse.json(410, ok(false))
        if (request.contentLength <= 0 || request.contentLength > secret.size * 2 + 16) return HttpResponse.json(400, ok(false))
        val posted = String(request.body.readBytes(), Charsets.US_ASCII)
        val key = OneTimePad.reveal(posted, secret) ?: return HttpResponse.json(400, ok(false))
        val saved = events.onKey(key)
        if (saved) keyTaken = true
        return HttpResponse.json(if (saved) 200 else 500, ok(saved))
    }

    private fun takePlace(request: HttpRequest): HttpResponse {
        if (request.contentLength <= 0 || request.contentLength > MAX_PLACE_BYTES) return HttpResponse.json(400, ok(false))
        val sent = runCatching { Json.parseToJsonElement(String(request.body.readBytes())).jsonObject }.getOrNull() ?: return HttpResponse.json(400, ok(false))
        fun text(key: String) = (sent[key] as? JsonPrimitive)?.content?.trim().orEmpty()
        val place = text("text")
        if (place.isEmpty()) return HttpResponse.json(400, ok(false))
        if (!changing.compareAndSet(false, true)) return HttpResponse.json(409, ok(false, "busy"))
        return try {
            HttpResponse.json(200, events.onPlace(place, text("name"), save = text("save") == "true").json())
        } finally {
            changing.set(false)
        }
    }

    private fun takeApk(request: HttpRequest): HttpResponse {
        val directory = uploadDirectory ?: return NOT_FOUND
        val length = request.contentLength
        if (length <= 0) return HttpResponse.json(411, ok(false))
        if (length > maxApkBytes || length + SPARE_BYTES > freeBytes()) return HttpResponse.json(413, ok(false, "too_big"))
        // One at a time: the car installs what it was sent before it takes the next.
        if (!uploading.compareAndSet(false, true)) return HttpResponse.json(409, ok(false, "busy"))
        val name = displayName(request.query["name"])
        val part = File(directory, "upload.apk.part")
        val target = File(directory, "upload.apk")
        try {
            directory.mkdirs()
            target.delete()
            var received = 0L
            var reported = -1
            part.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = request.body.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                    received += read
                    val percent = (received * 100 / length).toInt().coerceAtMost(100)
                    if (percent != reported) {
                        reported = percent
                        events.onUploadProgress(name, percent)
                    }
                }
            }
            if (received != length || !part.renameTo(target)) {
                part.delete()
                return HttpResponse.json(400, ok(false))
            }
        } catch (e: IOException) {
            part.delete()
            throw e
        } finally {
            uploading.set(false)
        }
        events.onApk(target, name)
        return HttpResponse.json(200, ok(true))
    }

    private fun ok(ok: Boolean, error: String? = null): String = buildJsonObject {
        put("ok", ok)
        if (error != null) put("error", error)
    }.toString()

    companion object {
        /** Room left on the car after an APK has been taken, for the install itself. */
        const val SPARE_BYTES = 64L * 1024 * 1024

        /** The header the page sends the code in: not the address, which is left clean, and not a cookie, which a browser keeps. */
        const val CODE_HEADER = "x-car-code"
        const val CODE_LENGTH = 6

        /** After this many wrong codes the session takes nothing more: at most this many of a million guesses for each code shown. */
        const val MAX_WRONG_CODES = 5

        private const val MAX_PACKAGE_NAME = 255

        /** A maps link can be long, but not this long. */
        const val MAX_PLACE_BYTES = 16_384L

        // The page runs its own script and talks to nothing but the car; nothing else may be loaded into it. The one kind of
        // picture is an app's icon, which the script fetches from the car with the code and shows from memory (`blob:`).
        private val PAGE_HEADERS = mapOf(
            "Content-Security-Policy" to
                "default-src 'none'; script-src 'unsafe-inline'; style-src 'unsafe-inline'; connect-src 'self'; img-src blob:; base-uri 'none'; form-action 'none'",
        )

        private val NOT_FOUND = HttpResponse.text(404, "Not found")

        /** Six digits, each as likely as any other, the leading zeros kept. */
        fun newCode(random: SecureRandom = SecureRandom()): String =
            (1..CODE_LENGTH).map { '0' + random.nextInt(10) }.joinToString("")

        /** What the phone called the file, cut down to something that can be shown: no path, no control characters, not too long. */
        fun displayName(name: String?): String {
            val base = name.orEmpty().substringAfterLast('/').substringAfterLast('\\').filter { it >= ' ' && it != '\u007f' }.trim()
            return base.take(80).ifEmpty { "app.apk" }
        }
    }
}
