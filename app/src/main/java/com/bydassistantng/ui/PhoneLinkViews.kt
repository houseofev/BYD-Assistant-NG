package com.bydassistantng.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.bydassistantng.R
import com.bydassistantng.phone.PhoneLinkState
import com.bydassistantng.phone.PhoneStep
import com.bydassistantng.phone.QrCode
import kotlinx.coroutines.delay

// A reader wants this many light squares around a code before it takes it for one.
private const val QUIET_SQUARES = 4
private const val CLOSE_AFTER_SAVED_MS = 2_500L

/**
 * The QR code for [text]: black on white whatever the app's theme (a camera reads nothing else reliably), with the
 * blank border a reader needs.
 */
@Composable
fun QrImage(text: String, modifier: Modifier = Modifier) {
    val code = remember(text) { QrCode.encode(text) }
    Canvas(modifier = modifier.clip(RoundedCornerShape(14.dp)).background(Color.White)) {
        val square = size.minDimension / (code.size + QUIET_SQUARES * 2)
        for (y in 0 until code.size) {
            for (x in 0 until code.size) {
                if (code[x, y]) {
                    // A hair wider than a square, so that no light line shows between two dark ones.
                    drawRect(Color.Black, Offset((x + QUIET_SQUARES) * square, (y + QUIET_SQUARES) * square), Size(square + 0.5f, square + 0.5f))
                }
            }
        }
    }
}

/** How a pairing stands, in a line: who is waited for, or what has arrived. */
@Composable
fun phoneLinkStatus(state: PhoneLinkState.Active): String = when (val step = state.step) {
    PhoneStep.Waiting -> stringResource(if (state.phoneConnected) R.string.phone_connected else R.string.phone_waiting)
    PhoneStep.KeySaved -> stringResource(R.string.phone_key_saved)
    is PhoneStep.Receiving -> stringResource(R.string.install_receiving, step.name, step.percent)
    is PhoneStep.Installing -> stringResource(R.string.install_installing, step.label)
    is PhoneStep.Installed -> stringResource(R.string.install_done, step.label)
    is PhoneStep.HandedOver -> stringResource(R.string.install_handed, step.label)
    is PhoneStep.InstallFailed -> step.message
    is PhoneStep.Uninstalled -> stringResource(R.string.apps_uninstalled, step.label)
    is PhoneStep.PlaceTaken -> stringResource(if (step.saved) R.string.place_saved else R.string.place_going, step.label)
}

/**
 * The dialog a key is asked for through the phone: the code to scan, what to do with it, and how it stands. It closes
 * by itself a moment after the key has arrived. Whoever shows it starts the pairing first and stops it when the dialog goes.
 */
@Composable
fun PhoneKeyDialog(state: PhoneLinkState, onRetry: () -> Unit, onDismiss: () -> Unit) = PhoneLinkDialog(
    state, stringResource(R.string.phone_key_title), stringResource(R.string.phone_key_steps), done = { it == PhoneStep.KeySaved }, once = true, onRetry, onDismiss,
)

/**
 * The dialog a place is sent through: as for a key, with the address and the code for a phone that will not scan. It stays
 * after a place has come, for another one or a better one; once the page has gone down by itself it goes too.
 */
@Composable
fun PhonePlaceDialog(state: PhoneLinkState, onRetry: () -> Unit, onDismiss: () -> Unit) = PhoneLinkDialog(
    state, stringResource(R.string.place_phone_title), stringResource(R.string.place_phone_steps), done = { it is PhoneStep.PlaceTaken }, once = false, onRetry, onDismiss,
)

@Composable
private fun PhoneLinkDialog(
    state: PhoneLinkState,
    title: String,
    steps: String,
    done: (PhoneStep) -> Boolean,
    once: Boolean,
    onRetry: () -> Unit,
    onDismiss: () -> Unit,
) {
    val saved = (state as? PhoneLinkState.Active)?.step?.let(done) == true
    var taken by remember { mutableStateOf(false) }
    LaunchedEffect(saved, state is PhoneLinkState.Off) {
        if (saved) {
            taken = true
            if (once) {
                delay(CLOSE_AFTER_SAVED_MS)
                onDismiss()
            }
        } else if (taken && state is PhoneLinkState.Off) {
            onDismiss()
        }
    }
    val canRetry = state is PhoneLinkState.Off || state is PhoneLinkState.NoNetwork || state is PhoneLinkState.StartFailed
    AppAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            when (state) {
                is PhoneLinkState.Active -> Row(horizontalArrangement = Arrangement.spacedBy(20.dp), verticalAlignment = Alignment.CenterVertically) {
                    QrImage(state.qr, modifier = Modifier.size(230.dp))
                    Column {
                        Text(steps, style = MaterialTheme.typography.bodyMedium, lineHeight = 22.sp)
                        state.address?.let { address ->
                            Text("\u2066$address\u2069", fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 8.dp))
                            state.pairingCode?.let { Text(stringResource(R.string.phone_code_line, "\u2066" + it.chunked(3).joinToString(" ") + "\u2069"), style = MaterialTheme.typography.bodyMedium) }
                        }
                        Text(
                            phoneLinkStatus(state),
                            style = MaterialTheme.typography.bodyLarge,
                            fontWeight = FontWeight.SemiBold,
                            color = if (saved) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.padding(top = 14.dp),
                        )
                    }
                }
                PhoneLinkState.Starting -> CircularProgressIndicator(modifier = Modifier.padding(12.dp).size(28.dp), strokeWidth = 3.dp)
                PhoneLinkState.NoNetwork -> Text(stringResource(R.string.phone_no_network), style = MaterialTheme.typography.bodyMedium)
                PhoneLinkState.StartFailed -> Text(stringResource(R.string.phone_start_failed), style = MaterialTheme.typography.bodyMedium)
                PhoneLinkState.Off -> Text(stringResource(R.string.phone_expired), style = MaterialTheme.typography.bodyMedium)
            }
        },
        confirmButton = {
            if (canRetry) TextButton(onClick = onRetry) { Text(stringResource(R.string.live_model_retry)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.action_close)) } },
    )
}
