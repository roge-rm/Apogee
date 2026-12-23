package com.rm.apogee.ui.screens

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import com.rm.apogee.core.career.Best
import com.rm.apogee.core.career.Logbook
import com.rm.apogee.core.career.TripEntry
import com.rm.apogee.core.orbit.SolarSystem
import com.rm.apogee.core.world.Wonders
import com.rm.apogee.ui.components.Backdrop
import com.rm.apogee.ui.components.padFocus
import com.rm.apogee.ui.theme.ApogeeAlpha
import com.rm.apogee.ui.theme.ApogeeColors
import com.rm.apogee.ui.theme.Dimens
import com.rm.apogee.ui.theme.TelemetryTextStyle
import com.rm.apogee.ui.theme.alpha

/** A player's logbook: worlds reached, [places] found by id, and personal bests. */
@Composable
fun LogbookScreen(book: Logbook, places: Set<String>, onClose: (() -> Unit)? = null, startTab: Int = 0) {
    var tab by remember { mutableStateOf(startTab) }
    val system = remember { SolarSystem.defaultSystem() }
    Backdrop(maxContentWidth = Dimens.PanelContentMaxWidth, title = "Logbook", onBack = onClose) { content ->
        Column(content, horizontalAlignment = Alignment.CenterHorizontally) {
            TabRow(listOf("Worlds", "Places", "Bests"), tab) { tab = it }
            Spacer(Modifier.height(14.dp))
            when (tab) {
                0 -> ReachedTab(book, system)
                1 -> PlacesTab(places, system)
                else -> BestsTab(book, system)
            }
        }
    }
}

@Composable
private fun ReachedTab(book: Logbook, system: SolarSystem) {
    // The star last.
    for (body in system.bodies.values.sortedBy { it.id == system.rootId }) {
        if (body.id == SolarSystem.HOMEWORLD_ID) continue
        val entry = book.worlds[body.id]
        LogRow(
            body.displayName,
            entry?.most?.title,
            entry?.at?.takeIf { it >= 0.0 }?.let { "First on ${Best.dayText(it).lowercase()}" },
        )
    }
}

/** How many of each world's places are found, and what those are. The rest stay unnamed. */
@Composable
private fun PlacesTab(found: Set<String>, system: SolarSystem) {
    for (body in system.bodies.values) {
        val here = Wonders.byBody[body.id] ?: continue
        val known = here.filter { it.id in found }
        Card(highlight = false, stop = known.isEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(body.displayName, style = MaterialTheme.typography.titleSmall, color = Color.White, modifier = Modifier.weight(1f))
                Text(
                    "${known.size} of ${here.size}",
                    style = TelemetryTextStyle,
                    color = if (known.isEmpty()) Color.White.alpha(ApogeeAlpha.SUBTITLE) else ApogeeColors.Prograde,
                )
            }
            for (place in known) {
                Column(Modifier.fillMaxWidth().padFocus().focusable().padding(vertical = 4.dp)) {
                    Text(place.name, style = MaterialTheme.typography.labelLarge, color = Color.White)
                    Text(place.blurb, style = MaterialTheme.typography.bodySmall, color = Color.White.alpha(ApogeeAlpha.BODY))
                }
            }
        }
    }
}

/** Personal bests, and the trips to other worlds and back. */
@Composable
internal fun BestsTab(book: Logbook, system: SolarSystem) {
    for (best in Best.entries) {
        val entry = book.best(best)
        LogRow(best.title, entry?.let { best.text(it.value) }, entry?.let { byWhat(it.craft, it.at) })
    }
    Heading("Trips")
    LogRow("Flights", book.flights.takeIf { it > 0 }?.toString(), null)
    LogRow("Longest trip", book.longestTrip?.let { Best.timeText(it.seconds) }, book.longestTrip?.let { route(it, system) })
    LogRow("Fastest trip", book.fastestTrip?.let { Best.timeText(it.seconds) }, book.fastestTrip?.let { route(it, system) })
}

private fun byWhat(craft: String, at: Double): String =
    listOf(craft, if (at >= 0.0) Best.dayText(at) else "").filter { it.isNotBlank() }.joinToString(" · ")

private fun route(trip: TripEntry, system: SolarSystem): String =
    trip.worlds.joinToString(", ") { system.bodies[it]?.displayName ?: it } + " · " + byWhat(trip.craft, trip.at)

/** One line of the book: [value] at its end, or a dash while there's none, and [detail] under it. */
@Composable
private fun LogRow(title: String, value: String?, detail: String?) {
    Card(highlight = false, stop = true) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                title,
                style = MaterialTheme.typography.titleSmall,
                color = Color.White.alpha(if (value == null) ApogeeAlpha.SECONDARY else 1f),
                modifier = Modifier.weight(1f),
            )
            Spacer(Modifier.width(8.dp))
            Text(value ?: "-", style = TelemetryTextStyle, color = if (value == null) Color.White.alpha(ApogeeAlpha.SUBTITLE) else ApogeeColors.Prograde)
        }
        if (!detail.isNullOrEmpty()) {
            Spacer(Modifier.height(2.dp))
            Text(detail, style = MaterialTheme.typography.labelSmall, color = Color.White.alpha(ApogeeAlpha.SECONDARY))
        }
    }
}
