package com.rm.apogee.ui.screens

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.rm.apogee.core.career.Best
import com.rm.apogee.core.career.CareerState
import com.rm.apogee.core.career.Feat
import com.rm.apogee.core.career.Grade
import com.rm.apogee.core.career.GrandTour
import com.rm.apogee.core.career.Logbook
import com.rm.apogee.core.craft.CraftDesign
import com.rm.apogee.core.orbit.SolarSystem
import com.rm.apogee.game.GameSession
import com.rm.apogee.ui.components.ApogeeButton
import com.rm.apogee.ui.components.Backdrop
import com.rm.apogee.ui.components.padFocus
import com.rm.apogee.ui.components.verticalScrollbar
import com.rm.apogee.ui.theme.ApogeeAlpha
import com.rm.apogee.ui.theme.ApogeeColors
import com.rm.apogee.ui.theme.Dimens
import com.rm.apogee.ui.theme.TelemetryTextStyle
import com.rm.apogee.ui.theme.alpha

/** Large pictures of craft: [of] one if it's drawn, and [request] for one that isn't. */
class CraftPictures(val of: (CraftDesign) -> ImageBitmap? = { null }, val request: (CraftDesign) -> Unit = {})

/** The player's best Grand Tour, and what the career has come to with it. */
@Composable
fun GrandTourScreen(tour: GrandTour, state: CareerState, logbook: Logbook?, pictures: CraftPictures, onClose: () -> Unit) {
    tour.design?.let { design -> LaunchedEffect(design) { pictures.request(design) } }
    val system = remember { SolarSystem.defaultSystem() }
    Backdrop(maxContentWidth = Dimens.WideContentMaxWidth, title = Feat.GRAND_TOUR.title, fillHeight = true) { content ->
        BoxWithConstraints(content.weight(1f)) {
            val across = maxWidth
            val tall = maxHeight
            val wide = across >= WIDE
            // With the bar just clear of the cards.
            val scroll = rememberScrollState()
            Box(Modifier.fillMaxSize().verticalScrollbar(scroll)) {
                if (wide) {
                    val side = minOf(tall - NAMES, across * 0.32f)
                    Row(Modifier.fillMaxWidth().verticalScroll(scroll).padding(end = 12.dp)) {
                        Column(Modifier.width(side)) {
                            Homecoming(tour, pictures, side)
                            Spacer(Modifier.height(8.dp))
                            Who(tour)
                        }
                        Spacer(Modifier.width(24.dp))
                        Column(Modifier.weight(1f)) {
                            Route(tour, system)
                            Totals(state, logbook, system)
                        }
                    }
                } else {
                    Column(Modifier.fillMaxWidth().verticalScroll(scroll).padding(end = 12.dp)) {
                        Row(Modifier.padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            Homecoming(tour, pictures, minOf(tall * 0.42f, across * 0.4f))
                            if (tour.design != null) Spacer(Modifier.width(16.dp))
                            Column(Modifier.weight(1f)) { Who(tour) }
                        }
                        Route(tour, system)
                        Totals(state, logbook, system)
                    }
                }
            }
        }
        ApogeeButton("Keep flying", onClose, Modifier.widthIn(max = Dimens.MenuContentMaxWidth))
    }
}

/** The craft that came home, or an empty frame till its picture's drawn. */
@Composable
private fun Homecoming(tour: GrandTour, pictures: CraftPictures, side: Dp) {
    val design = tour.design ?: return
    Box(
        Modifier.size(side).clip(RoundedCornerShape(Dimens.CornerPanel)).background(Color.White.alpha(ApogeeAlpha.FILL_FAINT)),
        contentAlignment = Alignment.Center,
    ) {
        pictures.of(design)?.let { Image(it, contentDescription = tour.craft, modifier = Modifier.fillMaxSize(), contentScale = ContentScale.Fit) }
    }
}

/** Who went, the medal, how long it took and when they were home. */
@Composable
private fun ColumnScope.Who(tour: GrandTour) {
    Column(Modifier.fillMaxWidth().padFocus().focusable()) {
        Text(tour.crew, style = MaterialTheme.typography.titleLarge, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text("${tour.grade.title} · ${tour.worlds.size} worlds", style = MaterialTheme.typography.titleSmall, color = medalColour(tour.grade))
        Text(
            listOf(Best.timeText(tour.seconds), if (tour.at >= 0.0) Best.dayText(tour.at) else "").filter { it.isNotEmpty() }.joinToString(" · "),
            style = MaterialTheme.typography.bodySmall, color = Color.White.alpha(ApogeeAlpha.BODY),
        )
        if (tour.craft.isNotBlank()) {
            Text(tour.craft, style = MaterialTheme.typography.bodySmall, color = Color.White.alpha(ApogeeAlpha.SECONDARY), maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** Every stop from Terra to Terra on a line, in rows of as many as fit. */
@Composable
private fun Route(tour: GrandTour, system: SolarSystem) {
    val stops = listOf(SolarSystem.HOMEWORLD_ID) + tour.worlds + SolarSystem.HOMEWORLD_ID
    Card(highlight = false, stop = true) {
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val most = (maxWidth / STOP).toInt().coerceAtLeast(2)
            // Rows as even as they go, so the last isn't one world by itself.
            val rows = (stops.size + most - 1) / most
            val each = (stops.size + rows - 1) / rows
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                for ((r, row) in stops.chunked(each).withIndex()) {
                    Row(Modifier.fillMaxWidth()) {
                        for ((i, id) in row.withIndex()) {
                            Stop(
                                system.bodies[id]?.displayName ?: id, id,
                                before = r > 0 || i > 0, after = r * each + i < stops.lastIndex, Modifier.weight(1f),
                            )
                        }
                        repeat(each - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
    }
}

/** One world of the route, in its colour, with the line [before] and [after] it. */
@Composable
private fun Stop(name: String, id: String, before: Boolean, after: Boolean, modifier: Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.fillMaxWidth().height(22.dp), contentAlignment = Alignment.Center) {
            Row(Modifier.fillMaxWidth().height(2.dp)) {
                for (drawn in listOf(before, after)) Box(Modifier.weight(1f).height(2.dp).background(if (drawn) ApogeeColors.Accent.alpha(0.6f) else Color.Transparent))
            }
            val c = remember(id) { GameSession.worldColour(id) }
            Box(Modifier.size(22.dp).clip(CircleShape).background(Color(c[0], c[1], c[2])))
        }
        Spacer(Modifier.height(4.dp))
        Text(name, style = MaterialTheme.typography.labelSmall, color = Color.White, textAlign = TextAlign.Center, maxLines = 1)
    }
}

/** The career so far, a line each. */
@Composable
private fun Totals(state: CareerState, logbook: Logbook?, system: SolarSystem) {
    val done = Feat.entries.mapNotNull { feat -> state.grade(feat)?.let { feat to it } }
    Card(highlight = false, stop = true) {
        Total("Feats") { Value("${done.size} of ${Feat.entries.size}") }
        Total("Medals") {
            for (grade in Grade.entries.reversed()) {
                Value("${done.count { (feat, had) -> feat.graded && had == grade }} ${grade.title.lowercase()}", medalColour(grade))
            }
        }
        if (logbook != null) {
            // Every world but Terra.
            Total("Worlds reached") { Value("${logbook.worlds.size} of ${system.bodies.size - 1}") }
            Total("Flights") { Value("${logbook.flights}") }
            logbook.longestTrip?.let { Total("Longest trip") { Value(Best.timeText(it.seconds)) } }
            logbook.fastestTrip?.let { Total("Fastest trip") { Value(Best.timeText(it.seconds)) } }
        }
    }
}

@Composable
private fun Total(title: String, values: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = MaterialTheme.typography.bodyMedium, color = Color.White.alpha(ApogeeAlpha.BODY), modifier = Modifier.weight(1f))
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) { values() }
    }
}

@Composable
private fun Value(text: String, colour: Color = Color.White) = Text(text, style = TelemetryTextStyle, color = colour)

/** A medal's colour, wherever one's named. */
internal fun medalColour(grade: Grade): Color = when (grade) {
    Grade.GOLD -> Color(0xFFFFC94D)
    Grade.SILVER -> Color(0xFFD0D6E0)
    Grade.BRONZE -> Color(0xFFD89A62)
}

/** The width that puts the picture beside the rest, room for the names under it, and the least a stop takes. */
private val WIDE = 620.dp
private val NAMES = 96.dp
private val STOP = 58.dp
