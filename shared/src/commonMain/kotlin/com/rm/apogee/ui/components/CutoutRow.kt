package com.rm.apogee.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.rm.apogee.ui.cutouts

/**
 * A row that steps round the camera hole. A child that would land under a hole goes past it and
 * the row carries on from there. Padding the whole row would move every button for one hole. With
 * [wrap], what doesn't fit the width goes in another row under it.
 */
@Composable
fun CutoutRow(
    modifier: Modifier = Modifier,
    spacing: Dp,
    wrap: Boolean = false,
    content: @Composable () -> Unit,
) {
    val cutouts = cutouts()
    // The row's window position, to bring the holes into its coordinates. Known only after
    // placement, so a row that moves settles a frame later.
    var origin by remember { mutableStateOf(Offset.Unspecified) }
    Layout(
        content = content,
        modifier = modifier.onGloballyPositioned { origin = it.positionInWindow() },
    ) { measurables, constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val placeables = measurables.map { it.measure(loose) }
        val height = placeables.maxOfOrNull { it.height } ?: 0
        val at = origin
        val holes = if (at == Offset.Unspecified) emptyList() else cutouts.map { it.translate(-at.x, -at.y) }
        val spots = stepRound(
            IntArray(placeables.size) { placeables[it].width }, height, spacing.roundToPx(), CUTOUT_ROW_GAP.roundToPx(),
            if (wrap) constraints.maxWidth else Int.MAX_VALUE, holes,
        )
        val width = placeables.indices.maxOfOrNull { spots[it].x + placeables[it].width } ?: 0
        val high = (spots.lastOrNull()?.y ?: 0) + height
        layout(width.coerceIn(constraints.minWidth, constraints.maxWidth), high.coerceIn(constraints.minHeight, constraints.maxHeight)) {
            placeables.forEachIndexed { i, p -> p.place(spots[i].x, spots[i].y + (height - p.height) / 2) }
        }
    }
}

/** Between one row of buttons and the next. */
internal val CUTOUT_ROW_GAP = 6.dp

/**
 * Where things [widths] wide and [height] high go, in order: [gap] apart, past every one of [holes]
 * they'd overlap, and on in another row [rowGap] lower where one would go past [most]. In pixels.
 */
internal fun stepRound(widths: IntArray, height: Int, gap: Int, rowGap: Int, most: Int, holes: List<Rect>): List<IntOffset> {
    val spots = ArrayList<IntOffset>(widths.size)
    var x = 0
    var y = 0
    var first = true
    for (width in widths) {
        var at = pastHoles(x, y, width, height, gap, holes)
        if (!first && at + width > most) {
            y += height + rowGap
            at = pastHoles(0, y, width, height, gap, holes)
        }
        first = false
        spots.add(IntOffset(at, y))
        x = at + width + gap
    }
    return spots
}

/** [x], or further on where something [width] by [height] is clear of all the [holes]. */
private fun pastHoles(x: Int, y: Int, width: Int, height: Int, gap: Int, holes: List<Rect>): Int {
    var at = x
    var moved = true
    while (moved) {
        moved = false
        for (hole in holes) {
            if (hole.left < at + width && hole.right > at && hole.top < y + height && hole.bottom > y) {
                at = kotlin.math.ceil(hole.right).toInt() + gap
                moved = true
            }
        }
    }
    return at
}
