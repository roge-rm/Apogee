package com.rm.apogee.ui.components

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import com.rm.apogee.game.tutorial.TutorialLine
import com.rm.apogee.ui.theme.ApogeeColors
import com.rm.apogee.ui.theme.Dimens
import com.rm.apogee.ui.theme.TelemetryTextStyle
import com.rm.apogee.ui.theme.SeeThrough

/** A tutorial's step: which of how many, what to do with the button or key for it, and a tick once it's done. */
@Composable
fun TutorialStepLine(line: TutorialLine, modifier: Modifier = Modifier, hint: String? = null, /** Low, its words drawn smaller to stay on one line. */ flat: Boolean = false) {
    if (!flat) StepLine(line, modifier, hint, false, MaterialTheme.typography.titleSmall)
    else BoxWithConstraints(modifier) {
        val words = rememberTextMeasurer()
        val density = LocalDensity.current
        val base = MaterialTheme.typography.titleSmall
        val shrink = remember(line, hint, base, density, maxWidth) {
            fun wide(text: String, style: TextStyle) = with(density) { words.measure(text, style, softWrap = false, maxLines = 1).size.width.toDp() }
            val number = wide("${line.number}/${line.count}", TelemetryTextStyle)
            val badge = if (hint != null) wide(hint, TelemetryTextStyle.copy(fontWeight = FontWeight.Bold)) + 20.dp else 0.dp
            val room = maxWidth - 28.dp - number - 10.dp - badge - (if (line.ticked) 28.dp else 0.dp) - 1.dp
            (room / wide(line.text, base.copy(fontWeight = FontWeight.SemiBold))).coerceIn(SMALLEST_WORDS, 1f)
        }
        StepLine(line, Modifier, hint, true, base.copy(fontSize = base.fontSize * shrink))
    }
}

/** How much smaller the words go at most. Past that they take two lines. */
private const val SMALLEST_WORDS = 0.7f

/** The flat line's height, and how much of it is words. */
internal val FLAT_LINE_ENDS = 6.dp
internal val FLAT_LINE_WORDS = 20.dp

@Composable
private fun StepLine(line: TutorialLine, modifier: Modifier, hint: String?, flat: Boolean, style: TextStyle) {
    val tick by animateFloatAsState(if (line.ticked) 1f else 0f, label = "tutorial tick")
    Row(
        modifier
            .seeThrough(RoundedCornerShape(Dimens.CornerPanel), backing = SeeThrough.READING)
            .padding(horizontal = 14.dp, vertical = if (flat) 3.dp else 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OutlinedText("${line.number}/${line.count}", style = TelemetryTextStyle, color = ApogeeColors.Accent)
        Spacer(Modifier.width(10.dp))
        OutlinedText(
            line.text,
            style = style,
            fontWeight = FontWeight.SemiBold,
            color = if (line.ticked) ApogeeColors.Prograde else Color.White,
            modifier = Modifier.weight(1f, fill = false),
        )
        if (hint != null) {
            Spacer(Modifier.width(8.dp))
            ButtonBadge(hint)
        }
        if (tick > 0f) {
            Spacer(Modifier.width(8.dp))
            Icon(Icons.Filled.Check, contentDescription = "Done", tint = ApogeeColors.Prograde, modifier = Modifier.size(20.dp).scale(tick))
        }
    }
}

/** A controller's button or a key to press, by its name. */
@Composable
internal fun ButtonBadge(name: String, modifier: Modifier = Modifier) {
    Text(
        name,
        style = TelemetryTextStyle,
        fontWeight = FontWeight.Bold,
        color = ApogeeColors.Caution,
        maxLines = 1,
        modifier = modifier
            .border(1.dp, ApogeeColors.Caution, RoundedCornerShape(Dimens.CornerTight))
            .padding(horizontal = 6.dp, vertical = 1.dp),
    )
}
