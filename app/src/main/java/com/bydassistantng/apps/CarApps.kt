package com.bydassistantng.apps

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Build
import androidx.core.graphics.createBitmap
import com.bydassistantng.util.AdbHelper
import com.bydassistantng.util.AppLogger
import com.bydassistantng.util.AppUser
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "CarApps"
private const val ADB_TIMEOUT_MS = 10_000L

/** An app on the car that has an icon to open it by. */
data class CarApp(
    val packageName: String,
    val label: String,
    /** The version as its maker names it; blank when it names none. */
    val version: String,
    /** It came with the car, or is an update of one that did: it can be opened, not uninstalled. */
    val system: Boolean,
    /** This app itself. */
    val own: Boolean,
    /** When it was installed or last updated, in milliseconds since 1970. */
    val updatedAt: Long,
) {
    /** Whether the Install APK page offers to uninstall it: what the user put on the car, and not this app from inside itself. */
    val removable: Boolean get() = !system && !own
}

/**
 * The apps on the car, for the Install APK page of the settings: which there are, and uninstalling one the user
 * installed.
 *
 * Only apps with a launcher icon are listed: those are the ones a person calls "the apps", and the ones this app is
 * allowed to see (the manifest asks for exactly them, for "open <app>"). An app that came with the car is listed, to be
 * opened, but is never uninstalled: on a head unit, taking a system app away from its user can leave the car without
 * its launcher or its air-conditioning screen.
 *
 * An uninstall goes the way an install does ([com.bydassistantng.phone.PhoneApkInstaller]): over the loopback ADB
 * connection, where it needs no confirmation screen (a head unit has no usable one); without that connection the car's
 * own uninstaller is opened and the user confirms there.
 *
 * An app the user installed can also be enabled for the car's second Android user, the one the passenger screen runs
 * ([AppUser.SECOND_USER]): an install from the phone is for the main user only, so the passenger screen does not have
 * the app until it is asked for. That is done over ADB alone, and only on a car that has that user. This app itself is
 * never enabled there: [AppUser] says what its copy in that user does at every boot.
 */
@Singleton
class CarApps @Inject constructor(@ApplicationContext private val context: Context) {
    sealed interface Removal {
        data object Removed : Removal

        /** The car's uninstaller has it now; the user confirms on the car's screen. */
        data object HandedOver : Removal

        data class Failed(val reason: Reason, val detail: String = "") : Removal
    }

    /** How enabling an app on the passenger screen went. */
    sealed interface Passenger {
        data object Enabled : Passenger

        /** The car has no second user: there is no passenger screen to have the app. */
        data object NoPassengerScreen : Passenger

        data class Failed(val reason: Reason, val detail: String = "") : Passenger
    }

    enum class Reason { NOT_ALLOWED, REJECTED, NO_UNINSTALLER, NO_ADB }

    /** Every app with a launcher icon, in the order of [ORDER]. */
    suspend fun list(): List<CarApp> = withContext(Dispatchers.IO) {
        val pm = context.packageManager
        val launcher = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val found = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                pm.queryIntentActivities(launcher, PackageManager.ResolveInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                pm.queryIntentActivities(launcher, 0)
            }
        } catch (e: RuntimeException) {
            // A package manager with too much to say for one answer: an empty list rather than a crashed page.
            AppLogger.log(TAG, "The apps could not be listed: ${e.javaClass.simpleName}")
            emptyList()
        }
        found.mapNotNull { it.activityInfo?.applicationInfo }
            .distinctBy { it.packageName }
            .map { app ->
                val info = packageInfo(app.packageName)
                CarApp(
                    packageName = app.packageName,
                    label = runCatching { app.loadLabel(pm).toString() }.getOrNull()?.trim().orEmpty().ifEmpty { app.packageName },
                    version = info?.versionName?.trim().orEmpty(),
                    system = isSystem(app),
                    own = app.packageName == context.packageName,
                    updatedAt = info?.lastUpdateTime ?: 0L,
                )
            }
            .sortedWith(ORDER)
    }

    /** The app's icon as a square of [sizePx] pixels; null when it has gone or has none that can be drawn. */
    suspend fun icon(packageName: String, sizePx: Int): Bitmap? = withContext(Dispatchers.IO) {
        try {
            val drawable = context.packageManager.getApplicationIcon(packageName)
            createBitmap(sizePx, sizePx).also { bitmap ->
                drawable.setBounds(0, 0, sizePx, sizePx)
                drawable.draw(Canvas(bitmap))
            }
        } catch (_: PackageManager.NameNotFoundException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }

    /** The app's icon as a PNG file's bytes, for the page a phone is shown; null when there is none. */
    suspend fun iconPng(packageName: String, sizePx: Int): ByteArray? = icon(packageName, sizePx)?.let { bitmap ->
        withContext(Dispatchers.IO) {
            ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
        }
    }

    /** Opens the app; false when it has nothing to open (it was uninstalled meanwhile). */
    fun open(packageName: String): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return false
        return runCatching { context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }.isSuccess
    }

    /**
     * Uninstalls [packageName] for every user of the car. Refused for anything that is not an app the user installed:
     * what the page offers is not trusted here a second time, it is looked up again.
     */
    suspend fun uninstall(packageName: String): Removal {
        if (!isPackageName(packageName) || packageName == context.packageName) return Removal.Failed(Reason.NOT_ALLOWED)
        // Gone already (uninstalled from somewhere else while the page was open): that is what was asked for.
        val app = applicationInfo(packageName) ?: return Removal.Removed
        if (isSystem(app)) return Removal.Failed(Reason.NOT_ALLOWED)

        // The name is one the system gave and has been checked above: nothing in it can be read as more of a command.
        val output = AdbHelper.output(context, "pm uninstall $packageName", ADB_TIMEOUT_MS) ?: run {
            AppLogger.log(TAG, "No local ADB connection: opening the car's uninstaller")
            return openSystemUninstaller(packageName)
        }
        val refused = uninstallResult(output)
        return if (refused == null) {
            AppLogger.log(TAG, "Uninstalled $packageName")
            Removal.Removed
        } else {
            AppLogger.log(TAG, "The uninstall of $packageName was refused: $refused")
            Removal.Failed(Reason.REJECTED, refused)
        }
    }

    /**
     * Enables [packageName] for the passenger screen's user, so that the app is there too. Only for an app the user
     * installed, never this one, and only over ADB: there is no screen of the car's to ask instead.
     */
    suspend fun enableOnPassengerScreen(packageName: String): Passenger {
        if (!isPackageName(packageName) || packageName == context.packageName) return Passenger.Failed(Reason.NOT_ALLOWED)
        val app = applicationInfo(packageName) ?: return Passenger.Failed(Reason.NOT_ALLOWED)
        if (isSystem(app)) return Passenger.Failed(Reason.NOT_ALLOWED)

        // One connection for the three things to know: is there such a user, what the car said, and whether it has the app now.
        val output = AdbHelper.output(context, passengerCommand(packageName), ADB_TIMEOUT_MS) ?: run {
            AppLogger.log(TAG, "No local ADB connection: the app cannot be enabled on the passenger screen")
            return Passenger.Failed(Reason.NO_ADB)
        }
        return passengerResult(output, packageName).also {
            AppLogger.log(TAG, "Enabling $packageName on the passenger screen: ${if (it is Passenger.Failed) "refused (${it.detail})" else it::class.simpleName}")
        }
    }

    private fun openSystemUninstaller(packageName: String): Removal {
        val intent = Intent(Intent.ACTION_DELETE, Uri.fromParts("package", packageName, null)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return try {
            context.startActivity(intent)
            Removal.HandedOver
        } catch (_: ActivityNotFoundException) {
            Removal.Failed(Reason.NO_UNINSTALLER)
        } catch (_: SecurityException) {
            Removal.Failed(Reason.NO_UNINSTALLER)
        }
    }

    private fun applicationInfo(packageName: String): ApplicationInfo? = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getApplicationInfo(packageName, 0)
        }
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

    private fun packageInfo(packageName: String): PackageInfo? = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageInfo(packageName, 0)
        }
    } catch (_: PackageManager.NameNotFoundException) {
        null
    }

    companion object {
        /** By name as a person reads it, capitals and small letters together; two apps of one name by their package. */
        val ORDER: Comparator<CarApp> = compareBy<CarApp, String>(String.CASE_INSENSITIVE_ORDER) { it.label }.thenBy { it.packageName }

        private val PACKAGE_NAME = Regex("""[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+""")

        /** Whether [name] has the shape of an Android package name, which is all that may be put into a shell command. */
        fun isPackageName(name: String): Boolean = name.length <= 255 && PACKAGE_NAME.matches(name)

        /** An app that came with the car, also once it has been updated. */
        fun isSystem(app: ApplicationInfo): Boolean = isSystem(app.flags)

        internal fun isSystem(flags: Int): Boolean = flags and (ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0

        private const val PART = "@@part@@"

        /** The shell's part of [enableOnPassengerScreen]: the users, the request, and the second user's packages of that name. */
        internal fun passengerCommand(packageName: String): String {
            val user = AppUser.SECOND_USER
            return "pm list users; echo $PART; pm install-existing --user $user $packageName 2>&1; echo $PART; pm list packages --user $user $packageName 2>&1"
        }

        /**
         * What [passengerCommand] printed, read: no second user means no passenger screen; otherwise what counts is
         * whether that user has the package afterwards, because the request says "installed" also when the car refused it.
         */
        internal fun passengerResult(output: String, packageName: String): Passenger {
            val parts = output.split(PART)
            if (parts.size != 3) return Passenger.Failed(Reason.REJECTED, output.trim().take(80).ifEmpty { "no answer" })
            val (users, answer, packages) = parts
            if (!Regex("""UserInfo\{${AppUser.SECOND_USER}:""").containsMatchIn(users)) return Passenger.NoPassengerScreen
            if (packages.lineSequence().any { it.trim() == "package:$packageName" }) return Passenger.Enabled
            val said = answer.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty()
            return Passenger.Failed(Reason.REJECTED, said.take(80).ifEmpty { "no answer" })
        }

        /** Why the system did not uninstall it, as it names it (`DELETE_FAILED_…`), or null when it did. */
        fun uninstallResult(output: String): String? {
            if (output.lineSequence().any { it.trim() == "Success" }) return null
            return Regex("""DELETE_FAILED_[A-Z_]+""").find(output)?.value ?: output.trim().take(80).ifEmpty { "no answer" }
        }

        /**
         * What the page shows of [apps]: those the user installed, or with [includeSystem] all of them; only those whose
         * name or package has [query] in it; and what was installed or updated since [since] first, so that an app that
         * has just arrived from the phone is not somewhere down the list.
         */
        fun shown(apps: List<CarApp>, query: String, includeSystem: Boolean, since: Long): List<CarApp> {
            val wanted = query.trim()
            return apps
                .filter { includeSystem || !it.system }
                .filter { wanted.isEmpty() || it.label.contains(wanted, ignoreCase = true) || it.packageName.contains(wanted, ignoreCase = true) }
                .sortedWith(compareByDescending<CarApp> { isNew(it, since) }.then(ORDER))
        }

        /** Installed or updated while the page has been open. */
        fun isNew(app: CarApp, since: Long): Boolean = app.updatedAt >= since
    }
}
