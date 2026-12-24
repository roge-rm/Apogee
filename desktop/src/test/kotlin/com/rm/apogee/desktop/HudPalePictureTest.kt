package com.rm.apogee.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Density
import com.rm.apogee.core.world.Signal
import com.rm.apogee.game.FlightTelemetry
import com.rm.apogee.game.HudFade
import com.rm.apogee.game.HudState
import com.rm.apogee.game.StageCard
import com.rm.apogee.ui.screens.FlightScreen
import com.rm.apogee.ui.theme.ApogeeTheme
import org.jetbrains.skia.EncodedImageFormat
import org.junit.Test
import java.io.File

/** The flight controls over ice, sand and space, awake and faded, to build/looks-review. */
@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class HudPalePictureTest {
    private val out = File("../build/looks-review").apply { mkdirs() }
    private val shapes = mapOf("phone" to (2400 to 1080), "square" to (1240 to 1080))

    /** Sky, then ground, top to bottom. */
    private val views = mapOf(
        "ice" to listOf(Color(0xFFBFD9F2), Color(0xFFE9F2FA), Color(0xFFF4F8FC), Color(0xFFFFFFFF)),
        "sand" to listOf(Color(0xFF9CC4EA), Color(0xFFE6E4DA), Color(0xFFE8CF9C), Color(0xFFDDBB80)),
        "space" to listOf(Color(0xFF030308), Color(0xFF030308)),
    )

    private fun flying() = HudState().apply {
        connecting = false; surfaceReady = true
        ownedCraft = 1; crewSeats = 1; warpAllowed = true
        throttle = 0.6f
        hasRcs = true; hasWheels = true; brakes = true; hasFlaps = true; hasFoldouts = true
        stages = listOf(
            StageCard(0, true, "3 engines · separation", emptyList(), 0.6f, 1_200.0, 60.0),
            StageCard(1, false, "2 engines · separation", emptyList(), 1f, 900.0, 60.0),
        )
        power = HudState.PowerReadout(
            charge = 0.7f, capacity = 1f, net = 0f, powered = true, needsSignal = false, signal = Signal.entries.first(),
            relays = 0, controllable = true, deployed = true, gearFolds = true, lamps = true,
        )
        telemetry = FlightTelemetry(
            altitude = 1_240.0, heightAboveGround = 1_240.0, surfaceSpeed = 182.0, orbitalSpeed = 2_280.0, apoapsisAltitude = 9_990.0,
            periapsisAltitude = -8_880.0, timeToApoapsis = 39.0, throttle = 0.6, stage = 1, inOrbit = false, craftName = "Long Reach Explorer",
            dynamicPressure = 9_000.0, rotation = FlightTelemetry.EMPTY.rotation, up = FlightTelemetry.EMPTY.up, prograde = null,
            heat = 0.8, damaged = 2, structure = 0.93,
        )
    }

    @Test fun pictures() {
        for ((shape, size) in shapes) for ((view, colours) in views) for (faded in listOf(false, true)) {
            val hud = flying()
            val scene = ImageComposeScene(size.first, size.second, Density(2.625f)) {
                ApogeeTheme {
                    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(colours))) {
                        FlightScreen(
                            hud = hud, controlOpacity = 1f, showDebugOverlay = false, leftHandMode = false, fadeWhenIdle = true,
                            onThrottleChange = {}, onAttitude = { _, _ -> }, onRoll = {}, onStage = {}, onToggleSas = {},
                            onToggleBrakes = {}, onToggleMap = {}, onJoin = {}, onExit = {},
                        )
                    }
                }
            }
            var now = 0L
            fun settle(times: Int) = repeat(times) { now += 100_000_000L; scene.render(now); Thread.sleep(50) }
            settle(6)
            if (faded) {
                hud.throttle = 0f
                settle(2)
                hud.fade.wake(System.nanoTime() - HudFade.IDLE_NANOS - 1)
                settle(40)
            }
            now += 100_000_000L
            File(out, "looks-hud-$view-$shape${if (faded) "-faded" else ""}.png")
                .writeBytes(scene.render(now).encodeToData(EncodedImageFormat.PNG)!!.bytes)
            scene.close()
        }
    }
}
