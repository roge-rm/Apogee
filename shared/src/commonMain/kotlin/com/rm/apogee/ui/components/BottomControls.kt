package com.rm.apogee.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import com.rm.apogee.ui.theme.Dimens
import kotlin.math.abs

/**
 * The bottom of the flight screen: [left] and [right] in the corners, and the navball and STAGE
 * fitted in the space they leave, all under [top]. Side by side if there's room, then with the
 * stage tab over both, then one over the other, then above the corners, and last wherever each
 * piece fits. The navball shrinks a little when none of that works.
 */
@Composable
fun BottomControls(
    left: @Composable () -> Unit,
    right: @Composable () -> Unit,
    navball: @Composable () -> Unit,
    stageTab: @Composable () -> Unit,
    stage: @Composable () -> Unit,
    /** The navball over STAGE even where they'd fit side by side. */
    stacked: Boolean,
    /** In from the side edges and up from the bottom, for the corners and for the middle. */
    side: Dp,
    bottom: Dp,
    middleBottom: Dp,
    /** How far down the buttons, strip and chips along the top reach. */
    top: Dp,
    /** As high as the stage tab can go when there's nowhere else for it, beside the chips. */
    tabTop: Dp,
    alpha: Float,
    modifier: Modifier = Modifier,
    /** Where the chips are, in pixels, for the middle pieces to keep off. */
    chips: () -> IntRect = { IntRect.Zero },
    /** Out of the way of a panel along the bottom. They keep their state. */
    hidden: Boolean = false,
) {
    val faded: @Composable (String, @Composable () -> Unit) -> (@Composable () -> Unit) = { tag, content ->
        { CompositionLocalProvider(LocalControlsHidden provides hidden) { Box(Modifier.testTag(tag).alpha(alpha)) { content() } } }
    }
    Layout(
        contents = listOf(faded(HUD_LEFT, left), faded(HUD_RIGHT, right), faded(HUD_NAVBALL, navball), faded(HUD_STAGE_TAB, stageTab), faded(HUD_STAGE, stage)),
        modifier = modifier,
    ) { groups, constraints ->
        val width = constraints.maxWidth
        val height = constraints.maxHeight
        val loose = Constraints(maxWidth = width, maxHeight = height)
        val l = groups[0].single().measure(loose)
        val r = groups[1].single().measure(loose)
        val button = groups[4].single().measure(loose)
        val margin = side.roundToPx()
        val corner = height - bottom.roundToPx()
        val lAt = IntRect(margin, corner - l.height, margin + l.width, corner)
        val rAt = IntRect(width - margin - r.width, corner - r.height, width - margin, corner)

        fun fitRound(chips: IntRect) = Fit(
            left = lAt, right = rAt, chips = chips, width = width, side = margin, top = top.roundToPx(), tabTop = tabTop.roundToPx(), floor = height - middleBottom.roundToPx(),
            stage = IntSize(button.width, button.height), stacked = stacked, gap = Dimens.HudGroupGap.roundToPx(), small = 6.dp.roundToPx(),
            tabRoom = STAGE_TAB_ROOM.roundToPx(), tabWidths = TAB_WIDTHS.map { it.roundToPx() },
        )
        val fullBall = groups[2].single().maxIntrinsicWidth(height)
        val fullTab = IntSize(groups[3].single().maxIntrinsicWidth(height), groups[3].single().maxIntrinsicHeight(width))
        val fit = fitRound(chips())
        val smallest = minOf(fullBall, NAVBALL_SMALLEST.roundToPx())
        val step = 4.dp.roundToPx().coerceAtLeast(1)
        var size = fullBall
        var spots = fit.place(size, fullTab)
        while (spots == null && size > smallest) {
            size = (size - step).coerceAtLeast(smallest)
            spots = fit.place(size, fullTab)
        }
        // With no room left, over the chips before the strip and the buttons.
        val at = spots ?: fitRound(IntRect.Zero).place(smallest, fullTab) ?: fit.above(smallest, fullTab)
        val ball = groups[2].single().measure(Constraints(maxWidth = size, maxHeight = size))
        val tab = groups[3].single().measure(loose.copy(maxWidth = at.tab.width))

        layout(width, height) {
            if (hidden) return@layout
            l.place(lAt.topLeft)
            r.place(rAt.topLeft)
            ball.place(at.ball.topLeft)
            button.place(at.stage.topLeft)
            tab.place(at.tab.left + (at.tab.width - tab.width) / 2, at.tab.top)
        }
    }
}

/** Whether the control is out of the way. It gets no more touches then, so anything held lets go by itself. */
internal val LocalControlsHidden = compositionLocalOf { false }

/** Where the three middle pieces go. */
private class Spots(val ball: IntRect, val stage: IntRect, val tab: IntRect) {
    val top get() = minOf(ball.top, stage.top, tab.top)
}

/** Finds room for the navball, STAGE and its tab round the two corner groups, in pixels. */
private class Fit(
    val left: IntRect, val right: IntRect, val chips: IntRect,
    val width: Int, val side: Int, val top: Int, val tabTop: Int, val floor: Int,
    val stage: IntSize, val stacked: Boolean, val gap: Int, val small: Int,
    val tabRoom: Int, val tabWidths: List<Int>,
) {
    private val from = left.right + small
    private val to = right.left - small
    private val room = (to - from).coerceAtLeast(0)

    /** The first arrangement that stays under [top], or null if none does. */
    fun place(ball: Int, tab: IntSize): Spots? {
        val pair = ball + (if (stage.width > 0) gap + stage.width else 0)
        val between = when {
            room < maxOf(ball, stage.width) -> null
            stacked -> stack(ball, tab)
            room >= ball + gap + tabRoom -> beside(ball, tab, room, null)
            room >= pair -> underTab(ball, tab, pair)
            else -> stack(ball, tab)
        }
        if (between != null && between.top >= top && clear(between)) return between
        return above(ball, tab).takeIf { it.top >= top && clear(it) } ?: loose(ball, tab)
    }

    private fun clear(at: Spots) = !at.ball.overlaps(chips) && !at.stage.overlaps(chips) && !at.tab.overlaps(chips)

    /** Side by side over the taller corner group. */
    fun above(ball: Int, tab: IntSize): Spots =
        beside(ball, tab, width - 2 * side, minOf(left.top, right.top) - small)

    private fun tabFor(tab: IntSize, within: Int) = IntSize(tab.width.coerceIn(0, within.coerceAtLeast(0)), tab.height)
    private fun up(tab: IntSize) = if (tab.height > 0) tab.height + small else 0
    /** In the middle of the screen, or shifted over to clear the corners. */
    private fun middle(wide: Int) = ((if (stacked) (from + to - wide) / 2 else (width - wide) / 2)).coerceIn(from, (to - wide).coerceAtLeast(from))

    private fun beside(ball: Int, fullTab: IntSize, within: Int, over: Int?): Spots {
        val tab = tabFor(fullTab, within - ball - gap)
        val column = maxOf(tab.width, stage.width)
        val wide = ball + if (column > 0) gap + column else 0
        val x = if (over != null) (width - wide) / 2 else middle(wide)
        val low = over ?: floor
        val c = x + ball + gap
        return Spots(
            box(x, low - ball, ball, ball),
            box(c + (column - stage.width) / 2, low - stage.height, stage.width, stage.height),
            box(c + (column - tab.width) / 2, low - stage.height - up(tab), tab.width, tab.height),
        )
    }

    private fun underTab(ball: Int, fullTab: IntSize, pair: Int): Spots {
        val tab = tabFor(fullTab, room)
        val wide = maxOf(tab.width, pair)
        val x = middle(wide)
        val start = x + (wide - pair) / 2
        return Spots(
            box(start, floor - ball, ball, ball),
            box(start + pair - stage.width, floor - stage.height, stage.width, stage.height),
            box(x + (wide - tab.width) / 2, floor - maxOf(ball, stage.height) - up(tab), tab.width, tab.height),
        )
    }

    private fun stack(ball: Int, fullTab: IntSize): Spots {
        val tab = tabFor(fullTab, room)
        val wide = maxOf(ball, tab.width, stage.width)
        val x = middle(wide)
        val over = stage.height + up(tab)
        return Spots(
            box(x + (wide - ball) / 2, floor - over - (if (over > 0) small else 0) - ball, ball, ball),
            box(x + (wide - stage.width) / 2, floor - stage.height, stage.width, stage.height),
            box(x + (wide - tab.width) / 2, floor - over, tab.width, tab.height),
        )
    }

    /** Each piece in a gap of its own, STAGE and the tab first beside the navball. */
    private fun loose(ball: Int, fullTab: IntSize): Spots? {
        for (space in intArrayOf(small, 1)) {
            for (stageFirst in booleanArrayOf(true, false)) {
                val taken = if (chips.isEmpty) arrayListOf(left, right) else arrayListOf(left, right, chips)
                fun put(w: Int, h: Int) = find(w, h, taken, space)?.also { if (w > 0 && h > 0) taken.add(it) }
                val first = put(if (stageFirst) stage.width else ball, if (stageFirst) stage.height else ball) ?: continue
                val second = put(if (stageFirst) ball else stage.width, if (stageFirst) ball else stage.height) ?: continue
                val b = if (stageFirst) second else first
                val s = if (stageFirst) first else second
                if (fullTab.height == 0) return Spots(b, s, box(s.left, s.top, 0, 0))
                for (w in tabWidths) put(minOf(w, fullTab.width), fullTab.height)?.let { return Spots(b, s, it) }
                find(minOf(tabWidths.last(), fullTab.width), fullTab.height, taken, 1, tabTop)?.let { return Spots(b, s, it) }
            }
        }
        return null
    }

    /** The lowest free spot [space] clear of everything [taken], nearest the middle, or null. */
    private fun find(w: Int, h: Int, taken: List<IntRect>, space: Int, top: Int = this.top): IntRect? {
        var best: IntRect? = null
        fun consider(x: Int, y: Int) {
            if (x < side || x + w > width - side || y < top || y + h > floor) return
            if (taken.any { x < it.right + space && x + w > it.left - space && y < it.bottom + space && y + h > it.top - space }) return
            val b = best
            if (b == null || y > b.top || y == b.top && abs(2 * x + w - width) < abs(2 * b.left + w - width)) best = box(x, y, w, h)
        }
        for (y in taken.map { it.top - space - h } + (floor - h) + top) {
            consider((width - w) / 2, y)
            consider(side, y)
            consider(width - side - w, y)
            // Between the corners, in the middle of the gap.
            consider((left.right + right.left - w) / 2, y)
            for (t in taken) { consider(t.right + space, y); consider(t.left - space - w, y) }
        }
        return best
    }

    private fun box(x: Int, y: Int, w: Int, h: Int) = IntRect(x, y, x + w, y + h)
}

/** Room for the stage tab at its widest, and the widths it's squeezed to. */
private val STAGE_TAB_ROOM = 190.dp
private val TAB_WIDTHS = listOf(190.dp, 140.dp, 110.dp, 72.dp)

/** The navball isn't readable any smaller. */
private val NAVBALL_SMALLEST = 72.dp

/** The groups' tags, for the layout tests. */
const val HUD_LEFT = "hud-left"
const val HUD_RIGHT = "hud-right"
const val HUD_NAVBALL = "hud-navball"
const val HUD_STAGE_TAB = "hud-stage-tab"
const val HUD_STAGE = "hud-stage"
const val HUD_BUTTONS = "top-buttons"
const val HUD_STRIP = "top-strip"
const val HUD_CHIPS = "top-chips"
const val HUD_PROMPT = "top-prompt"
const val HUD_THROTTLE = "part-throttle"
const val HUD_RAIL = "part-rail"
