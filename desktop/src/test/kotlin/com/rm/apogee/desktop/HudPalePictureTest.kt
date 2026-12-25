package com.rm.apogee.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.paint
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.Density
import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.world.PlannedBurn
import com.rm.apogee.core.world.Signal
import com.rm.apogee.game.FlightTelemetry
import com.rm.apogee.game.HudFade
import com.rm.apogee.game.GameSession
import com.rm.apogee.game.HudState
import com.rm.apogee.game.MapKey
import com.rm.apogee.game.MapSelection
import com.rm.apogee.game.MapToolTarget
import com.rm.apogee.game.StageCard
import com.rm.apogee.game.WeatherWarnings
import com.rm.apogee.ui.screens.FlightScreen
import com.rm.apogee.ui.theme.ApogeeTheme
import org.jetbrains.skia.EncodedImageFormat
import org.junit.Test
import java.io.File

/**
 * The flight controls over ice, sand and space, awake and faded, to
 * build/looks-review. With HUD_BACKDROPS, a folder of pictures named for what they show, over those too.
 */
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

    private val desktop = Triple(1920, 1080, Density(312f / 160f))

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

    private fun draw(name: String, width: Int, height: Int, density: Density, faded: Boolean, backdrop: Modifier, hud: HudState = flying()) {
        val scene = ImageComposeScene(width, height, density) {
            ApogeeTheme {
                Box(Modifier.fillMaxSize().then(backdrop)) {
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
        File(out, "$name.png").writeBytes(scene.render(now).encodeToData(EncodedImageFormat.PNG)!!.bytes)
        scene.close()
    }

    @Test fun pictures() {
        for ((shape, size) in shapes) for ((view, colours) in views) for (faded in listOf(false, true)) {
            draw("looks-hud-$view-$shape${if (faded) "-faded" else ""}", size.first, size.second, Density(2.625f), faded, Modifier.background(Brush.verticalGradient(colours)))
        }
    }

    @Test fun overWorlds() {
        val folder = File(System.getenv("HUD_BACKDROPS") ?: return)
        for (file in folder.listFiles()!!.filter { it.extension == "png" }.sorted()) {
            val picture = org.jetbrains.skia.Image.makeFromEncoded(file.readBytes()).toComposeImageBitmap()
            val backdrop = Modifier.paint(BitmapPainter(picture), contentScale = ContentScale.Crop)
            fun hud(warned: Boolean) = flying().apply {
                weatherWarning = WeatherWarnings.Warning(WeatherWarnings.Kind.TORNADO, 1L, 3_200.0, 0.0, warned, Vec3.unitY(), 0.0)
                landing = GameSession.LandingReadout(42.0, 118.0, 12.0, auto = false)
            }
            val name = file.nameWithoutExtension
            draw("clear-$name-phone", 2400, 1080, Density(2.625f), false, backdrop, hud(true))
            draw("clear-$name-desktop", desktop.first, desktop.second, desktop.third, false, backdrop, hud(false).apply { sasEnabled = true; hasFlaps = false })
            // Nearly square: a burn in flight, and planned on the map, by touch, folded and with a controller.
            draw("clear-sq-$name-burn", 1240, 1080, Density(2.625f), false, backdrop, orbiting())
            draw("clear-sq-$name-map", 1240, 1080, Density(2.625f), false, backdrop, orbiting().apply { mapMode = true })
            draw("clear-sq-$name-folded", 1240, 1080, Density(2.625f), false, backdrop, orbiting().apply { mapMode = true; burnUnfolded = false })
            draw("clear-sq-$name-pad", 1240, 1080, Density(2.625f), false, backdrop, orbiting().apply {
                mapMode = true; padActive = true; mapBurnButton = "R3"
                mapTool.toggle(planner, keys = false)
                repeat(3) { mapTool.press(MapKey.DOWN, planner, keys = false) }
            })
            // Ten switches, and a tutorial's step, with that burn.
            draw("clear-sq-$name-busy", 1240, 1080, Density(2.625f), false, backdrop, orbiting().apply { hasDrill = true; hasConverter = true; groupsUsed = listOf(1) })
            draw("clear-sq-$name-tutorial", 1240, 1080, Density(2.625f), false, backdrop, orbiting().apply {
                hasWheels = false; hasFlaps = false; hasFoldouts = false; hasRcs = false
                burn = burn!!.copy(startsIn = -2.0)
                tutorial = com.rm.apogee.game.tutorial.TutorialLine("Full throttle when it says Burn now", 7, 16, false, false, com.rm.apogee.game.tutorial.Control.THROTTLE)
            })
            draw("clear-sq-$name-chat", 1240, 1080, Density(2.625f), false, backdrop, flying().apply {
                multiplayer = true
                chatToasts = listOf(0, 3, 5).mapIndexed { i, stripe -> com.rm.apogee.game.ChatToast(com.rm.apogee.net.ChatLine(i.toLong(), "Valentina", "On my way to the base", stripe), System.nanoTime()) }
            })
            draw("clear-map-$name-phone", 2400, 1080, Density(2.625f), false, backdrop, orbiting().apply { mapMode = true })
            draw("clear-lights-$name-desktop", 1920, 1080, Density(1.25f), false, backdrop, orbiting())
        }
    }

    /** Stands in for the flight: a burn to open and nothing else. */
    private val planner = java.lang.reflect.Proxy.newProxyInstance(javaClass.classLoader, arrayOf(MapToolTarget::class.java)) { _, method, _ ->
        when (method.returnType) {
            Boolean::class.java -> method.name == "getHasBurn" || method.name.startsWith("getCan")
            MapSelection::class.java -> MapSelection()
            else -> null
        }
    } as MapToolTarget

    /** In orbit with a burn planned and the lights on. */
    private fun orbiting() = flying().apply {
        throttle = 0f; brakes = false
        power = power!!.copy(lights = com.rm.apogee.core.part.LightMode.ON)
        telemetry = FlightTelemetry(
            altitude = 100_000.0, heightAboveGround = 100_000.0, surfaceSpeed = 2_100.0, orbitalSpeed = 2_246.0, apoapsisAltitude = 100_000.0,
            periapsisAltitude = 100_000.0, timeToApoapsis = 970.0, throttle = 0.0, stage = 1, inOrbit = true, craftName = "Stilt Lander",
            dynamicPressure = 0.0, rotation = FlightTelemetry.EMPTY.rotation, up = FlightTelemetry.EMPTY.up, prograde = null,
        )
        burn = GameSession.BurnReadout(
            startsIn = 261.0, burn = PlannedBurn(261.0, prograde = 847.0), left = 847.0, duration = 41.0,
            apoapsis = 11_900_000.0, periapsis = 100_000.0, meets = "Luna", meetsAt = 230_000.0, auto = false,
        )
    }
}
