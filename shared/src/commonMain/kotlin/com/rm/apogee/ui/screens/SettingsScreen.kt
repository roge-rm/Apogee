package com.rm.apogee.ui.screens

import com.rm.apogee.ui.components.verticalScrollbar
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.rm.apogee.BuildInfo
import com.rm.apogee.core.part.StockParts
import com.rm.apogee.core.world.Protocol
import com.rm.apogee.render.QualityTier
import com.rm.apogee.settings.GameSettings
import com.rm.apogee.settings.PitchStyle
import com.rm.apogee.ui.components.ApogeeButton
import com.rm.apogee.ui.components.Backdrop
import com.rm.apogee.ui.components.ChoiceGroup
import com.rm.apogee.ui.components.SectionHeading
import com.rm.apogee.ui.components.padFocus
import com.rm.apogee.ui.components.SliderRow
import com.rm.apogee.ui.components.SwitchRow
import com.rm.apogee.ui.theme.ApogeeAlpha
import com.rm.apogee.ui.theme.ApogeeColors
import com.rm.apogee.ui.theme.Dimens
import com.rm.apogee.ui.theme.TelemetryTextStyle
import com.rm.apogee.ui.theme.alpha
import kotlin.math.roundToInt

/**
 * The Settings tabs. The title and tabs stay fixed and only the settings under them scroll. Tabs
 * share the width evenly.
 */

/** From this width the settings sit in two columns. */
private val TWO_COLUMNS_FROM = 840.dp
private val TWO_COLUMN_MAX_WIDTH = 1040.dp
private val COLUMN_GAP = 48.dp

/** Room on the right for the scroll bar, so it doesn't touch the switches and sliders. */
private val SCROLLBAR_LANE = 16.dp
private enum class SettingsTab(val label: String) {
    PLAYER("Player"),
    CONTROLS("Controls"),
    DISPLAY("Display"),
    AUDIO("Audio"),
}

@Composable
fun SettingsScreen(
    settings: GameSettings,
    detectedTier: QualityTier?,
    onBack: () -> Unit = {},
    /** Whether the 3D view can be drawn below full resolution, to show the Resolution choice. */
    canScaleRender: Boolean = false,
    /** The connected controller's name, if any. [onController] opens its buttons page. */
    controllerName: String? = null,
    onController: () -> Unit = {},
    /** Whether the window is full screen, or null where that isn't a choice. */
    fullScreen: Boolean? = null,
    onFullScreen: (Boolean) -> Unit = {},
    /** What Auto gives for the interface size, or null where the size isn't a choice. */
    autoInterfaceScale: Float? = null,
    inGame: Boolean = false,
) {
    // Not kept across visits: Settings always opens on the first tab.
    val tabs = remember(inGame) { SettingsTab.entries.filter { !inGame || it != SettingsTab.PLAYER } }
    var tab by remember(inGame) { mutableStateOf(if (inGame) SettingsTab.DISPLAY else SettingsTab.PLAYER) }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(listOf(ApogeeColors.BackdropTop, ApogeeColors.BackdropBottom))
            )
            // Clear of the notch.
            .windowInsetsPadding(androidx.compose.foundation.layout.WindowInsets.displayCutout)
            .imePadding(),
    ) {
        val wide = maxWidth >= TWO_COLUMNS_FROM
        Column(
            modifier = Modifier
                .widthIn(max = if (wide) TWO_COLUMN_MAX_WIDTH else Dimens.PanelContentMaxWidth)
                .fillMaxSize()
                .align(Alignment.TopCenter)
                .padding(horizontal = Dimens.ScreenPaddingH, vertical = Dimens.ScreenPaddingV),
        ) {
            // Back sits on the fixed title row. The header leaves the scroll bar's lane too, so its
            // right edge lines up with the settings.
            Column(Modifier.padding(end = SCROLLBAR_LANE)) {
                com.rm.apogee.ui.components.TitleRow("Settings", onBack)
                Spacer(Modifier.height(8.dp))

                TabRow(
                    selectedTabIndex = tabs.indexOf(tab),
                    containerColor = Color.Transparent,
                    contentColor = ApogeeColors.Accent,
                    divider = { HorizontalDivider(color = Color.White.alpha(ApogeeAlpha.DIVIDER)) },
                ) {
                    tabs.forEach { candidate ->
                        Tab(
                            selected = candidate == tab,
                            onClick = { tab = candidate },
                            modifier = Modifier.padFocus(),
                            selectedContentColor = ApogeeColors.Accent,
                            unselectedContentColor = Color.White.alpha(ApogeeAlpha.SUBTITLE),
                            // Narrower padding than the stock tab's, so "Controls" fits a quarter of
                            // an upright phone without wrapping.
                        ) {
                            Text(
                                candidate.label,
                                style = MaterialTheme.typography.titleSmall,
                                maxLines = 1,
                                softWrap = false,
                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 14.dp),
                            )
                        }
                    }
                }
            }

            // Keyed on the tab, so each one starts at its top.
            val scroll = remember(tab) { ScrollState(0) }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScrollbar(scroll)
                    .verticalScroll(scroll)
                    .padding(top = 8.dp, bottom = 16.dp, end = SCROLLBAR_LANE),
            ) {
                when (tab) {
                    SettingsTab.PLAYER -> PlayerTab(settings, wide)
                    SettingsTab.CONTROLS -> ControlsTab(settings, wide, controllerName, onController)
                    SettingsTab.DISPLAY -> DisplayTab(settings, wide, detectedTier, canScaleRender, fullScreen, onFullScreen, autoInterfaceScale)
                    SettingsTab.AUDIO -> AudioTab(settings, wide)
                }
            }
        }
    }
}

/** One column, or [left] and [right] side by side when [wide]. */
@Composable
private fun SettingsColumns(
    wide: Boolean,
    left: @Composable ColumnScope.() -> Unit,
    right: @Composable ColumnScope.() -> Unit,
) {
    if (wide) {
        Row(horizontalArrangement = Arrangement.spacedBy(COLUMN_GAP)) {
            Column(Modifier.weight(1f), content = left)
            Column(Modifier.weight(1f), content = right)
        }
    } else {
        Column { left(); right() }
    }
}

/** A short note under a setting, like when it takes effect. */
@Composable
private fun Note(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = Color.White.alpha(ApogeeAlpha.SUBTITLE),
    )
}

@Composable
private fun PlayerTab(settings: GameSettings, wide: Boolean) = SettingsColumns(wide, left = {
    Spacer(Modifier.height(12.dp))
    OutlinedTextField(
        value = settings.playerName,
        onValueChange = { settings.playerName = it.take(32) },
        singleLine = true,
        label = { Text("Name") },
        modifier = Modifier.fillMaxWidth(),
    )

    SectionHeading("Suit stripe")
    com.rm.apogee.ui.components.Swatches(
        choices = com.rm.apogee.render.SuitColours.STRIPES,
        selected = settings.suitStripe,
        onPick = { settings.suitStripe = it },
        size = 28.dp,
        autoLabel = "Picked for you",
    )
    Spacer(Modifier.height(6.dp))
    Note("From your next flight.")
}, right = {
    SectionHeading("Weather")
    ChoiceGroup(
        title = "In games you host",
        options = com.rm.apogee.core.weather.WeatherIntensity.entries,
        selected = settings.weatherIntensity,
        label = { it.label },
        onSelect = { settings.weatherIntensity = it },
    )
    ChoiceGroup(
        title = "Cloud cover",
        options = com.rm.apogee.core.weather.CloudCover.entries,
        selected = settings.cloudCover,
        label = { it.label },
        onSelect = { settings.cloudCover = it },
    )
    Note("From your next flight.")
})

@Composable
private fun ControlsTab(
    settings: GameSettings,
    wide: Boolean,
    controllerName: String?,
    onController: () -> Unit,
) = SettingsColumns(wide, left = {
    SectionHeading("Stick")
    ChoiceGroup(
        title = "Pull back to climb",
        options = PitchStyle.entries,
        selected = settings.pitchStyle,
        label = { it.label },
        description = { it.description.ifEmpty { null } },
        onSelect = { settings.pitchStyle = it },
    )
    ChoiceGroup(
        title = "Steer by the screen",
        options = com.rm.apogee.settings.SteeringStyle.entries,
        selected = settings.steeringStyle,
        label = { it.label },
        onSelect = { settings.steeringStyle = it },
    )
}, right = {
    SectionHeading("Layout")
    SwitchRow(
        title = "Left-hand layout",
        checked = settings.leftHandMode,
        onCheckedChange = { settings.leftHandMode = it },
    )
    SliderRow(
        title = "Control opacity",
        value = settings.controlOpacity,
        onValueChange = { settings.controlOpacity = it },
        valueLabel = "${(settings.controlOpacity * 100).roundToInt()}%",
        range = 0.3f..1.0f,
    )
    SwitchRow(
        title = "Fade controls when idle",
        checked = settings.fadeWhenIdle,
        onCheckedChange = { settings.fadeWhenIdle = it },
    )
    SwitchRow(
        title = "Haptics",
        checked = settings.hapticsEnabled,
        onCheckedChange = { settings.hapticsEnabled = it },
    )

    SectionHeading("Controller")
    Note(controllerName?.let { "Connected: $it" } ?: "No controller found")
    com.rm.apogee.ui.components.ApogeeButton(
        "Controller buttons",
        onController,
    )
    SwitchRow(
        title = "Hide the touch stick with a controller",
        checked = settings.padHideTouch,
        onCheckedChange = { settings.padHideTouch = it },
    )
    SwitchRow(
        title = "Hold A to stage",
        checked = settings.padHoldToStage,
        onCheckedChange = { settings.padHoldToStage = it },
    )
})

@Composable
private fun DisplayTab(
    settings: GameSettings,
    wide: Boolean,
    detectedTier: QualityTier?,
    canScaleRender: Boolean,
    fullScreen: Boolean?,
    onFullScreen: (Boolean) -> Unit,
    autoInterfaceScale: Float?,
) = SettingsColumns(wide, left = {
    if (fullScreen != null) SwitchRow(title = "Full screen", checked = fullScreen, onCheckedChange = onFullScreen)
    if (autoInterfaceScale != null) {
        // The far left is Auto, then 100% to 250% in 25% steps.
        val chosen = settings.interfaceScale
        SliderRow(
            title = "Interface size",
            value = if (chosen <= 0f) 0.75f else chosen,
            onValueChange = { settings.interfaceScale = if (it < 0.875f) 0f else kotlin.math.round(it * 4f) / 4f },
            valueLabel = if (chosen <= 0f) "Auto (${(autoInterfaceScale * 100).roundToInt()}%)" else "${(chosen * 100).roundToInt()}%",
            range = 0.75f..2.5f,
            steps = 6,
        )
    }
    SliderRow(
        title = "Text size",
        value = settings.textScale,
        onValueChange = { settings.textScale = (kotlin.math.round(it * 20f) / 20f) },
        valueLabel = "${(settings.textScale * 100).roundToInt()}%",
        range = 1f..1.5f,
    )
    SwitchRow(
        title = "Colour-blind colours",
        checked = settings.colourBlind,
        onCheckedChange = { settings.colourBlind = it },
    )

    SectionHeading("Performance")
    Note(
        detectedTier?.let {
            "Detected: ${it.name.lowercase()}, up to ${it.maxPartsPerVessel} parts per craft"
        } ?: "Found on your first flight",
    )
    Spacer(Modifier.height(8.dp))
    QualityTier.entries.forEach { tier ->
        val selected = settings.qualityOverride == tier
        ApogeeButton(
            label = if (selected) "✓  ${tier.name.lowercase()}" else tier.name.lowercase(),
            onClick = { settings.qualityOverride = if (selected) null else tier },
        )
    }
}, right = {
    if (canScaleRender) {
        SectionHeading("Resolution")
        var resolution by remember { mutableStateOf(settings.resolution) }
        ChoiceGroup(
            title = "3D view resolution",
            options = com.rm.apogee.render.Resolution.entries,
            selected = resolution,
            label = { it.label },
            onSelect = { resolution = it; settings.resolution = it },
        )
    }

    SectionHeading("Shadows")
    // Compose state, so a choice redraws the list at once.
    var shadows by remember { mutableStateOf(settings.shadowQualityOverride) }
    val byTier = com.rm.apogee.render.ShadowQuality.defaultFor(settings.effectiveTier ?: QualityTier.MEDIUM)
    ChoiceGroup(
        title = "Shadow quality",
        options = listOf<com.rm.apogee.render.ShadowQuality?>(null) + com.rm.apogee.render.ShadowQuality.entries,
        selected = shadows,
        label = { it?.label ?: "Automatic (${byTier.label.lowercase()})" },
        description = {
            when (it) {
                com.rm.apogee.render.ShadowQuality.LOW -> "No mountain shadows"
                else -> null
            }
        },
        onSelect = { shadows = it; settings.shadowQualityOverride = it },
    )

    SectionHeading("Diagnostics")
    SwitchRow(
        title = "Frame timing overlay",
        checked = settings.showDebugOverlay,
        onCheckedChange = { settings.showDebugOverlay = it },
    )
})

@Composable
private fun AudioTab(settings: GameSettings, wide: Boolean) = SettingsColumns(wide, left = {
    SectionHeading("Sounds")
    SwitchRow(
        title = "Vehicle sounds",
        checked = settings.vehicleSoundEnabled,
        onCheckedChange = { settings.vehicleSoundEnabled = it },
    )
    SwitchRow(
        title = "Ambient sounds",
        checked = settings.ambientSoundEnabled,
        onCheckedChange = { settings.ambientSoundEnabled = it },
    )
    SwitchRow(
        title = "Interface sounds",
        checked = settings.uiSoundEnabled,
        onCheckedChange = { settings.uiSoundEnabled = it },
    )
}, right = {
    SectionHeading("Volume")
    VolumeRow("Everything", settings.masterVolume) { settings.masterVolume = it }
    VolumeRow("Craft and crashes", settings.effectsVolume) { settings.effectsVolume = it }
    VolumeRow("Wind, weather and places", settings.ambienceVolume) { settings.ambienceVolume = it }
    VolumeRow("Interface", settings.interfaceVolume) { settings.interfaceVolume = it }
    VolumeRow("Music", settings.musicVolume) { settings.musicVolume = it }
})

@Composable
private fun VolumeRow(title: String, value: Float, onChange: (Float) -> Unit) {
    SliderRow(
        title = title,
        value = value,
        onValueChange = onChange,
        valueLabel = "${(value * 100).roundToInt()}%",
        range = 0f..1f,
    )
}

@Composable
fun AboutScreen(onBack: () -> Unit = {}) {
    Backdrop(maxContentWidth = Dimens.PanelContentMaxWidth, title = "About", onBack = onBack) { contentModifier ->
        Text(
            "Build vehicles and take them anywhere: over land, through the air, on and under " +
                "the sea, and into space.",
            style = MaterialTheme.typography.bodyMedium,
            color = Color.White.alpha(ApogeeAlpha.BODY),
            modifier = contentModifier,
        )
        Spacer(Modifier.height(12.dp))

        // The protocol, terrain generation and parts hash decide whether a server lets you in.
        SectionHeading("Build", contentModifier)
        Text(
            "Apogee ${BuildInfo.VERSION_NAME}  (${BuildInfo.VERSION_CODE})\n" +
                "Protocol ${Protocol.VERSION}  \u00b7  " +
                "terrain ${com.rm.apogee.core.terrain.TerrainField.GENERATION}  \u00b7  " +
                "parts ${StockParts.catalog.contentHash}",
            style = TelemetryTextStyle,
            color = Color.White.alpha(ApogeeAlpha.SUBTITLE),
            textAlign = TextAlign.Center,
            modifier = contentModifier,
        )
    }
}
