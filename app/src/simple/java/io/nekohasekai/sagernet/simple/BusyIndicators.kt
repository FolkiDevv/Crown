package io.nekohasekai.sagernet.simple

import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularWavyProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * The wavy progress of Material 3 Expressive for a place smaller than its 48 dp default (a row, a dialog): the stroke,
 * the gap and the wave shrink with the [size], so it does not turn into a blot.
 */
@Composable
fun BusyIndicator(size: Dp, modifier: Modifier = Modifier) {
    val stroke = rememberRoundStroke(size / 12)
    CircularWavyProgressIndicator(
        modifier = modifier.size(size),
        stroke = stroke,
        trackStroke = stroke,
        gapSize = size / 12,
        wavelength = size / 3.2f,
    )
}

/** The ring around the connect button while the connection changes. The low wave keeps its inner crests off the button. */
@Composable
fun ConnectRing(modifier: Modifier = Modifier) {
    val stroke = rememberRoundStroke(4.dp)
    CircularWavyProgressIndicator(
        modifier = modifier,
        stroke = stroke,
        trackStroke = stroke,
        amplitude = 0.4f,
        wavelength = 30.dp,
    )
}

@Composable
private fun rememberRoundStroke(width: Dp): Stroke {
    val px = with(LocalDensity.current) { width.toPx() }
    return remember(px) { Stroke(width = px, cap = StrokeCap.Round) }
}
