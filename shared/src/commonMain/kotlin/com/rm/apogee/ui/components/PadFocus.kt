package com.rm.apogee.ui.components

import androidx.compose.foundation.border
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.rm.apogee.ui.theme.ApogeeColors
import com.rm.apogee.ui.theme.Dimens
import kotlinx.coroutines.delay

/**
 * An accent ring round whatever the D-pad is on, since Material's focus wash can't be seen on
 * these dark screens. Put it before the clickable in the chain. It rings while it or anything in
 * it has focus.
 */
fun Modifier.padFocus(
    shape: Shape = RoundedCornerShape(Dimens.CornerTight),
    /** White on something already filled with the accent, where an accent ring wouldn't show. */
    ring: Color = ApogeeColors.Accent,
): Modifier = composed {
    var focused by remember { mutableStateOf(false) }
    onFocusChanged { focused = it.hasFocus }
        .border(2.dp, if (focused) ring else Color.Transparent, shape)
}

/** The same ring on what's [on] in a panel a controller works without focus, scrolled into view. It goes [beside] it by this much each side. */
internal fun Modifier.picked(on: Boolean, shape: Shape = RoundedCornerShape(Dimens.CornerTight), beside: Dp = 0.dp): Modifier = if (!on) this else composed {
    val view = remember { BringIntoViewRequester() }
    LaunchedEffect(Unit) { view.bringIntoView() }
    bringIntoViewRequester(view).then(
        if (beside == 0.dp) Modifier.border(2.dp, ApogeeColors.Accent, shape)
        else Modifier.drawWithContent {
            drawContent()
            val out = beside.toPx()
            val line = 2.dp.toPx()
            drawRoundRect(
                ApogeeColors.Accent, Offset(line / 2 - out, line / 2), Size(size.width + out * 2 - line, size.height - line),
                CornerRadius(Dimens.CornerTight.toPx()), Stroke(line),
            )
        },
    )
}

/**
 * Whether a card is up over the flight, so what's behind it takes no focus. Given as a state, so a
 * card coming up doesn't lay the whole screen out again.
 */
internal val LocalCardUp = staticCompositionLocalOf<State<Boolean>> { mutableStateOf(false) }

/**
 * Keeps a controller off what this holds while a card is up. It doesn't reach past anything that
 * takes focus itself, like a scroller, so it goes after each of those as well.
 */
@Composable
internal fun Modifier.behindCard(): Modifier {
    val up by LocalCardUp.current
    return focusProperties { if (up) canFocus = false }
}

/** A card over the flight that a controller works, starting on its [first] button. See [rememberCardFocus]. */
internal class CardFocus {
    private val requester = FocusRequester()
    var ready by mutableStateOf(false)
    private var within = false

    /** For the card. Nothing on it takes focus until it's [ready]. */
    val card: Modifier = Modifier.onFocusChanged { within = it.hasFocus }.focusProperties { if (!ready) canFocus = false }

    /** For its first button. */
    val first: Modifier = Modifier.focusRequester(requester)

    fun take(input: InputModeManager) {
        if (within) return
        // Nothing takes focus while the last thing used was a finger or the mouse.
        input.requestInputMode(InputMode.Keyboard)
        runCatching { requester.requestFocus() }
    }
}

/**
 * Puts the focus on a card as soon as a controller's used, whatever was used before it. It waits a
 * moment after the card opens, so a press meant for the craft doesn't land on it.
 */
@Composable
internal fun rememberCardFocus(padActive: Boolean): CardFocus {
    val focus = remember { CardFocus() }
    val input = LocalInputModeManager.current
    LaunchedEffect(Unit) {
        delay(CARD_FOCUS_MS)
        focus.ready = true
    }
    LaunchedEffect(padActive, focus.ready) { if (padActive && focus.ready) focus.take(input) }
    return focus
}

/** How long a card is up before a controller's on it, in ms. */
private const val CARD_FOCUS_MS = 700L
