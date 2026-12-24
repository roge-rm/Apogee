package com.rm.apogee.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.PushPin
import androidx.compose.material.icons.outlined.PushPin
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.rm.apogee.core.career.CareerState
import com.rm.apogee.core.career.Feat
import com.rm.apogee.core.career.Grade
import com.rm.apogee.core.career.NextFeat
import com.rm.apogee.core.career.NextFeats
import com.rm.apogee.core.career.NextUnlock
import com.rm.apogee.core.career.TechTree
import com.rm.apogee.core.math.Math
import com.rm.apogee.core.weather.WeatherIntensity
import com.rm.apogee.platform.format
import com.rm.apogee.ui.theme.ApogeeAlpha
import com.rm.apogee.ui.theme.ApogeeColors
import com.rm.apogee.ui.theme.Dimens
import com.rm.apogee.ui.theme.alpha

/**
 * The pinned goal, then the feats a career is ready for, each with a pin, and an unlock when
 * there are too few of those. [onUnlock] opens it, by its id. Nothing when there are none.
 */
@Composable
fun NextFeatsPanel(
    state: CareerState,
    tree: TechTree,
    pinned: Feat?,
    onPin: (Feat?) -> Unit,
    modifier: Modifier = Modifier,
    onUnlock: (String) -> Unit = {},
) {
    val weather = com.rm.apogee.ui.LocalWeatherSetting.current()
    val next = remember(state, tree, pinned, weather) { goals(state, tree, pinned, weather) }
    if (next.isEmpty()) return
    Column(modifier.panel().padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 8.dp)) {
        NextHeading()
        for ((goal, unlock) in next) {
            if (unlock != null) {
                val shape = RoundedCornerShape(Dimens.CornerTight)
                Row(
                    Modifier.fillMaxWidth().clip(shape).padFocus(shape)
                        .clickable { com.rm.apogee.audio.Sounds.click(); onUnlock(unlock.node.id) }.padding(vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(unlock.node.title, style = MaterialTheme.typography.titleSmall, color = Color.White)
                        Text(wanted(unlock), style = MaterialTheme.typography.bodySmall, color = Color.White.alpha(ApogeeAlpha.BODY))
                    }
                    Box(Modifier.size(PIN_SIZE), contentAlignment = Alignment.Center) { OpenArrow() }
                }
                continue
            }
            if (goal == null) continue
            Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(goal.feat.title, style = MaterialTheme.typography.titleSmall, color = titleColour(goal.feat == pinned))
                    Text(wanted(goal), style = MaterialTheme.typography.bodySmall, color = Color.White.alpha(ApogeeAlpha.BODY))
                }
                // Only a feat not done yet can be pinned.
                if (goal.grade == null) PinButton(goal.feat, goal.feat == pinned, onPin)
            }
        }
    }
}

/** The same in small, for the Play screen. A tap opens the program, at the unlock with [onUnlock]. */
@Composable
fun NextFeatsCard(
    state: CareerState,
    pinned: Feat?,
    onOpen: () -> Unit,
    modifier: Modifier = Modifier,
    tree: TechTree = TechTree.stock,
    onUnlock: (String) -> Unit = { onOpen() },
) {
    val weather = com.rm.apogee.ui.LocalWeatherSetting.current()
    val next = remember(state, tree, pinned, weather) { goals(state, tree, pinned, weather) }
    if (next.isEmpty()) return
    val shape = RoundedCornerShape(Dimens.CornerPanel)
    Column(
        modifier.padding(vertical = 6.dp).panel().padFocus(shape)
            .clickable(onClick = onOpen).padding(horizontal = 14.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        NextHeading()
        for ((goal, unlock) in next) {
            val tight = RoundedCornerShape(Dimens.CornerTight)
            Row(if (unlock == null) Modifier else Modifier.clip(tight).padFocus(tight).clickable { onUnlock(unlock.node.id) }.padding(vertical = 4.dp)) {
                Text(
                    buildAnnotatedString {
                        withStyle(SpanStyle(fontWeight = FontWeight.Bold, color = titleColour(goal != null && goal.feat == pinned))) { append(goal?.feat?.title ?: unlock?.node?.title.orEmpty()) }
                        append("  ")
                        append(goal?.let(::wanted) ?: unlock?.let(::wanted).orEmpty())
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White.alpha(ApogeeAlpha.BODY),
                    modifier = Modifier.weight(1f),
                )
                if (unlock != null) OpenArrow()
                if (goal != null && goal.feat == pinned) {
                    Spacer(Modifier.width(8.dp))
                    Icon(Icons.Filled.PushPin, contentDescription = "Pinned", tint = ApogeeColors.Accent, modifier = Modifier.size(15.dp))
                }
            }
        }
    }
}

/** What the pinned goal takes, opened from its chip in flight. */
@Composable
internal fun GoalDetail(goal: Feat) {
    Column(Modifier.widthIn(max = 240.dp)) {
        Text(goal.title, style = MaterialTheme.typography.titleSmall, color = Color.White)
        Spacer(Modifier.height(2.dp))
        Text(goal.what, style = MaterialTheme.typography.bodySmall, color = Color.White.alpha(ApogeeAlpha.BODY))
    }
}

/** Pins [feat], or unpins it when it's the one [pinned]. */
@Composable
internal fun PinButton(feat: Feat, pinned: Boolean, onPin: (Feat?) -> Unit) {
    Box(
        Modifier.size(PIN_SIZE).clip(CircleShape).padFocus(CircleShape)
            .clickable { com.rm.apogee.audio.Sounds.click(); onPin(if (pinned) null else feat) },
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            if (pinned) Icons.Filled.PushPin else Icons.Outlined.PushPin,
            contentDescription = (if (pinned) "Unpin " else "Pin ") + feat.title,
            tint = if (pinned) ApogeeColors.Accent else Color.White.alpha(ApogeeAlpha.SECONDARY),
            modifier = Modifier.size(18.dp),
        )
    }
}

/** [grade]'s threshold in words: "height over 45 km". */
internal fun medalLine(feat: Feat, grade: Grade): String {
    val metric = feat.metric ?: return ""
    // A count is only so many of them.
    if (metric.label.isEmpty()) return "${featNumber(if (grade == Grade.GOLD) feat.gold else feat.silver)} ${metric.unit}"
    val word = if (metric.lowerIsBetter) "under" else "over"
    return "${metric.label} $word ${featNumber(if (grade == Grade.GOLD) feat.gold else feat.silver)} ${metric.unit}"
}

internal fun featNumber(x: Double) = if (x == Math.floor(x)) "%.0f".format(x) else "%.1f".format(x)

/** One line of the list: a feat, or an unlock. */
internal data class NextLine(val goal: NextFeat?, val unlock: NextUnlock? = null)

/** The pinned goal, the feats in reach, an unlock if there is one, then medals. The unlock takes a medal's place. */
internal fun goals(state: CareerState, tree: TechTree, pinned: Feat?, weather: WeatherIntensity = WeatherIntensity.EXTREME): List<NextLine> {
    val unlock = NextFeats.unlock(state, tree, weather)
    val (medals, fresh) = NextFeats.pick(state, tree, besides = pinned, weather = weather).partition { it.grade != null }
    val room = NextFeats.COUNT - fresh.size - (if (unlock != null) 1 else 0)
    return listOfNotNull(pinned?.let { NextLine(NextFeat(it)) }) + fresh.map { NextLine(it) } +
        listOfNotNull(unlock?.let { NextLine(null, it) }) + medals.take(maxOf(room, 0)).map { NextLine(it) }
}

internal fun wanted(unlock: NextUnlock): String =
    "Unlock for ${unlock.node.cost}" + (if (unlock.more) ", on the way to " else " to try ") + unlock.feat.title

@Composable
private fun OpenArrow() = Icon(
    Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null,
    tint = Color.White.alpha(ApogeeAlpha.SECONDARY), modifier = Modifier.size(18.dp),
)

/** What it takes, or for one already done, what the next medal does. */
private fun wanted(goal: NextFeat): String = goal.grade?.let { "${it.title}: ${medalLine(goal.feat, it)}" } ?: goal.feat.what

private fun titleColour(pinned: Boolean) = if (pinned) ApogeeColors.Accent else Color.White

@Composable
private fun NextHeading() = Text("NEXT", style = MaterialTheme.typography.labelSmall, color = ApogeeColors.Accent)

private fun Modifier.panel(): Modifier =
    fillMaxWidth().clip(RoundedCornerShape(Dimens.CornerPanel)).background(ApogeeColors.SurfaceRaised.alpha(0.85f))

private val PIN_SIZE = 40.dp
