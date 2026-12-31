package io.nekohasekai.sagernet.simple.settings

import android.content.pm.PackageManager
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import io.nekohasekai.sagernet.simple.FocusShapes
import io.nekohasekai.sagernet.simple.focusRing
import io.nekohasekai.sagernet.simple.focusWhenShown
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.window.DialogWindowProvider
import androidx.core.graphics.drawable.toBitmap
import androidx.core.view.WindowCompat
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.simple.home.modeHeadline
import io.nekohasekai.sagernet.simple.modes.*
import io.nekohasekai.sagernet.utils.PackageCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private enum class Page(val title: Int) {
    ROUTING(R.string.simple_routing),
    SERVICES(R.string.simple_presets),
    SELECTED(R.string.simple_settings_apps_selected),
    BYPASS(R.string.simple_settings_apps_bypass),
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun RoutingScreen(modes: ModesViewModel, snackbar: SnackbarHostState, close: () -> Unit) {
    // Keep the originating pane composed (including scroll and focus), but outside the dialog's focus tree.
    var page by rememberSaveable { mutableStateOf(Page.ROUTING) }
    val back = { if (page == Page.ROUTING) close() else page = Page.ROUTING }
    val state by modes.state.collectAsState()
    val list = rememberLazyListState()
    Dialog(onDismissRequest = back, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        // A full-screen dialog has its own system bars, independent of SimpleTheme's activity window.
        val view = LocalView.current
        val light = MaterialTheme.colorScheme.background.luminance() > 0.5f
        SideEffect {
            val window = (view.parent as? DialogWindowProvider)?.window ?: return@SideEffect
            WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = light
                isAppearanceLightNavigationBars = light
            }
        }
        Scaffold(
            modifier = Modifier.fillMaxSize().imePadding(),
            snackbarHost = { SnackbarHost(snackbar) },
            topBar = {
                TopAppBar(
                    title = { Text(stringResource(page.title)) },
                    navigationIcon = {
                        IconButton(onClick = back, modifier = Modifier.focusRing(FocusShapes.Pill, (-3).dp).focusWhenShown(page)) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, stringResource(R.string.navigation_back))
                        }
                    },
                )
            },
        ) { padding ->
            Box(Modifier.padding(padding).consumeWindowInsets(padding).fillMaxSize()) {
                when (page) {
                    Page.ROUTING -> LazyColumn(
                        state = list,
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        if (state.fallback) item { FallbackNotice(modes::dismissFallback) }
                        item { Label(stringResource(R.string.simple_settings_mode)) }
                        if (state.card == ModeCard.CUSTOM) item { Text(stringResource(R.string.simple_settings_mode_custom)) }
                        item {
                            Column(Modifier.clip(MaterialTheme.shapes.extraLarge).selectableGroup()) {
                                TrafficMode.entries.forEach { mode ->
                                    ModeOption(mode, state.card != ModeCard.CUSTOM && state.mode == mode, !state.busy && state.card != null) {
                                        if (mode == TrafficMode.APPS && state.selected.isEmpty()) page = Page.SELECTED
                                        else modes.select(mode)
                                    }
                                }
                            }
                        }
                        if (state.mode == TrafficMode.AUTO && state.card != ModeCard.CUSTOM) {
                            item { Text(modeHeadline(state.card), style = MaterialTheme.typography.bodyMedium) }
                        }
                        item {
                            val selected = state.mode == TrafficMode.APPS
                            val count = if (selected) state.selected.size else state.bypass.size
                            NavigationItem(
                                stringResource(if (selected) R.string.simple_settings_apps_selected else R.string.simple_settings_apps_bypass),
                                if (!selected && count == 0) stringResource(R.string.simple_settings_apps_bypass_none)
                                else pluralStringResource(R.plurals.simple_apps_count, count, count),
                                enabled = !state.busy && state.card != null && state.card != ModeCard.CUSTOM,
                                asCard = true,
                            ) { page = if (selected) Page.SELECTED else Page.BYPASS }
                        }
                        item {
                            NavigationItem(stringResource(R.string.simple_presets), presetHint(state), asCard = true) { page = Page.SERVICES }
                        }
                        item {
                            SwitchItem(
                                title = stringResource(R.string.simple_adblock),
                                summary = stringResource(R.string.simple_adblock_summary),
                                checked = state.adBlock,
                                enabled = !state.busy && state.card != null,
                                asCard = true,
                                onChange = modes::setAdBlock,
                            )
                        }
                        item { Text(stringResource(R.string.simple_routing_reload), style = MaterialTheme.typography.bodySmall) }
                    }
                    Page.SERVICES -> LazyColumn(contentPadding = PaddingValues(16.dp)) {
                        item { Text(presetHint(state)) }
                        items(state.services.keys.toList(), key = { it.tag }) { service ->
                            Label(service.title)
                            SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
                                Direction.entries.forEachIndexed { index, direction ->
                                    val shape = SegmentedButtonDefaults.itemShape(index, Direction.entries.size)
                                    SegmentedButton(
                                        selected = state.services[service] == direction,
                                        onClick = { modes.setService(service, direction) },
                                        enabled = !state.busy && state.card != null,
                                        shape = shape,
                                        modifier = Modifier.focusRing(shape, (-2).dp),
                                        icon = {},
                                    ) {
                                        Text(stringResource(when (direction) {
                                            Direction.DEFAULT -> R.string.simple_route_default
                                            Direction.DIRECT -> R.string.simple_route_direct
                                            Direction.VPN -> R.string.simple_route_vpn
                                        }))
                                    }
                                }
                            }
                        }
                    }
                    Page.SELECTED, Page.BYPASS -> AppPicker(state, page == Page.SELECTED, back) {
                        modes.saveApps(it)
                        back()
                    }
                }
            }
        }
    }
}

@Composable
private fun Label(text: String) {
    Text(text, Modifier.padding(vertical = 8.dp), color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleSmall)
}

@Composable
private fun presetHint(state: ModesUiState) = stringResource(
    if (state.card?.whitelists == true || state.card == ModeCard.CUSTOM || state.mode == TrafficMode.APPS)
        R.string.simple_presets_paused else R.string.simple_presets_hint,
)

// PackageManager decodes the original app resource before it can be scaled down.
private val iconDispatcher = Dispatchers.IO.limitedParallelism(2)

private fun PackageManager.pickerIcon(packageName: String, size: Int): ImageBitmap? = try {
    getApplicationIcon(packageName).toBitmap(size, size).asImageBitmap()
} catch (_: PackageManager.NameNotFoundException) {
    null // Uninstalled after the list was loaded.
} catch (e: CancellationException) {
    throw e
} catch (_: RuntimeException) {
    null // Broken drawable.
} catch (_: OutOfMemoryError) {
    null // Oversized bitmap.
} catch (_: StackOverflowError) {
    null // Recursive drawable.
}

private data class AppRow(val label: String, val packages: List<String>, val installed: Boolean)

@Composable
private fun AppPicker(state: ModesUiState, selected: Boolean, cancel: () -> Unit, save: (AppEdit) -> Unit) {
    val context = LocalContext.current
    val iconSize = with(LocalDensity.current) { 40.dp.roundToPx() }
    val icons = remember(iconSize) { LruCache<String, ImageBitmap>(64) }
    val original = rememberSaveable { ArrayList(if (selected) state.selected else state.bypass) }
    val revision = rememberSaveable { state.revision }
    var draft by rememberSaveable { mutableStateOf(original) }
    var query by rememberSaveable { mutableStateOf("") }
    val rows by produceState<List<AppRow>?>(null) {
        value = withContext(Dispatchers.IO) {
            val installed = PackageCache.reload().let { cache ->
                cache.installedPackages.filterKeys { it != context.packageName && it in cache.installedApps }
            }
            val visible = installed.values.mapNotNull { it.applicationInfo }.groupBy { it.uid }.values.map { group ->
                val info = group.first()
                AppRow(info.loadLabel(context.packageManager).toString(), group.map { it.packageName }, true)
            }
            val missing = original.filterNot { installed.containsKey(it) || it == context.packageName }
            (visible + missing.map { AppRow(it, listOf(it), false) })
                .sortedWith(compareByDescending<AppRow> { it.packages.any(original::contains) }.thenBy { it.label.lowercase() })
        }
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
            label = { Text(stringResource(R.string.search_apps)) })
        if (rows == null) LinearWavyProgressIndicator(Modifier.fillMaxWidth())
        LazyColumn(Modifier.weight(1f)) {
            items(rows.orEmpty().filter { row ->
                row.label.contains(query, true) || row.packages.any { it.contains(query, true) }
            }, key = { it.packages.first() }) { row ->
                val checked = row.packages.any(draft::contains)
                ListItem(
                    leadingContent = {
                        val packageName = row.packages.first()
                        val icon by produceState(icons.get(packageName), packageName, iconSize) {
                            value = icons.get(packageName)
                            if (value == null && row.installed) {
                                value = withContext(iconDispatcher) {
                                    context.packageManager.pickerIcon(packageName, iconSize)
                                        ?.also { icons.put(packageName, it) }
                                }
                            }
                        }
                        val bitmap = icon
                        if (bitmap != null) {
                            Image(bitmap, contentDescription = null, modifier = Modifier.size(40.dp))
                        } else {
                            Icon(painterResource(R.drawable.ic_navigation_apps), contentDescription = null, modifier = Modifier.size(40.dp))
                        }
                    },
                    headlineContent = { Text(row.label, maxLines = 2) },
                    supportingContent = { Text(row.packages.joinToString(), maxLines = 2, overflow = TextOverflow.Ellipsis) },
                    trailingContent = { Checkbox(checked, null) },
                    modifier = Modifier.toggleable(checked, role = Role.Checkbox) {
                        draft = ArrayList(if (it) draft + row.packages else draft - row.packages.toSet())
                    },
                )
            }
        }
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = cancel, modifier = Modifier.focusRing(FocusShapes.Pill)) { Text(stringResource(R.string.simple_cancel)) }
            Button(
                modifier = Modifier.focusRing(FocusShapes.Pill),
                enabled = state.card != null && !state.busy && rows != null && (!selected || rows.orEmpty().any { it.installed && it.packages.any(draft::contains) }),
                onClick = {
                    save(AppEdit(if (selected) AppList.SELECTED else AppList.BYPASS, original, draft, revision))
                },
            ) { Text(stringResource(R.string.apply) + " · " + draft.size) }
        }
    }
}
