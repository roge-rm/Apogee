package com.rm.apogee.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.offset
import com.rm.apogee.game.BurnRow
import com.rm.apogee.game.GameSession
import com.rm.apogee.game.MapTool
import com.rm.apogee.ui.theme.ApogeeAlpha
import com.rm.apogee.ui.theme.ApogeeColors
import com.rm.apogee.ui.theme.Dimens
import com.rm.apogee.ui.theme.TelemetryTextStyle
import com.rm.apogee.ui.theme.SeeThrough
import com.rm.apogee.ui.theme.alpha
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.roundToInt
import com.rm.apogee.platform.format

/** What the burn panel and chips can ask for. */
class BurnActions(
    /** The next burn changed by this much along prograde, normal and radial, in m/s. */
    val onNudge: (Double, Double, Double) -> Unit = { _, _, _ -> },
    /** The next burn moved this many seconds later (earlier if negative). */
    val onShift: (Double) -> Unit = {},
    /** A slider or nudge was let go, so send the burn as it is now. */
    val onEdited: () -> Unit = {},
    val onDelete: () -> Unit = {},
    val onWarpTo: () -> Unit = {},
    val onAutoBurn: (Boolean) -> Unit = {},
    val onAutoLand: (Boolean) -> Unit = {},
    val onMapSelect: (String) -> Unit = {},
    val onMapDismiss: () -> Unit = {},
    val onMapAction: (com.rm.apogee.game.MapAction) -> Unit = {},
)

/**
 * Planned burns and landings on the HUD. On the map it edits the next burn and shows its effect
 * on the orbit. In flight it's a countdown chip for the burn, and an impact chip with auto land
 * when coming down.
 */
@Composable
fun BurnPanel(
    burn: GameSession.BurnReadout?,
    landing: GameSession.LandingReadout?,
    mapMode: Boolean,
    note: String,
    actions: BurnActions,
    modifier: Modifier = Modifier,
    window: GameSession.WindowReadout? = null,
    align: Alignment.Horizontal = Alignment.End,
    /** On the map, whether the path shown is one to plan burns on, or a course over the ground. */
    plannable: Boolean = true,
    /** Whether that course has dots along it. */
    dotted: Boolean = false,
    selection: com.rm.apogee.game.MapSelection = com.rm.apogee.game.MapSelection(),
    /** What a controller or keyboard has picked on the map, and the buttons that plan a burn and pick, with one in use. */
    tool: MapTool? = null,
    burnButton: String? = null,
    pickButton: String? = null,
    /** A nearly square screen: flat chips in flight, and the open burn panel along the bottom of the map. */
    square: Boolean = false,
    /** Whether the burn panel is open or folded to its first line, and to change it. */
    unfolded: Boolean = true,
    onUnfold: (Boolean) -> Unit = {},
    /** On the map, under the rest where there's room. */
    under: @Composable () -> Unit = {},
) {
    Column(modifier, horizontalAlignment = align, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (mapMode) {
            window?.let { WindowChip(it) }
            when {
                selection.selected != null || selection.choices.isNotEmpty() -> MapSelectionPanel(selection, actions, tool)
                burn != null -> {
                    val picking = tool?.takeIf { it.open == MapTool.Open.BURN }
                    BurnEditor(burn, actions, Modifier.weight(1f, fill = square && (unfolded || picking != null)), picking, burnButton, square, unfolded, onUnfold, under)
                }
                plannable && burnButton != null && pickButton != null -> Row(
                    Modifier.clip(RoundedCornerShape(Dimens.CornerTight)).background(Color.Black.alpha(ApogeeAlpha.SCRIM)).padding(horizontal = 10.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically,
                ) {
                    for ((button, does) in listOf(burnButton to "Plan a burn", pickButton to "Pick")) {
                        ButtonBadge(button)
                        Text(does, style = MaterialTheme.typography.labelSmall, color = Color.White.alpha(ApogeeAlpha.BODY))
                    }
                }
                plannable -> Hint("Tap to select · choose an action")
                dotted -> Hint("A dot a minute")
            }
        } else {
            burn?.let { BurnChip(it, actions, square) }
            landing?.takeIf { it.soon }?.let { LandingChip(it, actions, square) }
        }
        if (note.isNotEmpty() && note != "Landed") Hint(note)
        if (mapMode && (burn == null || selection.selected != null || selection.choices.isNotEmpty())) under()
    }
}

@Composable
private fun Card(
    gap: Dp = 6.dp,
    /** Over other controls, so they don't read through it. */
    heavy: Boolean = false,
    /** In flight, where the view matters more. Its text needs outlines. */
    clear: Boolean = false,
    flat: Boolean = false,
    content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit,
) {
    Column(
        Modifier
            .then(
                if (clear) Modifier.seeThrough(RoundedCornerShape(Dimens.CornerTight), backing = SeeThrough.READING)
                else Modifier.clip(RoundedCornerShape(Dimens.CornerTight)).background(Color.Black.alpha(if (heavy) 0.9f else ApogeeAlpha.SCRIM)),
            )
            // Keeps its touches from what's under it.
            .pointerInput(Unit) { detectTapGestures { } }
            .padding(horizontal = 10.dp, vertical = if (flat) 4.dp else 8.dp),
        horizontalAlignment = Alignment.End,
        verticalArrangement = Arrangement.spacedBy(gap),
    ) { content() }
}

@Composable
private fun Hint(text: String) {
    OutlinedText(
        text,
        style = MaterialTheme.typography.labelSmall,
        color = Color.White,
        modifier = Modifier
            .seeThrough(RoundedCornerShape(Dimens.CornerTight), backing = SeeThrough.READING)
            .padding(horizontal = 10.dp, vertical = 6.dp),
    )
}

/** How the open burn panel is laid out: one column, the buttons beside the rest, or three columns. LOW is three narrower ones with the outcome under them. */
private enum class BurnShape { TALL, BESIDE, WIDE, LOW }

/**
 * The next burn's panel. It's laid out for the room it's given: the first line and the buttons
 * always show, and what's between them scrolls if even the lowest layout is too tall. [under] goes
 * below it, once it's folded if there's no room before.
 */
@Composable
private fun BurnEditor(
    burn: GameSession.BurnReadout,
    actions: BurnActions,
    modifier: Modifier = Modifier,
    /** The line picked from a controller or keyboard, when one has the panel, and the button that takes it. */
    tool: MapTool? = null,
    burnButton: String? = null,
    /** As low as it goes, against the bottom of its room. */
    low: Boolean = false,
    /** A tap folds it to its first line. */
    unfolded: Boolean = true,
    onUnfold: (Boolean) -> Unit = {},
    under: @Composable () -> Unit = {},
) {
    val open = unfolded || tool != null
    // The next burn's panel starts open.
    val unfold by rememberUpdatedState(onUnfold)
    DisposableEffect(Unit) { onDispose { unfold(true) } }
    val on = tool?.row
    BoxWithConstraints(modifier, contentAlignment = if (low) Alignment.BottomCenter else Alignment.TopCenter) {
        // By the text's size alone, so a line coming or going under a slider doesn't move it.
        val scale = LocalDensity.current.fontScale
        val row = 14.dp + 16.dp * scale
        val text = 19.dp * scale
        val top = 16.dp + text
        val tall = top + row * 5 + text * 2 + 42.dp
        val beside = top + row * 4 + text * 2 + 24.dp
        val wide = top + maxOf(row * 3 + 12.dp, row * 2 + text * 3 + 20.dp)
        val lowest = top + row * 3 + text + 16.dp
        val shape = when {
            low && maxWidth >= LOW_BURN * scale -> BurnShape.LOW
            low && maxHeight >= beside -> BurnShape.BESIDE
            maxHeight >= tall -> BurnShape.TALL
            // Too low for the buttons one over the other, so they go in a row under the rest.
            maxHeight < top + row * 3 + 12.dp -> BurnShape.TALL
            maxHeight < beside && maxWidth >= WIDE_BURN * scale -> BurnShape.WIDE
            else -> BurnShape.BESIDE
        }
        val needs = when (shape) { BurnShape.TALL -> tall; BurnShape.BESIDE -> beside; BurnShape.WIDE -> wide; BurnShape.LOW -> lowest }
        val scrolls = maxHeight < needs
        val spare = maxHeight >= needs + text + 20.dp
        val gap = if (shape == BurnShape.TALL && !scrolls) 6.dp else 4.dp
        val slider = (maxWidth - (if (shape == BurnShape.TALL) 190.dp else if (shape == BurnShape.BESIDE) 285.dp else if (shape == BurnShape.LOW) 362.dp else 440.dp) * scale).coerceIn(if (shape == BurnShape.LOW) 48.dp else 60.dp, 120.dp)
        // What the orbit comes to after it.
        val outcome = @Composable {
            val line = @Composable { words: String, colour: Color ->
                Text(words, style = TelemetryTextStyle, color = colour, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (shape == BurnShape.WIDE) after(burn).split(" · ").forEach { line(it, ApogeeColors.Data) } else line(after(burn), ApogeeColors.Data)
            burn.passes?.let { line(if (shape == BurnShape.WIDE) "${distance(burn.passesAt)} · $it" else "$it · passes at ${distance(burn.passesAt)}", MOON_GREY) }
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Card(gap, heavy = true) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.clickable { onUnfold(!unfolded) }) {
                    Text("BURN", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = BURN_BLUE)
                    Spacer(Modifier.width(8.dp))
                    // Folded on a nearly square screen, short enough to miss the switches.
                    Text(
                        "${countdown(burn.startsIn)} · Δv ${burn.burn.deltaV.roundToInt()} m/s${if (low && !open) "" else " · ${duration(burn.duration)}"}",
                        style = TelemetryTextStyle, color = Color.White, maxLines = 1,
                    )
                    Spacer(Modifier.width(6.dp))
                    if (tool == null && burnButton != null) ButtonBadge(burnButton)
                    else Text(if (open) "▴" else "▾", style = MaterialTheme.typography.labelMedium, color = Color.White.alpha(ApogeeAlpha.SECONDARY))
                }
                if (!open) return@Card
                val scroll = rememberScrollState()
                BurnLayout(
                    shape, gap,
                    scrolling = Modifier.verticalScrollbar(scroll).verticalScroll(scroll).behindCard().padding(end = if (scrolls) 10.dp else 0.dp),
                    axes = {
                        Column(verticalArrangement = Arrangement.spacedBy(gap)) {
                            Axis("PRO", ApogeeColors.Prograde, burn.burn.prograde, slider, { actions.onNudge(it, 0.0, 0.0) }, actions.onEdited, tool.takeIf { on == BurnRow.PRO }, shape == BurnShape.LOW)
                            Axis("NRM", NORMAL_PURPLE, burn.burn.normal, slider, { actions.onNudge(0.0, it, 0.0) }, actions.onEdited, tool.takeIf { on == BurnRow.NRM }, shape == BurnShape.LOW)
                            Axis("RAD", RADIAL_CYAN, burn.burn.radial, slider, { actions.onNudge(0.0, 0.0, it) }, actions.onEdited, tool.takeIf { on == BurnRow.RAD }, shape == BurnShape.LOW)
                        }
                    },
                    time = {
                        Row(Modifier.picked(on == BurnRow.TIME, beside = 5.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            val label = @Composable { Text("TIME", style = MaterialTheme.typography.labelSmall, color = Color.White.alpha(ApogeeAlpha.SECONDARY), maxLines = 1) }
                            if (shape != BurnShape.LOW) label()
                            val shift: @Composable (Double) -> Unit = { s ->
                                SmallButton(if (s < 0) "−${(-s).roundToInt()}s" else "+${s.roundToInt()}s") { actions.onShift(s); actions.onEdited() }
                            }
                            val steps = @Composable {
                                StepOver(tool.takeIf { on == BurnRow.TIME }, { timeStep(it.timeStep) }, stacked = shape == BurnShape.LOW) { if (shape == BurnShape.WIDE || shape == BurnShape.LOW) {
                                    Column(verticalArrangement = Arrangement.spacedBy(gap)) { shift(-60.0); shift(60.0) }
                                    Column(verticalArrangement = Arrangement.spacedBy(gap)) { shift(-10.0); shift(10.0) }
                                } else for (s in SHIFTS) shift(s) }
                            }
                            // Over its buttons, where the width is short.
                            if (shape == BurnShape.LOW) Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(gap)) { label(); steps() } else steps()
                        }
                    },
                    after = {
                        Column(horizontalAlignment = if (shape == BurnShape.WIDE) Alignment.Start else Alignment.End, verticalArrangement = Arrangement.spacedBy(gap)) {
                            if (shape != BurnShape.LOW) outcome()
                        }
                    },
                    actions = {
                        val buttons = @Composable { each: Modifier ->
                            SmallButton("DELETE", ApogeeColors.Caution, each.picked(on == BurnRow.DELETE)) { actions.onDelete() }
                            if (burn.canWarp) SmallButton("WARP TO", modifier = each.picked(on == BurnRow.WARP)) { actions.onWarpTo() }
                            if (burn.canAuto) SmallButton(if (burn.auto) "AUTO ✓" else "AUTO", if (burn.auto) BURN_BLUE else Color.White, each.picked(on == BurnRow.AUTO)) { actions.onAutoBurn(!burn.auto) }
                        }
                        if (shape == BurnShape.TALL) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { buttons(Modifier) }
                        else Column(Modifier.width(IntrinsicSize.Max), verticalArrangement = Arrangement.spacedBy(gap)) { buttons(Modifier.fillMaxWidth()) }
                    },
                )
                if (shape == BurnShape.LOW) FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp, Alignment.End)) { outcome() }
            }
            if (!open || spare) under()
        }
    }
}

/** The open panel under its first line: the scrolling part, and the buttons under or beside it. */
@Composable
private fun BurnLayout(
    shape: BurnShape, gap: Dp, scrolling: Modifier,
    axes: @Composable () -> Unit, time: @Composable () -> Unit, after: @Composable () -> Unit, actions: @Composable () -> Unit,
) {
    // The sliders keep their place in the tree in every shape, so a change of shape doesn't let go of one.
    val body: @Composable () -> Unit = {
        Box(scrolling) {
            Layout(contents = listOf(axes, time, after)) { groups, limits ->
                val loose = limits.copy(minWidth = 0, minHeight = 0)
                val a = groups[0].single().measure(loose)
                val t = groups[1].single().measure(loose)
                // In three columns a long name gives way.
                val e = groups[2].single().measure(if (shape == BurnShape.WIDE) loose.offset(horizontal = -a.width - COLUMNS.roundToPx()) else loose)
                val space = gap.roundToPx()
                val under = t.height + if (e.height > 0) space + e.height else 0
                if (shape == BurnShape.LOW) {
                    val x = a.width + LOW_COLUMNS.roundToPx()
                    layout(x + t.width, maxOf(a.height, t.height)) { a.place(0, 0); t.place(x, 0) }
                } else if (shape == BurnShape.WIDE) {
                    val x = a.width + COLUMNS.roundToPx()
                    layout(x + maxOf(t.width, e.width), maxOf(a.height, under)) {
                        a.place(0, 0); t.place(x, 0); e.place(x, t.height + space)
                    }
                } else {
                    val w = maxOf(a.width, t.width, e.width)
                    layout(w, a.height + space + under) {
                        a.place(w - a.width, 0); t.place(w - t.width, a.height + space); e.place(w - e.width, a.height + t.height + space * 2)
                    }
                }
            }
        }
    }
    Layout(contents = listOf(body, actions)) { groups, limits ->
        val loose = limits.copy(minWidth = 0, minHeight = 0)
        val buttons = groups[1].single().measure(loose)
        val tall = shape == BurnShape.TALL
        val space = (if (tall) gap else if (shape == BurnShape.LOW) LOW_COLUMNS else COLUMNS).roundToPx()
        val rest = groups[0].single().measure(if (tall) loose.offset(vertical = -buttons.height - space) else loose.offset(horizontal = -buttons.width - space))
        if (tall) {
            val w = maxOf(rest.width, buttons.width)
            layout(w, rest.height + space + buttons.height) { rest.place(w - rest.width, 0); buttons.place(w - buttons.width, rest.height + space) }
        } else {
            layout(rest.width + space + buttons.width, maxOf(rest.height, buttons.height)) { rest.place(0, 0); buttons.place(rest.width + space, 0) }
        }
    }
}

private val SHIFTS = listOf(-60.0, -10.0, 10.0, 60.0)

/** Between the panel's columns, and how wide it is with three of them. */
private val COLUMNS = 12.dp
private val WIDE_BURN = 520.dp

/** The same for the low one. */
private val LOW_COLUMNS = 8.dp
private val LOW_BURN = 410.dp

/**
 * A line's [controls], or while it's picked in [tool] how much a press changes it, between the
 * buttons that make that less or more. It takes the same room, so nothing moves.
 */
@Composable
private fun StepOver(tool: MapTool?, step: (MapTool) -> String, stacked: Boolean = false, controls: @Composable () -> Unit) {
    Box {
        Row(
            if (tool != null) Modifier.alpha(0f) else Modifier,
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) { controls() }
        if (tool != null && stacked) Column(
            Modifier.matchParentSize().pointerInput(Unit) { detectTapGestures { } },
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically),
        ) {
            Text(step(tool), style = TelemetryTextStyle, color = Color.White, maxLines = 1)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ButtonBadge(if (tool.byKeys) "Q" else "L1")
                ButtonBadge(if (tool.byKeys) "E" else "R1")
            }
        } else if (tool != null) Row(
            Modifier.matchParentSize().pointerInput(Unit) { detectTapGestures { } },
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        ) {
            ButtonBadge(if (tool.byKeys) "Q" else "L1")
            Text(step(tool), style = TelemetryTextStyle, color = Color.White, maxLines = 1, textAlign = TextAlign.Center, modifier = Modifier.widthIn(min = 64.dp))
            ButtonBadge(if (tool.byKeys) "E" else "R1")
        }
    }
}

private fun timeStep(seconds: Double) = if (seconds >= 60.0) "${(seconds / 60.0).roundToInt()} min" else "${seconds.roundToInt()} s"
private fun speedStep(speed: Double) = (if (speed < 1.0) "%.1f" else "%.0f").format(speed) + " m/s"

/**
 * One axis of the burn: a spring-back rate slider and a nudge each way. Picked in [tool], how much
 * a press changes it instead.
 */
@Composable
private fun Axis(label: String, colour: Color, value: Double, slider: Dp, onChange: (Double) -> Unit, onDone: () -> Unit, tool: MapTool? = null, narrow: Boolean = false) {
    val scale = LocalDensity.current.fontScale
    Row(Modifier.picked(tool != null, beside = 5.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, style = MaterialTheme.typography.labelSmall, color = colour, maxLines = 1, modifier = Modifier.width(30.dp * scale))
        StepOver(tool, { speedStep(it.speedStep) }) {
            SmallButton("−") { onChange(-1.0); onDone() }
            RateSlider(colour, slider, onChange, onDone)
            SmallButton("+") { onChange(1.0); onDone() }
        }
        Text(
            (if (value >= 0) "+" else "−") + if (tool != null && tool.speedStep < 1.0) "%.1f".format(abs(value)) else "${abs(value).roundToInt()}",
            style = TelemetryTextStyle, color = colour, maxLines = 1,
            modifier = Modifier.width((if (narrow) 44.dp else 52.dp) * scale),
        )
    }
}

/** Held off centre, it changes the burn, faster towards the ends. Springs back on release. */
@Composable
private fun RateSlider(colour: Color, width: Dp, onChange: (Double) -> Unit, onDone: () -> Unit) {
    var widthPx by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableFloatStateOf(0f) }
    var held by remember { mutableStateOf(false) }
    val change by rememberUpdatedState(onChange)
    LaunchedEffect(held) {
        while (held) {
            val share = (offset / (widthPx / 2f)).coerceIn(-1f, 1f)
            // Squared, so it's fine near the middle and a few hundred m/s a second at the ends.
            val rate = share * abs(share) * MOST_RATE
            if (rate != 0f) change((rate * TICK_SECONDS).toDouble())
            delay((TICK_SECONDS * 1000).toLong())
        }
    }
    Box(
        Modifier
            .width(width)
            .height(28.dp)
            .onSizeChanged { widthPx = it.width.toFloat() }
            .clip(RoundedCornerShape(14.dp))
            .background(Color.White.alpha(ApogeeAlpha.CONTROL_FILL))
            .pointerInput(Unit) {
                detectDragGestures(
                    onDragStart = { held = true; offset = 0f },
                    onDragEnd = { held = false; offset = 0f; onDone() },
                    onDragCancel = { held = false; offset = 0f; onDone() },
                ) { change, drag ->
                    change.consume()
                    offset = (offset + drag.x).coerceIn(-widthPx / 2f, widthPx / 2f)
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Box(Modifier.width(2.dp).fillMaxHeight().background(Color.White.alpha(ApogeeAlpha.SECONDARY)))
        Box(
            Modifier
                .offset { IntOffset(offset.roundToInt(), 0) }
                .size(20.dp)
                .clip(CircleShape)
                .background(colour.alpha(if (held) 1f else 0.7f)),
        )
    }
}

private const val MOST_RATE = 200f
private const val TICK_SECONDS = 0.05f

@Composable
private fun BurnChip(burn: GameSession.BurnReadout, actions: BurnActions, flat: Boolean) {
    Card(clear = true, flat = flat) {
        val now = burn.startsIn <= 0.0
        val cut = now && burn.left < 1.0
        val (verb, colour) = when {
            cut -> "CUT" to ApogeeColors.Caution
            now -> "BURN NOW" to ApogeeColors.Caution
            else -> "BURN IN ${countdown(burn.startsIn).removePrefix("T−")}" to BURN_BLUE
        }
        val buttons = @Composable {
            if (burn.canWarp) SmallButton("WARP TO") { actions.onWarpTo() }
            if (burn.canAuto) SmallButton(if (burn.auto) "AUTO ✓" else "AUTO", if (burn.auto) BURN_BLUE else Color.White) { actions.onAutoBurn(!burn.auto) }
        }
        // How much of it is done.
        val done = if (burn.burn.deltaV > 0.0) (1.0 - burn.left / burn.burn.deltaV).coerceIn(0.0, 1.0) else 0.0
        val bar = @Composable { size: Modifier ->
            Box(size.clip(RoundedCornerShape(2.dp)).background(Color.Black.alpha(TROUGH))) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(done.toFloat()).background(colour))
            }
        }
        val named = @Composable { OutlinedText(verb, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = colour, maxLines = 1) }
        val figures = @Composable { OutlinedText("${burn.left.roundToInt()} m/s · ${duration(burn.duration)}", style = TelemetryTextStyle, color = Color.White, maxLines = 1) }
        if (flat) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Column(Modifier.width(IntrinsicSize.Max), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                named(); figures()
                bar(Modifier.fillMaxWidth().height(3.dp))
            }
            buttons()
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) { named(); Spacer(Modifier.width(8.dp)); figures() }
            bar(Modifier.width(160.dp).height(4.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) { buttons() }
        }
    }
}

/** A planet targeted from another: when the window opens, and what it costs. */
@Composable
private fun WindowChip(window: GameSession.WindowReadout) {
    Card {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("TO ${window.target.uppercase()}", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = BURN_BLUE, maxLines = 1)
            Spacer(Modifier.width(8.dp))
            val open = window.waitFor < WINDOW_OPEN
            Text(
                if (open) "WINDOW OPEN" else "WINDOW IN ${long(window.waitFor)}",
                style = TelemetryTextStyle, color = if (open) ApogeeColors.Caution else Color.White, maxLines = 1,
            )
        }
        Text(
            "PHASE ${window.phase.roundToInt()}° · NEED ${window.needed.roundToInt()}° · CROSSING ${long(window.flight)}",
            style = TelemetryTextStyle, color = Color.White.alpha(ApogeeAlpha.BODY), maxLines = 1,
        )
        Text(
            "Δv ${window.departure.roundToInt()} m/s OUT · ${window.arrival.roundToInt()} m/s IN",
            style = TelemetryTextStyle, color = Color.White, maxLines = 1,
        )
    }
}

/** Days and hours, for waits and crossings of weeks. */
private fun long(seconds: Double): String {
    if (seconds.isNaN() || seconds.isInfinite()) return "—"
    val h = (seconds / 3600.0).roundToInt()
    return if (h >= 48) "${h / 24} d ${h % 24} h" else duration(seconds)
}

/** Within a day of the window, it's open. */
private const val WINDOW_OPEN = 86_400.0

@Composable
private fun LandingChip(landing: GameSession.LandingReadout, actions: BurnActions, flat: Boolean) {
    val words = @Composable {
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedText("IMPACT", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = ApogeeColors.Caution)
            Spacer(Modifier.width(8.dp))
            OutlinedText("${duration(landing.impactIn)} · ${landing.impactSpeed.roundToInt()} m/s", style = TelemetryTextStyle, color = Color.White, maxLines = 1)
        }
        // When to brake, when flying by hand with speed still to lose.
        if (!landing.auto && !landing.brakeIn.isNaN() && landing.impactSpeed > 5.0) {
            val now = landing.brakeIn <= 0.0
            OutlinedText(
                if (now) "BRAKE NOW" else "BRAKE IN ${duration(landing.brakeIn)}",
                style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold,
                color = if (now) ApogeeColors.Caution else ApogeeColors.Data,
            )
        }
    }
    val button = @Composable {
        if (landing.canAuto) SmallButton(if (landing.auto) "AUTO LAND ✓" else "AUTO LAND", if (landing.auto) BURN_BLUE else Color.White) { actions.onAutoLand(!landing.auto) }
    }
    Card(clear = true, flat = flat) {
        if (flat) Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(horizontalAlignment = Alignment.End) { words() }
            button()
        } else {
            words()
            button()
        }
    }
}

@Composable
private fun SmallButton(text: String, colour: Color = Color.White, modifier: Modifier = Modifier, onTap: () -> Unit) {
    OutlinedText(
        text,
        style = MaterialTheme.typography.labelSmall,
        fontWeight = FontWeight.Bold,
        color = colour,
        maxLines = 1,
        textAlign = TextAlign.Center,
        modifier = modifier
            .clip(RoundedCornerShape(Dimens.CornerTight))
            .background(Color.White.alpha(ApogeeAlpha.CONTROL_FILL))
            .clickable(onClick = onTap)
            .padding(horizontal = 10.dp, vertical = 7.dp),
    )
}

private fun after(burn: GameSession.BurnReadout): String = when {
    burn.periapsis.isNaN() -> "working it out…"
    burn.apoapsis.isInfinite() -> "ESCAPE · PE ${distance(burn.periapsis)}"
    else -> "AP ${distance(burn.apoapsis)} · PE ${if (burn.periapsis < 0) "under ground" else distance(burn.periapsis)}"
}

private fun countdown(seconds: Double): String = if (seconds < 0) "NOW" else "T−${duration(seconds)}"

private fun duration(seconds: Double): String {
    if (seconds.isNaN() || seconds.isInfinite()) return "—"
    val s = seconds.coerceAtLeast(0.0).roundToInt()
    val h = s / 3600
    val m = (s % 3600) / 60
    val sec = s % 60
    return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
}

private fun distance(metres: Double): String = when {
    metres.isNaN() -> "—"
    abs(metres) >= 100_000 -> "%,d km".format((metres / 1000).roundToInt())
    abs(metres) >= 1_000 -> "%.1f km".format(metres / 1000)
    else -> "${metres.roundToInt()} m"
}

private val BURN_BLUE = Color(0xFF4FA3FF)
private val NORMAL_PURPLE = Color(0xFFD27CFF)
private val RADIAL_CYAN = Color(0xFF6FE3FF)
private val MOON_GREY = Color(0xFFD9D9E0)
