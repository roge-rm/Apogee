package com.rm.apogee.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.rm.apogee.game.*
import com.rm.apogee.ui.theme.*
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun MapSelectionPanel(selection: MapSelection, actions: BurnActions, tool: MapTool? = null) {
    // The line picked from a controller or keyboard, or -1 for none.
    val on = if (tool?.open == MapTool.Open.CARD) tool.picked else -1
    // The marker can slide behind the card, so it shows through.
    val sliding = on >= 0 && selection.selected?.kind == MapPickKind.PATH
    Column(
        Modifier.widthIn(max = 340.dp)
            .background(ApogeeColors.BackdropBottom.copy(alpha = if (sliding) 0.6f else 0.96f), RoundedCornerShape(Dimens.CornerTight))
            .pointerInput(Unit) { detectTapGestures { } }
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(selection.selected?.name ?: "Choose an object", Modifier.weight(1f),
                style = MaterialTheme.typography.titleSmall, color = ApogeeColors.Accent, fontWeight = FontWeight.Bold)
            if (tool != null && on >= 0) {
                ButtonBadge(if (tool.byKeys) "Q" else "L1")
                Spacer(Modifier.width(6.dp))
                ButtonBadge(if (tool.byKeys) "E" else "R1")
            }
            TextButton(onClick = actions.onMapDismiss) { Text("Close") }
        }
        val pick = selection.selected
        if (pick == null) {
            val scroll = rememberScrollState()
            Column(Modifier.heightIn(max = 220.dp).verticalScrollbar(scroll).verticalScroll(scroll).behindCard()) {
                for ((k, choice) in selection.choices.withIndex()) TextButton(onClick = { actions.onMapSelect(choice.key) }, modifier = Modifier.fillMaxWidth().picked(k == on)) {
                    Text(choice.name)
                }
            }
        } else {
            val information = buildList {
                if (selection.inSeconds.isFinite()) add(if (selection.inSeconds > 0) "In ${formatDuration(selection.inSeconds)}" else "Passing now")
                if (selection.distance.isFinite()) add("${formatDistance(selection.distance)} away")
            }
            if (pick.altitude.isFinite()) Text("Altitude ${formatDistance(pick.altitude)}", style = MaterialTheme.typography.labelMedium, color = ApogeeColors.Data)
            if (pick.speed.isFinite()) Text("Speed ${pick.speed.roundToInt()} m/s", style = MaterialTheme.typography.labelMedium, color = ApogeeColors.Data)
            if (pick.separation.isFinite()) Text("Separation ${formatDistance(pick.separation)}", style = MaterialTheme.typography.labelMedium, color = ApogeeColors.Data)
            Text(information.joinToString(" · "), style = MaterialTheme.typography.labelMedium, color = ApogeeColors.Data)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for ((k, action) in selection.actions.withIndex()) OutlinedButton(onClick = { actions.onMapAction(action) }, modifier = Modifier.picked(k == on, CircleShape)) { Text(action.label) }
            }
        }
    }
}
