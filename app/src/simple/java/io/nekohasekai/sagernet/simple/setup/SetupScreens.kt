package io.nekohasekai.sagernet.simple.setup

import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearWavyProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.Painter
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.toBitmap
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.SagerNet
import io.nekohasekai.sagernet.simple.BusyIndicator
import io.nekohasekai.sagernet.simple.FocusShapes
import io.nekohasekai.sagernet.simple.add.AddActions
import io.nekohasekai.sagernet.simple.add.AddMethods
import io.nekohasekai.sagernet.simple.add.ImportSummary
import io.nekohasekai.sagernet.simple.add.WhereToGetLink
import io.nekohasekai.sagernet.simple.focusRing
import io.nekohasekai.sagernet.simple.focusWhenShown
import java.text.DateFormat
import java.util.Date

/** What the wizard asks of the activity and of the rest of the interface. */
class SetupActions(
    /** Opens Android's request or settings screen for a permission. */
    val ask: (SetupPermission) -> Unit,
    /** The answer to «Переключатель включён?» (also: there is no such switch). */
    val autostartAnswered: () -> Unit,
    val add: AddActions,
    /** Starts the check once its screen shows, unless its result is there. */
    val checkShown: () -> Unit,
    val checkAgain: () -> Unit,
    /** Takes the VPN over from another app and checks again. */
    val takeVpn: () -> Unit,
    val openRepair: () -> Unit,
    val addAnother: () -> Unit,
    val setAutoConnect: (Boolean) -> Unit,
    /** Asks Android for the quick settings tile; null below Android 13. */
    val addTile: (() -> Unit)?,
)

/** The first-start wizard (simple-ui "Мастер первого запуска"): permissions, a server, the check, the last settings. */
@Composable
fun SetupScreen(
    setup: SetupViewModel,
    state: SetupUiState,
    actions: SetupActions,
    snackbar: SnackbarHostState,
    hasServers: Boolean,
    autoConnect: Boolean,
) {
    BackHandler(enabled = state.recheck || state.step != SetupStep.WELCOME && state.step != SetupStep.DONE) { setup.back() }
    when {
        state.recheck || state.step == SetupStep.CHECK -> CheckStep(setup, state, actions, snackbar)
        state.step == SetupStep.WELCOME -> WelcomeStep(state, setup::start, snackbar)
        state.step == SetupStep.PERMISSIONS -> state.permission?.let { PermissionStep(it, setup, state, actions, snackbar) }
        state.step == SetupStep.SERVER -> ServerStep(setup, state, actions, snackbar, hasServers)
        state.step == SetupStep.DONE -> DoneStep(setup, actions, snackbar, autoConnect, state.tileAdded)
    }
    if (state.autostartQuestion && state.step == SetupStep.PERMISSIONS) {
        AutostartQuestion(actions.autostartAnswered, { actions.ask(SetupPermission.AUTOSTART) }, setup::autostartQuestionClosed)
    }
}

// -------------------------------------------------------------------------------------------------------- frame

/**
 * A screen of the wizard: the scrolling [content] and the buttons always in view below it, in a row on a wide window.
 * [main] stands where the thumb or the eye ends: on top of [second] in a column, at the end of a row.
 */
@Composable
private fun StepFrame(
    snackbar: SnackbarHostState,
    top: @Composable () -> Unit = {},
    main: (@Composable (Modifier) -> Unit)?,
    second: @Composable (Modifier) -> Unit = {},
    content: @Composable ColumnScope.(wide: Boolean) -> Unit,
) {
    Scaffold(
        topBar = top,
        snackbarHost = { SnackbarHost(snackbar) },
        contentWindowInsets = WindowInsets.safeDrawing,
    ) { padding ->
        BoxWithConstraints(
            Modifier
                .padding(padding)
                .fillMaxSize(),
        ) {
            val wide = maxWidth >= 600.dp && maxWidth > maxHeight
            Column(Modifier.fillMaxSize(), horizontalAlignment = Alignment.CenterHorizontally) {
                Column(
                    Modifier
                        .weight(1f)
                        .widthIn(max = if (wide) 960.dp else 560.dp)
                        .fillMaxWidth()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 24.dp, vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) { content(wide) }
                if (main != null) {
                    if (wide) {
                        // Three buttons in a large font do not fit in one line of a phone.
                        FlowRow(
                            Modifier
                                .widthIn(max = 960.dp)
                                .fillMaxWidth()
                                .padding(horizontal = 24.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
                            itemVerticalAlignment = Alignment.CenterVertically,
                        ) {
                            second(Modifier)
                            main(Modifier)
                        }
                    } else {
                        Column(
                            Modifier
                                .widthIn(max = 560.dp)
                                .fillMaxWidth()
                                .padding(horizontal = 24.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            main(Modifier.fillMaxWidth())
                            second(Modifier.fillMaxWidth())
                        }
                    }
                }
            }
        }
    }
}

/** «Шаг N из 3» with the way back and the wavy progress of the whole wizard. */
@Composable
private fun StepBar(number: Int, @StringRes name: Int, progress: Float, onBack: () -> Unit) {
    val shown by animateFloatAsState(progress, label = "setup-progress")
    Surface {
        Column(
            Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                .padding(start = 4.dp, end = 24.dp, bottom = 4.dp),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BackButton(onBack)
                Text(
                    stringResource(R.string.simple_setup_step, number, stringResource(name)),
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            LinearWavyProgressIndicator(
                progress = { shown },
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 20.dp),
            )
        }
    }
}

@Composable
internal fun BackButton(onBack: () -> Unit) {
    IconButton(onClick = onBack, modifier = Modifier.focusRing(FocusShapes.Pill, outset = (-3).dp)) {
        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.navigation_back))
    }
}

@Composable
private fun MainButton(@StringRes text: Int, modifier: Modifier, focusKey: Any? = Unit, onClick: () -> Unit) {
    Button(
        onClick = onClick,
        modifier = modifier
            .focusRing(FocusShapes.Pill)
            .focusWhenShown(key = focusKey),
    ) { Text(stringResource(text), textAlign = TextAlign.Center) }
}

@Composable
private fun SecondButton(@StringRes text: Int, modifier: Modifier, onClick: () -> Unit) {
    TextButton(onClick = onClick, modifier = modifier.focusRing(FocusShapes.Pill)) {
        Text(stringResource(text), textAlign = TextAlign.Center)
    }
}

/** The heading of a screen; a screen reader says it when the screen changes. */
@Composable
private fun StepTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.headlineMedium,
        textAlign = TextAlign.Center,
        modifier = Modifier
            .fillMaxWidth()
            .semantics {
                heading()
                liveRegion = LiveRegionMode.Polite
            },
    )
}

@Composable
private fun StepText(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodyLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun RoundIcon(icon: Painter, size: Dp, done: Boolean = false) {
    val colors = MaterialTheme.colorScheme
    Box(
        Modifier
            .size(size)
            .background(if (done) colors.primary else colors.primaryContainer, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            if (done) rememberVectorPainter(Icons.Filled.Check) else icon,
            contentDescription = null,
            tint = if (done) colors.onPrimary else colors.onPrimaryContainer,
            modifier = Modifier.size(size / 2),
        )
    }
}

/** A short message in the way of the step: what was refused, what will happen. */
@Composable
private fun StepNote(text: String, error: Boolean = false, icon: Painter = rememberVectorPainter(Icons.Filled.Info)) {
    val colors = MaterialTheme.colorScheme
    Card(
        colors = CardDefaults.cardColors(
            containerColor = if (error) colors.errorContainer else colors.secondaryContainer,
            contentColor = if (error) colors.onErrorContainer else colors.onSecondaryContainer,
        ),
        modifier = Modifier
            .fillMaxWidth()
            .semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Row(Modifier.padding(16.dp)) {
            Icon(icon, contentDescription = null)
            Text(
                text,
                style = MaterialTheme.typography.bodyMedium,
                modifier = Modifier
                    .weight(1f)
                    .padding(start = 12.dp),
            )
        }
    }
}

// -------------------------------------------------------------------------------------------------------- welcome

@Composable
private fun WelcomeStep(state: SetupUiState, onStart: () -> Unit, snackbar: SnackbarHostState) {
    StepFrame(snackbar, main = { modifier -> MainButton(R.string.simple_setup_start, modifier, onClick = onStart) }) { wide ->
        val head = @Composable {
            AppIcon(if (wide) 72.dp else 96.dp)
            Spacer(Modifier.height(16.dp))
            StepTitle(stringResource(R.string.simple_setup_welcome_title))
            Spacer(Modifier.height(8.dp))
            StepText(stringResource(R.string.simple_setup_welcome_text))
            state.linkHost?.let { host ->
                Spacer(Modifier.height(16.dp))
                StepNote(
                    if (host.isEmpty()) stringResource(R.string.simple_setup_link_waits)
                    else stringResource(R.string.simple_setup_link_waits_from, host),
                )
            }
        }
        val steps = @Composable {
            NumberedStep(1, R.string.simple_setup_step_permissions, R.string.simple_setup_step_permissions_summary)
            NumberedStep(2, R.string.simple_setup_step_server, R.string.simple_setup_step_server_summary)
            NumberedStep(3, R.string.simple_setup_step_check, R.string.simple_setup_step_check_summary)
            // It speaks of a phone and of the questions a phone asks later.
            if (!SagerNet.isTv) {
                Spacer(Modifier.height(8.dp))
                StepNote(stringResource(R.string.simple_setup_for_someone))
            }
        }
        if (wide) {
            Row(horizontalArrangement = Arrangement.spacedBy(32.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) { head() }
                Column(Modifier.weight(1f)) { steps() }
            }
        } else {
            Spacer(Modifier.height(24.dp))
            head()
            Spacer(Modifier.height(24.dp))
            steps()
        }
    }
}

/** The launcher's icon, in the shape this phone gives it. */
@Composable
private fun AppIcon(size: Dp) {
    val context = LocalContext.current
    val px = with(LocalDensity.current) { size.roundToPx() }
    val icon = remember(px) { ContextCompat.getDrawable(context, R.mipmap.ic_launcher)?.toBitmap(px, px)?.asImageBitmap() }
    if (icon != null) Image(icon, contentDescription = null, modifier = Modifier.size(size))
}

@Composable
private fun NumberedStep(number: Int, @StringRes title: Int, @StringRes summary: Int) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp)
            .semantics(mergeDescendants = true) {},
    ) {
        Box(
            Modifier
                .size(36.dp)
                .background(MaterialTheme.colorScheme.primaryContainer, CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Text("$number", style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onPrimaryContainer)
        }
        Column(
            Modifier
                .weight(1f)
                .padding(start = 16.dp),
        ) {
            Text(stringResource(title), style = MaterialTheme.typography.titleMedium)
            Text(
                stringResource(summary),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

// -------------------------------------------------------------------------------------------------------- permissions

@Composable
private fun PermissionStep(
    permission: SetupPermission,
    setup: SetupViewModel,
    state: SetupUiState,
    actions: SetupActions,
    snackbar: SnackbarHostState,
) {
    val texts = permission.texts
    val given = permission in state.granted
    val index = state.needed.indexOf(permission).coerceAtLeast(0)
    val count = state.needed.size.coerceAtLeast(1)
    StepFrame(
        snackbar,
        top = {
            StepBar(1, R.string.simple_setup_step_permissions, (index + if (given) 1f else 0f) / count / 3f) { setup.back() }
        },
        main = { modifier ->
            MainButton(
                when {
                    given -> R.string.simple_setup_next
                    state.refused -> R.string.simple_setup_try_again
                    else -> texts.action
                },
                modifier,
                focusKey = permission to given,
            ) { if (given) setup.nextPermission() else actions.ask(permission) }
        },
        second = { modifier ->
            if (!given && !permission.required) SecondButton(R.string.simple_setup_skip_notifications, modifier, setup::skipPermission)
        },
    ) { wide ->
        val head = @Composable {
            RoundIcon(permission.icon(), if (wide) 56.dp else 72.dp, done = given)
            Spacer(Modifier.height(12.dp))
            Text(
                stringResource(R.string.simple_setup_permission_count, index + 1, count),
                style = MaterialTheme.typography.labelLarge,
                color = MaterialTheme.colorScheme.primary,
            )
            Spacer(Modifier.height(4.dp))
            StepTitle(stringResource(texts.title))
            Spacer(Modifier.height(8.dp))
            StepText(permissionText(texts.why))
            if (state.refused && !given) {
                Spacer(Modifier.height(16.dp))
                StepNote(refusedText(permission, texts), error = permission.required, icon = rememberVectorPainter(Icons.Filled.Warning))
            } else if (permission == SetupPermission.VPN && state.otherVpn) {
                Spacer(Modifier.height(16.dp))
                StepNote(stringResource(R.string.simple_setup_other_vpn_warning), icon = rememberVectorPainter(Icons.Filled.Warning))
            }
        }
        val cue = @Composable {
            if (!given) {
                Text(
                    permissionText(texts.cue),
                    style = MaterialTheme.typography.titleSmall,
                    textAlign = TextAlign.Center,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(12.dp))
                SystemWindowPicture(texts)
            }
        }
        if (wide) {
            Row(horizontalArrangement = Arrangement.spacedBy(32.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) { head() }
                if (!given) Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) { cue() }
            }
        } else {
            Spacer(Modifier.height(16.dp))
            head()
            Spacer(Modifier.height(24.dp))
            cue()
        }
    }
}

@Composable
private fun refusedText(permission: SetupPermission, texts: PermissionTexts): String = when {
    !permission.required -> stringResource(R.string.simple_setup_notifications_refused)
    texts.window == SystemWindow.SWITCH -> stringResource(R.string.simple_setup_refused_switch)
    else -> stringResource(R.string.simple_setup_refused, stringResource(texts.yes))
}

/** A small drawing of what Android is about to show, with the button to press marked; the text above says the same. */
@Composable
private fun SystemWindowPicture(texts: PermissionTexts) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = colors.surfaceContainerHigh,
        border = BorderStroke(1.dp, colors.outlineVariant),
        modifier = Modifier
            .widthIn(max = 320.dp)
            .fillMaxWidth()
            .clearAndSetSemantics { },
    ) {
        Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            when (texts.window) {
                SystemWindow.SWITCH -> Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(texts.yes), style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                    Spacer(Modifier.width(12.dp))
                    Switch(checked = true, onCheckedChange = null)
                }

                SystemWindow.DIALOG -> {
                    TextLines()
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        PictureButton(texts.no, marked = false)
                        PictureButton(texts.yes, marked = true)
                    }
                }

                SystemWindow.STACKED_DIALOG -> {
                    TextLines()
                    PictureButton(texts.yes, marked = true, Modifier.fillMaxWidth())
                    PictureButton(texts.no, marked = false, Modifier.fillMaxWidth())
                }
            }
        }
    }
}

@Composable
private fun TextLines() {
    for (width in floatArrayOf(0.9f, 0.6f)) {
        Box(
            Modifier
                .fillMaxWidth(width)
                .height(10.dp)
                .background(MaterialTheme.colorScheme.outlineVariant, CircleShape),
        )
    }
}

@Composable
private fun PictureButton(@StringRes text: Int, marked: Boolean, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    Box(
        modifier
            .background(if (marked) colors.primary else Color.Transparent, CircleShape)
            .padding(horizontal = 16.dp, vertical = 8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            stringResource(text),
            style = MaterialTheme.typography.labelLarge,
            color = if (marked) colors.onPrimary else colors.onSurfaceVariant,
        )
    }
}

/** Crown cannot read the vendor's switch, so the user says whether it is on. */
@Composable
internal fun AutostartQuestion(onAnswer: () -> Unit, onReopen: () -> Unit, onClose: () -> Unit) {
    val button = Modifier.focusRing(FocusShapes.Pill)
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(stringResource(R.string.simple_setup_autostart_question, stringResource(R.string.app_name))) },
        text = { Text(stringResource(R.string.simple_setup_autostart_question_text)) },
        confirmButton = {
            Column(horizontalAlignment = Alignment.End) {
                TextButton(onClick = onAnswer, modifier = button.focusWhenShown()) {
                    Text(stringResource(R.string.simple_setup_autostart_on))
                }
                TextButton(onClick = onReopen, modifier = button) {
                    Text(stringResource(R.string.simple_setup_autostart_reopen))
                }
                TextButton(onClick = onAnswer, modifier = button) {
                    Text(stringResource(R.string.simple_setup_autostart_absent))
                }
            }
        },
    )
}

// -------------------------------------------------------------------------------------------------------- server

@Composable
private fun ServerStep(
    setup: SetupViewModel,
    state: SetupUiState,
    actions: SetupActions,
    snackbar: SnackbarHostState,
    hasServers: Boolean,
) {
    StepFrame(
        snackbar,
        top = { StepBar(2, R.string.simple_setup_step_server, if (hasServers) 2f / 3 else 1f / 3) { setup.back() } },
        // The first way to add has the focus of a remote, not the button.
        main = if (hasServers) {
            { modifier -> MainButton(R.string.simple_setup_check, modifier, onClick = setup::toCheck) }
        } else {
            { modifier ->
                OutlinedButton(onClick = setup::finish, modifier = modifier.focusRing(FocusShapes.Pill)) {
                    Text(stringResource(R.string.simple_setup_add_later))
                }
            }
        },
    ) {
        Spacer(Modifier.height(8.dp))
        StepTitle(stringResource(if (hasServers) R.string.simple_setup_server_added else R.string.simple_setup_server_title))
        Spacer(Modifier.height(8.dp))
        StepText(stringResource(if (hasServers) R.string.simple_setup_server_added_text else R.string.simple_setup_server_text))
        if (state.cameraRefused) {
            Spacer(Modifier.height(16.dp))
            StepNote(stringResource(R.string.simple_setup_camera_refused), error = true)
        }
        Spacer(Modifier.height(16.dp))
        AddMethods(actions.add, highlightFirst = !hasServers, focusFirst = !hasServers)
        Spacer(Modifier.height(12.dp))
        WhereToGetLink()
        Spacer(Modifier.height(8.dp))
    }
}

// -------------------------------------------------------------------------------------------------------- check

@Composable
private fun CheckStep(setup: SetupViewModel, state: SetupUiState, actions: SetupActions, snackbar: SnackbarHostState) {
    // Shown again after «Починка», it starts again.
    LaunchedEffect(state.checkRequests) { actions.checkShown() }
    val check = state.check
    val failure = check.failure
    val done = check.rows.values.count { it == RowState.OK || it == RowState.WARNING }
    // The way past a failed check opens only after «Починка» could not help.
    val wayOut = failure != null && failure != CheckFailure.VPN_PERMISSION && state.repaired
    StepFrame(
        snackbar,
        top = { StepBar(3, R.string.simple_setup_step_check, (2 + done / 4f) / 3) { setup.back() } },
        main = failure?.let {
            { modifier ->
                when {
                    failure == CheckFailure.VPN_PERMISSION ->
                        MainButton(R.string.simple_setup_allow_vpn, modifier, failure, actions.checkAgain)

                    failure == CheckFailure.OTHER_VPN -> MainButton(R.string.simple_setup_take_vpn, modifier, failure, actions.takeVpn)
                    // The user turns the network on themselves; «Починка» is there for when that does not help.
                    state.repaired || failure == CheckFailure.NO_INTERNET -> MainButton(R.string.simple_setup_check_again, modifier, failure, actions.checkAgain)
                    else -> MainButton(R.string.simple_problem_repair, modifier, failure, actions.openRepair)
                }
            }
        },
        second = { modifier ->
            if ((failure == CheckFailure.OTHER_VPN || failure == CheckFailure.NO_INTERNET) && !state.repaired) {
                SecondButton(R.string.simple_problem_repair, modifier, actions.openRepair)
            }
            if (wayOut) {
                SecondButton(R.string.simple_setup_add_another, modifier, actions.addAnother)
                SecondButton(R.string.simple_setup_check_later, modifier, setup::checkLater)
            }
        },
    ) { wide ->
        val head = @Composable {
            CheckRing(done / 4f, failed = failure != null)
            Spacer(Modifier.height(16.dp))
            StepTitle(stringResource(failure?.title ?: R.string.simple_setup_checking))
            Spacer(Modifier.height(8.dp))
            StepText(
                stringResource(
                    when {
                        failure == null -> R.string.simple_setup_checking_text
                        wayOut && failure != CheckFailure.NO_INTERNET -> R.string.simple_setup_repair_failed
                        else -> failure.text
                    }
                )
            )
        }
        val rows = @Composable {
            AddedRow(state.added)
            CheckRow.entries.forEach { row -> CheckLine(row, check.rows.getValue(row), failure?.takeIf { it.row == row }) }
        }
        if (wide) {
            Row(horizontalArrangement = Arrangement.spacedBy(32.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) { head() }
                Column(Modifier.weight(1f)) { rows() }
            }
        } else {
            Spacer(Modifier.height(16.dp))
            head()
            Spacer(Modifier.height(24.dp))
            rows()
        }
    }
}

private val CheckFailure.title: Int
    @StringRes get() = when (this) {
        CheckFailure.NO_INTERNET -> R.string.simple_setup_failed_internet
        CheckFailure.SERVER -> R.string.simple_setup_failed_server
        CheckFailure.VPN_PERMISSION -> R.string.simple_setup_failed_permission
        CheckFailure.OTHER_VPN -> R.string.simple_setup_failed_other_vpn
        CheckFailure.VPN_START -> R.string.simple_setup_failed_vpn
        CheckFailure.SITES -> R.string.simple_setup_failed_sites
    }

private val CheckFailure.text: Int
    @StringRes get() = when (this) {
        CheckFailure.NO_INTERNET -> R.string.simple_setup_failed_internet_text
        CheckFailure.VPN_PERMISSION -> R.string.simple_setup_vpn_why
        CheckFailure.OTHER_VPN -> R.string.simple_setup_failed_other_vpn_text
        CheckFailure.SERVER, CheckFailure.VPN_START, CheckFailure.SITES -> R.string.simple_setup_failed_text
    }

@Composable
private fun CheckRing(progress: Float, failed: Boolean) {
    val shown by animateFloatAsState(progress, label = "check-progress")
    val colors = MaterialTheme.colorScheme
    Box(Modifier.size(112.dp), contentAlignment = Alignment.Center) {
        if (failed) {
            RoundIcon(rememberVectorPainter(Icons.Filled.Warning), 88.dp)
        } else {
            // Never empty: something is under way from the start.
            CircularWavyProgressIndicator(progress = { 0.12f + shown * 0.88f }, modifier = Modifier.fillMaxSize())
            Icon(
                painterResource(R.drawable.simple_ic_power),
                contentDescription = null,
                tint = colors.primary,
                modifier = Modifier.size(44.dp),
            )
        }
    }
}

/** «Подписка добавлена» with what it holds: the first line, in place of the summary dialog. */
@Composable
private fun AddedRow(summary: ImportSummary?) {
    val details = summary?.let {
        listOfNotNull(
            it.name.takeIf(String::isNotBlank),
            pluralStringResource(R.plurals.simple_summary_servers, it.servers, it.servers),
            it.expire?.let { expire ->
                val date = DateFormat.getDateInstance(DateFormat.LONG).format(Date(expire * 1000))
                stringResource(
                    if (expire * 1000 < System.currentTimeMillis()) R.string.simple_summary_expired else R.string.simple_summary_expires, date,
                )
            },
        ).joinToString(" · ")
    }
    CheckLineLayout(
        stringResource(if (summary != null) R.string.simple_summary_title else R.string.simple_setup_server_added),
        details,
        RowState.OK,
    )
}

@Composable
private fun CheckLine(row: CheckRow, state: RowState, failure: CheckFailure?) {
    val text = stringResource(
        failure?.title ?: when (row) {
            CheckRow.SERVER -> R.string.simple_setup_row_server
            CheckRow.VPN -> R.string.simple_setup_row_vpn
            CheckRow.SITES -> R.string.simple_setup_row_sites
            CheckRow.RUSSIAN -> R.string.simple_setup_row_russian
        }
    )
    val note = if (state == RowState.WARNING) stringResource(R.string.simple_setup_row_russian_closed) else null
    CheckLineLayout(text, note, state)
}

@Composable
private fun CheckLineLayout(text: String, note: String?, state: RowState) {
    val colors = MaterialTheme.colorScheme
    val said = stringResource(
        when (state) {
            RowState.WAITING -> R.string.simple_setup_state_waiting
            RowState.RUNNING -> R.string.simple_setup_state_running
            RowState.OK -> R.string.simple_setup_state_ok
            RowState.WARNING -> R.string.simple_setup_state_warning
            RowState.FAILED -> R.string.simple_setup_state_failed
        }
    )
    Row(
        Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp)
            .semantics(mergeDescendants = true) { stateDescription = said },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(28.dp), contentAlignment = Alignment.Center) {
            when (state) {
                RowState.WAITING -> Surface(Modifier.size(20.dp), CircleShape, Color.Transparent, border = BorderStroke(2.dp, colors.outlineVariant)) {}
                RowState.RUNNING -> BusyIndicator(28.dp)
                RowState.OK -> StateIcon(Icons.Filled.Check, colors.primary, colors.onPrimary)
                RowState.WARNING -> StateIcon(Icons.Filled.Info, colors.secondaryContainer, colors.onSecondaryContainer)
                RowState.FAILED -> StateIcon(Icons.Filled.Close, colors.error, colors.onError)
            }
        }
        Column(
            Modifier
                .weight(1f)
                .padding(start = 16.dp),
        ) {
            Text(
                text,
                style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (state == RowState.RUNNING || state == RowState.FAILED) FontWeight.Medium else null,
                color = if (state == RowState.WAITING) colors.onSurfaceVariant else colors.onSurface,
            )
            if (note != null) Text(note, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        }
    }
}

@Composable
private fun StateIcon(icon: ImageVector, container: Color, content: Color) {
    Box(
        Modifier
            .size(24.dp)
            .background(container, CircleShape),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, contentDescription = null, tint = content, modifier = Modifier.size(16.dp)) }
}

// -------------------------------------------------------------------------------------------------------- done

@Composable
private fun DoneStep(
    setup: SetupViewModel,
    actions: SetupActions,
    snackbar: SnackbarHostState,
    autoConnect: Boolean,
    tileAdded: Boolean,
) {
    // Shown on from the first frame: the switch must not flip by itself in front of the user.
    var turningOn by remember { mutableStateOf(setup.autoConnectDue) }
    LaunchedEffect(Unit) { if (setup.takeAutoConnect()) actions.setAutoConnect(true) }
    LaunchedEffect(autoConnect) { if (autoConnect) turningOn = false }
    val connects = autoConnect || turningOn
    StepFrame(snackbar, main = { modifier -> MainButton(R.string.simple_setup_to_home, modifier, onClick = setup::finish) }) { wide ->
        val head = @Composable {
            RoundIcon(rememberVectorPainter(Icons.Filled.Check), if (wide) 72.dp else 96.dp, done = true)
            Spacer(Modifier.height(16.dp))
            StepTitle(stringResource(R.string.simple_setup_done_title))
            Spacer(Modifier.height(8.dp))
            StepText(stringResource(R.string.simple_setup_done_text))
        }
        val options = @Composable {
            DoneRow(
                R.string.simple_settings_autostart,
                R.string.simple_settings_autostart_summary,
                Modifier.toggleable(connects, role = Role.Switch) { on ->
                    turningOn = false
                    actions.setAutoConnect(on)
                },
            ) { Switch(checked = connects, onCheckedChange = null) }
            actions.addTile?.let { add ->
                DoneRow(R.string.simple_setup_tile, R.string.simple_setup_tile_summary) {
                    if (tileAdded) {
                        Text(stringResource(R.string.simple_setup_tile_added), color = MaterialTheme.colorScheme.primary)
                    } else {
                        SecondButton(R.string.simple_add_action, Modifier, add)
                    }
                }
            }
        }
        if (wide) {
            Row(horizontalArrangement = Arrangement.spacedBy(32.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) { head() }
                Column(Modifier.weight(1f)) { options() }
            }
        } else {
            Spacer(Modifier.height(48.dp))
            head()
            Spacer(Modifier.height(32.dp))
            options()
        }
    }
}

@Composable
private fun DoneRow(@StringRes title: Int, @StringRes summary: Int, modifier: Modifier = Modifier, trailing: @Composable () -> Unit) {
    Row(
        modifier
            .fillMaxWidth()
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(title), style = MaterialTheme.typography.bodyLarge)
            Text(
                stringResource(summary),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Spacer(Modifier.width(16.dp))
        trailing()
    }
}
