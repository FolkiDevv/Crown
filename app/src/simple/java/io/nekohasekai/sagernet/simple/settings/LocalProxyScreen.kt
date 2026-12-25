package io.nekohasekai.sagernet.simple.settings

import android.content.Context
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.simple.FocusShapes
import io.nekohasekai.sagernet.simple.focusRing
import io.nekohasekai.sagernet.simple.focusWhenShown

/** What the «Локальный прокси» screen changes. */
class LocalProxyActions(
    val setOn: (Boolean) -> Unit,
    val setPassword: (Boolean) -> Unit,
    val newPassword: () -> Unit,
)

private enum class ProxyDialog { NO_PASSWORD, NEW_PASSWORD }

/**
 * The «Локальный прокси» screen: the switch and, while it is on, what to enter in an app. Turning the password off shows
 * only in the advanced mode; a proxy without one warns in either mode and offers the password back.
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun LocalProxyScreen(
    proxy: LocalProxy,
    advanced: Boolean,
    actions: LocalProxyActions,
    snackbar: SnackbarHostState,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)
    val context = LocalContext.current
    var dialog by rememberSaveable { mutableStateOf<ProxyDialog?>(null) }
    // Not saved: hidden again whenever the screen is opened.
    var passwordShown by remember { mutableStateOf(false) }
    Scaffold(
        // The navigation suite around it already keeps clear of the system bars (as SectionScaffold).
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.simple_local_proxy)) },
                navigationIcon = {
                    IconButton(onClick = onBack, modifier = Modifier.focusRing(FocusShapes.Pill, outset = (-3).dp).focusWhenShown()) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.navigation_back))
                    }
                },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (proxy.open) OpenProxyWarning { actions.setPassword(true) }
            SwitchItem(
                title = stringResource(R.string.simple_local_proxy),
                summary = stringResource(
                    if (proxy.proxyOnly) R.string.simple_local_proxy_mode_summary else R.string.simple_local_proxy_summary,
                ),
                checked = proxy.on,
                enabled = !proxy.proxyOnly,
                asCard = true,
                onChange = actions.setOn,
            )
            if (proxy.on && advanced) {
                SwitchItem(
                    title = stringResource(R.string.simple_local_proxy_password_switch),
                    summary = stringResource(R.string.simple_local_proxy_password_switch_summary),
                    checked = proxy.password,
                    asCard = true,
                    onChange = { if (it) actions.setPassword(true) else dialog = ProxyDialog.NO_PASSWORD },
                )
            }
            if (proxy.on) {
                Text(
                    stringResource(R.string.simple_local_proxy_details),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
                Column(Modifier.clip(MaterialTheme.shapes.large)) {
                    Field(R.string.simple_local_proxy_type, stringResource(R.string.simple_local_proxy_type_value), copied = null)
                    HorizontalDivider()
                    Field(R.string.simple_local_proxy_address, LocalProxy.HOST)
                    HorizontalDivider()
                    Field(R.string.simple_local_proxy_port, proxy.port.toString())
                    if (proxy.password) {
                        HorizontalDivider()
                        Field(R.string.simple_local_proxy_user, proxy.user)
                        HorizontalDivider()
                        Field(
                            R.string.simple_local_proxy_password,
                            if (passwordShown) proxy.pass else HIDDEN,
                            copied = proxy.pass,
                        ) {
                            FieldButton(
                                if (passwordShown) R.drawable.ic_simple_visibility_off else R.drawable.ic_simple_visibility,
                                stringResource(
                                    if (passwordShown) R.string.simple_local_proxy_password_hide else R.string.simple_local_proxy_password_show,
                                ),
                            ) { passwordShown = !passwordShown }
                        }
                    }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { copy(context, proxy.link, R.string.simple_share_copied) },
                        modifier = Modifier.focusRing(FocusShapes.Pill),
                    ) { Text(stringResource(R.string.simple_local_proxy_copy_link)) }
                    if (proxy.password) {
                        FilledTonalButton(
                            onClick = { dialog = ProxyDialog.NEW_PASSWORD },
                            modifier = Modifier.focusRing(FocusShapes.Pill),
                        ) { Text(stringResource(R.string.simple_local_proxy_new_password)) }
                    }
                }
                if (proxy.lan) Note(R.string.simple_local_proxy_lan)
            } else {
                Note(R.string.simple_local_proxy_off_note)
            }
            Note(R.string.simple_local_proxy_reload)
        }
    }

    when (dialog) {
        ProxyDialog.NO_PASSWORD -> ConfirmDialog(
            R.string.simple_local_proxy_no_password_title, R.string.simple_local_proxy_no_password_text,
            R.string.simple_local_proxy_no_password_confirm, onDismiss = { dialog = null },
        ) { actions.setPassword(false) }
        ProxyDialog.NEW_PASSWORD -> ConfirmDialog(
            R.string.simple_local_proxy_new_password_title, R.string.simple_local_proxy_new_password_text,
            R.string.simple_local_proxy_new_password_confirm, onDismiss = { dialog = null }, onConfirm = actions.newPassword,
        )
        null -> Unit
    }
}

private const val HIDDEN = "••••••••••••"

private fun copy(context: Context, text: String, @StringRes done: Int) {
    if (SagerNet.trySetPrimaryClip(text)) Toast.makeText(context, done, Toast.LENGTH_SHORT).show()
}

@Composable
private fun Note(@StringRes text: Int) {
    Text(
        stringResource(text),
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

/** One value to enter in an app; [copied] is what its button copies, null for none. */
@Composable
private fun Field(@StringRes label: Int, value: String, copied: String? = value, action: @Composable () -> Unit = {}) {
    val context = LocalContext.current
    ListItem(
        colors = ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        overlineContent = { Text(stringResource(label)) },
        headlineContent = { Text(value, fontFamily = if (copied == null) null else FontFamily.Monospace) },
        trailingContent = if (copied == null) null else {
            {
                Row {
                    action()
                    FieldButton(R.drawable.ic_simple_copy, stringResource(R.string.simple_local_proxy_copy, stringResource(label))) {
                        copy(context, copied, R.string.grp_copied)
                    }
                }
            }
        },
    )
}

@Composable
private fun FieldButton(@DrawableRes icon: Int, description: String, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.focusRing(FocusShapes.Pill, outset = (-3).dp)) {
        Icon(painterResource(icon), contentDescription = description)
    }
}

@Composable
private fun OpenProxyWarning(onRequire: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
        ),
    ) {
        Column(Modifier.padding(start = 16.dp, end = 16.dp, top = 12.dp)) {
            Text(stringResource(R.string.simple_local_proxy_open_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.simple_local_proxy_open_text), style = MaterialTheme.typography.bodyMedium)
        }
        TextButton(
            onClick = onRequire,
            colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.onErrorContainer),
            modifier = Modifier.padding(start = 4.dp, bottom = 4.dp).focusRing(FocusShapes.Pill),
        ) { Text(stringResource(R.string.simple_local_proxy_open_fix)) }
    }
}

/** Cancel has the focus, so a stray press of a remote changes nothing. */
@Composable
private fun ConfirmDialog(
    @StringRes title: Int,
    @StringRes text: Int,
    @StringRes confirm: Int,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(title)) },
        text = { Text(stringResource(text), modifier = Modifier.verticalScroll(rememberScrollState())) },
        confirmButton = {
            TextButton(
                onClick = {
                    onDismiss()
                    onConfirm()
                },
                modifier = Modifier.focusRing(FocusShapes.Pill),
            ) { Text(stringResource(confirm)) }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.focusRing(FocusShapes.Pill).focusWhenShown()) {
                Text(stringResource(R.string.simple_cancel))
            }
        },
    )
}
