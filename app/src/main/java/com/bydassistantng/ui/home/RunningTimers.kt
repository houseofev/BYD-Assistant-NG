package com.bydassistantng.ui.home

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.bydassistantng.R
import com.bydassistantng.timer.AssistantTimer
import kotlinx.coroutines.delay

/** "4:07", or "1:02:09" from an hour on. Rounded up, so that it shows 0:00 only when the time is up. */
internal fun countdown(ms: Long): String {
    val seconds = (ms + 999) / 1000
    val h = seconds / 3600
    val m = seconds / 60 % 60
    val s = seconds % 60
    return if (h > 0) "%d:%02d:%02d".format(java.util.Locale.ROOT, h, m, s) else "%d:%02d".format(java.util.Locale.ROOT, m, s)
}

/** The timers that are running, side by side: what each is for, how long is left, and a cross to stop it. */
@Composable
internal fun RunningTimers(
    timers: List<AssistantTimer>,
    remainingMs: (AssistantTimer) -> Long,
    onCancel: (AssistantTimer) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (timers.isEmpty()) return
    var tick by remember { mutableLongStateOf(0L) }
    LaunchedEffect(Unit) {
        while (true) {
            delay(250)
            tick++
        }
    }
    Row(modifier = modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 24.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        timers.forEach { timer ->
            Surface(color = MaterialTheme.colorScheme.secondaryContainer, shape = RoundedCornerShape(24.dp)) {
                Row(modifier = Modifier.padding(start = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Timer, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(22.dp))
                    Text(
                        timer.label,
                        style = MaterialTheme.typography.bodyLarge,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(horizontal = 10.dp).widthIn(max = 320.dp),
                    )
                    // Reading [tick] is what makes the clock go on.
                    Text(
                        "\u2066" + tick.let { countdown(remainingMs(timer)) } + "\u2069",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    IconButton(onClick = { onCancel(timer) }, modifier = Modifier.size(52.dp)) {
                        Icon(Icons.Outlined.Close, contentDescription = stringResource(R.string.timer_cancel, timer.label))
                    }
                }
            }
        }
    }
}
