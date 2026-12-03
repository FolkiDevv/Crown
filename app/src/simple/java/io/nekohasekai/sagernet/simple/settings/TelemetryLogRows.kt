package io.nekohasekai.sagernet.simple.settings

import android.text.format.DateUtils
import androidx.compose.material3.ListItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.simple.telemetry.LogBundles
import io.nekohasekai.sagernet.simple.telemetry.Telemetry
import io.nekohasekai.sagernet.simple.telemetry.TelemetryQueue
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

/**
 * The Пакет журнала on the «Телеметрия» screen (telemetry C8, spec «Хранилище backend заполнено»): «Журнал ждёт
 * отправки» while one is pending (507, no network yet), and the number of the last one sent, so the number a toast
 * showed can be read again. Re-read every few seconds while shown, off the main thread.
 */
@Composable
fun TelemetryLogRows() {
    if (!Telemetry.configured) return
    val state by produceState<Pair<LogBundles.Pending?, LogBundles.Last?>>(null to null) {
        while (true) {
            value = withContext(Dispatchers.IO) {
                TelemetryQueue.withStore { store -> LogBundles.pending(store) to LogBundles.last(store) }
            } ?: (null to null)
            delay(5_000)
        }
    }
    val context = LocalContext.current
    fun time(t: Long) = DateUtils.formatDateTime(
        context, t,
        DateUtils.FORMAT_SHOW_TIME or if (DateUtils.isToday(t)) 0 else (DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH),
    )
    val (pending, last) = state
    if (pending != null) {
        ListItem(
            headlineContent = { Text(stringResource(R.string.simple_telemetry_log_pending)) },
            supportingContent = { Text(stringResource(R.string.simple_telemetry_log_pending_summary, time(pending.t))) },
        )
    }
    val number = last?.logId
    if (last != null && number != null) {
        ListItem(
            headlineContent = { Text(stringResource(R.string.simple_telemetry_log_last)) },
            supportingContent = { Text(stringResource(R.string.simple_telemetry_log_last_summary, number, time(last.t))) },
        )
    }
}
