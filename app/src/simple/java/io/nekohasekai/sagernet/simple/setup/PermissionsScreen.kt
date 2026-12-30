package io.nekohasekai.sagernet.simple.setup

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.simple.FocusShapes
import io.nekohasekai.sagernet.simple.focusRing

/** The state of the permissions in one line, for the row in the settings. */
@Composable
internal fun permissionsSummary(state: SetupUiState): String {
    val missing = state.needed.filter { it !in state.granted }
    if (missing.isEmpty()) return stringResource(R.string.simple_setup_all_given)
    val names = missing.map { stringResource(it.texts.name) }
    // «VPN-подключение» keeps its capitals.
    val inside = names.joinToString(", ") { if (it.take(2).all(Char::isUpperCase)) it else it.replaceFirstChar(Char::lowercase) }
    return stringResource(R.string.simple_setup_not_given, inside)
}

/** «Разрешения» in the settings: each with its state; a tap on a missing one asks Android for it. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PermissionsScreen(
    state: SetupUiState,
    ask: (SetupPermission) -> Unit,
    autostartAnswered: () -> Unit,
    autostartQuestionClosed: () -> Unit,
    snackbar: SnackbarHostState,
    onBack: () -> Unit,
) {
    BackHandler(onBack = onBack)
    Scaffold(
        // The navigation suite around it already keeps clear of the system bars (as SectionScaffold).
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.simple_setup_step_permissions)) },
                navigationIcon = { BackButton(onBack) },
            )
        },
    ) { padding ->
        Column(
            Modifier
                .padding(padding)
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(bottom = 16.dp),
        ) {
            val (required, optional) = state.needed.partition { it.required }
            if (required.isNotEmpty()) GroupHeader(R.string.simple_setup_required)
            required.forEach { PermissionRow(it, it in state.granted, ask) }
            if (optional.isNotEmpty()) GroupHeader(R.string.simple_setup_optional)
            optional.forEach { PermissionRow(it, it in state.granted, ask) }
        }
    }
    if (state.autostartQuestion) {
        AutostartQuestion(autostartAnswered, { ask(SetupPermission.AUTOSTART) }, autostartQuestionClosed)
    }
}

@Composable
private fun GroupHeader(@StringRes text: Int) {
    Text(
        stringResource(text),
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier
            .padding(start = 16.dp, end = 16.dp, top = 16.dp, bottom = 8.dp)
            .semantics { heading() },
    )
}

@Composable
private fun PermissionRow(permission: SetupPermission, given: Boolean, ask: (SetupPermission) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val texts = permission.texts
    // The vendor's switch cannot be read, so its screen stays within reach.
    val opens = !given || permission == SetupPermission.AUTOSTART
    ListItem(
        headlineContent = { Text(stringResource(texts.name)) },
        supportingContent = {
            Text(
                permissionText(if (given) texts.summary else texts.missing),
                color = if (given || !permission.required) colors.onSurfaceVariant else colors.error,
            )
        },
        leadingContent = { Icon(permission.icon(), contentDescription = null) },
        trailingContent = {
            val state = stringResource(if (given) R.string.simple_setup_given else R.string.simple_setup_missing)
            if (given) {
                Icon(Icons.Filled.CheckCircle, contentDescription = state, tint = colors.primary)
            } else {
                Icon(
                    Icons.Filled.Warning,
                    contentDescription = state,
                    tint = if (permission.required) colors.error else colors.onSurfaceVariant,
                )
            }
        },
        colors = ListItemDefaults.colors(),
        modifier = if (opens) {
            Modifier.clickable(onClickLabel = stringResource(texts.action)) { ask(permission) }
        } else {
            // A remote scrolls the list over the granted ones too.
            Modifier
                .focusRing(FocusShapes.Card, outset = (-3).dp)
                .focusable()
        },
    )
}

/** The cards on home after the wizard: a required permission that is gone, and the check that was put off. */
@Composable
internal fun SetupCards(
    state: SetupUiState,
    hasServers: Boolean,
    ask: (SetupPermission) -> Unit,
    check: () -> Unit,
    modifier: Modifier,
) {
    state.missing.firstOrNull()?.let { permission ->
        val texts = permission.texts
        SetupCard(
            title = stringResource(R.string.simple_setup_card_permission, stringResource(texts.name)),
            text = permissionText(texts.missing),
            button = texts.action,
            onClick = { ask(permission) },
            modifier = modifier,
        )
    }
    if (state.unchecked && hasServers) {
        SetupCard(
            title = stringResource(R.string.simple_setup_card_check),
            text = stringResource(R.string.simple_setup_card_check_text),
            button = R.string.simple_setup_card_check_action,
            onClick = check,
            modifier = modifier,
        )
    }
}

@Composable
private fun SetupCard(title: String, text: String, @StringRes button: Int, onClick: () -> Unit, modifier: Modifier) {
    val dark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    val content = if (dark) Color(0xFFFFE08F) else Color(0xFF3A2A00)
    val container = if (dark) Color(0xFF4A3800) else Color(0xFFFFE6A6)
    Card(
        colors = CardDefaults.cardColors(containerColor = container, contentColor = content),
        modifier = modifier.semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Filled.Warning, contentDescription = null)
                Text(
                    title,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier
                        .weight(1f)
                        .padding(start = 12.dp),
                )
            }
            Text(
                text,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp),
            )
            Button(
                onClick = onClick,
                colors = ButtonDefaults.buttonColors(containerColor = content, contentColor = container),
                modifier = Modifier
                    .align(Alignment.End)
                    .padding(top = 8.dp)
                    .focusRing(FocusShapes.Pill),
            ) { Text(stringResource(button)) }
        }
    }
    Spacer(Modifier.height(16.dp))
}
