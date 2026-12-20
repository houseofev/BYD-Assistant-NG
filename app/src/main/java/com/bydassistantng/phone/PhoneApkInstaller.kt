package com.bydassistantng.phone

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.StatFs
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import com.bydassistantng.update.InstallHandoff
import com.bydassistantng.update.UpdateFailure
import com.bydassistantng.update.UpdateInstaller
import com.bydassistantng.util.AdbHelper
import com.bydassistantng.util.AppLogger
import dadb.InstallResult
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

private const val TAG = "PhoneApkInstaller"
private const val ADB_CONNECT_TIMEOUT_MS = 10_000L
private const val APK_MIME = "application/vnd.android.package-archive"

/**
 * Installs an APK that a phone sent to the car: over the loopback ADB connection, where an install needs no
 * confirmation screen (a head unit has no usable one), and for the main Android user only (see
 * [com.bydassistantng.util.AppUser] for why not for every user). Without that connection the car's own installer is
 * opened and the user confirms there.
 *
 * The file is sent down the ADB connection by the app itself, not named to the shell for it to read: whether the shell
 * may read an app's folder on shared storage differs from one Android to the next (on an Android 11 emulator it may
 * not, and `pm` was then handed an empty file and called it "not an APK").
 *
 * An APK of this app itself is an update of it, and is given to [UpdateInstaller], which knows how to start the app
 * again once the system has replaced it.
 */
@Singleton
class PhoneApkInstaller @Inject constructor(
    @ApplicationContext private val context: Context,
    private val updateInstaller: UpdateInstaller,
) {
    sealed interface Outcome {
        /** The app's own name, or the file's when it could not be read. */
        val label: String

        data class Installed(override val label: String, val packageName: String) : Outcome

        /** The car's installer has it now; the user confirms on the car's screen. */
        data class HandedOver(override val label: String) : Outcome

        data class Failed(override val label: String, val reason: Reason, val detail: String = "") : Outcome
    }

    enum class Reason { NOT_AN_APK, REJECTED, NO_INSTALLER }

    /** Where a file from the phone is kept until it is installed (shared storage: an update of this app is read from there by the shell). */
    val directory: File
        get() = (context.getExternalFilesDir("phone-apk") ?: File(context.cacheDir, "phone-apk")).apply { mkdirs() }

    /** Removes what an earlier upload left. */
    fun sweep() {
        directory.listFiles()?.forEach { it.delete() }
    }

    fun freeBytes(): Long = try {
        StatFs(directory.path).availableBytes
    } catch (_: IllegalArgumentException) {
        0L
    }

    /** Installs [file], which the phone called [name]. The file is removed afterwards, unless the car's installer still needs it. */
    suspend fun install(file: File, name: String): Outcome {
        val archive = packageArchive(file)
        if (archive == null) {
            file.delete()
            return Outcome.Failed(name, Reason.NOT_AN_APK)
        }
        val label = archive.applicationInfo?.let { app ->
            // A package that is not installed has its resources in the file itself.
            app.sourceDir = file.path
            app.publicSourceDir = file.path
            runCatching { app.loadLabel(context.packageManager).toString() }.getOrNull()
        }?.takeIf { it.isNotBlank() } ?: name
        AppLogger.log(TAG, "An APK from the phone: ${archive.packageName} (${file.length()} bytes)")

        val outcome = if (archive.packageName == context.packageName) updateThisApp(file, archive, label) else installOther(file, archive.packageName, label)
        if (outcome !is Outcome.HandedOver) file.delete()
        return outcome
    }

    private suspend fun updateThisApp(file: File, archive: PackageInfo, label: String): Outcome = try {
        // A silent install never comes back from this call: the system replaces the app and this process with it.
        when (updateInstaller.install(file, PackageInfoCompat.getLongVersionCode(archive))) {
            InstallHandoff.SYSTEM_INSTALLER -> Outcome.HandedOver(label)
        }
    } catch (e: UpdateFailure) {
        if (e.kind == UpdateFailure.Kind.NO_INSTALLER) Outcome.Failed(label, Reason.NO_INSTALLER) else Outcome.Failed(label, Reason.REJECTED, e.kind.name)
    }

    private suspend fun installOther(file: File, packageName: String, label: String): Outcome {
        val adb = AdbHelper.connect(context, ADB_CONNECT_TIMEOUT_MS, socketTimeoutMs = 0) ?: run {
            AppLogger.log(TAG, "No local ADB connection: opening the car's installer")
            return openSystemInstaller(file, label)
        }
        val result = try {
            withContext(Dispatchers.IO) { adb.install(file, *INSTALL_OPTIONS) }
        } catch (e: IOException) {
            AppLogger.log(TAG, "The ADB connection ended during the install: ${e.javaClass.simpleName}")
            return Outcome.Failed(label, Reason.REJECTED, "ADB")
        } finally {
            runCatching { adb.close() }
        }
        return when (result) {
            is InstallResult.Failure -> {
                AppLogger.log(TAG, "The install was refused: ${result.reason.trim().take(200)}")
                Outcome.Failed(label, Reason.REJECTED, installResult(result.reason) ?: "no answer")
            }
            else -> {
                AppLogger.log(TAG, "Installed $packageName")
                Outcome.Installed(label, packageName)
            }
        }
    }

    private fun openSystemInstaller(file: File, label: String): Outcome {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val intent = Intent(Intent.ACTION_VIEW)
            .setDataAndType(uri, APK_MIME)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        return try {
            context.startActivity(intent)
            Outcome.HandedOver(label)
        } catch (_: ActivityNotFoundException) {
            Outcome.Failed(label, Reason.NO_INSTALLER)
        } catch (_: SecurityException) {
            Outcome.Failed(label, Reason.NO_INSTALLER)
        }
    }

    private fun packageArchive(file: File): PackageInfo? = try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.packageManager.getPackageArchiveInfo(file.path, PackageManager.PackageInfoFlags.of(0))
        } else {
            @Suppress("DEPRECATION")
            context.packageManager.getPackageArchiveInfo(file.path, 0)
        }
    } catch (_: Exception) {
        null
    }

    internal companion object {
        /** Replace an app that is there already, and install for the main user only. */
        val INSTALL_OPTIONS = arrayOf("-r", "--user", "0")

        /** Why the system did not install it, as it names it (`INSTALL_FAILED_…`), or null when it did. */
        fun installResult(output: String): String? {
            if (output.contains("Success")) return null
            return Regex("""INSTALL_[A-Z_]+""").find(output)?.value ?: output.trim().take(80).ifEmpty { "no answer" }
        }
    }
}
