package com.rm.apogee.ui.components

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.toSize
import com.rm.apogee.game.tutorial.Control
import com.rm.apogee.ui.theme.ApogeeColors
import com.rm.apogee.ui.theme.alpha

/** The control a tutorial step is about, and where it is on screen in px. UI thread only. */
class Pointing {
    var control: Control? by mutableStateOf(null)
    var bounds: Rect? by mutableStateOf(null)
    /** The map's burn planner has the bottom of the screen, so the flight controls there can't be pointed at. */
    var planning: Boolean by mutableStateOf(false)
}

/** The screen's [Pointing], for its controls to say where they are. */
val LocalPointing = staticCompositionLocalOf<Pointing?> { null }

/** Marks this as [control], so a tutorial step about it can light it up with a [PointingRing]. */
@Composable
fun Modifier.pointedAt(control: Control): Modifier {
    val pointing = LocalPointing.current ?: return this
    if (pointing.control?.spot != control) return this
    DisposableEffect(control) { onDispose { pointing.bounds = null } }
    return onGloballyPositioned { pointing.bounds = Rect(it.positionInRoot(), it.size.toSize()) }
}

/** A ring round the control pointed at, with another spreading out from it. Goes over the whole screen and takes no touches. */
@Composable
fun PointingRing(pointing: Pointing) {
    if (pointing.bounds == null) return
    val spread by rememberInfiniteTransition(label = "pointing").animateFloat(
        0f, 1f, infiniteRepeatable(tween(PULSE_MS, easing = LinearEasing)), label = "pointing",
    )
    var origin by remember { mutableStateOf(Offset.Zero) }
    Canvas(Modifier.fillMaxSize().onGloballyPositioned { origin = it.positionInRoot() }) {
        val at = pointing.bounds?.translate(-origin) ?: return@Canvas
        fun ring(out: Float, width: Float, alpha: Float) {
            val r = at.inflate(out)
            // Round a round button, and a pill round anything longer.
            val corner = r.minDimension / 2f
            drawRoundRect(
                ApogeeColors.Caution.alpha(alpha), r.topLeft, Size(r.width, r.height), CornerRadius(corner),
                style = Stroke(width),
            )
        }
        ring(4.dp.toPx(), 3.dp.toPx(), 1f)
        ring((4f + 14f * spread).dp.toPx(), 3.dp.toPx(), 0.9f * (1f - spread))
    }
}

private const val PULSE_MS = 1_100
