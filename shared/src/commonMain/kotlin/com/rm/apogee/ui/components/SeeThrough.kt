package com.rm.apogee.ui.components

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.LocalTextStyle
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.rememberVectorPainter
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import com.rm.apogee.ui.theme.SeeThrough
import com.rm.apogee.ui.theme.alpha
import com.rm.apogee.ui.theme.overDark
import kotlin.math.ceil

// The flight controls' looks: the world shows through their backings, and a dark outline round
// text, icons and edges keeps them readable over pale ground.

/**
 * A see-through backing in [shape], with a pale edge and a dark one outside it, so one of the two
 * shows over any ground. [tint] colours it and its edge, for a control that's on.
 */
fun Modifier.seeThrough(shape: Shape, tint: Color = Color.Unspecified, backing: Float = SeeThrough.BACKING): Modifier {
    val lit = tint != Color.Unspecified
    return clip(shape)
        .background(if (lit) tint.alpha(SeeThrough.TINT).overDark(backing) else Color.White.alpha(SeeThrough.WASH).overDark(backing))
        .border(EDGE, Color.Black.alpha(SeeThrough.DARK_EDGE), shape)
        .border(EDGE / 2, if (lit) tint.alpha(SeeThrough.LIT_EDGE) else Color.White.alpha(SeeThrough.PALE_EDGE), shape)
}

/** Text with a dark outline, for over the world. */
@Composable
fun OutlinedText(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = Color.Unspecified,
    style: TextStyle = LocalTextStyle.current,
    fontSize: TextUnit = TextUnit.Unspecified,
    lineHeight: TextUnit = TextUnit.Unspecified,
    fontWeight: FontWeight? = null,
    maxLines: Int = Int.MAX_VALUE,
    overflow: TextOverflow = TextOverflow.Clip,
    softWrap: Boolean = true,
    textAlign: androidx.compose.ui.text.style.TextAlign? = null,
) {
    var layout by remember { mutableStateOf<TextLayoutResult?>(null) }
    Text(
        text,
        modifier.drawBehind { layout?.let { outline(it) } },
        color = color, fontSize = fontSize, fontWeight = fontWeight, lineHeight = lineHeight,
        textAlign = textAlign, overflow = overflow, softWrap = softWrap, maxLines = maxLines, onTextLayout = { layout = it }, style = style,
    )
}

/** The dark outline of [text], to draw it over. */
internal fun DrawScope.outline(text: TextLayoutResult, topLeft: Offset = Offset.Zero) {
    drawText(text, INK, topLeft, drawStyle = Stroke(OUTLINE.toPx() * 2f, join = StrokeJoin.Round))
}

/** An icon with a dark outline, for over the world. 24 dp unless [modifier] sizes it. */
@Composable
fun OutlinedIcon(icon: ImageVector, contentDescription: String?, modifier: Modifier = Modifier, tint: Color = LocalContentColor.current) {
    val painter = rememberVectorPainter(icon)
    val named = if (contentDescription == null) Modifier
    else Modifier.semantics { this.contentDescription = contentDescription; role = Role.Image }
    Box(
        modifier.then(named).size(24.dp).drawWithCache {
            val dark = ColorFilter.tint(ICON_INK)
            val reach = OUTLINE.toPx()
            // Kept as a bitmap, so each frame draws one picture and not nine.
            val edge = ceil(reach).toInt() + 1
            val icon = size
            val whole = ImageBitmap(ceil(icon.width).toInt() + 2 * edge, ceil(icon.height).toInt() + 2 * edge)
            // The picture itself, in the dark and nudged each way. Overlapping, they add up near it and thin out past it.
            CanvasDrawScope().draw(this, layoutDirection, Canvas(whole), Size(whole.width.toFloat(), whole.height.toFloat())) {
                with(painter) {
                    for (k in AROUND.indices step 2) translate(edge + AROUND[k] * reach, edge + AROUND[k + 1] * reach) { draw(icon, colorFilter = dark) }
                    translate(edge.toFloat(), edge.toFloat()) { draw(icon, colorFilter = ColorFilter.tint(tint)) }
                }
            }
            onDrawBehind { drawImage(whole, Offset(-edge.toFloat(), -edge.toFloat())) }
        },
    )
}

/** A round button along the top of the flight screen. [tint] when it's on. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun RoundHudButton(
    onClick: () -> Unit,
    size: Dp,
    modifier: Modifier = Modifier,
    tint: Color = Color.Unspecified,
    onLongClick: (() -> Unit)? = null,
    content: @Composable () -> Unit,
) {
    Box(
        modifier.size(size).seeThrough(CircleShape, tint).combinedClickable(role = Role.Button, onClick = onClick, onLongClick = onLongClick),
        contentAlignment = Alignment.Center,
    ) {
        androidx.compose.runtime.CompositionLocalProvider(LocalContentColor provides if (tint == Color.Unspecified) Color.White else tint) { content() }
    }
}

/** The dark edge's width. The pale one is half of it. */
private val EDGE = 1.5.dp

/** How far the outline reaches past text and icons. */
private val OUTLINE = 1.3.dp

/** The outline's colour, the backdrop's navy nearly black. */
private val INK = Color(0xFF05070F).alpha(0.95f)
private val ICON_INK = INK.alpha(0.4f)

/** Eight ways round, x then y. */
private val AROUND = floatArrayOf(1f, 0f, 0.7f, 0.7f, 0f, 1f, -0.7f, 0.7f, -1f, 0f, -0.7f, -0.7f, 0f, -1f, 0.7f, -0.7f)
