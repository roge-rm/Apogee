package com.rm.apogee.ui.components

import androidx.compose.foundation.border
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.composed
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.rm.apogee.ui.theme.ApogeeColors
import com.rm.apogee.ui.theme.Dimens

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
