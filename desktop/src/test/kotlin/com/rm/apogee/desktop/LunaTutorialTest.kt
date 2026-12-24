package com.rm.apogee.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.unit.Density
import com.rm.apogee.ApogeeApp
import com.rm.apogee.AppHost
import com.rm.apogee.WorldGestures
import com.rm.apogee.core.Folder
import com.rm.apogee.core.world.PlannedBurn
import com.rm.apogee.core.world.SasMode
import com.rm.apogee.game.DiscoveredServer
import com.rm.apogee.game.FlightTelemetry
import com.rm.apogee.game.GameSession
import com.rm.apogee.game.HudState
import com.rm.apogee.game.ServerBrowser
import com.rm.apogee.game.StageCard
import com.rm.apogee.game.tutorial.Control
import com.rm.apogee.game.tutorial.Tutorial
import com.rm.apogee.game.tutorial.TutorialLine
import com.rm.apogee.game.tutorial.TutorialView
import com.rm.apogee.game.tutorial.Tutorials
import com.rm.apogee.input.FlightKeys
import com.rm.apogee.input.PadBindings
import com.rm.apogee.input.PadLayer
import com.rm.apogee.render.GlRenderer
import com.rm.apogee.render.PictureStore
import com.rm.apogee.render.QualityTier
import com.rm.apogee.settings.GameSettings
import com.rm.apogee.settings.Preferences
import com.rm.apogee.ui.screens.AppScreen
import com.rm.apogee.ui.screens.FlightScreen
import com.rm.apogee.ui.theme.ApogeeTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.jetbrains.skia.EncodedImageFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.ConcurrentHashMap

/** The Luna tutorial in the game itself, what its steps look at and the SAS key, with pictures to build/luna-tutorial-review. */
@OptIn(ExperimentalComposeUiApi::class)
class LunaTutorialTest {
    private val tutorial = Tutorials.byId("to-luna")!!

    @Test fun theGameTellsItsStepsWhatTheyAsk() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val app = ApogeeApp(Host(scope))
        try {
            app.navigateTo(AppScreen.TUTORIALS)
            app.javaClass.getDeclaredMethod("startTutorial", Tutorial::class.java).apply { isAccessible = true }.invoke(app, tutorial)
            val session = app.session!!
            val hud = app.hudState
            fun view() = TutorialView.of(hud, session)
            suspend fun until(what: String, check: () -> Boolean) {
                try { withTimeout(20_000) { while (!check()) delay(20) } } catch (e: Exception) { throw AssertionError("$what: ${view()}", e) }
            }
            until("in orbit of Terra") { view().body == "terra" }
            assertEquals("", view().targetBody)
            assertEquals("", view().reaches)
            val luna = session.targetChoices().first { it.name == "Luna" }
            session.setTarget(luna.id)
            until("Luna targeted") { view().targetBody == "luna" }

            val now = GameSession::class.java.getDeclaredField("lastRenderTime").apply { isAccessible = true }.getDouble(session)
            session.planBurnAt(now + 470.0)
            session.nudgeBurn(850.0, 0.0, 0.0)
            session.burnEdited()
            until("the burn meets Luna") { view().burnReaches == "luna" }
            assertEquals("not without the burn", "", view().reaches)
            assertEquals("Luna", session.burnReadout?.meets)

            // Nothing draws here, so the ground the keys wait for is said to be built.
            hud.surfaceReady = true
            // The SAS key: a tap toggles it, and with the list open it closes that instead.
            val before = hud.sasEnabled
            app.key("KeyT", true); app.key("KeyT", false)
            until("SAS toggled") { hud.sasEnabled != before }
            hud.sasPickerOpen = true
            app.key("KeyT", true); app.key("KeyT", false)
            assertFalse(hud.sasPickerOpen)
            assertEquals("and leaves SAS alone", !before, hud.sasEnabled)
        } finally {
            app.navigateTo(AppScreen.MENU)
            scope.cancel()
        }
    }

    private fun telemetry(mode: SasMode?, low: Boolean = false) = FlightTelemetry(
        altitude = if (low) 14_000.0 else 104_000.0, heightAboveGround = if (low) 12_300.0 else 104_000.0, surfaceSpeed = if (low) 512.0 else 2_010.0,
        orbitalSpeed = if (low) 512.0 else 2_280.0, apoapsisAltitude = if (low) 41_000.0 else 140_000.0, periapsisAltitude = if (low) -30_000.0 else 100_000.0,
        timeToApoapsis = 900.0, throttle = 0.0, stage = 3, inOrbit = !low, craftName = "Moonshot", dynamicPressure = 0.0,
        rotation = FlightTelemetry.EMPTY.rotation, up = FlightTelemetry.EMPTY.up, prograde = null, sasMode = mode,
        targetName = "Luna", targetDistance = 11_800_000.0,
    )

    private fun flying(text: String, point: Control?, mode: SasMode?, low: Boolean = false) = HudState().apply {
        connecting = false; surfaceReady = true; ownedCraft = 1; crewSeats = 1; warpAllowed = true
        sasEnabled = mode != null
        telemetry = telemetry(mode, low)
        stages = listOf(StageCard(3, true, if (low) "1 engine" else "1 engine · separation", emptyList(), 0.8f, 1_160.0, 56.0))
        power = HudState.PowerReadout(
            charge = 0.9f, capacity = 1f, net = 0f, powered = true, needsSignal = false, signal = com.rm.apogee.core.world.Signal.entries.first(),
            relays = 0, controllable = true, deployed = false, gear = false, gearFolds = true, lamps = true,
        )
        val at = this@LunaTutorialTest.tutorial.steps.indexOfFirst { it.text == text }
        assertTrue(text, at >= 0)
        tutorial = TutorialLine(text, at + 1, this@LunaTutorialTest.tutorial.steps.size, false, false, point)
    }

    private fun burn(startsIn: Double) = GameSession.BurnReadout(
        startsIn = startsIn, burn = PlannedBurn(500.0, prograde = 850.0), left = 850.0, duration = 52.0,
        apoapsis = 11_900_000.0, periapsis = 100_000.0, meets = "Luna", meetsAt = 230_000.0, auto = false,
    )

    @Test fun pictures() {
        val out = File("../build/luna-tutorial-review").apply { mkdirs() }
        val keys: (Control) -> String? = { c -> c.action?.let(FlightKeys::label) }
        val buttons: (Control) -> String? = { c -> c.action?.let { PadBindings.RETROID_MINI.buttonFor(PadLayer.FLYING, it)?.label } }
        val shapes = mapOf("square" to Triple(1240, 1080, 2.625f), "phone" to Triple(2400, 1080, 2.625f), "desktop" to Triple(1920, 1080, 1.25f))
        val steps = mapOf(
            "burn" to { flying("Slide PRO to about 850 to meet Luna", null, SasMode.HOLD).apply { mapMode = true; burn = burn(430.0) } },
            "sas" to { flying("Close the map, hold SAS and pick Prograde", Control.SAS_LIST, SasMode.HOLD).apply { burn = burn(400.0) } },
            "list" to { flying("Close the map, hold SAS and pick Retrograde", Control.SAS_LIST, SasMode.PROGRADE).apply { sasPickerOpen = true; keyboardFirst = true } },
            "legs" to {
                flying("Put the legs out", Control.GEAR, SasMode.RETROGRADE, low = true).apply { landing = GameSession.LandingReadout(74.0, 560.0, 21.0, false) }
            },
        )
        for ((shape, size) in shapes) for ((name, hud) in steps) {
            val scene = ImageComposeScene(size.first, size.second, Density(size.third)) {
                ApogeeTheme {
                    Box(Modifier.fillMaxSize().background(Color(0xFF1B2430))) {
                        FlightScreen(
                            hud = hud.remembered(shape + name), controlOpacity = 1f, showDebugOverlay = false, leftHandMode = false, hideTouchStick = shape == "square",
                            onThrottleChange = {}, onAttitude = { _, _ -> }, onRoll = {}, onStage = {}, onToggleSas = {},
                            onToggleBrakes = {}, onToggleMap = {}, onJoin = {}, onExit = {},
                            controlHint = if (shape == "square") buttons else if (shape == "desktop") keys else ({ null }),
                            targetChoices = { listOf(GameSession.TargetChoice(-1L, "Terra", 1.1e7), GameSession.TargetChoice(-2L, "Rubra", 8e10)) },
                        )
                    }
                }
            }
            scene.render(); scene.render(200_000_000L); Thread.sleep(30); scene.render(400_000_000L)
            File(out, "luna-tutorial-$name-$shape.png").writeBytes(scene.render(600_000_000L).encodeToData(EncodedImageFormat.PNG)!!.bytes)
            scene.close()
        }
    }

    private val huds = HashMap<String, HudState>()
    private fun (() -> HudState).remembered(name: String) = huds.getOrPut(name) { this() }

    internal class Files : Folder {
        private val files = ConcurrentHashMap<String, String>()
        override fun read(name: String): String? = files[name]
        override fun names(): List<String> = files.keys.toList()
        override fun write(name: String, text: String) { files[name] = text }
        override fun delete(name: String) = files.remove(name) != null
        override fun exists(name: String) = files.containsKey(name)
        override fun lastModified(name: String) = 0L
        override fun size(name: String) = files[name]?.length?.toLong() ?: 0L
        override fun path(name: String) = name
    }

    internal class Host(override val scope: CoroutineScope) : AppHost {
        private val folders = ConcurrentHashMap<String, Folder>()
        override val settings = GameSettings(object : Preferences {
            private val values = ConcurrentHashMap<String, Any>()
            override fun getString(key: String, default: String?) = values[key] as? String ?: default
            override fun getBoolean(key: String, default: Boolean) = values[key] as? Boolean ?: default
            override fun getFloat(key: String, default: Float) = values[key] as? Float ?: default
            override fun getInt(key: String, default: Int) = values[key] as? Int ?: default
            override fun putString(key: String, value: String?) { if (value == null) values.remove(key) else values[key] = value }
            override fun putBoolean(key: String, value: Boolean) { values[key] = value }
            override fun putFloat(key: String, value: Float) { values[key] = value }
            override fun putInt(key: String, value: Int) { values[key] = value }
        })
        override fun folder(name: String): Folder = folders.getOrPut(name) { Files() }
        override val pictures = object : PictureStore {
            override fun load(folder: String, key: String): ImageBitmap? = null
            override fun save(folder: String, key: String, argb: IntArray, size: Int) {}
        }
        override val serverBrowser = object : ServerBrowser {
            override val servers = emptyList<DiscoveredServer>()
            override val scanning = false
            override fun start(scope: CoroutineScope) {}
            override fun stop() {}
            override fun reasonFor(server: DiscoveredServer): String? = null
        }
        override fun showSurface(renderer: GlRenderer, gestures: WorldGestures) {}
        override fun hideSurface() {}
        override fun detectTier() = QualityTier.LOW
        override fun perfHints(): com.rm.apogee.platform.PerfHints? = null
        override fun fullscreen(on: Boolean) {}
        override fun shareCraft(name: String, text: String) {}
        override fun pickSharedCraft() {}
        override fun toast(message: String) {}
        override fun debugSwitch(name: String) = false
        override fun timeNow() = "14:05"
        override fun runOnMain(block: () -> Unit) = block()
    }
}
