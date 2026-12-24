package com.rm.apogee.ui.screens

import com.rm.apogee.ui.components.padFocus
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import com.rm.apogee.core.world.LaunchTime
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.rm.apogee.ui.components.ApogeeButton
import com.rm.apogee.ui.components.Backdrop
import com.rm.apogee.ui.theme.ApogeeAlpha
import com.rm.apogee.ui.theme.ApogeeColors
import com.rm.apogee.ui.theme.alpha

@Composable
fun MainMenuScreen(onNavigate: (AppScreen) -> Unit, onQuit: (() -> Unit)? = null) {
    Backdrop { contentModifier ->
        Text(
            "APOGEE",
            style = MaterialTheme.typography.displayLarge,
            color = Color.White,
        )
        Text(
            "build · launch · land · repeat",
            style = MaterialTheme.typography.bodyMedium,
            color = ApogeeColors.Accent,
            textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(40.dp))

        ApogeeButton("Play", { onNavigate(AppScreen.PLAY) }, contentModifier)
        ApogeeButton("Settings", { onNavigate(AppScreen.SETTINGS) }, contentModifier)
        ApogeeButton("About", { onNavigate(AppScreen.ABOUT) }, contentModifier)
        if (onQuit != null) ApogeeButton("Quit", onQuit, contentModifier)
    }
}

@Composable
fun PlayScreen(
    onNavigate: (AppScreen) -> Unit,
    launchTime: LaunchTime = LaunchTime.NOW,
    onLaunchTime: (LaunchTime) -> Unit = {},
    /** On the career world instead of the sandbox. */
    career: Boolean = false,
    onCareer: (Boolean) -> Unit = {},
    /** The career's own state when you're on it, and its pinned goal. */
    program: com.rm.apogee.core.career.CareerState? = null,
    pinned: com.rm.apogee.core.career.Feat? = null,
    /** Opens the program at an unlock, by its id. */
    onUnlock: (String) -> Unit = { onNavigate(AppScreen.PROGRAM) },
    /** Whether games can be hosted and joined. A web page can't open sockets. */
    networked: Boolean = true,
    /** The name of the world being played, of the kind chosen. */
    worldName: String = "",
    onBack: () -> Unit = {},
) {
    var chosen by remember { mutableStateOf(launchTime) }
    Backdrop { contentModifier ->
        Text(
            "Play",
            style = MaterialTheme.typography.titleLarge,
            color = Color.White,
        )
        Spacer(Modifier.height(16.dp))
        // Career or sandbox: two separate worlds.
        PillRow(listOf("Career" to true, "Sandbox" to false), career, onCareer)
        Spacer(Modifier.height(if (program != null) 10.dp else 20.dp))
        if (program != null) {
            com.rm.apogee.ui.components.NextFeatsCard(program, pinned, { onNavigate(AppScreen.PROGRAM) }, contentModifier, onUnlock = onUnlock)
        }
        ApogeeButton((if (career) "Career: " else "Universe: ") + worldName, { onNavigate(AppScreen.WORLDS) }, contentModifier)
        ApogeeButton("Tutorials", { onNavigate(AppScreen.TUTORIALS) }, contentModifier)
        if (career) {
            ApogeeButton(
                "Program",
                { onNavigate(AppScreen.PROGRAM) },
                contentModifier,
                subtitle = program?.let { "${it.insight} insight" },
            )
        }

        // Not in a career: it has no stock craft.
        if (!career) {
            ApogeeButton(
                "Quick Launch",
                { onNavigate(AppScreen.QUICK_LAUNCH) },
                contentModifier,
            )
            LaunchTimeRow(chosen, contentModifier) { chosen = it; onLaunchTime(it) }
        }
        ApogeeButton(
            "Out There",
            { onNavigate(AppScreen.RESUME_FLIGHT) },
            contentModifier,
        )
        ApogeeButton(
            "Crew",
            { onNavigate(AppScreen.CREW) },
            contentModifier,
        )
        ApogeeButton(
            "Vehicle Assembly",
            { onNavigate(AppScreen.BUILDER) },
            contentModifier,
        )
        // A career has its bests in the Program.
        if (!career) ApogeeButton("Logbook", { onNavigate(AppScreen.LOGBOOK) }, contentModifier)
        if (career) {
            LaunchTimeRow(chosen, contentModifier) { chosen = it; onLaunchTime(it) }
        }
        if (networked) {
            ApogeeButton(
                "Host a Game",
                { onNavigate(AppScreen.HOST_GAME) },
                contentModifier,
            )
            ApogeeButton(
                "Join a Game",
                { onNavigate(AppScreen.JOIN_GAME) },
                contentModifier,
            )
        }
        Spacer(Modifier.height(12.dp))
        com.rm.apogee.ui.components.BackButton(onBack)
    }
}

/** A row of pills to pick one from, the chosen one lit, going onto a second line if they don't fit. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun <T> PillRow(options: List<Pair<String, T>>, selected: T, onSelect: (T) -> Unit) {
    androidx.compose.foundation.layout.FlowRow(
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        for ((label, value) in options) {
            val on = value == selected
            Box(
                Modifier
                    .clip(RoundedCornerShape(50))
                    .background(if (on) ApogeeColors.Accent else ApogeeColors.SurfaceRaised)
                    .padFocus(RoundedCornerShape(50), if (on) Color.White else ApogeeColors.Accent)
                    .clickable { onSelect(value) }
                    .padding(horizontal = 20.dp, vertical = 8.dp),
            ) {
                Text(
                    label,
                    maxLines = 1,
                    softWrap = false,
                    style = MaterialTheme.typography.labelLarge,
                    color = if (on) ApogeeColors.Surface else Color.White.alpha(ApogeeAlpha.BODY),
                )
            }
        }
    }
}

/** Launch now, or at the next dawn, noon, dusk or midnight at the pad. */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
internal fun LaunchTimeRow(selected: LaunchTime, modifier: Modifier, onSelect: (LaunchTime) -> Unit) {
    Column(modifier.padding(bottom = 10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(
            "Launch at",
            style = MaterialTheme.typography.labelSmall,
            color = Color.White.alpha(ApogeeAlpha.SUBTITLE),
        )
        Spacer(Modifier.height(6.dp))
        androidx.compose.foundation.layout.FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            for (option in LaunchTime.entries) {
                val on = option == selected
                Box(
                    Modifier
                        .clip(RoundedCornerShape(50))
                        .background(if (on) ApogeeColors.Accent else ApogeeColors.SurfaceRaised)
                        .padFocus(RoundedCornerShape(50), if (on) Color.White else ApogeeColors.Accent)
                        .clickable { onSelect(option) }
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                ) {
                    Text(
                        option.label,
                        maxLines = 1,
                        softWrap = false,
                        style = MaterialTheme.typography.labelMedium,
                        color = if (on) ApogeeColors.Surface else Color.White.alpha(ApogeeAlpha.BODY),
                    )
                }
            }
        }
    }
}

/** The first time Apogee starts: a name, and where to begin. */
@Composable
fun WelcomeDialog(
    name: String,
    onName: (String) -> Unit,
    onFirstFlight: () -> Unit,
    onSandbox: () -> Unit,
    onCareer: () -> Unit,
) {
    androidx.compose.material3.AlertDialog(
        onDismissRequest = {},
        title = { Text("Welcome to Apogee") },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                androidx.compose.material3.OutlinedTextField(
                    value = name,
                    onValueChange = { onName(it.take(32)) },
                    singleLine = true,
                    label = { Text("Your name") },
                )
                Spacer(Modifier.height(16.dp))
                ApogeeButton("First flight", onFirstFlight, Modifier.fillMaxWidth())
                ApogeeButton("Sandbox", onSandbox, Modifier.fillMaxWidth())
                ApogeeButton("Career", onCareer, Modifier.fillMaxWidth())
            }
        },
        confirmButton = {},
    )
}
