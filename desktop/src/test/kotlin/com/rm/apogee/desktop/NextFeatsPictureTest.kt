package com.rm.apogee.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.unit.Density
import com.rm.apogee.core.career.CareerState
import com.rm.apogee.core.career.Feat
import com.rm.apogee.core.career.TechTree
import com.rm.apogee.game.HudState
import com.rm.apogee.ui.screens.FlightScreen
import com.rm.apogee.ui.screens.PlayScreen
import com.rm.apogee.ui.screens.ProgramScreen
import com.rm.apogee.ui.theme.ApogeeTheme
import org.jetbrains.skia.EncodedImageFormat
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/** What a career tries next, on the program, Play and flight screens, to build/career-next-review, and pinned from a controller. */
@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class NextFeatsPictureTest {
    private val fresh = CareerState("me", insight = 10)
    private val midway = CareerState(
        "me", insight = 45, nodes = listOf("tanks", "vacuum", "reentry", "flight", "boats"),
        feats = listOf(Feat.HOP, Feat.STAGING, Feat.SPACE, Feat.ORBIT, Feat.FIRST_FLIGHT).associate { it.id to 0 },
    )
    private val late = CareerState(
        "me", insight = 120, nodes = TechTree.stock.nodes.map { it.id },
        feats = Feat.entries.filter { it != Feat.CLOUD_CITY }.associate { it.id to 0 },
    )

    private fun scene(width: Int, height: Int, density: Float, content: @Composable () -> Unit) =
        ImageComposeScene(width, height, Density(density)) { ApogeeTheme { content() } }

    @Composable
    private fun Flight(hud: HudState) = Box(Modifier.fillMaxSize().background(Color(0xFF35506B))) {
        FlightScreen(
            hud = hud, controlOpacity = 1f, showDebugOverlay = false, leftHandMode = false,
            onThrottleChange = {}, onAttitude = { _, _ -> }, onRoll = {}, onStage = {}, onToggleSas = {},
            onToggleBrakes = {}, onToggleMap = {}, onJoin = {}, onExit = {},
        )
    }

    private fun flying(open: Boolean) = HudState().apply {
        connecting = false
        surfaceReady = true
        ownedCraft = 1
        crewSeats = 1
        chute = "ARMED"
        career = midway
        goal = Feat.PRECISION_LANDING
        if (open) statusOpen = HudState.STATUS_GOAL
    }

    @Test fun pictures() {
        val out = File("../build/career-next-review").apply { mkdirs() }
        val shapes = mapOf(
            "phone" to Triple(2400, 1080, 2.625f), "square" to Triple(1240, 1080, 2.625f),
            "upright" to Triple(1080, 2400, 2.625f), "desktop" to Triple(1920, 1080, 1.25f),
        )
        val screens = mapOf<String, @Composable () -> Unit>(
            "program-new" to { ProgramScreen(fresh, emptyList(), "me", { null }, onClose = {}) },
            "program-midway" to { ProgramScreen(midway, emptyList(), "me", { null }, pinned = Feat.TOUCHDOWN, onClose = {}) },
            "program-late" to { ProgramScreen(late, emptyList(), "me", { null }, onClose = {}) },
            "play" to { PlayScreen({}, career = true, program = midway, pinned = Feat.TOUCHDOWN, worldName = "Career 1") },
            "play-sandbox" to { PlayScreen({}, worldName = "Universe 1") },
            "flight" to { Flight(flying(open = false)) },
            "flight-open" to { Flight(flying(open = true)) },
        )
        for ((shape, size) in shapes) for ((name, content) in screens) {
            val scene = scene(size.first, size.second, size.third, content)
            scene.render()
            scene.render(200_000_000L)
            val image = scene.render(500_000_000L)
            File(out, "career-next-$name-$shape.png").writeBytes(image.encodeToData(EncodedImageFormat.PNG)!!.bytes)
            scene.close()
        }
    }

    @Test fun aControllerPinsAndUnpins() {
        var pinned by mutableStateOf<Feat?>(null)
        val scene = scene(1240, 1080, 2.625f) {
            ProgramScreen(fresh, emptyList(), "me", { null }, pinned = pinned, onPin = { pinned = it }, onClose = {})
        }
        // MenuPad's keys: A is Enter, down is Tab.
        var now = 0L
        fun press(key: Key) {
            scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown))
            scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp))
            repeat(5) { now += 100_000_000L; scene.render(now) }
        }
        scene.render(now)
        // Past Back to the first feat's pin.
        press(Key.Tab); press(Key.Tab); press(Key.Enter)
        assertEquals(Feat.HOP, pinned)
        press(Key.Enter)
        assertEquals(null, pinned)
        scene.close()
    }
}
