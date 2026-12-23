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
import com.rm.apogee.core.world.SasMode
import com.rm.apogee.game.FlightTelemetry
import com.rm.apogee.game.GameSession
import com.rm.apogee.game.HudState
import com.rm.apogee.input.MenuPad
import com.rm.apogee.input.PadAction
import com.rm.apogee.input.PadButton
import com.rm.apogee.input.PadConfig
import com.rm.apogee.input.PadInput
import com.rm.apogee.input.PadLayer
import com.rm.apogee.input.PadMode
import com.rm.apogee.input.PadState
import com.rm.apogee.input.PadTarget
import com.rm.apogee.ui.screens.FlightScreen
import com.rm.apogee.ui.theme.ApogeeTheme
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The list of what SAS holds, worked from a keyboard and from a controller. */
@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class SasPickerTest {
    private val picked = ArrayList<Any>()
    private val hud = HudState().apply {
        connecting = false
        surfaceReady = true
        ownedCraft = 1
        sasEnabled = true
        telemetry = FlightTelemetry(
            altitude = 100_000.0, heightAboveGround = 100_000.0, surfaceSpeed = 2_000.0, orbitalSpeed = 2_280.0, apoapsisAltitude = 140_000.0,
            periapsisAltitude = 100_000.0, timeToApoapsis = 900.0, throttle = 0.0, stage = 1, inOrbit = true, craftName = "Moonshot",
            dynamicPressure = 0.0, rotation = FlightTelemetry.EMPTY.rotation, up = FlightTelemetry.EMPTY.up, prograde = null, sasMode = SasMode.HOLD,
        )
    }
    private val scene = ImageComposeScene(1240, 1080, Density(2.625f)) {
        ApogeeTheme {
            Box(Modifier.fillMaxSize().background(Color(0xFF35506B))) {
                FlightScreen(
                    hud = hud, controlOpacity = 1f, showDebugOverlay = false, leftHandMode = false,
                    onThrottleChange = {}, onAttitude = { _, _ -> }, onRoll = {}, onStage = {}, onToggleSas = {},
                    onToggleBrakes = {}, onToggleMap = {}, onJoin = {}, onExit = {},
                    onSasMode = { picked += it },
                    targetChoices = { listOf(GameSession.TargetChoice(-10L, "Luna", 1.1e7), GameSession.TargetChoice(-11L, "Rubra", 8e10)) },
                    onTarget = { picked += it },
                )
            }
        }
    }
    private var now = 0L

    @After fun close() = scene.close()

    private fun settle() = repeat(4) {
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        now += 100_000_000L; scene.render(now); Thread.sleep(20)
    }

    private fun key(key: Key, shift: Boolean = false) {
        for (type in listOf(KeyEventType.KeyDown, KeyEventType.KeyUp)) scene.sendKeyEvent(KeyEvent(key, type, isShiftPressed = shift))
        settle()
    }

    private fun open() {
        settle()
        hud.sasPickerOpen = true
        settle()
    }

    @Test fun theArrowsMoveEnterPicksAndEscCloses() {
        hud.keyboardFirst = true
        open()
        // From Hold, down to Prograde and right to Retrograde.
        key(Key.DirectionDown)
        key(Key.DirectionLeft)
        key(Key.DirectionRight)
        key(Key.Enter)
        assertEquals(listOf<Any>(SasMode.RETROGRADE), picked)
        assertFalse("closed by a pick", hud.sasPickerOpen)

        picked.clear()
        open()
        key(Key.Enter)
        assertEquals("starts on what it's holding", listOf<Any>(SasMode.HOLD), picked)

        picked.clear()
        open()
        // Target and Anti-target can't be picked with nothing targeted, so the worlds come next.
        repeat(4) { key(Key.DirectionDown) }
        key(Key.DirectionDown)
        key(Key.Enter)
        assertEquals(1, picked.size)
        assertTrue("a world: $picked", picked.single() is Long)

        picked.clear()
        open()
        key(Key.Escape)
        assertFalse(hud.sasPickerOpen)
        assertTrue(picked.isEmpty())
    }

    /** Held X opens it, the D-pad and A pick from it, and the A that picked doesn't stage. */
    @Test fun aHeldSasButtonOpensItAndTheDpadWorksIt() {
        settle()
        val acted = ArrayList<PadAction>()
        val target = object : PadTarget {
            override fun steer(pitch: Float, yaw: Float) {}
            override fun roll(roll: Float) {}
            override fun look(yaw: Double, pitch: Double) {}
            override fun zoom(factor: Float) {}
            override val throttle = 0f
            override fun setThrottle(value: Float) {}
            override fun act(action: PadAction) { acted += action; if (action == PadAction.SAS_LIST) hud.sasPickerOpen = true }
            override fun used() { hud.padActive = true }
        }
        val pad = PadInput { PadConfig() }
        val menus = MenuPad { key, shift ->
            when (key) {
                "Tab" -> key(Key.Tab, shift)
                "Enter" -> key(Key.Enter)
                "Escape" -> hud.closePanel()
                else -> key(if (key == "ArrowLeft") Key.DirectionLeft else Key.DirectionRight)
            }
            true
        }
        val state = PadState()
        var millis = 0.0
        fun frames(count: Int = 1) = repeat(count) {
            millis += 100.0
            pad.update(state)
            if (hud.panelOpen) menus.update(state, millis) else menus.idle(state)
            pad.tick((millis * 1e6).toLong(), if (hud.panelOpen) PadMode.MENU else PadMode.FLIGHT, PadLayer.FLYING, target)
        }
        fun tap(button: PadButton) { state.press(button, true); frames(); state.press(button, false); frames() }
        frames()
        tap(PadButton.X)
        assertEquals("a tap is still SAS on or off", listOf(PadAction.SAS), acted)
        assertFalse(hud.sasPickerOpen)
        acted.clear()
        state.press(PadButton.X, true)
        frames(8)
        assertTrue(hud.sasPickerOpen)
        settle()
        state.press(PadButton.X, false)
        frames()
        assertEquals("letting go does nothing more", listOf(PadAction.SAS_LIST), acted)
        tap(PadButton.DOWN)
        tap(PadButton.RIGHT)
        state.press(PadButton.A, true)
        frames(8)
        assertEquals(listOf<Any>(SasMode.RETROGRADE), picked)
        assertFalse(hud.sasPickerOpen)
        state.press(PadButton.A, false)
        frames()
        assertEquals("the A that picked doesn't stage", listOf(PadAction.SAS_LIST), acted)

        // B backs out, and doesn't work the brakes.
        state.press(PadButton.X, true); frames(8); state.press(PadButton.X, false); frames()
        settle()
        acted.clear()
        tap(PadButton.B)
        assertFalse(hud.sasPickerOpen)
        assertTrue("$acted", acted.isEmpty())
        assertEquals(1, picked.size)
    }
}
