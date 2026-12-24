package com.rm.apogee.desktop

import com.rm.apogee.ApogeeApp
import com.rm.apogee.core.world.PlannedBurn
import com.rm.apogee.game.BurnRow
import com.rm.apogee.game.MapAction
import com.rm.apogee.game.MapPickKind
import com.rm.apogee.game.MapTool
import com.rm.apogee.game.tutorial.Tutorial
import com.rm.apogee.game.tutorial.Tutorials
import com.rm.apogee.input.PadButton
import com.rm.apogee.input.PadState
import com.rm.apogee.ui.screens.AppScreen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Burns planned in the game itself with only a controller, and with only a keyboard. */
class BurnPadTest {
    /** In orbit in [tutorial]'s craft, with the map and the presses that work it. */
    private class Game(val app: ApogeeApp) {
        val hud = app.hudState
        val session get() = app.session!!
        val tool = hud.mapTool
        private val pad = PadState()
        private val tick = app.javaClass.getDeclaredMethod("controlsTick", Long::class.java).apply { isAccessible = true }
        private var now = System.nanoTime()

        /** Frames for this long, as the display would run them. */
        private suspend fun frames(millis: Long) = repeat((millis / 16).toInt().coerceAtLeast(2)) {
            now += 16_000_000L
            session.clock?.let { hud.warpRequested = it.warpRequested }
            tick.invoke(app, now)
            delay(4)
        }

        suspend fun until(what: String, check: () -> Boolean) {
            try { withTimeout(20_000) { while (!check()) { frames(16); delay(10) } } } catch (e: Exception) {
                throw AssertionError("$what: ${tool.open} ${tool.row} ${tool.picked} ${hud.mapSelection} ${burn()}", e)
            }
        }
        fun burn(): PlannedBurn? = session.burnReadout?.burn
        suspend fun hold(button: PadButton, millis: Long) {
            pad.press(button, true); app.pad.update(pad)
            frames(millis)
            pad.press(button, false); app.pad.update(pad)
            frames(60)
        }
        suspend fun tap(vararg buttons: PadButton) { if (buttons.isEmpty()) frames(32); for (b in buttons) hold(b, 60) }
        suspend fun stick(x: Float, y: Float, millis: Long) {
            pad.leftX = x; pad.leftY = y; app.pad.update(pad)
            frames(millis)
            pad.leftX = 0f; pad.leftY = 0f; app.pad.update(pad)
            frames(60)
        }
        suspend fun key(vararg codes: String, millis: Long = 60) {
            for (code in codes) { assertTrue(code, app.key(code, true)); frames(millis); app.key(code, false); frames(60) }
        }
        /** The marker on the path, once there's a path. */
        suspend fun marker(open: suspend () -> Unit) {
            repeat(200) { if (tool.open != MapTool.Open.CARD) { delay(50); open() } }
            assertEquals(MapTool.Open.CARD, tool.open)
        }
        /** Up or down until the card has [action] picked. */
        suspend fun goTo(action: MapAction, down: suspend () -> Unit) {
            repeat(6) { if (hud.mapSelection.actions.getOrNull(tool.picked) == action) return; down() }
            throw AssertionError("no $action in ${hud.mapSelection.actions}")
        }
        suspend fun goTo(row: BurnRow, down: suspend () -> Unit) {
            repeat(8) { if (tool.row == row) return; down() }
            throw AssertionError("no $row")
        }
    }

    private fun play(tutorial: String, run: suspend Game.() -> Unit) = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))
        val app = ApogeeApp(LunaTutorialTest.Host(scope))
        try {
            app.navigateTo(AppScreen.TUTORIALS)
            app.javaClass.getDeclaredMethod("startTutorial", Tutorial::class.java).apply { isAccessible = true }.invoke(app, Tutorials.byId(tutorial)!!)
            val game = Game(app)
            game.until("in orbit") { app.session!!.telemetry.apoapsisAltitude > 50_000.0 && app.session!!.connected }
            // Nothing draws here, so the ground the controls wait for is said to be built.
            app.hudState.surfaceReady = true
            app.hudState.warpAllowed = true
            app.session!!.mapLabels(1240f, 1080f, 2.6f)
            // A menu had the controller until now.
            game.tap()
            game.run()
        } finally {
            app.navigateTo(AppScreen.MENU)
            scope.cancel()
        }
    }

    @Test fun aControllerPlansMovesTunesAndDeletesABurn() = play("to-luna") {
        tap(PadButton.Y)
        assertTrue(hud.mapMode)
        marker { tap(PadButton.R3) }
        until("on the path") { hud.mapSelection.selected?.kind == MapPickKind.PATH }
        val warp = session.clock!!.warpRequested
        val stage = session.telemetry.stage
        val camera = session.mapCamera.view()

        // Along the path by a tap, a hold and the stick, without the time, zoom or view changing.
        fun at() = hud.mapSelection.selected!!.time
        val first = at()
        tap(PadButton.RIGHT); val tapped = at()
        hold(PadButton.RIGHT, 1_200); val held = at()
        assertTrue("$first, $tapped, $held", tapped > first && held - tapped > (tapped - first) * 5)
        stick(-1f, 0f, 400)
        assertTrue(at() < held)
        assertEquals(warp, session.clock!!.warpRequested, 0.0)
        assertEquals(camera, session.mapCamera.view())

        // A shoulder goes to the next mark after it.
        val before = at()
        tap(PadButton.R1)
        assertEquals(MapPickKind.EVENT, hud.mapSelection.selected?.kind)
        assertTrue(at() > before)
        goTo(MapAction.ADD_BURN) { tap(PadButton.DOWN) }
        val planned = at()
        tap(PadButton.A)
        assertEquals(MapTool.Open.BURN, tool.open)
        until("the burn") { burn() != null }
        assertEquals(planned, burn()!!.time, 0.01)

        tap(PadButton.RIGHT)
        until("ten more") { burn()!!.prograde == 10.0 }
        tap(PadButton.L1, PadButton.LEFT)
        until("one less") { burn()!!.prograde == 9.0 }
        tap(PadButton.R1, PadButton.R1, PadButton.RIGHT)
        until("a hundred more") { burn()!!.prograde == 109.0 }
        tap(PadButton.DOWN, PadButton.RIGHT)
        until("normal") { burn()!!.normal == 100.0 }
        tap(PadButton.DOWN); stick(-0.8f, 0f, 200)
        until("radial by the stick") { burn()!!.radial < 0.0 }
        tap(PadButton.DOWN, PadButton.RIGHT)
        until("ten seconds later") { kotlin.math.abs(burn()!!.time - planned - 10.0) < 0.01 }
        until("the server has it too") { focus().burns.firstOrNull()?.time == burn()!!.time }

        goTo(BurnRow.AUTO) { tap(PadButton.DOWN) }
        tap(PadButton.A)
        until("auto") { session.burnReadout?.auto == true }
        tap(PadButton.A)
        until("auto off") { session.burnReadout?.auto == false }

        // B leaves with the burn kept and the map open, then the D-pad and B are the map's again.
        tap(PadButton.B)
        assertFalse(tool.isOpen)
        assertTrue(hud.mapMode && burn() != null)
        tap(PadButton.RIGHT)
        until("time faster") { session.clock!!.warpRequested > warp }
        tap(PadButton.LEFT)
        until("time as it was") { session.clock!!.warpRequested == warp }

        tap(PadButton.R3)
        assertEquals(MapTool.Open.BURN, tool.open)
        goTo(BurnRow.DELETE) { tap(PadButton.DOWN) }
        tap(PadButton.A)
        until("deleted") { burn() == null }
        assertFalse(tool.isOpen)
        assertTrue(hud.mapMode)
        tap(PadButton.B)
        assertFalse(hud.mapMode)
        assertEquals("nothing staged", stage, session.telemetry.stage)
    }

    private fun Game.focus() = session.let { s ->
        val client = s.javaClass.getDeclaredField("client").apply { isAccessible = true }.get(s) as com.rm.apogee.net.GameClient
        client.vessel(client.controlledVessel!!)!!
    }

    private fun com.rm.apogee.game.MapCamera.view() = listOf(rotation.x, rotation.y, rotation.z, rotation.w, distance)

    @Test fun aKeyboardPlansMovesTunesAndDeletesABurn() = play("to-luna") {
        key("KeyM")
        assertTrue(hud.mapMode)
        marker { key("KeyP") }
        until("on the path") { hud.mapSelection.selected?.kind == MapPickKind.PATH }
        val first = hud.mapSelection.selected!!.time
        key("ArrowRight", "KeyD")
        assertTrue(hud.mapSelection.selected!!.time > first)
        goTo(MapAction.ADD_BURN) { key("ArrowDown") }
        key("Enter")
        until("the burn") { burn() != null }
        val planned = burn()!!.time
        key("ArrowRight", "KeyQ", "ArrowLeft")
        until("ten and one less") { burn()!!.prograde == 9.0 }
        goTo(BurnRow.TIME) { key("KeyS") }
        key("KeyE", "ArrowRight")
        until("a minute later") { kotlin.math.abs(burn()!!.time - planned - 60.0) < 0.01 }
        // The keys that steer didn't, nor did the ones that roll.
        for (name in listOf("commandedPitch", "commandedYaw", "commandedRoll")) {
            assertEquals(name, 0f, app.javaClass.getDeclaredField(name).apply { isAccessible = true }.getFloat(app), 0f)
        }
        key("KeyP")
        assertEquals("the marker again, for somewhere else", MapTool.Open.CARD, tool.open)
        goTo(MapAction.MOVE_BURN) { key("ArrowDown") }
        key("Enter")
        assertEquals(MapTool.Open.BURN, tool.open)
        goTo(BurnRow.DELETE) { key("ArrowUp") }
        key("Enter")
        until("deleted") { burn() == null }
        assertFalse(tool.isOpen)
        assertTrue(hud.mapMode)
    }

    @Test fun aControllerFindsWhatToMeetWithoutAiming() = play("rendezvous") {
        tap(PadButton.Y)
        marker { tap(PadButton.R3) }
        repeat(12) { if (hud.mapSelection.selected?.name != "Dock Probe") tap(PadButton.R1) }
        assertEquals("Dock Probe", hud.mapSelection.selected?.name)
        goTo(MapAction.TARGET) { tap(PadButton.DOWN) }
        tap(PadButton.A)
        until("targeted") { MapAction.CLEAR_TARGET in session.mapSelection.actions }
        repeat(12) { if (hud.mapSelection.selected?.name != "Luna") tap(PadButton.R1) }
        assertEquals("Luna", hud.mapSelection.selected?.name)
        tap(PadButton.B)
        assertNull(session.mapSelection.selected)
        tap(PadButton.Y)
        // Held, the camera button turns the navball to the target, and the camera's left alone.
        val mode = session.camera.mode
        hold(PadButton.R3, 2_700)
        assertEquals(com.rm.apogee.core.world.NavFrame.TARGET, session.javaClass.getDeclaredField("localNavFrame").apply { isAccessible = true }.get(session))
        assertEquals(mode, session.camera.mode)
    }

    @Test fun aTouchLeavesTheMapAsItWas() = play("to-luna") {
        tap(PadButton.Y)
        marker { tap(PadButton.R3) }
        app.touched()
        assertFalse(tool.isOpen)
        assertEquals("the card stays for a finger", MapPickKind.PATH, session.mapSelection.selected?.kind)
        // Picked by touch, nothing's been taken over.
        session.dismissMapSelection()
        session.selectMapObject("world:terra")
        until("shown") { hud.mapSelection.selected != null }
        assertFalse(tool.isOpen)
    }

    /** The burn panel open on a burn, on its prograde line. */
    private suspend fun Game.burning() {
        key("KeyM")
        marker { key("KeyP") }
        until("on the path") { hud.mapSelection.selected?.kind == MapPickKind.PATH }
        goTo(MapAction.ADD_BURN) { key("ArrowDown") }
        key("Enter")
        until("the burn") { burn() != null }
        assertEquals(BurnRow.PRO, tool.row)
    }

    /** Whether the burn is left alone for a second, once the readout has caught up. */
    private suspend fun Game.still(what: String) {
        repeat(3) { tap() }; delay(300)
        val was = burn()!!.prograde
        repeat(20) { tap() }
        assertEquals(what, was, burn()!!.prograde, 0.0)
    }

    @Test fun aKeyHeldInTheBurnPanelIsLetGoWithTheKeyboard() = play("to-luna") {
        burning()
        // Chat clicked open with the key still down, which goes on repeating into it and after it.
        app.key("ArrowRight", true); repeat(30) { tap() }
        assertTrue("${burn()!!.prograde}", burn()!!.prograde > 20.0)
        hud.chatOpen = true
        still("chat")
        app.key("ArrowRight", true)
        still("repeating into the chat")
        hud.chatOpen = false
        app.key("ArrowRight", true)
        still("after the chat, never let go")
        app.key("ArrowRight", false)
        val before = burn()!!.prograde
        key("ArrowRight")
        assertEquals("pressed again", before + 10.0, burn()!!.prograde, 1e-9)

        for ((what, change) in listOf<Pair<String, (Boolean) -> Unit>>(
            "a panel" to { open -> hud.programOpen = open }, "the SAS list" to { open -> hud.sasPickerOpen = open },
            "the window" to { open -> if (open) app.releaseKeys() },
        )) {
            app.key("ArrowRight", true); repeat(30) { tap() }
            change(true)
            still(what)
            app.key("ArrowRight", false)
            change(false)
            still("after $what")
            val then = burn()!!.prograde
            key("ArrowRight")
            assertEquals("works again after $what", then + 10.0, burn()!!.prograde, 1e-9)
        }
    }

    @Test fun aControllerPulledOutInTheBurnPanelLetsGo() = play("to-luna") {
        burning()
        val held = PadState().apply { press(PadButton.RIGHT, true) }
        app.pad.update(held); repeat(20) { tap() }
        app.pad.clear()
        still("pulled out")
        held.press(PadButton.RIGHT, false); held.leftX = 1f
        app.pad.update(held); repeat(10) { tap() }
        app.pad.clear()
        still("with its stick over")
    }

    @Test fun aLostCraftClosesTheBurnPanel() = play("to-luna") {
        burning()
        val lost = session.telemetry
        lost.javaClass.getDeclaredField("destroyed").apply { isAccessible = true }.set(lost, "Lost")
        hud.telemetry = lost
        tap()
        assertFalse(tool.isOpen)
    }
}
