package com.bydassistantng.ui.settings

import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.bydassistantng.R
import com.bydassistantng.apps.CarApp
import com.bydassistantng.apps.CarApps
import com.bydassistantng.phone.PhoneLinkKind
import com.bydassistantng.phone.PhoneLinkState
import com.bydassistantng.phone.PhoneStep
import com.bydassistantng.ui.AppAlertDialog
import com.bydassistantng.ui.QrImage
import com.bydassistantng.ui.phoneLinkStatus

/**
 * Install APK: an app is sent from a phone on the same Wi-Fi and installed on the car, and the apps that are on the car
 * are listed underneath, to be opened or (those the user installed) uninstalled. The page the phone opens is only up
 * while its code is on this screen: leaving the page of settings, or pressing Stop, takes it down.
 */
@Composable
internal fun InstallPane(viewModel: SettingsViewModel) {
    val link by viewModel.phoneLink.collectAsState()
    // A pairing for a key (the Assistant page's) is not this page's to show.
    val state = if ((link as? PhoneLinkState.Active)?.kind.let { it != null && it != PhoneLinkKind.APK }) PhoneLinkState.Off else link
    DisposableEffect(Unit) { onDispose { viewModel.stopPhoneLink() } }

    val apps by viewModel.carApps.collectAsState()
    LaunchedEffect(Unit) { viewModel.openCarApps() }
    // An app that has just arrived from the phone belongs in the list at once.
    val step = (state as? PhoneLinkState.Active)?.step
    LaunchedEffect(step) { if (step is PhoneStep.Installed || step is PhoneStep.Uninstalled) viewModel.refreshCarApps() }
    // The car's own installer and uninstaller (the way without ADB) are other screens: what they did shows on coming back.
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_RESUME) viewModel.refreshCarApps() }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
        SettingsSection(stringResource(R.string.group_from_phone)) {
            row {
                val active = state is PhoneLinkState.Active || state is PhoneLinkState.Starting
                SettingRow(
                    title = stringResource(R.string.install_title),
                    subtitle = stringResource(R.string.install_desc),
                    trailing = {
                        SettingButton(
                            label = stringResource(if (active) R.string.install_stop else R.string.install_show_code),
                            primary = !active,
                            onClick = { if (active) viewModel.stopPhoneLink() else viewModel.startPhoneInstall() },
                        )
                    },
                )
            }
            when (state) {
                is PhoneLinkState.Active -> row { InstallCode(state, onOpen = viewModel::openInstalledApp) }
                PhoneLinkState.Starting -> row {
                    CircularProgressIndicator(modifier = Modifier.padding(20.dp).size(28.dp), strokeWidth = 3.dp)
                }
                PhoneLinkState.NoNetwork -> row { SettingNote(stringResource(R.string.phone_no_network)) }
                PhoneLinkState.StartFailed -> row { SettingNote(stringResource(R.string.phone_start_failed)) }
                PhoneLinkState.Off -> Unit
            }
        }
        AppsSection(apps, viewModel)
        SettingsSection(stringResource(R.string.group_good_to_know)) {
            row { SettingRow(title = stringResource(R.string.install_how_title), subtitle = stringResource(R.string.install_how_desc)) }
            row { SettingNote(stringResource(R.string.install_trust_note)) }
        }
    }
}

/** The code to scan, what to do with it, the address for a phone that will not scan, and how the transfer stands. */
@Composable
private fun InstallCode(state: PhoneLinkState.Active, onOpen: (String) -> Unit) {
    Row(
        modifier = Modifier.padding(20.dp),
        horizontalArrangement = Arrangement.spacedBy(24.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        QrImage(state.qr, modifier = Modifier.size(250.dp))
        Column {
            Text(stringResource(R.string.install_steps), fontSize = 15.sp, lineHeight = 23.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            state.address?.let { address ->
                Text(
                    stringResource(R.string.phone_address),
                    fontSize = 14.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 12.dp),
                )
                // An address reads from left to right in every language.
                CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Ltr) {
                    Text(address, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.onSurface)
                }
                // A page opened from the typed address has not got the code the QR code carries, and asks for it.
                state.pairingCode?.let { code ->
                    Text(
                        stringResource(R.string.phone_code_line, code.chunked(3).joinToString(" ")),
                        fontSize = 15.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 4.dp),
                    )
                }
            }
            val failed = state.step is PhoneStep.InstallFailed
            Text(
                phoneLinkStatus(state),
                fontSize = 17.sp,
                lineHeight = 24.sp,
                fontWeight = FontWeight.SemiBold,
                color = if (failed) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                modifier = Modifier.padding(top = 16.dp),
            )
            (state.step as? PhoneStep.Installed)?.let { installed ->
                SettingButton(label = stringResource(R.string.install_open), onClick = { onOpen(installed.packageName) })
            }
        }
    }
}

/**
 * The apps on the car: a search box and a choice between what the user installed and everything, then a row for each
 * app with its icon, a button to open it and, for one the user installed, a button to uninstall it (asked once more
 * before it is done).
 */
@Composable
private fun AppsSection(state: CarAppsState, viewModel: SettingsViewModel) {
    var query by rememberSaveable { mutableStateOf("") }
    var everything by rememberSaveable { mutableStateOf(false) }
    // The app the user is being asked about, by its package: the dialog goes if the app does.
    var asking by rememberSaveable { mutableStateOf<String?>(null) }
    val shown = remember(state.apps, query, everything, state.since) { CarApps.shown(state.apps, query, everything, state.since) }
    val installedByUser = state.apps.count { !it.system }

    SettingsSection(stringResource(R.string.group_apps)) {
        row {
            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                SearchField(
                    query = query,
                    onQueryChange = { query = it },
                    modifier = Modifier.weight(1f),
                    hint = stringResource(R.string.apps_search_hint),
                    container = MaterialTheme.colorScheme.background,
                )
                SegmentedControl(
                    options = listOf(
                        stringResource(R.string.apps_filter_user, installedByUser.toString()),
                        stringResource(R.string.apps_filter_all, state.apps.size.toString()),
                    ),
                    selected = if (everything) 1 else 0,
                    onSelect = { everything = it == 1 },
                    modifier = Modifier.width(460.dp),
                )
            }
        }
        state.notice?.let { notice -> row { AppsNotice(notice) } }
        when {
            state.loading -> row {
                Row(
                    modifier = Modifier.padding(20.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 3.dp)
                    Text(stringResource(R.string.apps_loading), fontSize = 15.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
            shown.isEmpty() -> row {
                Text(
                    if (query.isBlank()) stringResource(R.string.apps_none_user) else stringResource(R.string.apps_none_match, query.trim()),
                    fontSize = 15.sp,
                    lineHeight = 22.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth().padding(20.dp),
                )
            }
            else -> shown.forEach { app ->
                row {
                    AppRow(
                        app = app,
                        fresh = CarApps.isNew(app, state.since),
                        removing = state.removing == app.packageName,
                        enabling = state.enabling == app.packageName,
                        busy = state.busy,
                        icon = viewModel::carAppIcon,
                        onOpen = { viewModel.openInstalledApp(app.packageName) },
                        onPassenger = { viewModel.enableCarAppOnPassengerScreen(app) },
                        onUninstall = { asking = app.packageName },
                    )
                }
            }
        }
        if (everything && !state.loading) {
            row {
                Text(
                    stringResource(R.string.apps_system_note),
                    fontSize = 14.sp,
                    lineHeight = 20.sp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
                )
            }
        }
    }

    state.apps.firstOrNull { it.packageName == asking && it.removable }?.let { app ->
        AppAlertDialog(
            onDismissRequest = { asking = null },
            title = { Text(stringResource(R.string.apps_uninstall_title, app.label)) },
            text = { Text(stringResource(R.string.apps_uninstall_body), style = MaterialTheme.typography.bodyMedium) },
            confirmButton = {
                TextButton(
                    onClick = {
                        asking = null
                        viewModel.uninstallCarApp(app)
                    },
                ) { Text(stringResource(R.string.apps_uninstall), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { asking = null }) { Text(stringResource(R.string.action_cancel)) } },
        )
    }
}

/** Why the car did not do what was asked of an app. */
@Composable
private fun reasonText(reason: CarApps.Reason, detail: String): String = when (reason) {
    CarApps.Reason.NOT_ALLOWED -> stringResource(R.string.apps_reason_not_allowed)
    CarApps.Reason.NO_UNINSTALLER -> stringResource(R.string.apps_reason_no_uninstaller)
    CarApps.Reason.NO_ADB -> stringResource(R.string.apps_reason_no_adb)
    CarApps.Reason.REJECTED -> stringResource(R.string.install_reason_rejected, detail)
}

/** How the last thing asked of an app went. */
@Composable
private fun AppsNotice(notice: CarAppsNotice) {
    val colors = MaterialTheme.colorScheme
    val (text, color) = when (notice) {
        is CarAppsNotice.Removed -> stringResource(R.string.apps_uninstalled, notice.label) to colors.primary
        is CarAppsNotice.HandedOver -> stringResource(R.string.apps_uninstall_handed, notice.label) to colors.onSurface
        is CarAppsNotice.Failed ->
            stringResource(R.string.apps_uninstall_failed, notice.label, reasonText(notice.reason, notice.detail)) to colors.error
        is CarAppsNotice.OnPassengerScreen -> stringResource(R.string.apps_passenger_done, notice.label) to colors.primary
        is CarAppsNotice.NoPassengerScreen -> stringResource(R.string.apps_passenger_none, notice.label) to colors.error
        is CarAppsNotice.PassengerFailed ->
            stringResource(R.string.apps_passenger_failed, notice.label, reasonText(notice.reason, notice.detail)) to colors.error
    }
    Text(
        text,
        fontSize = 16.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.SemiBold,
        color = color,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp),
    )
}

/** One app: its icon, its name and what it is, and what can be done with it. */
@Composable
private fun AppRow(
    app: CarApp,
    fresh: Boolean,
    removing: Boolean,
    enabling: Boolean,
    busy: Boolean,
    icon: suspend (String, Int) -> Bitmap?,
    onOpen: () -> Unit,
    onPassenger: () -> Unit,
    onUninstall: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AppIcon(app.packageName, icon)
        Column(modifier = Modifier.weight(1f).padding(horizontal = 16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    app.label,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (fresh) StatusChip(stringResource(R.string.apps_chip_new), ChipKind.OK)
                if (app.system) StatusChip(stringResource(R.string.apps_chip_system))
                if (app.own) StatusChip(stringResource(R.string.apps_chip_own))
            }
            // A version and a package name read from left to right in every language.
            val about = listOfNotNull(
                app.version.takeIf { it.isNotEmpty() }?.let { stringResource(R.string.apps_version, isolated(it)) },
                isolated(app.packageName),
            ).joinToString("  ·  ")
            Text(
                about,
                fontSize = 14.sp,
                color = colors.onSurfaceVariant,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.padding(top = 2.dp),
            )
            if (app.removable) {
                // An install from the phone is for the driver's screen alone; this asks the car to have the app on the
                // passenger's too, which only a car with that second screen can do.
                Box(modifier = Modifier.padding(top = 10.dp)) {
                    SettingButton(
                        label = stringResource(if (enabling) R.string.apps_passenger_working else R.string.apps_passenger),
                        onClick = onPassenger,
                        enabled = !busy,
                    )
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
            SettingButton(label = stringResource(R.string.install_open), onClick = onOpen, enabled = !removing)
            if (app.removable) {
                // The one button on the page that takes something away: in the colour of a warning.
                Button(
                    onClick = onUninstall,
                    enabled = !busy,
                    shape = RoundedCornerShape(50),
                    colors = ButtonDefaults.buttonColors(containerColor = colors.errorContainer, contentColor = colors.onErrorContainer),
                    contentPadding = PaddingValues(horizontal = 22.dp, vertical = 10.dp),
                    modifier = Modifier.heightIn(min = 44.dp),
                ) {
                    Text(
                        stringResource(if (removing) R.string.apps_uninstalling else R.string.apps_uninstall),
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }
}

/** The app's own icon, read away from the screen's thread; an empty tile until it is there. */
@Composable
private fun AppIcon(packageName: String, load: suspend (String, Int) -> Bitmap?) {
    val sizePx = with(LocalDensity.current) { ICON_SIZE.roundToPx() }
    val image by produceState<ImageBitmap?>(initialValue = null, packageName, sizePx) {
        value = load(packageName, sizePx)?.asImageBitmap()
    }
    Box(
        modifier = Modifier.size(ICON_SIZE).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.background),
        contentAlignment = Alignment.Center,
    ) {
        image?.let { Image(bitmap = it, contentDescription = null, modifier = Modifier.fillMaxSize()) }
    }
}

private val ICON_SIZE = 48.dp
