package io.nekohasekai.sagernet.simple.settings

import android.content.Context
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.simple.FocusShapes
import io.nekohasekai.sagernet.simple.focusRing
import io.nekohasekai.sagernet.simple.focusWhenShown
import io.nekohasekai.sagernet.simple.telemetry.AttemptOutcome
import io.nekohasekai.sagernet.simple.telemetry.SenderState
import io.nekohasekai.sagernet.simple.telemetry.SenderStatus
import io.nekohasekai.sagernet.simple.telemetry.Telemetry
import io.nekohasekai.sagernet.simple.telemetry.TelemetryQueue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * The status of telemetry, read from `telemetry.db` (spec «Статус телеметрии в простом интерфейсе»): null while it is
 * not shown (no backend address in the build, or neither an own subscription nor a farewell). Re-read every few
 * seconds while the screen is started, off the main thread; a read that fails keeps the last value.
 */
@Composable
fun rememberTelemetryStatus(active: Boolean): State<SenderStatus?> {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    return produceState<SenderStatus?>(null, active, lifecycle) {
        if (!active || !Telemetry.configured) {
            value = null
            return@produceState
        }
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                val read = withContext(Dispatchers.IO) { TelemetryQueue.withStore { store -> SenderState.status(store) } }
                if (read != null) value = read.takeIf { it.enabled || it.farewell }
                delay(5_000)
            }
        }
    }
}

/** «Доставлено в 10:42 · ждут 12» for the row in «Расширенные». */
fun telemetrySummary(context: Context, status: SenderStatus): String {
    val delivered = status.lastDeliveryT
    return if (delivered == null) {
        context.getString(R.string.simple_telemetry_summary_never, status.waiting)
    } else {
        context.getString(R.string.simple_telemetry_summary, time(context, delivered), status.waiting)
    }
}

private fun time(context: Context, t: Long): String {
    val today = DateUtils.isToday(t)
    val flags = DateUtils.FORMAT_SHOW_TIME or if (today) 0 else (DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH)
    return DateUtils.formatDateTime(context, t, flags)
}

/**
 * The «Телеметрия» screen of the simple interface (opened from «Расширенные»): the last delivery, the events waiting,
 * why the last attempt failed, and a farewell under way. There is no "send now" button (spec «Отправитель и триггеры
 * отправки»). «Журнал ждёт отправки» (C8) joins this screen in its batch. «Изменения администратора» (C7) opens from
 * here ([onOpenHistory]), also with telemetry off: the changes applied before stay listed.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TelemetryStatusScreen(
    status: SenderStatus?,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    onOpenHistory: (() -> Unit)? = null,
) {
    BackHandler(onBack = onBack)
    // Telemetry ended while the screen is open (the farewell finished, an own subscription went): its text no longer
    // holds, so the screen closes. Only after a status was shown: the first read is still on its way at the start.
    var shown by remember { mutableStateOf(false) }
    LaunchedEffect(status == null) {
        if (status != null) shown = true else if (shown) onBack()
    }
    val context = LocalContext.current
    Scaffold(
        modifier = modifier,
        // The navigation suite around it already keeps clear of the system bars (as SectionScaffold).
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.simple_telemetry_title)) },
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
            Text(
                stringResource(R.string.simple_telemetry_explain),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )
            if (onOpenHistory != null) {
                ListItem(
                    headlineContent = { Text(stringResource(R.string.simple_remote_history)) },
                    supportingContent = { Text(stringResource(R.string.simple_remote_history_summary)) },
                    trailingContent = { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null) },
                    modifier = Modifier.clickable(onClick = onOpenHistory),
                )
            }
            if (status == null) return@Column
            ListItem(
                headlineContent = { Text(stringResource(R.string.simple_telemetry_last_delivery)) },
                supportingContent = {
                    Text(status.lastDeliveryT?.let { time(context, it) } ?: stringResource(R.string.simple_telemetry_never))
                },
            )
            ListItem(
                headlineContent = { Text(stringResource(R.string.simple_telemetry_waiting)) },
                supportingContent = { Text(status.waiting.toString()) },
            )
            val failure = when (status.lastOutcome) {
                AttemptOutcome.NO_NETWORK -> R.string.simple_telemetry_failed_no_network
                AttemptOutcome.UNREACHABLE -> R.string.simple_telemetry_failed_unreachable
                AttemptOutcome.REFUSED -> R.string.simple_telemetry_failed_refused
                AttemptOutcome.REJECTED -> R.string.simple_telemetry_failed_rejected
                AttemptOutcome.WAITING -> R.string.simple_telemetry_failed_waiting
                AttemptOutcome.DELIVERED, null -> null
            }
            if (failure != null && status.lastAttemptT != null) {
                ListItem(
                    headlineContent = { Text(stringResource(R.string.simple_telemetry_last_attempt)) },
                    supportingContent = { Text(stringResource(failure, time(context, status.lastAttemptT))) },
                )
            }
            TelemetryLogRows()
            if (status.farewell) {
                ListItem(
                    headlineContent = { Text(stringResource(R.string.simple_telemetry_farewell)) },
                    supportingContent = { Text(stringResource(R.string.simple_telemetry_farewell_summary)) },
                )
            }
        }
    }
}
