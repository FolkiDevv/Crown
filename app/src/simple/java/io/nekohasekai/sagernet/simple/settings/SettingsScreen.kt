package io.nekohasekai.sagernet.simple.settings

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.ListItemDefaults
import io.nekohasekai.sagernet.simple.home.modeHeadline
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.draw.clip
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.simple.FocusShapes
import io.nekohasekai.sagernet.simple.focusRing
import io.nekohasekai.sagernet.simple.focusWhenShown
import io.nekohasekai.sagernet.simple.rememberFocusWhenShown
import io.nekohasekai.sagernet.simple.unavailable
import io.nekohasekai.sagernet.simple.modes.ModesUiState
import io.nekohasekai.sagernet.simple.modes.TrafficMode
import io.nekohasekai.sagernet.simple.setup.TourStep
import io.nekohasekai.sagernet.simple.setup.tourTarget
import io.nekohasekai.sagernet.simple.telemetry.SenderStatus
import io.nekohasekai.sagernet.utils.AlwaysOnVpn

/** What the settings section opens and changes. */
class SettingsActions(
    val openRouting: () -> Unit,
    val dismissFallback: () -> Unit,
    val setAutostart: (Boolean) -> Unit,
    val setAutoUpdate: (Boolean) -> Unit,
    /** «Авто» learns from experience (AutoMemory). */
    val setAutoLearning: (Boolean) -> Unit,
    val openLocalProxy: () -> Unit,
    /** «Разрешения»; null where the device asks for none. */
    val openPermissions: (() -> Unit)?,
    /** «Показать подсказки»; null without servers and on Android TV. */
    val showHints: (() -> Unit)?,
    val setNightMode: (NightMode) -> Unit,
    val setAdvanced: (Boolean) -> Unit,
    /** The daily update check and pre-releases (advanced mode, in-app updater builds). */
    val setUpdateWifi: (Boolean) -> Unit,
    val setUpdateCheck: (Boolean) -> Unit,
    val setBetaUpdates: (Boolean) -> Unit,
    /** «Разрешить управление VPN другим приложениям» (advanced mode; restrict-exported-vpn-controls). */
    val setExternalControl: (Boolean) -> Unit,
    /** A classic screen: the backup («Перенос на другое устройство») or a screen of the advanced mode. */
    val openClassicScreen: (ClassicScreen) -> Unit,
    /** The whole classic interface (advanced mode, after [ClassicWarningDialog]); not remembered (see SimpleUi). */
    val openClassic: () -> Unit,
    /** «Починка» (batch 7). */
    val openRepair: () -> Unit,
    /** The system VPN settings, where «Постоянный VPN» and «Блокировать соединения без VPN» are. */
    val openVpnSettings: () -> Unit,
    /** The «Телеметрия» status screen (advanced mode, while an own subscription or a farewell is there). */
    val openTelemetry: () -> Unit,
    /** The in-app updater's check, at once; null where the build has no in-app updater (fdroid). */
    val checkUpdates: (() -> Unit)?,
)

/**
 * The settings section (simple-ui "Короткие настройки упрощённого интерфейса", "Расширенный режим"): the traffic mode,
 * «Приложения без VPN», auto connect at boot, automatic subscription updates, «Локальный прокси», the theme, the move to another device
 * (the classic backup) and the advanced mode with its links to the classic screens and the classic interface. Nothing
 * technical shows while the advanced mode is off; the classic interface opens only after a warning, since it is meant
 * for a user support sends there.
 *
 * The first item of the list is the accent «Починка» button (simple-ui "Вход в «Починку» в настройках", batch 7).
 */
@Composable
fun SettingsScreen(
    state: ModesUiState,
    settings: SettingsUiState,
    actions: SettingsActions,
    /** The telemetry status for its row in the advanced block; null hides the row. */
    telemetry: SenderStatus? = null,
    /** The state of the permissions in one line. */
    permissions: String = "",
    permissionsMissing: Boolean = false,
    modifier: Modifier = Modifier,
) {
    var themeDialog by rememberSaveable { mutableStateOf(false) }
    var classicDialog by rememberSaveable { mutableStateOf(false) }
    // A remote (D-pad) starts on «Починка»; asked here, not in the item, which appears again as it scrolls into view.
    val list = rememberLazyListState()
    val repairFocus = rememberFocusWhenShown(bringIntoComposition = { list.scrollToItem(0) })
    LazyColumn(modifier.fillMaxSize(), state = list) {
        item { RepairEntry(actions.openRepair, Modifier.focusRequester(repairFocus)) }
        if (state.fallback) item { FallbackNotice(actions.dismissFallback, Modifier.padding(horizontal = 16.dp)) }
        item {
            NavigationItem(stringResource(R.string.simple_routing), modeHeadline(state.card), onClick = actions.openRouting)
        }

        item { SectionDivider() }
        item { Header(R.string.simple_settings_connection) }
        item {
            SwitchItem(
                title = stringResource(R.string.simple_settings_autostart),
                summary = stringResource(R.string.simple_settings_autostart_summary),
                checked = settings.autostart,
                onChange = actions.setAutostart,
            )
        }
        item {
            SwitchItem(
                title = stringResource(R.string.simple_settings_auto_update),
                summary = stringResource(R.string.simple_settings_auto_update_summary),
                checked = settings.autoUpdate,
                onChange = actions.setAutoUpdate,
            )
        }
        item {
            SwitchItem(
                title = stringResource(R.string.simple_settings_auto_learning),
                summary = stringResource(R.string.simple_settings_auto_learning_summary),
                checked = settings.autoLearning,
                onChange = actions.setAutoLearning,
            )
        }
        item {
            NavigationItem(
                title = stringResource(R.string.simple_local_proxy),
                summary = stringResource(
                    when {
                        settings.localProxy.open -> R.string.simple_local_proxy_on_open
                        settings.localProxy.on -> R.string.simple_local_proxy_on
                        else -> R.string.simple_local_proxy_off
                    },
                ),
                onClick = actions.openLocalProxy,
            )
        }
        item {
            NavigationItem(
                title = stringResource(R.string.simple_settings_always_on),
                summary = stringResource(settings.alwaysOn.summary),
                onClick = actions.openVpnSettings,
            )
        }
        actions.openPermissions?.let { open ->
            item {
                NavigationItem(
                    title = stringResource(R.string.simple_setup_step_permissions),
                    summary = permissions,
                    summaryIsError = permissionsMissing,
                    onClick = open,
                )
            }
        }

        item { SectionDivider() }
        item { Header(R.string.simple_settings_general) }
        item {
            NavigationItem(
                title = stringResource(R.string.simple_settings_theme),
                summary = stringResource(settings.nightMode.label),
                arrow = false,
            ) { themeDialog = true }
        }
        item { ClassicScreenItem(ClassicScreen.BACKUP, actions.openClassicScreen) }
        actions.showHints?.let { show ->
            item {
                NavigationItem(
                    title = stringResource(R.string.simple_setup_hints),
                    summary = stringResource(R.string.simple_setup_hints_summary),
                    arrow = false,
                    onClick = show,
                )
            }
        }
        item {
            SwitchItem(
                title = stringResource(R.string.simple_settings_advanced),
                summary = stringResource(R.string.simple_settings_advanced_summary),
                checked = settings.advanced,
                onChange = actions.setAdvanced,
            )
        }
        actions.checkUpdates?.let { check -> updateItems(check, settings, actions) }

        if (settings.advanced) {
            item { SectionDivider() }
            item { Header(R.string.simple_advanced_header) }
            telemetry?.let { status ->
                item {
                    val context = LocalContext.current
                    NavigationItem(
                        title = stringResource(R.string.simple_telemetry_title),
                        summary = telemetrySummary(context, status),
                        onClick = actions.openTelemetry,
                    )
                }
            }
            item {
                SwitchItem(
                    title = stringResource(R.string.simple_external_control),
                    summary = stringResource(R.string.simple_external_control_summary),
                    checked = settings.externalControl,
                    onChange = actions.setExternalControl,
                )
            }
            items(ClassicScreen.entries.filter { it.advanced }, key = { it.name }) { screen ->
                ClassicScreenItem(screen, actions.openClassicScreen)
            }
            item {
                ListItem(
                    headlineContent = { Text(stringResource(R.string.simple_settings_classic)) },
                    supportingContent = { Text(stringResource(R.string.simple_settings_classic_summary)) },
                    modifier = Modifier.clickable { classicDialog = true },
                )
            }
        }
    }

    if (classicDialog) {
        ClassicWarningDialog(
            onOpen = {
                classicDialog = false
                actions.openClassic()
            },
            onDismiss = { classicDialog = false },
        )
    }

    if (themeDialog) {
        ThemeDialog(
            current = settings.nightMode,
            onSelect = {
                themeDialog = false
                actions.setNightMode(it)
            },
            onDismiss = { themeDialog = false },
        )
    }
}

/** The accent «Починка» button at the top of the section. */
@Composable
private fun RepairEntry(onClick: () -> Unit, modifier: Modifier) {
    Card(
        onClick = onClick,
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 4.dp)
            .tourTarget(TourStep.REPAIR)
            .focusRing(FocusShapes.Card),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.primary,
            contentColor = MaterialTheme.colorScheme.onPrimary,
        ),
    ) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.Build, contentDescription = null)
            Column(
                Modifier
                    .weight(1f)
                    .padding(start = 16.dp),
            ) {
                Text(stringResource(R.string.simple_repair_entry), style = MaterialTheme.typography.titleMedium)
                Text(stringResource(R.string.simple_repair_entry_summary), style = MaterialTheme.typography.bodyMedium)
            }
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
        }
    }
}

/**
 * «Обновления», only where the in-app updater exists: «Проверить обновления» ([check]) always, and in the advanced
 * mode the switches of the classic Settings › General › Updates on the same keys — the daily check and pre-releases
 * (simple-ui "Короткие настройки упрощённого интерфейса", "Переключатели обновлений в расширенном режиме").
 */
private fun LazyListScope.updateItems(check: () -> Unit, settings: SettingsUiState, actions: SettingsActions) {
    item { SectionDivider() }
    item { Header(R.string.simple_updates_header) }
    item {
        NavigationItem(
            title = stringResource(R.string.simple_settings_check_updates),
            summary = stringResource(R.string.simple_settings_check_updates_summary, BuildConfig.VERSION_NAME),
            arrow = false,
            onClick = check,
        )
    }
    if (!settings.advanced) return
    item {
        SwitchItem(
            title = stringResource(R.string.simple_update_check),
            summary = stringResource(R.string.simple_update_check_summary),
            checked = settings.updateCheck,
            onChange = actions.setUpdateCheck,
        )
    }
    item {
        SwitchItem(
            title = stringResource(R.string.simple_update_wifi),
            summary = stringResource(R.string.simple_update_wifi_summary),
            checked = settings.updateWifi,
            enabled = settings.updateCheck,
            onChange = actions.setUpdateWifi,
        )
    }
    item {
        SwitchItem(
            title = stringResource(R.string.simple_update_beta),
            summary = stringResource(R.string.simple_update_beta_summary),
            checked = settings.betaUpdates,
            onChange = actions.setBetaUpdates,
        )
    }
}

private val NightMode.label: Int
    @StringRes get() = when (this) {
        NightMode.SYSTEM -> R.string.simple_theme_system
        NightMode.LIGHT -> R.string.simple_theme_light
        NightMode.DARK -> R.string.simple_theme_dark
        NightMode.BATTERY -> R.string.simple_theme_battery
    }

@Composable
private fun SectionDivider() = HorizontalDivider(Modifier.padding(vertical = 8.dp))

@Composable
private fun Header(@StringRes text: Int) {
    Text(
        stringResource(text),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp),
    )
}

@Composable
internal fun ModeOption(mode: TrafficMode, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val (title, summary) = when (mode) {
        TrafficMode.AUTO -> R.string.simple_mode_auto to R.string.simple_mode_auto_summary
        TrafficMode.SMART -> R.string.simple_mode_smart to R.string.simple_mode_smart_summary
        TrafficMode.WHITELIST -> R.string.simple_mode_whitelist to R.string.simple_mode_whitelist_summary
        TrafficMode.APPS -> R.string.simple_mode_apps to R.string.simple_mode_apps_summary
    }
    ListItem(
        colors = ListItemDefaults.colors(
            containerColor = if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainer,
        ),
        headlineContent = { Text(stringResource(title)) },
        supportingContent = { Text(stringResource(summary)) },
        leadingContent = { RadioButton(selected = selected, onClick = null, enabled = enabled) },
        // While a mode is applied the rows stay focusable, so a remote keeps its place (Focus.kt unavailable).
        modifier = Modifier
            .unavailable(!enabled)
            .selectable(selected = selected, role = Role.RadioButton) { if (enabled) onClick() },
    )
}

@Composable
internal fun NavigationItem(
    title: String,
    summary: String,
    enabled: Boolean = true,
    arrow: Boolean = true,
    asCard: Boolean = false,
    summaryIsError: Boolean = false,
    onClick: () -> Unit,
) {
    ListItem(
        colors = if (asCard) ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
            else ListItemDefaults.colors(),
        headlineContent = { Text(title) },
        supportingContent = { Text(summary, color = if (summaryIsError) MaterialTheme.colorScheme.error else Color.Unspecified) },
        trailingContent = if (arrow) {
            { Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null) }
        } else {
            null
        },
        modifier = (if (asCard) Modifier.clip(MaterialTheme.shapes.large) else Modifier)
            .unavailable(!enabled)
            .clickable { if (enabled) onClick() },
    )
}

@Composable
private fun ClassicScreenItem(screen: ClassicScreen, open: (ClassicScreen) -> Unit) {
    NavigationItem(title = stringResource(screen.title), summary = stringResource(screen.summary)) { open(screen) }
}

@Composable
internal fun SwitchItem(
    title: String,
    summary: String,
    checked: Boolean,
    enabled: Boolean = true,
    asCard: Boolean = false,
    onChange: (Boolean) -> Unit,
) {
    ListItem(
        colors = if (asCard) ListItemDefaults.colors(containerColor = MaterialTheme.colorScheme.surfaceContainer)
            else ListItemDefaults.colors(),
        headlineContent = { Text(title) },
        supportingContent = { Text(summary) },
        trailingContent = { Switch(checked = checked, onCheckedChange = null, enabled = enabled) },
        modifier = (if (asCard) Modifier.clip(MaterialTheme.shapes.large) else Modifier)
            .unavailable(!enabled)
            .toggleable(value = checked, role = Role.Switch) { if (enabled) onChange(it) },
    )
}

@Composable
private fun ThemeDialog(current: NightMode, onSelect: (NightMode) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.simple_settings_theme)) },
        text = {
            Column(Modifier.selectableGroup()) {
                SettingsValues.nightModes(current).forEach { mode ->
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .then(if (mode == current) Modifier.focusWhenShown() else Modifier)
                            .selectable(selected = mode == current, role = Role.RadioButton) { onSelect(mode) }
                            .padding(vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = mode == current, onClick = null)
                        Text(
                            stringResource(mode.label),
                            style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.padding(start = 16.dp),
                        )
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.focusRing(FocusShapes.Pill)) { Text(stringResource(R.string.simple_cancel)) }
        },
    )
}

/**
 * The warning before the classic interface: only on support's word, since its settings can break this interface
 * for good. Cancel has the focus, so a stray press of a remote does not open it.
 */
@Composable
private fun ClassicWarningDialog(onOpen: () -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = { Icon(Icons.Filled.Warning, contentDescription = null) },
        title = { Text(stringResource(R.string.simple_classic_warning_title)) },
        text = {
            Text(
                stringResource(R.string.simple_classic_warning_text),
                modifier = Modifier.verticalScroll(rememberScrollState()),
            )
        },
        confirmButton = {
            TextButton(onClick = onOpen, modifier = Modifier.focusRing(FocusShapes.Pill)) {
                Text(stringResource(R.string.simple_classic_warning_open))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.focusRing(FocusShapes.Pill).focusWhenShown()) {
                Text(stringResource(R.string.simple_cancel))
            }
        },
    )
}

/** «Только выбранные приложения» lost its last app, so «Авто» is on (traffic-modes "Пустой список выбранных приложений"). */
@Composable
internal fun FallbackNotice(onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier.fillMaxWidth().padding(vertical = 4.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.secondaryContainer,
            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
        ),
    ) {
        Row(Modifier.padding(start = 16.dp, top = 12.dp, end = 16.dp)) {
            Icon(Icons.Filled.Info, contentDescription = null, modifier = Modifier.padding(top = 2.dp))
            Text(
                stringResource(R.string.simple_mode_fallback_notice),
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 12.dp),
            )
        }
        Row(
            Modifier
                .fillMaxWidth()
                .padding(end = 8.dp, bottom = 4.dp),
            horizontalArrangement = Arrangement.End,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = onDismiss, modifier = Modifier.focusRing(FocusShapes.Pill)) { Text(stringResource(R.string.simple_ok)) }
        }
    }
}

/** «Постоянный VPN»: lockdown keeps apps from going online around the VPN while it reconnects or switches servers. */
@get:StringRes
private val AlwaysOnVpn.State.summary: Int
    get() = when (this) {
        AlwaysOnVpn.State.OFF -> R.string.simple_settings_always_on_off
        AlwaysOnVpn.State.ON -> R.string.simple_settings_always_on_on
        AlwaysOnVpn.State.LOCKDOWN -> R.string.simple_settings_always_on_lockdown
        AlwaysOnVpn.State.UNKNOWN -> R.string.simple_settings_always_on_unknown
    }
