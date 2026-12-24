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
import com.rm.apogee.ui.screens.AppScreen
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

    /** Hop, Staging and Space done, with nothing unlocked. */
    private val first = CareerState("me", insight = 32, feats = listOf(Feat.HOP, Feat.STAGING, Feat.SPACE).associate { it.id to 0 })

    /** The one unlock in the list, on the program and Play screens and opened, to the debug folder. */
    @Test fun unlockPictures() {
        val out = File("/srv/downloads/temp/debug/apogee").apply { mkdirs() }
        for ((shape, width) in listOf("phone" to 2400, "square" to 1240)) {
            for ((name, content) in mapOf<String, @Composable () -> Unit>(
                "program" to { ProgramScreen(first, emptyList(), "me", { null }, onClose = {}) },
                "play" to { PlayScreen({}, career = true, program = first, worldName = "Career 1") },
                "open" to { ProgramScreen(first, emptyList(), "me", { null }, onClose = {}, startAt = "balloons") },
            )) {
                val scene = scene(width, 1080, 2.625f, content)
                for (k in 0..15) scene.render(k * 100_000_000L)
                File(out, "career-unlock-$name-$shape.png").writeBytes(scene.render(1_600_000_000L).encodeToData(EncodedImageFormat.PNG)!!.bytes)
                scene.close()
            }
        }
    }

    @Test fun aControllerOpensTheUnlockAndBuysIt() {
        var bought: String? = null
        val scene = scene(1240, 1080, 2.625f) {
            // On another tab, which the unlock leaves for the tree.
            ProgramScreen(first, emptyList(), "me", { bought = it; null }, onClose = {}, startTab = 1)
        }
        var now = 0L
        fun press(key: Key) {
            scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown))
            scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp))
            repeat(8) { now += 100_000_000L; scene.render(now) }
        }
        scene.render(now)
        // Past Back to the unlock, the first line that can be pressed, and there on its button.
        press(Key.Tab); press(Key.Tab); press(Key.Enter)
        assertEquals(null, bought)
        press(Key.Enter)
        assertEquals("balloons", bought)
        scene.close()
    }

    @Test fun thePlayScreenOpensTheProgramAtTheUnlock() {
        var opened: String? = null
        var went: AppScreen? = null
        val scene = scene(1240, 1080, 2.625f) { PlayScreen({ went = it }, career = true, program = first, onUnlock = { opened = it }) }
        var now = 0L
        scene.render(now)
        repeat(6) {
            if (opened != null || went != null) return@repeat
            scene.sendKeyEvent(KeyEvent(Key.Tab, KeyEventType.KeyDown)); scene.sendKeyEvent(KeyEvent(Key.Tab, KeyEventType.KeyUp))
            repeat(5) { now += 100_000_000L; scene.render(now) }
            // The card is first, then the line in it.
            if (it >= 3) { scene.sendKeyEvent(KeyEvent(Key.Enter, KeyEventType.KeyDown)); scene.sendKeyEvent(KeyEvent(Key.Enter, KeyEventType.KeyUp)) }
        }
        assertEquals("balloons", opened)
        scene.close()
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
