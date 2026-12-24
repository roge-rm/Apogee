package com.rm.apogee.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Density
import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.world.PlannedBurn
import com.rm.apogee.game.*
import com.rm.apogee.game.tutorial.Control
import com.rm.apogee.game.tutorial.TutorialLine
import com.rm.apogee.ui.screens.FlightScreen
import com.rm.apogee.ui.theme.ApogeeTheme
import org.jetbrains.skia.EncodedImageFormat
import org.junit.Test
import java.io.File

/** The map worked by a controller: its hint, the marker and the burn panel with a line picked, to the debug folder. */
class BurnPadPictureTest {
    private val orbit = MapSelection(
        selected = MapPick("path", "Orbit point", MapPickKind.PATH, Vec3(), time = 1000.0, altitude = 256_000.0, speed = 2300.0),
        distance = 110_000.0, inSeconds = 340.0, actions = listOf(MapAction.ADD_BURN, MapAction.WARP),
    )

    private class Fake(override var selection: MapSelection, override var hasBurn: Boolean) : MapToolTarget {
        override val canWarp = true
        override val canAuto = true
        override fun placeMarker() = true
        override fun slideMarker(share: Double) {}
        override fun step(by: Int) {}
        override fun choose(key: String) {}
        override fun act(action: MapAction) {}
        override fun dismiss() {}
        override fun nudge(row: BurnRow, metresPerSecond: Double) {}
        override fun shift(seconds: Double) {}
        override fun edited() {}
        override fun deleteBurn() {}
        override fun warpToBurn() {}
        override fun toggleAuto() {}
    }

    private fun map(what: HudState.() -> Unit) = HudState().apply {
        connecting = false; surfaceReady = true; mapMode = true; mapPlannable = true; ownedCraft = 1; crewSeats = 1
        padActive = true; mapBurnButton = "R3"; mapPickButton = "A"
        what()
    }

    private fun HudState.planned() {
        burn = GameSession.BurnReadout(
            startsIn = 430.0, burn = PlannedBurn(500.0, prograde = 850.0), left = 850.0, duration = 52.0,
            apoapsis = 11_900_000.0, periapsis = 100_000.0, meets = "Luna", meetsAt = 230_000.0, auto = false,
        )
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Test fun pictures() {
        val out = File("/srv/downloads/temp/debug/apogee").apply { mkdirs() }
        val cases = mapOf(
            "hint" to { map {} },
            "marker" to { map { mapSelection = orbit; mapTool.toggle(Fake(orbit, false), keys = false) } },
            "panel" to { map { planned(); mapTool.toggle(Fake(MapSelection(), true), keys = false) } },
            "panel-time" to {
                map {
                    planned()
                    val burn = Fake(MapSelection(), true)
                    mapTool.toggle(burn, keys = true)
                    repeat(3) { mapTool.press(MapKey.DOWN, burn, keys = true) }
                }
            },
            "panel-auto" to {
                map { planned(); val burn = Fake(MapSelection(), true); mapTool.toggle(burn, keys = false); mapTool.press(MapKey.UP, burn, keys = false) }
            },
            "panel-shut" to { map { planned() } },
            "touch" to { map { planned(); padActive = false } },
            "tutorial" to {
                map {
                    tutorial = TutorialLine("Zoom out, tap Luna and pick Set target", 2, 16, false, false, padText = "Go to Luna with L1 or R1 and pick Set target", padPoint = Control.MAP_BURN)
                    mapSelection = orbit; mapTool.toggle(Fake(orbit, false), keys = false)
                }
            },
        )
        for ((shape, width) in listOf("phone" to 2400, "square" to 1240)) for ((name, make) in cases) {
            val hud = make()
            val scene = ImageComposeScene(width, 1080, Density(2.625f)) {
                ApogeeTheme {
                    Box(Modifier.fillMaxSize().background(Color(0xFF10151C))) {
                        FlightScreen(
                            hud, 1f, false, false, onThrottleChange = {}, onAttitude = { _, _ -> }, onRoll = {},
                            onStage = {}, onToggleSas = {}, onToggleBrakes = {}, onToggleMap = {}, onJoin = {}, onExit = {},
                            mapLabels = { _, _, _ ->
                                if (hud.mapSelection.selected == null) emptyList()
                                else listOf(GameSession.MapLabel("", width * 0.72f, 640f, picked = true, selectionRadius = 47f))
                            },
                            controlHint = { "R3" },
                        )
                    }
                }
            }
            try {
                scene.render()
                scene.render(300_000_000L)
                File(out, "burn-pad-$name-$shape.png").writeBytes(scene.render(600_000_000L).encodeToData(EncodedImageFormat.PNG)!!.bytes)
            } finally { scene.close() }
        }
    }
}
