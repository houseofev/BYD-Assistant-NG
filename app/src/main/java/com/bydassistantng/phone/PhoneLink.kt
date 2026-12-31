package com.bydassistantng.phone

import android.content.Context
import com.bydassistantng.R
import com.bydassistantng.apps.CarApps
import com.bydassistantng.data.LiveService
import com.bydassistantng.data.PreferencesRepository
import com.bydassistantng.data.SecureCredentials
import com.bydassistantng.navigation.FavoritePlace
import com.bydassistantng.navigation.FavoritePlaces
import com.bydassistantng.navigation.NavigationTool
import com.bydassistantng.navigation.SavePlaceResult
import com.bydassistantng.navigation.SharedPlaces
import com.bydassistantng.navigation.ShortLinks
import com.bydassistantng.util.AppLanguage
import com.bydassistantng.util.AppLogger
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "PhoneLink"

// A key is a few dozen characters; an app can be large, but a head unit's storage is not.
private const val MAX_KEY_BODY_BYTES = 4_096L
private const val MAX_APK_BYTES = 1_024L * 1_024 * 1_024

// The page is taken down by itself when nobody has used it for this long: it is not left open on the network.
private const val KEY_IDLE_MS = 10 * 60_000L
private const val APK_IDLE_MS = 30 * 60_000L
private const val AFTER_KEY_MS = 60_000L

// Long enough to send another place, or the same one better.
private const val PLACE_IDLE_MS = 10 * 60_000L

// Long enough for the phone that sent the last wrong code to be told so before the page comes down.
private const val AFTER_LOCK_MS = 300L

// One port for each page, always the same, so that the address is the car's address and a port and nothing after it:
// short, possible to type, and the same next time. If something else on the head unit has taken a port, the system
// picks a free one instead.
private const val GEMINI_KEY_PORT = 8765
private const val OPENROUTER_KEY_PORT = 8766
private const val APK_PORT = 8767
private const val PLACE_PORT = 8768

// An app's icon on the phone's page: enough for a tile on a phone's screen, small enough to send by the dozen.
private const val ICON_PX = 144

/** What the car's screen shows of a pairing with a phone. */
sealed interface PhoneLinkState {
    /** No page is being served: none was asked for, or the one that was has been taken down. */
    data object Off : PhoneLinkState

    /** A page was asked for and is being put up. */
    data object Starting : PhoneLinkState

    /** The car is on no network a phone could be on. */
    data object NoNetwork : PhoneLinkState

    /** The page could not be started. */
    data object StartFailed : PhoneLinkState

    /**
     * The page is up. [qr] is what the QR code holds: the page's address and, after a `#`, what lets the phone in.
     * [address] is the address alone, for typing, with the [pairingCode] the page then asks for; both are set only where
     * typing is enough (a key also needs a pad that only the QR code can carry).
     */
    data class Active(
        val kind: PhoneLinkKind,
        val qr: String,
        val address: String?,
        val pairingCode: String?,
        val phoneConnected: Boolean = false,
        val step: PhoneStep = PhoneStep.Waiting,
    ) : PhoneLinkState
}

/** How far the phone has got. */
sealed interface PhoneStep {
    data object Waiting : PhoneStep
    data object KeySaved : PhoneStep
    data class Receiving(val name: String, val percent: Int) : PhoneStep
    data class Installing(val label: String) : PhoneStep
    data class Installed(val label: String, val packageName: String) : PhoneStep
    data class HandedOver(val label: String) : PhoneStep
    data class InstallFailed(val message: String) : PhoneStep

    /** A place arrived from the phone, and the car is going there or has kept it. */
    data class PlaceTaken(val label: String, val saved: Boolean) : PhoneStep

    /** The phone had an app uninstalled. */
    data class Uninstalled(val label: String) : PhoneStep
}

/**
 * Lets a phone on the same Wi-Fi do for the car what is awkward on the car's own screen: type an API key, or send an
 * APK to install and look after the apps that are there (uninstall one, enable one on the passenger screen). The car serves a small page ([PhonePages]) and shows its address as a QR code; the phone scans it,
 * and what is done on the page arrives here. One pairing at a time, and only while its screen is open: [stop] takes
 * the page down, and it comes down by itself when it is left unused.
 *
 * Who may reach the page and what keeps a key unreadable on the way is in [PhoneLinkSession] and [OneTimePad].
 */
@Singleton
class PhoneLink @Inject constructor(
    @ApplicationContext private val context: Context,
    private val secureCredentials: SecureCredentials,
    private val installer: PhoneApkInstaller,
    private val carApps: CarApps,
    private val preferences: PreferencesRepository,
    private val shortLinks: ShortLinks,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _state = MutableStateFlow<PhoneLinkState>(PhoneLinkState.Off)
    val state: StateFlow<PhoneLinkState> = _state.asStateFlow()

    private var server: LanHttpServer? = null
    private var starting: Job? = null
    private var idle: Job? = null

    private fun text(id: Int, vararg args: Any): String = AppLanguage.string(context, id, *args)

    private fun layout() = PhonePages.Layout(
        language = AppLanguage.locale(context).language,
        // Arabic is the app's one right-to-left language.
        rightToLeft = AppLanguage.isArabic(context),
        appName = text(R.string.app_name),
    )

    /** Shows the page a key for [service] is typed on. The key is saved as that service's as soon as it arrives. */
    @Synchronized
    fun startKey(service: LiveService) {
        val openRouter = service == LiveService.OPENROUTER
        val page = PhonePages.keyPage(
            layout(),
            PhonePages.KeyText(
                title = text(if (openRouter) R.string.api_key_title_openrouter else R.string.api_key_title),
                intro = text(R.string.page_key_intro),
                field = text(R.string.onb_api_label),
                send = text(R.string.page_send),
                done = text(R.string.page_key_done),
                empty = text(if (openRouter) R.string.onb_enter_key_openrouter else R.string.onb_enter_key),
                tooLong = text(R.string.page_key_too_long),
                rescan = text(R.string.page_rescan),
                failed = text(R.string.page_failed),
            ),
        )
        val events = object : PhoneLinkSession.Events {
            override fun onPhoneConnected() = phoneConnected()

            override fun onLocked() = tooManyWrongCodes()

            override fun onKey(key: String): Boolean {
                val saved = runBlocking { secureCredentials.setApiKey(key, service) }
                AppLogger.log(TAG, if (saved) "A key for $service came from the phone and was saved" else "A key came from the phone but could not be saved")
                if (saved) {
                    step(PhoneStep.KeySaved)
                    // The page has said so to the phone; nothing more is to come.
                    stopAfter(AFTER_KEY_MS)
                }
                return saved
            }

            override fun status() = PhoneStatus(if ((state.value as? PhoneLinkState.Active)?.step == PhoneStep.KeySaved) "saved" else "waiting")
        }
        val port = if (openRouter) OPENROUTER_KEY_PORT else GEMINI_KEY_PORT
        start(PhoneLinkSession(PhoneLinkKind.KEY, page, events), port, MAX_KEY_BODY_BYTES, KEY_IDLE_MS)
    }

    /** Shows the page a place is sent from: a link out of a maps app, or an address. */
    @Synchronized
    fun startPlace() {
        val page = PhonePages.placePage(
            layout(),
            PhonePages.PlaceText(
                title = text(R.string.page_place_title),
                intro = text(R.string.page_place_intro),
                field = text(R.string.page_place_field),
                name = text(R.string.page_place_name),
                go = text(R.string.page_place_go),
                save = text(R.string.page_place_save),
                working = text(R.string.page_place_working),
                going = text(R.string.page_place_going),
                saved = text(R.string.page_place_saved),
                empty = text(R.string.page_place_empty),
                needName = text(R.string.page_place_need_name),
                rescan = text(R.string.page_rescan),
                failed = text(R.string.page_failed),
                codeLabel = text(R.string.page_code_label),
                codeContinue = text(R.string.page_code_continue),
                wrongCode = text(R.string.page_code_wrong),
            ),
        )
        val events = object : PhoneLinkSession.Events {
            override fun onPhoneConnected() = phoneConnected()

            override fun onLocked() = tooManyWrongCodes()

            override fun onPlace(text: String, name: String, save: Boolean): PhoneStatus {
                stopAfter(PLACE_IDLE_MS)
                return takePlace(text, name, save)
            }
        }
        start(PhoneLinkSession(PhoneLinkKind.PLACE, page, events), PLACE_PORT, PhoneLinkSession.MAX_PLACE_BYTES, PLACE_IDLE_MS)
    }

    /** Works out what was sent and goes there or keeps it. Where it is does not go into the log. */
    private fun takePlace(sent: String, name: String, save: Boolean): PhoneStatus {
        fun failed(why: Int, vararg args: Any) = PhoneStatus("failed", text(why, *args))
        val place = when (val reading = SharedPlaces.read(sent)) {
            is SharedPlaces.Reading.Place -> reading.place
            is SharedPlaces.Reading.Short -> when (val outcome = shortLinks.resolve(reading)) {
                is ShortLinks.Outcome.Found -> outcome.place
                ShortLinks.Outcome.Offline -> return failed(R.string.page_place_offline)
                ShortLinks.Outcome.NoPlace -> return failed(R.string.page_place_none)
            }
            SharedPlaces.Reading.None -> return failed(R.string.page_place_none)
        }
        AppLogger.log(TAG, "A place came from the phone (${if (FavoritePlaces.isCoordinates(place.destination)) "coordinates" else "an address"}, ${if (save) "to keep" else "to go to"})")
        if (save) {
            return when (runBlocking { preferences.saveFavoritePlace(FavoritePlace(name, place.destination)) }) {
                is SavePlaceResult.Saved -> {
                    step(PhoneStep.PlaceTaken(name, saved = true))
                    PhoneStatus("saved")
                }
                SavePlaceResult.NameTaken -> failed(R.string.favorite_place_name_taken)
                SavePlaceResult.Full -> failed(R.string.favorite_place_full, FavoritePlaces.MAX_PLACES)
                SavePlaceResult.Empty -> failed(R.string.page_place_need_name)
            }
        }
        if (!runBlocking { NavigationTool.goTo(context, place.destination) }) return failed(R.string.page_place_no_app)
        step(PhoneStep.PlaceTaken(place.name.ifEmpty { place.destination }, saved = false))
        return PhoneStatus("going")
    }

    /** Shows the page an APK is sent from. Each one is installed as it arrives, and another can follow. */
    @Synchronized
    fun startInstall() {
        installer.sweep()
        val page = PhonePages.apkPage(
            layout(),
            PhonePages.ApkText(
                title = text(R.string.page_apk_title),
                intro = text(R.string.page_apk_intro),
                choose = text(R.string.page_apk_choose),
                sending = text(R.string.page_apk_sending),
                installing = text(R.string.page_apk_installing),
                done = text(R.string.page_apk_done),
                handed = text(R.string.page_apk_handed),
                another = text(R.string.page_apk_another),
                tooBig = text(R.string.page_apk_too_big),
                rescan = text(R.string.page_rescan),
                failed = text(R.string.page_failed),
                codeLabel = text(R.string.page_code_label),
                codeContinue = text(R.string.page_code_continue),
                wrongCode = text(R.string.page_code_wrong),
                // The page puts the app's name, a count or a version where the braces are.
                apps = PhonePages.AppsText(
                    title = text(R.string.group_apps),
                    tabUser = text(R.string.apps_filter_user, "{n}"),
                    tabAll = text(R.string.apps_filter_all, "{n}"),
                    loading = text(R.string.apps_loading),
                    empty = text(R.string.apps_none_user),
                    chipNew = text(R.string.apps_chip_new),
                    chipSystem = text(R.string.apps_chip_system),
                    version = text(R.string.apps_version, "{v}"),
                    system = text(R.string.page_apps_system),
                    own = text(R.string.page_apps_own),
                    passenger = text(R.string.apps_passenger),
                    passengerWorking = text(R.string.apps_passenger_working),
                    passengerDone = text(R.string.apps_passenger_done, "{app}"),
                    uninstall = text(R.string.apps_uninstall),
                    uninstalling = text(R.string.apps_uninstalling),
                    uninstallAsk = text(R.string.apps_uninstall_title, "{app}"),
                    uninstallBody = text(R.string.apps_uninstall_body),
                    uninstalled = text(R.string.apps_uninstalled, "{app}"),
                    uninstallHanded = text(R.string.apps_uninstall_handed, "{app}"),
                    cancel = text(R.string.action_cancel),
                    close = text(R.string.action_close),
                ),
            ),
        )
        // What is installed from now on is marked as new on the phone's page.
        val since = System.currentTimeMillis()
        val events = object : PhoneLinkSession.Events {
            override fun onPhoneConnected() = phoneConnected()

            override fun onLocked() = tooManyWrongCodes()

            override fun onUploadProgress(name: String, percent: Int) {
                step(PhoneStep.Receiving(name, percent))
                stopAfter(APK_IDLE_MS)
            }

            override fun onApk(file: File, name: String) {
                step(PhoneStep.Installing(name))
                scope.launch {
                    val outcome = installer.install(file, name)
                    AppLogger.log(TAG, "The APK from the phone: ${outcome::class.simpleName}")
                    step(
                        when (outcome) {
                            is PhoneApkInstaller.Outcome.Installed -> PhoneStep.Installed(outcome.label, outcome.packageName)
                            is PhoneApkInstaller.Outcome.HandedOver -> PhoneStep.HandedOver(outcome.label)
                            is PhoneApkInstaller.Outcome.Failed -> PhoneStep.InstallFailed(failureText(outcome))
                        },
                    )
                }
            }

            override fun status(): PhoneStatus = when (val step = (state.value as? PhoneLinkState.Active)?.step) {
                is PhoneStep.Receiving -> PhoneStatus("receiving", percent = step.percent)
                is PhoneStep.Installing -> PhoneStatus("installing")
                is PhoneStep.Installed -> PhoneStatus("installed")
                is PhoneStep.HandedOver -> PhoneStatus("handed")
                is PhoneStep.InstallFailed -> PhoneStatus("failed", step.message)
                else -> PhoneStatus("waiting")
            }

            override fun apps(): List<PhoneApp> = runBlocking { carApps.list() }.let { apps ->
                CarApps.shown(apps, query = "", includeSystem = true, since = since).map {
                    PhoneApp(it.packageName, it.label, it.version, removable = it.removable, system = it.system, own = it.own, fresh = CarApps.isNew(it, since))
                }
            }

            override fun icon(packageName: String): ByteArray? = runBlocking { carApps.iconPng(packageName, ICON_PX) }

            override fun uninstall(packageName: String): PhoneStatus {
                stopAfter(APK_IDLE_MS)
                // The name the phone sent is looked up among the apps that are there: its label is the car's, and so is the say on whether it may go.
                val app = runBlocking { carApps.list() }.firstOrNull { it.packageName == packageName }
                val label = app?.label ?: packageName
                val result = if (app?.removable == true) runBlocking { carApps.uninstall(packageName) } else CarApps.Removal.Failed(CarApps.Reason.NOT_ALLOWED)
                AppLogger.log(TAG, "The phone asked to uninstall an app: ${result::class.simpleName}")
                return when (result) {
                    CarApps.Removal.Removed -> {
                        step(PhoneStep.Uninstalled(label))
                        PhoneStatus("removed")
                    }
                    CarApps.Removal.HandedOver -> PhoneStatus("handed")
                    is CarApps.Removal.Failed -> PhoneStatus("failed", text(R.string.apps_uninstall_failed, label, reasonText(result.reason, result.detail)))
                }
            }

            override fun passenger(packageName: String): PhoneStatus {
                stopAfter(APK_IDLE_MS)
                val app = runBlocking { carApps.list() }.firstOrNull { it.packageName == packageName }
                val label = app?.label ?: packageName
                val result =
                    if (app?.removable == true) runBlocking { carApps.enableOnPassengerScreen(packageName) } else CarApps.Passenger.Failed(CarApps.Reason.NOT_ALLOWED)
                AppLogger.log(TAG, "The phone asked to enable an app on the passenger screen: ${result::class.simpleName}")
                return when (result) {
                    CarApps.Passenger.Enabled -> PhoneStatus("enabled")
                    CarApps.Passenger.NoPassengerScreen -> PhoneStatus("none", text(R.string.apps_passenger_none, label))
                    is CarApps.Passenger.Failed -> PhoneStatus("failed", text(R.string.apps_passenger_failed, label, reasonText(result.reason, result.detail)))
                }
            }
        }
        val session = PhoneLinkSession(
            PhoneLinkKind.APK,
            page,
            events,
            uploadDirectory = installer.directory,
            maxApkBytes = MAX_APK_BYTES,
            freeBytes = installer::freeBytes,
        )
        start(session, APK_PORT, MAX_APK_BYTES, APK_IDLE_MS)
    }

    private fun failureText(failed: PhoneApkInstaller.Outcome.Failed): String = text(
        R.string.install_failed,
        failed.label,
        when (failed.reason) {
            PhoneApkInstaller.Reason.NOT_AN_APK -> text(R.string.install_reason_not_apk)
            PhoneApkInstaller.Reason.NO_INSTALLER -> text(R.string.install_reason_no_installer)
            PhoneApkInstaller.Reason.REJECTED -> text(R.string.install_reason_rejected, failed.detail)
        },
    )

    /** Why the car did not do what was asked of an app, in the app's language. */
    private fun reasonText(reason: CarApps.Reason, detail: String): String = when (reason) {
        CarApps.Reason.NOT_ALLOWED -> text(R.string.apps_reason_not_allowed)
        CarApps.Reason.NO_UNINSTALLER -> text(R.string.apps_reason_no_uninstaller)
        CarApps.Reason.NO_ADB -> text(R.string.apps_reason_no_adb)
        CarApps.Reason.REJECTED -> text(R.string.install_reason_rejected, detail)
    }

    /** Puts the page up, away from the thread of the screens (it opens a socket), and says how that went through [state]. */
    private fun start(session: PhoneLinkSession, port: Int, maxBodyBytes: Long, idleMs: Long) {
        stop()
        _state.value = PhoneLinkState.Starting
        starting = scope.launch(Dispatchers.IO) {
            val address = LanAddress.find()
            val started = if (address == null) {
                null
            } else {
                try {
                    listen(port, maxBodyBytes, session).also { it.start() }
                } catch (e: IOException) {
                    AppLogger.logError(TAG, "The page for the phone could not be started", e)
                    null
                }
            }
            synchronized(this@PhoneLink) {
                // Stopped, or asked for again, while it was being put up: this one is not wanted any more.
                if (starting != coroutineContext[Job]) {
                    started?.close()
                    return@launch
                }
                starting = null
                if (address == null || started == null) {
                    _state.value = if (address == null) PhoneLinkState.NoNetwork else PhoneLinkState.StartFailed
                    return@launch
                }
                server = started
                val typed = "http://${address.hostAddress}:${started.port}"
                val forKey = session.kind == PhoneLinkKind.KEY
                _state.value = PhoneLinkState.Active(
                    kind = session.kind,
                    qr = "$typed/#${session.fragment}",
                    address = typed.takeUnless { forKey },
                    pairingCode = session.code.takeUnless { forKey },
                )
                // Neither the code nor the pad goes into the log, which can be shared.
                AppLogger.log(TAG, "The page for the phone is up (${session.kind}) on port ${started.port}")
                stopAfter(idleMs)
            }
        }
    }

    /** The page's own port, or one the system picks when something else on the head unit has it. */
    private fun listen(port: Int, maxBodyBytes: Long, session: PhoneLinkSession): LanHttpServer = try {
        LanHttpServer(maxBodyBytes, log = { AppLogger.log(TAG, it) }, port = port, handle = session::handle)
    } catch (e: IOException) {
        AppLogger.log(TAG, "Port $port is taken (${e.javaClass.simpleName}): using a free one")
        LanHttpServer(maxBodyBytes, log = { AppLogger.log(TAG, it) }, handle = session::handle)
    }

    /** Someone is guessing at the code: the page comes down, and a new code is shown only when the user asks for one. */
    private fun tooManyWrongCodes() {
        AppLogger.log(TAG, "Too many wrong codes: taking the page down")
        stopAfter(AFTER_LOCK_MS)
    }

    /** Takes the page down. Nothing happens if there is none. */
    @Synchronized
    fun stop() {
        starting?.cancel()
        starting = null
        idle?.cancel()
        idle = null
        server?.let {
            it.close()
            AppLogger.log(TAG, "The page for the phone is down")
        }
        server = null
        _state.value = PhoneLinkState.Off
    }

    @Synchronized
    private fun stopAfter(ms: Long) {
        idle?.cancel()
        idle = scope.launch {
            delay(ms)
            stop()
        }
    }

    private fun phoneConnected() = _state.update { if (it is PhoneLinkState.Active) it.copy(phoneConnected = true) else it }

    private fun step(step: PhoneStep) = _state.update { if (it is PhoneLinkState.Active) it.copy(step = step) else it }
}
