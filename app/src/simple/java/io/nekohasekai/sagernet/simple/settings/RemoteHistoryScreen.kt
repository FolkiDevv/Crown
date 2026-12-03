package io.nekohasekai.sagernet.simple.settings

import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.simple.FocusShapes
import io.nekohasekai.sagernet.simple.focusRing
import io.nekohasekai.sagernet.simple.focusWhenShown
import io.nekohasekai.sagernet.simple.telemetry.RemoteChangePlan
import io.nekohasekai.sagernet.simple.telemetry.RemoteChangeSignal
import io.nekohasekai.sagernet.simple.telemetry.RemoteChangeStore
import io.nekohasekai.sagernet.simple.telemetry.RemoteChangeText
import io.nekohasekai.sagernet.simple.telemetry.RemoteChanges
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * «Изменения администратора» (spec `remote-changes` «История «Изменения администратора»»; design D4): simple interface
 * only, opened from «Телеметрия» and from the notification. Newest first: time, «Администратор», before → after,
 * actions with what became of them, and the outcome. Re-read when a change is applied while it is open.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RemoteHistoryScreen(onBack: () -> Unit, modifier: Modifier = Modifier) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    var revision by remember { mutableIntStateOf(0) }
    DisposableEffect(context) {
        val watch = RemoteChangeSignal.Watch { revision++ }
        watch.start(context)
        onDispose { watch.stop(context) }
    }
    val rows by produceState<List<RemoteChangeStore.Row>?>(null, revision) {
        value = withContext(Dispatchers.IO) { runCatching { RemoteChanges.store().history() }.getOrDefault(emptyList()) }
    }
    Scaffold(
        modifier = modifier,
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.simple_remote_history)) },
                navigationIcon = {
                    IconButton(
                        onClick = onBack,
                        modifier = Modifier
                            .focusRing(FocusShapes.Pill, outset = (-3).dp)
                            .focusWhenShown(),
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.simple_telemetry_back))
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState()),
        ) {
            val list = rows ?: return@Column
            if (list.isEmpty()) {
                Text(
                    stringResource(R.string.simple_remote_history_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )
                return@Column
            }
            for (row in list) {
                val time = DateUtils.formatDateTime(
                    context, row.receivedAt,
                    DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH,
                )
                val status = when {
                    row.pending -> stringResource(R.string.simple_remote_status_pending)
                    row.record.optString("status") == RemoteChangePlan.PARTIALLY_SKIPPED ->
                        stringResource(R.string.simple_remote_status_partially_skipped)
                    else -> stringResource(R.string.simple_remote_status_applied)
                }
                ListItem(
                    overlineContent = { Text("$time · ${stringResource(R.string.simple_remote_author)}") },
                    headlineContent = { Text(status) },
                    supportingContent = { Text(RemoteChangeText.lines(context, row.record, results = true).joinToString("\n")) },
                )
                HorizontalDivider()
            }
        }
    }
}

/**
 * The notification's ask to open the history (an intent extra): set by SimpleActivity, taken by the settings section
 * the first time it is composed after it. Memory only: a recreation keeps the open screen by its saved state instead.
 */
object RemoteHistoryRequest {
    val pending = androidx.compose.runtime.mutableStateOf(false)
}
