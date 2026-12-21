package io.nekohasekai.sagernet.simple.update

import android.content.Context
import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.nekohasekai.sagernet.BuildConfig
import io.nekohasekai.sagernet.R
import io.nekohasekai.sagernet.simple.FocusShapes
import io.nekohasekai.sagernet.simple.focusRing
import io.nekohasekai.sagernet.simple.subs.linkified
import io.nekohasekai.sagernet.simple.subs.openLink
import io.nekohasekai.sagernet.update.ReleaseNotes
import io.nekohasekai.sagernet.update.UpdateActivity
import io.nekohasekai.sagernet.update.UpdateChecker
import io.nekohasekai.sagernet.update.UpdateManager

/**
 * What the update sheet and the home card do with a release. The download, its progress and the install permission
 * stay in [UpdateActivity], opened over this interface.
 */
object UpdateActions {

    /** «Обновить»: the update starts at once; a release the app cannot install opens on its page. */
    fun update(context: Context, offer: UpdateChecker.Offer) {
        if (offer.installable) {
            UpdateManager.offer(offer)
            UpdateActivity.start(context, handoff = true, install = offer)
        } else {
            releasePage(context, offer)
            UpdateManager.dismiss()
        }
    }

    fun releasePage(context: Context, offer: UpdateChecker.Offer) {
        openLink(context, offer.release.htmlUrl.takeIf(::isWebLink) ?: UpdateChecker.RELEASES_PAGE)
    }

    /** The changelog and the release page open only web pages, as the dialog's autoLink did. */
    fun isWebLink(url: String) = url.startsWith("https://", ignoreCase = true) || url.startsWith("http://", ignoreCase = true)

    /** The home card's «Что нового»: the sheet opens again. */
    fun show(offer: UpdateChecker.Offer) = UpdateManager.offer(offer)

    /** «Позже», or the sheet swiped away: the home card stays until the update is installed. */
    fun later() = UpdateManager.dismiss()
}

@Composable
private fun updateLabel(offer: UpdateChecker.Offer): Int {
    val ready by UpdateManager.ready.collectAsStateWithLifecycle()
    return when {
        !offer.installable -> R.string.update_action_browser
        ready == offer.key -> R.string.simple_update_install
        else -> R.string.update_action_update
    }
}

/**
 * The sheet of a release found ([UpdateManager.State.Available]) while [UpdateActivity] is not on screen: on entry, after
 * «Проверить обновления», from the notification or the home card.
 */
@Composable
fun UpdatePrompt() {
    val state by UpdateManager.state.collectAsStateWithLifecycle()
    val dialogShown by UpdateManager.dialogShown.collectAsStateWithLifecycle()
    val offer = (state as? UpdateManager.State.Available)?.offer ?: return
    if (dialogShown) return
    val context = LocalContext.current
    UpdateSheet(
        offer,
        onUpdate = { UpdateActions.update(context, offer) },
        onReleasePage = { UpdateActions.releasePage(context, offer) },
        onLater = UpdateActions::later,
    )
}

/**
 * A new version of the app: what changed scrolls on top, and the version with «Позже» and the accent «Обновить» stays
 * pinned to the bottom, so scrolling never hides the buttons. The sheet opens whole, as tall as it needs up to the
 * screen; a long changelog scrolls inside it.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun UpdateSheet(offer: UpdateChecker.Offer, onUpdate: () -> Unit, onReleasePage: () -> Unit, onLater: () -> Unit) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    // Fully open at once: a half-open sheet would keep its bottom, the buttons, below the screen.
    ModalBottomSheet(
        onDismissRequest = onLater,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(Modifier.navigationBarsPadding()) {
            Column(
                Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 24.dp),
            ) {
                Text(stringResource(R.string.simple_update_whats_new), style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(4.dp))
                if (offer.notes.isEmpty()) {
                    Spacer(Modifier.height(4.dp))
                    Text(stringResource(R.string.simple_update_no_notes), style = MaterialTheme.typography.bodyMedium)
                } else {
                    Notes(offer.notes, colors.primary) { if (UpdateActions.isWebLink(it)) openLink(context, it) }
                }
                // The release page is the accent button already when the app cannot install the release.
                if (offer.installable) {
                    Spacer(Modifier.height(8.dp))
                    TextButton(onClick = onReleasePage, modifier = Modifier.focusRing(FocusShapes.Pill)) {
                        Text(stringResource(R.string.simple_update_release_page))
                    }
                }
                Spacer(Modifier.height(16.dp))
            }
            HorizontalDivider()
            // Scrolls only in a window too short for it (landscape, split screen, large font): the changelog is gone
            // then, and the buttons are still reachable.
            Column(
                Modifier
                    .verticalScroll(rememberScrollState())
                    .padding(start = 24.dp, end = 24.dp, top = 16.dp, bottom = 16.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        painterResource(R.drawable.simple_ic_system_update),
                        contentDescription = null,
                        tint = colors.primary,
                        modifier = Modifier.size(28.dp),
                    )
                    Column(Modifier.padding(start = 12.dp)) {
                        Text(
                            stringResource(R.string.simple_update_title, offer.versionName),
                            style = MaterialTheme.typography.titleLarge,
                        )
                        Text(
                            remember(offer) { details(context, offer) },
                            style = MaterialTheme.typography.bodyMedium,
                            color = colors.onSurfaceVariant,
                        )
                    }
                }
                offer.browserReason?.let { reason ->
                    Spacer(Modifier.height(12.dp))
                    Text(stringResource(R.string.update_browser_only, reason), style = MaterialTheme.typography.bodyMedium)
                }
                Spacer(Modifier.height(16.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    val buttonModifier = Modifier
                        .weight(1f)
                        .heightIn(min = 48.dp)
                        .focusRing(FocusShapes.Pill)
                    OutlinedButton(onClick = onLater, modifier = buttonModifier) {
                        Text(stringResource(R.string.update_action_later))
                    }
                    Button(onClick = onUpdate, modifier = buttonModifier) {
                        Text(
                            stringResource(
                                updateLabel(offer)
                            )
                        )
                    }
                }
                if (offer.installable) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        stringResource(R.string.update_restart_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

/** «Сейчас установлена 1.0.0 · 32 МБ · Предварительная версия». */
private fun details(context: Context, offer: UpdateChecker.Offer): String = listOfNotNull(
    context.getString(R.string.simple_update_installed, BuildConfig.VERSION_NAME),
    offer.expected?.let { Formatter.formatShortFileSize(context, it.size) },
    context.getString(R.string.simple_update_pre).takeIf { offer.release.prerelease },
).joinToString(" · ")

/** The changelog (ReleaseNotes' subset of Markdown): headings, bullets and paragraphs, its links open outside. */
@Composable
private fun Notes(markdown: String, linkColor: Color, open: (String) -> Unit) {
    val blocks = remember(markdown) { ReleaseNotes.blocks(markdown) }
    val style = MaterialTheme.typography.bodyMedium
    Column {
        blocks.forEachIndexed { index, block ->
            val top = when {
                index == 0 -> 4.dp
                block.gapBefore -> 12.dp
                else -> 4.dp
            }
            val text = remember(block, linkColor) { annotated(block.text, linkColor, open) }
            when (block.kind) {
                ReleaseNotes.Kind.HEADING -> Text(
                    text,
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.padding(top = top),
                )

                ReleaseNotes.Kind.BULLET -> Row(Modifier.padding(top = top)) {
                    Text("•", style = style, modifier = Modifier.width(16.dp))
                    Text(text, style = style)
                }

                ReleaseNotes.Kind.TEXT -> Text(text, style = style, modifier = Modifier.padding(top = top))
            }
        }
    }
}

private fun annotated(line: String, linkColor: Color, open: (String) -> Unit): AnnotatedString = buildAnnotatedString {
    for (run in ReleaseNotes.runs(line)) {
        val url = run.url
        if (url != null) {
            pushLink(
                LinkAnnotation.Url(
                    url,
                    TextLinkStyles(SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)),
                ) { open(url) }
            )
        }
        val start = length
        // Bare addresses («Full changelog: https://…») open too, as the dialog's autoLink opened them.
        if (url == null) append(linkified(run.text, linkColor, open)) else append(run.text)
        if (run.bold) addStyle(SpanStyle(fontWeight = FontWeight.Bold), start, length)
        if (run.code) addStyle(SpanStyle(fontFamily = FontFamily.Monospace), start, length)
        if (url != null) pop()
    }
}

/**
 * The home screen's card while a new version is known ([UpdateManager.known]), also after «Позже»: «Что нового» opens
 * the sheet, «Обновить» starts the update.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun UpdateCard(offer: UpdateChecker.Offer, modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(containerColor = colors.surfaceContainerHigh, contentColor = colors.onSurface),
    ) {
        Row(Modifier.padding(start = 16.dp, top = 12.dp, end = 16.dp)) {
            Icon(
                painterResource(R.drawable.simple_ic_system_update),
                contentDescription = null,
                tint = colors.primary,
                modifier = Modifier.padding(top = 2.dp),
            )
            Column(
                Modifier
                    .weight(1f)
                    .padding(start = 12.dp),
            ) {
                Text(stringResource(R.string.simple_update_title, offer.versionName), style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(2.dp))
                Text(stringResource(R.string.simple_update_card_body), style = MaterialTheme.typography.bodyMedium)
            }
        }
        // The buttons go on two lines when one does not hold them (a narrow phone, a large font).
        FlowRow(
            Modifier
                .fillMaxWidth()
                .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        ) {
            val buttonModifier = Modifier.focusRing(FocusShapes.Pill)
            TextButton(
                onClick = { UpdateActions.show(offer) },
                colors = ButtonDefaults.textButtonColors(contentColor = colors.primary),
                modifier = buttonModifier,
            ) { Text(stringResource(R.string.simple_update_whats_new)) }
            Button(onClick = { UpdateActions.update(context, offer) }, modifier = buttonModifier) {
                Text(stringResource(updateLabel(offer)))
            }
        }
    }
}
