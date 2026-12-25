package com.rm.apogee.desktop

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.rm.apogee.game.HudState
import com.rm.apogee.ui.screens.FlightScreen
import com.rm.apogee.ui.theme.ApogeeTheme
import org.junit.Assert.assertEquals
import org.junit.Test

/** What the map says about a course over the ground. */
@OptIn(ExperimentalComposeUiApi::class)
class MapHintTest {
    private fun says(dotted: Boolean): Boolean {
        val hud = HudState().apply { connecting = false; surfaceReady = true; ownedCraft = 1; mapMode = true; mapPlannable = false; mapDotted = dotted }
        val scene = ImageComposeScene(1920, 1080, Density(2.625f)) {
            ApogeeTheme {
                FlightScreen(
                    hud = hud, controlOpacity = 1f, showDebugOverlay = false, leftHandMode = false,
                    onThrottleChange = {}, onAttitude = { _, _ -> }, onRoll = {}, onStage = {}, onToggleSas = {},
                    onToggleBrakes = {}, onToggleMap = {}, onJoin = {}, onExit = {},
                )
            }
        }
        try {
            scene.render(); scene.render(300_000_000L)
            fun any(n: SemanticsNode): Boolean = n.config.getOrNull(SemanticsProperties.Text).orEmpty().any { it.text == "A dot a minute" } || n.children.any(::any)
            return scene.semanticsOwners.any { any(it.unmergedRootSemanticsNode) }
        } finally { scene.close() }
    }

    @Test fun aDotAMinuteOnlyWithDots() {
        assertEquals(true, says(dotted = true))
        assertEquals(false, says(dotted = false))
    }
}
