package com.rm.apogee.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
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
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.rm.apogee.core.career.CareerState
import com.rm.apogee.core.career.Feat
import com.rm.apogee.core.career.Grade
import com.rm.apogee.core.career.Insight
import com.rm.apogee.core.career.NextFeats
import com.rm.apogee.core.career.TechNode
import com.rm.apogee.core.career.TechTree
import com.rm.apogee.core.career.Visit
import com.rm.apogee.core.career.WorldFirst
import com.rm.apogee.core.orbit.SolarSystem
import com.rm.apogee.core.part.StockParts
import com.rm.apogee.ui.components.Backdrop
import com.rm.apogee.ui.components.NextFeatsPanel
import com.rm.apogee.ui.components.PinButton
import com.rm.apogee.ui.components.medalLine
import com.rm.apogee.ui.components.padFocus
import com.rm.apogee.ui.theme.ApogeeAlpha
import com.rm.apogee.ui.theme.ApogeeColors
import com.rm.apogee.ui.theme.Dimens
import com.rm.apogee.ui.theme.TelemetryTextStyle
import com.rm.apogee.ui.theme.alpha
import com.rm.apogee.platform.format

/** A career's program: insight to spend on the tech tree, feats and grades, worlds visited, and bests from the [logbook]. */
@Composable
fun ProgramScreen(
    state: CareerState,
    firsts: List<WorldFirst>,
    /** This player's id, to tell their own firsts from other people's. */
    me: String,
    /** Unlocks a node. Null if it worked, or the reason it didn't. */
    onUnlock: (String) -> String?,
    tree: TechTree = TechTree.stock,
    /** The feat pinned as this career's goal, and how to pin another, or none with null. */
    pinned: Feat? = null,
    onPin: (Feat?) -> Unit = {},
    /** The player's logbook, or null if the server keeps none. */
    logbook: com.rm.apogee.core.career.Logbook? = null,
    /** Opens the Grand Tour's page, once there's one to show. */
    onTour: () -> Unit = {},
    /** Back to the Play screen, or to the flight it was opened over. */
    onClose: (() -> Unit)? = null,
    startTab: Int = 0,
    /** An unlock to open the tree at, by id. */
    startAt: String? = null,
) {
    var tab by remember { mutableStateOf(startTab) }
    var note by remember { mutableStateOf<String?>(null) }
    var shown by remember(startAt) { mutableStateOf(startAt) }
    Backdrop(maxContentWidth = Dimens.PanelContentMaxWidth, title = "Program", onBack = onClose) { content ->
        Column(content, horizontalAlignment = Alignment.CenterHorizontally) {
            Text("${state.insight} insight to spend", style = TelemetryTextStyle, color = ApogeeColors.Accent)
            Spacer(Modifier.height(10.dp))
            NextFeatsPanel(state, tree, pinned, onPin, onUnlock = { tab = 0; shown = it })
            state.grandTour?.let { tour ->
                Spacer(Modifier.height(8.dp))
                TourRow(tour, onTour)
            }
            Spacer(Modifier.height(14.dp))
            TabRow(listOf("Tree", "Feats", "Worlds") + if (logbook != null) listOf("Bests") else emptyList(), tab) { tab = it }
            note?.let {
                Spacer(Modifier.height(10.dp))
                Text(it, style = MaterialTheme.typography.bodySmall, color = ApogeeColors.Caution)
            }
            Spacer(Modifier.height(14.dp))
            when (tab) {
                0 -> TreeTab(state, tree, shown, { shown = null }) { id -> note = onUnlock(id) }
                1 -> FeatsTab(state, pinned, onPin)
                3 -> logbook?.let { BestsTab(it, remember { SolarSystem.defaultSystem() }) }
                else -> WorldsTab(state, tree, firsts, me)
            }
        }
    }
}

/** The way back to the Grand Tour's page. */
@Composable
private fun TourRow(tour: com.rm.apogee.core.career.GrandTour, onOpen: () -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(Dimens.CornerPanel))
            .background(ApogeeColors.SurfaceRaised.alpha(0.85f))
            .padFocus(RoundedCornerShape(Dimens.CornerPanel))
            .clickable { com.rm.apogee.audio.Sounds.click(); onOpen() }
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(Feat.GRAND_TOUR.title, style = MaterialTheme.typography.titleSmall, color = Color.White, modifier = Modifier.weight(1f))
        Text(tour.grade.title.uppercase(), style = TelemetryTextStyle, color = medalColour(tour.grade))
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null, tint = Color.White.alpha(ApogeeAlpha.SECONDARY))
    }
}

// --- the tree ------------------------------------------------------------------

private val BRANCH_ORDER = listOf("rocketry", "systems", "aviation", "skies", "ground", "sea", "deep", "crew")

@Composable
private fun TreeTab(state: CareerState, tree: TechTree, shown: String?, onShown: () -> Unit, onUnlock: (String) -> Unit) {
    for (branch in BRANCH_ORDER) {
        val nodes = tree.nodes.filter { it.branch == branch }
        if (nodes.isEmpty()) continue
        Heading(branch.replaceFirstChar { it.uppercase() })
        for (node in nodes) NodeCard(node, state, tree, node.id == shown, onShown, onUnlock)
    }
}

@Composable
private fun NodeCard(
    node: TechNode,
    state: CareerState,
    tree: TechTree,
    /** Scrolled to and focused, once, then [onShown]. */
    show: Boolean,
    onShown: () -> Unit,
    onUnlock: (String) -> Unit,
) {
    val have = state.has(node.id)
    val blocker = state.blocker(tree, node)
    val ready = !have && blocker == null
    val view = remember { BringIntoViewRequester() }
    val button = remember { FocusRequester() }
    if (show) LaunchedEffect(node.id) {
        withFrameNanos {}
        // The focus scrolls to its button by itself, so the whole card goes after it.
        if (ready) runCatching { button.requestFocus() }
        withFrameNanos {}
        view.bringIntoView()
        onShown()
    }
    Card(highlight = ready, stop = !ready, modifier = Modifier.bringIntoViewRequester(view)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                if (have) Icons.Filled.CheckCircle else Icons.Filled.Lock,
                contentDescription = if (have) "Unlocked" else "Locked",
                tint = if (have) ApogeeColors.Prograde else Color.White.alpha(ApogeeAlpha.SUBTITLE),
                modifier = Modifier.size(18.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(node.title, style = MaterialTheme.typography.titleSmall, color = Color.White, modifier = Modifier.weight(1f))
            if (!have) Text("${node.cost}", style = TelemetryTextStyle, color = if (ready) ApogeeColors.Accent else Color.White.alpha(ApogeeAlpha.SECONDARY))
        }
        if (node.blurb.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            Text(node.blurb, style = MaterialTheme.typography.bodySmall, color = Color.White.alpha(ApogeeAlpha.BODY))
        }
        val gives = gives(node)
        if (gives.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            Text(gives, style = MaterialTheme.typography.labelSmall, color = Color.White.alpha(ApogeeAlpha.SECONDARY))
        }
        if (!have) {
            Spacer(Modifier.height(6.dp))
            if (ready) {
                Text(
                    "UNLOCK · ${node.cost}",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFF1A1030),
                    modifier = Modifier
                        .clip(RoundedCornerShape(Dimens.CornerActionBar))
                        .background(ApogeeColors.Accent)
                        .padFocus(RoundedCornerShape(Dimens.CornerActionBar), Color.White)
                        .focusRequester(button)
                        .clickable { onUnlock(node.id) }
                        .padding(horizontal = 14.dp, vertical = 7.dp),
                )
            } else if (blocker != null) {
                Text(blocker, style = MaterialTheme.typography.labelSmall, color = ApogeeColors.Caution)
            }
        }
    }
}

/** What a node gives, in a line: its parts by name, a facility level, or an ability. */
private fun gives(node: TechNode): String {
    val parts = node.parts.mapNotNull { StockParts.catalog[it]?.title }
    val extra = buildList {
        if (node.pad > 0) add("Launch Pad ${roman(node.pad)}")
        if (node.hangar > 0) add("Hangar ${roman(node.hangar)}")
        if (node.harbour > 0) add("Harbour ${roman(node.harbour)}")
        if (node.crew > 0) add("room for ${node.crew} crew")
        if (TechTree.AUTOPILOT in node.abilities) add("auto-burn and auto-land")
    }
    return (parts + extra).joinToString(" · ")
}

private fun roman(n: Int) = listOf("", "I", "II", "III", "IV", "V").getOrElse(n) { "$n" }

// --- feats -----------------------------------------------------------------------

/** What [weather] can't bring for [feat], or seldom does. Null when it's nothing to wait for. */
internal fun weatherLine(feat: Feat, weather: com.rm.apogee.core.weather.WeatherIntensity): String? = when {
    feat.weather > weather -> "Needs ${feat.weather.label} weather"
    feat.oftenFrom > weather -> "Rare in ${weather.label} weather"
    else -> null
}

@Composable
private fun FeatsTab(state: CareerState, pinned: Feat?, onPin: (Feat?) -> Unit) {
    val weather = com.rm.apogee.ui.LocalWeatherSetting.current()
    for (branch in com.rm.apogee.core.career.Branch.entries) {
        val feats = Feat.entries.filter { it.branch == branch && NextFeats.listed(state, it) }
        if (feats.isEmpty()) continue
        Heading(branch.title)
        for (feat in feats) {
            val grade = state.grade(feat)
            Card(highlight = false, stop = grade != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(feat.title, style = MaterialTheme.typography.titleSmall, color = Color.White, modifier = Modifier.weight(1f))
                    if (grade == null) PinButton(feat, feat == pinned, onPin)
                    Text(
                        when {
                            grade == null -> "—"
                            feat.graded -> grade.title.uppercase()
                            else -> "DONE"
                        },
                        style = TelemetryTextStyle,
                        color = when (grade) {
                            null -> Color.White.alpha(ApogeeAlpha.SUBTITLE)
                            else -> if (feat.graded) medalColour(grade) else ApogeeColors.Prograde
                        },
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(feat.what, style = MaterialTheme.typography.bodySmall, color = Color.White.alpha(ApogeeAlpha.BODY))
                val lacking = weatherLine(feat, weather)
                if (grade == null && lacking != null) {
                    Spacer(Modifier.height(4.dp))
                    Text(lacking, style = MaterialTheme.typography.labelSmall, color = ApogeeColors.Caution)
                }
                if (feat.graded) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Silver: ${medalLine(feat, Grade.SILVER)} · Gold: ${medalLine(feat, Grade.GOLD).removePrefix("${feat.metric?.label} ")}",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White.alpha(ApogeeAlpha.SECONDARY),
                    )
                }
                Spacer(Modifier.height(2.dp))
                Text(
                    if (feat.graded) "Worth ${Insight.worth(feat, Grade.BRONZE)} · ${Insight.worth(feat, Grade.SILVER)} · ${Insight.worth(feat, Grade.GOLD)}"
                    else "Worth ${Insight.UNGRADED}",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White.alpha(ApogeeAlpha.SUBTITLE),
                )
            }
        }
    }
}

// --- worlds ----------------------------------------------------------------------

@Composable
private fun WorldsTab(state: CareerState, tree: TechTree, firsts: List<WorldFirst>, me: String) {
    val system = remember { SolarSystem.defaultSystem() }
    Heading("Where you've been")
    for ((id, base) in tree.worlds.entries.sortedBy { it.value }) {
        val name = system.bodies[id]?.displayName ?: id
        Card(highlight = false, stop = true) {
            Text(name, style = MaterialTheme.typography.titleSmall, color = Color.White)
            Spacer(Modifier.height(4.dp))
            // A giant has no ground, and the star even less.
            val visits = if (system.bodies[id]?.terrain == null) listOf(Visit.ORBIT) else Visit.entries
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                for (visit in visits) {
                    val done = state.visited(id, visit)
                    Text(
                        (if (done) "✓ " else "") + "${visit.title} ${base * visit.multiplier}",
                        style = TelemetryTextStyle,
                        color = if (done) ApogeeColors.Prograde else Color.White.alpha(ApogeeAlpha.SECONDARY),
                    )
                }
            }
            val theirs = firsts.filter { it.bodyId == id }
            if (theirs.isNotEmpty()) {
                Spacer(Modifier.height(4.dp))
                Text(
                    theirs.joinToString(" · ") { f ->
                        val who = if (f.owner == me) "you" else f.ownerName.ifBlank { "someone" }
                        "first to ${Visit.entries.firstOrNull { it.id == f.visit }?.title?.lowercase() ?: f.visit}: $who"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White.alpha(ApogeeAlpha.SUBTITLE),
                )
            }
        }
    }
    Places("Under the sea", com.rm.apogee.core.world.Wonders.sea, state, firsts, me) { wonder ->
        val depth = -(system.bodies[wonder.bodyId]?.terrain?.elevation(wonder.direction) ?: 0.0)
        "${system.bodies[wonder.bodyId]?.displayName ?: wonder.bodyId} · ${"%,d".format(depth.toInt())} m down"
    }
    Places("Out there", com.rm.apogee.core.world.Wonders.land, state, firsts, me) { wonder ->
        system.bodies[wonder.bodyId]?.displayName ?: wonder.bodyId
    }
}

/**
 * Named places: where each is, what finding it pays, and who found it first. What it is shows only
 * once found.
 */
@Composable
private fun Places(
    title: String,
    wonders: List<com.rm.apogee.core.world.Wonders.Wonder>,
    state: CareerState,
    firsts: List<WorldFirst>,
    me: String,
    where: (com.rm.apogee.core.world.Wonders.Wonder) -> String,
) {
    Heading(title)
    for (wonder in wonders) {
        val found = "${com.rm.apogee.core.career.Program.WONDER}:${wonder.id}" in state.visits
        val place = remember(wonder.id) { where(wonder) }
        Card(highlight = false, stop = true) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(wonder.name, style = MaterialTheme.typography.titleSmall, color = Color.White, modifier = Modifier.weight(1f))
                Text(
                    if (found) "✓ FOUND" else "${wonder.insight}",
                    style = TelemetryTextStyle,
                    color = if (found) ApogeeColors.Prograde else Color.White.alpha(ApogeeAlpha.SECONDARY),
                )
            }
            Spacer(Modifier.height(2.dp))
            Text(
                place,
                style = MaterialTheme.typography.labelSmall,
                color = Color.White.alpha(ApogeeAlpha.SECONDARY),
            )
            if (found) {
                Spacer(Modifier.height(4.dp))
                Text(wonder.blurb, style = MaterialTheme.typography.bodySmall, color = Color.White.alpha(ApogeeAlpha.BODY))
            }
            firsts.firstOrNull { it.bodyId == wonder.id && it.visit == com.rm.apogee.core.career.Program.WONDER }?.let { f ->
                Spacer(Modifier.height(4.dp))
                Text(
                    "first found by " + if (f.owner == me) "you" else f.ownerName.ifBlank { "someone" },
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.White.alpha(ApogeeAlpha.SUBTITLE),
                )
            }
        }
    }
}

// --- pieces ----------------------------------------------------------------------

/** A page's tabs, the open one lit. */
@Composable
internal fun TabRow(labels: List<String>, open: Int, onOpen: (Int) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for ((k, label) in labels.withIndex()) {
            val on = k == open
            Box(
                Modifier
                    .clip(RoundedCornerShape(50))
                    .background(if (on) ApogeeColors.Accent else ApogeeColors.SurfaceRaised)
                    .padFocus(RoundedCornerShape(50), if (on) Color.White else ApogeeColors.Accent)
                    .clickable { onOpen(k) }
                    .padding(horizontal = 18.dp, vertical = 8.dp),
            ) {
                Text(label, style = MaterialTheme.typography.labelLarge, color = if (on) ApogeeColors.Surface else Color.White.alpha(ApogeeAlpha.BODY))
            }
        }
    }
}

@Composable
internal fun Heading(text: String) {
    Text(
        text.uppercase(),
        style = MaterialTheme.typography.labelSmall,
        color = ApogeeColors.Accent,
        modifier = Modifier.fillMaxWidth().padding(top = 14.dp, bottom = 6.dp),
    )
}

/** [stop] for one with nothing to press, so a controller can still get to it and scroll the page. */
@Composable
internal fun Card(highlight: Boolean, stop: Boolean = false, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Column(
        modifier
            .fillMaxWidth()
            .padding(bottom = 8.dp)
            .then(if (stop) Modifier.padFocus(RoundedCornerShape(Dimens.CornerPanel)).focusable() else Modifier)
            .clip(RoundedCornerShape(Dimens.CornerPanel))
            .background(ApogeeColors.SurfaceRaised.alpha(0.85f))
            .then(if (highlight) Modifier.border(1.dp, ApogeeColors.Accent.alpha(0.7f), RoundedCornerShape(Dimens.CornerPanel)) else Modifier)
            .padding(12.dp),
    ) { content() }
}
