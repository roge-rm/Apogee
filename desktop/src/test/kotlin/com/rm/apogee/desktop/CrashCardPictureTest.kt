package com.rm.apogee.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.unit.Density
import com.rm.apogee.game.FlightTelemetry
import com.rm.apogee.game.HudState
import com.rm.apogee.ui.screens.FlightScreen
import com.rm.apogee.ui.screens.RewindActions
import com.rm.apogee.ui.theme.ApogeeTheme
import org.jetbrains.skia.EncodedImageFormat
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/** The crash card on small and near-square screens, to build/crash-review, and worked from a controller. */
@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class CrashCardPictureTest {
    private fun crashed(tutorial: Boolean = false, guest: Boolean = false) = HudState().apply {
        connecting = false
        surfaceReady = true
        telemetry = FlightTelemetry.lost("Wayfarer Heavy", "Hit the ground at 142 m/s", 23)
        crewLost = listOf("Ada Finch", "Milo Reyes", "Juno Okafor")
        ownedCraft = if (tutorial) 0 else 2
        canRestart = tutorial
        canRewind = !tutorial && !guest
        canRevert = !guest
        savePoint = "2:05 p.m."
    }

    private fun scene(width: Int, height: Int, density: Float, hud: HudState, rewind: RewindActions = RewindActions(), onExit: () -> Unit = {}) =
        ImageComposeScene(width, height, Density(density)) {
            ApogeeTheme {
                Box(Modifier.fillMaxSize().background(Color(0xFF35506B))) {
                    FlightScreen(
                        hud = hud, controlOpacity = 1f, showDebugOverlay = false, leftHandMode = false,
                        onThrottleChange = {}, onAttitude = { _, _ -> }, onRoll = {}, onStage = {}, onToggleSas = {},
                        onToggleBrakes = {}, onToggleMap = {}, onJoin = {}, onExit = onExit, rewind = rewind,
                    )
                }
            }
        }

    @Test fun pictures() {
        val out = File("../build/crash-review").apply { mkdirs() }
        for ((name, size) in mapOf("square" to Triple(1240, 1080, 2.625f), "phone" to Triple(2400, 1080, 2.625f), "upright" to Triple(1080, 2400, 2.625f), "small" to Triple(960, 600, 1.5f))) {
            for ((kind, hud) in mapOf("solo" to crashed(), "tutorial" to crashed(tutorial = true), "guest" to crashed(guest = true))) {
                val scene = scene(size.first, size.second, size.third, hud)
                scene.render()
                val image = scene.render(500_000_000L)
                File(out, "crash-$name-$kind.png").writeBytes(image.encodeToData(EncodedImageFormat.PNG)!!.bytes)
                scene.close()
            }
        }
    }

    @Test fun aControllerStartsOnTheFirstButtonAndMovesAlong() {
        val pressed = ArrayList<String>()
        val hud = crashed(tutorial = true).apply { padActive = true }
        val scene = scene(1240, 1080, 2.625f, hud, RewindActions(onRestart = { pressed += "restart" }), onExit = { pressed += "leave" })
        // MenuPad's keys: A is Enter, down is Tab.
        fun key(key: Key) {
            scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown))
            scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp))
        }
        var now = 0L
        fun settle() = repeat(20) { now += 100_000_000L; scene.render(now); Thread.sleep(50) }
        scene.render(now)
        key(Key.Enter)
        assertEquals("a press as it goes down does nothing", emptyList<String>(), pressed)
        settle()
        key(Key.Enter)
        settle()
        assertEquals(listOf("restart"), pressed)
        key(Key.Tab)
        settle()
        key(Key.Enter)
        settle()
        assertEquals(listOf("restart", "leave"), pressed)
        scene.close()
    }
}
