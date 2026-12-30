package io.nekohasekai.sagernet.simple.setup

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.traversalIndex
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.dp
import io.nekohasekai.sagernet.R
import kotlin.math.roundToInt

/** Where the controls the hints point at are now, in the root's pixels. */
class TourTargets {
    internal val bounds = mutableStateMapOf<TourStep, Rect>()

    /** The hint shown: its control scrolls into view. */
    internal var step by mutableStateOf(TourStep.WAITING)
}

val LocalTourTargets = staticCompositionLocalOf { TourTargets() }

/** Marks the control the hint [step] points at. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Modifier.tourTarget(step: TourStep): Modifier {
    val targets = LocalTourTargets.current
    val requester = remember { BringIntoViewRequester() }
    DisposableEffect(targets, step) { onDispose { targets.bounds.remove(step) } }
    val shown = targets.step == step
    LaunchedEffect(shown) { if (shown) requester.bringIntoView() }
    return bringIntoViewRequester(requester).onGloballyPositioned { targets.bounds[step] = it.boundsInRoot() }
}

/**
 * A hint over the real screen (simple-ui "Подсказки после настройки"): everything but the control it points at is
 * dimmed and takes no touches. The second one has no «Дальше»: the user opens «Настройки» as they will need to later.
 */
@Composable
fun Tour(step: TourStep, vpnOn: Boolean, onNext: () -> Unit, onSkip: () -> Unit) {
    val targets = LocalTourTargets.current
    val target = targets.bounds[step]?.takeIf { it.width > 0f && it.height > 0f }
    BackHandler(onBack = onSkip)
    val density = LocalDensity.current
    val gap = with(density) { 8.dp.toPx() }
    val hole = target?.inflate(gap / 2)
    // Light in both themes: the edge is seen against the dimmed screen.
    val ring = MaterialTheme.colorScheme.primary.let { if (it.luminance() < 0.5f) MaterialTheme.colorScheme.inversePrimary else it }
    Box(Modifier.fillMaxSize()) {
        Canvas(Modifier.fillMaxSize()) {
            val scrim = Path().apply {
                fillType = PathFillType.EvenOdd
                addRect(Rect(0f, 0f, size.width, size.height))
            }
            if (hole != null) {
                val radius = if (step == TourStep.POWER) hole.minDimension / 2 else 16.dp.toPx()
                val edge = RoundRect(hole, CornerRadius(radius))
                scrim.addRoundRect(edge)
                drawPath(scrim, Color.Black.copy(alpha = 0.62f))
                drawPath(Path().apply { addRoundRect(edge) }, ring, style = Stroke(3.dp.toPx()))
            } else {
                drawPath(scrim, Color.Black.copy(alpha = 0.62f))
            }
        }
        // The big button is only shown: a press would turn the VPN on or off in the middle of the explanation.
        TouchShield(hole.takeIf { step != TourStep.POWER })
        if (hole != null) HintPlace(hole) { HintCard(step, vpnOn, onNext, onSkip) }
    }
}

/** Takes the touches outside [hole]; a sibling above gets them all where it lies, so the hole is left out of it. */
@Composable
private fun TouchShield(hole: Rect?) {
    val density = LocalDensity.current
    val block = Modifier.pointerInput(Unit) {
        awaitPointerEventScope { while (true) awaitPointerEvent().changes.forEach { it.consume() } }
    }
    if (hole == null) {
        Box(
            Modifier
                .fillMaxSize()
                .then(block),
        )
        return
    }
    Layout(content = { repeat(4) { Box(block) } }) { measurables, constraints ->
        val w = constraints.maxWidth
        val h = constraints.maxHeight
        val left = hole.left.roundToInt().coerceIn(0, w)
        val right = hole.right.roundToInt().coerceIn(left, w)
        val top = hole.top.roundToInt().coerceIn(0, h)
        val bottom = hole.bottom.roundToInt().coerceIn(top, h)
        val sizes = listOf(w to top, w to h - bottom, left to bottom - top, w - right to bottom - top)
        val placeables = measurables.mapIndexed { i, it -> it.measure(Constraints.fixed(sizes[i].first, sizes[i].second)) }
        layout(w, h) {
            placeables[0].place(0, 0)
            placeables[1].place(0, bottom)
            placeables[2].place(0, top)
            placeables[3].place(right, top)
        }
    }
}

/** The card below its control, above it or beside it: the first place it fits whole, else the largest one. */
@Composable
private fun HintPlace(hole: Rect, card: @Composable () -> Unit) {
    val density = LocalDensity.current
    val insets = WindowInsets.safeDrawing
    val direction = LocalLayoutDirection.current
    Layout(content = card, modifier = Modifier.fillMaxSize()) { measurables, constraints ->
        val margin = 16.dp.roundToPx()
        val gap = 12.dp.roundToPx()
        val area = IntRect(
            insets.getLeft(density, direction) + margin,
            insets.getTop(density) + margin,
            constraints.maxWidth - insets.getRight(density, direction) - margin,
            constraints.maxHeight - insets.getBottom(density) - margin,
        )
        val measurable = measurables.single()
        val most = 400.dp.roundToPx()
        class Place(val width: Int, val height: Int, val beside: Boolean, val before: Boolean)

        val row = area.width.coerceIn(0, most)
        val left = (hole.left.roundToInt() - gap - area.left).coerceIn(0, most)
        val right = (area.right - hole.right.roundToInt() - gap).coerceIn(0, most)
        val places = listOf(
            Place(row, (area.bottom - hole.bottom.roundToInt() - gap).coerceAtLeast(0), beside = false, before = false),
            Place(row, (hole.top.roundToInt() - gap - area.top).coerceAtLeast(0), beside = false, before = true),
            Place(right, area.height.coerceAtLeast(0), beside = true, before = false),
            Place(left, area.height.coerceAtLeast(0), beside = true, before = true),
        ).filter { it.width >= 200.dp.roundToPx() }
        val place = places.firstOrNull { measurable.maxIntrinsicHeight(it.width) <= it.height }
            ?: places.maxByOrNull { it.height.toLong() * it.width }
            ?: return@Layout layout(constraints.maxWidth, constraints.maxHeight) {}
        val placeable = measurable.measure(Constraints(minWidth = place.width, maxWidth = place.width, maxHeight = place.height))
        val at = if (place.beside) {
            val y = (hole.center.y - placeable.height / 2f).roundToInt()
            IntOffset(
                if (place.before) hole.left.roundToInt() - gap - placeable.width else hole.right.roundToInt() + gap,
                y.coerceIn(area.top, (area.bottom - placeable.height).coerceAtLeast(area.top)),
            )
        } else {
            val x = (hole.center.x - placeable.width / 2f).roundToInt()
            IntOffset(
                x.coerceIn(area.left, (area.right - placeable.width).coerceAtLeast(area.left)),
                if (place.before) hole.top.roundToInt() - gap - placeable.height else hole.bottom.roundToInt() + gap,
            )
        }
        layout(constraints.maxWidth, constraints.maxHeight) { placeable.place(at) }
    }
}

@Composable
private fun HintCard(step: TourStep, vpnOn: Boolean, onNext: () -> Unit, onSkip: () -> Unit) {
    val number = step.ordinal - TourStep.POWER.ordinal + 1
    val count = stringResource(R.string.simple_setup_hint_count, number, 3)
    val (title, text) = when (step) {
        TourStep.POWER -> R.string.simple_setup_hint_power to
            if (vpnOn) R.string.simple_setup_hint_power_on else R.string.simple_setup_hint_power_off

        TourStep.SETTINGS -> R.string.simple_setup_hint_settings to R.string.simple_setup_hint_settings_text
        else -> R.string.simple_setup_hint_repair to R.string.simple_setup_hint_repair_text
    }
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainerHigh),
        shape = MaterialTheme.shapes.extraLarge,
        // A screen reader says the hint as it appears, and goes to it before the dimmed screen.
        modifier = Modifier.semantics {
            paneTitle = count
            isTraversalGroup = true
            traversalIndex = -1f
        },
    ) {
        Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 20.dp, bottom = 12.dp)) {
            Column(
                Modifier
                    .weight(1f, fill = false)
                    .verticalScroll(rememberScrollState()),
            ) {
                Text(count, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.height(4.dp))
                Text(stringResource(title), style = MaterialTheme.typography.titleLarge, modifier = Modifier.semantics { heading() })
                Spacer(Modifier.height(8.dp))
                Text(
                    stringResource(text),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                if (step != TourStep.REPAIR) TextButton(onClick = onSkip) { Text(stringResource(R.string.simple_setup_hint_skip)) }
                when (step) {
                    TourStep.POWER -> Button(onClick = onNext) { Text(stringResource(R.string.simple_setup_next)) }
                    TourStep.REPAIR -> Button(onClick = onNext) { Text(stringResource(R.string.simple_setup_hint_done)) }
                    else -> Unit
                }
            }
        }
    }
}
