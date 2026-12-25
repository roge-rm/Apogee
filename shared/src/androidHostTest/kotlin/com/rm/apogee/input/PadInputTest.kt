package com.rm.apogee.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PadBindingsTest {

    @Test
    fun `the Retroid layout gives every button and stick something to do, flying, on foot and on the map`() {
        val bindings = PadBindings.RETROID_MINI
        for (layer in PadLayer.entries) {
            for (button in PadButton.entries) {
                assertTrue("$layer $button", bindings.action(layer, button) != PadAction.NONE)
            }
            // On the map both sticks turn the view.
            assertEquals(if (layer == PadLayer.MAP) StickUse.LOOK else StickUse.STEER, bindings.stick(layer, PadStick.LEFT))
            assertEquals(StickUse.LOOK, bindings.stick(layer, PadStick.RIGHT))
        }
        assertEquals(PadAction.MAP_PICK, bindings.action(PadLayer.MAP, PadButton.A))
        assertEquals(PadAction.MAP_FOCUS, bindings.action(PadLayer.MAP, PadButton.X))
        assertEquals(PadAction.STAGE, bindings.action(PadLayer.FLYING, PadButton.A))
        assertEquals(PadAction.JUMP, bindings.action(PadLayer.ON_FOOT, PadButton.A))
        // On foot the triggers swim up and down, since there's no throttle to work.
        assertEquals(PadAction.SWIM_UP, bindings.action(PadLayer.ON_FOOT, PadButton.R2))
        assertEquals(PadAction.SWIM_DOWN, bindings.action(PadLayer.ON_FOOT, PadButton.L2))
    }

    @Test
    fun `a layout comes back the same after being saved`() {
        val changed = PadBindings.RETROID_MINI
            .with(PadLayer.FLYING, PadButton.B, PadAction.THROTTLE_CUT)
            .with(PadLayer.ON_FOOT, PadStick.RIGHT, StickUse.NOTHING)
        val read = PadBindings.parse(changed.format())
        assertEquals(changed, read)
        assertEquals(PadAction.THROTTLE_CUT, read.action(PadLayer.FLYING, PadButton.B))
        assertEquals(StickUse.NOTHING, read.stick(PadLayer.ON_FOOT, PadStick.RIGHT))
    }

    @Test
    fun `anything missing or unknown in a saved layout falls back to the default`() {
        val read = PadBindings.parse("f.b=no-such-thing;f.q=stage;x.a=map;f.y=flaps;garbage")
        assertEquals(PadAction.BRAKES, read.action(PadLayer.FLYING, PadButton.B))
        assertEquals(PadAction.FLAPS, read.action(PadLayer.FLYING, PadButton.Y))
        assertEquals(PadAction.STAGE, read.action(PadLayer.FLYING, PadButton.A))
        assertEquals(PadBindings.RETROID_MINI, PadBindings.parse(""))
        // Saved with the camera on the map, where it did nothing.
        assertEquals(PadAction.MAP_BURN, PadBindings.parse("m.r3=camera;f.r3=camera").action(PadLayer.MAP, PadButton.R3))
        assertEquals(PadAction.CAMERA_MODE, PadBindings.parse("m.r3=camera;f.r3=camera").action(PadLayer.FLYING, PadButton.R3))
    }
}

class PadInputTest {

    /** Everything the controller asked for, in order. */
    private class Target : PadTarget {
        val steers = ArrayList<Pair<Float, Float>>()
        val rolls = ArrayList<Float>()
        val actions = ArrayList<PadAction>()
        val zooms = ArrayList<Float>()
        var looked = 0.0 to 0.0
        var holds = ArrayList<Float>()
        var level = 0f
        override val throttle: Float get() = level
        override fun steer(pitch: Float, yaw: Float) { steers += pitch to yaw }
        override fun roll(roll: Float) { rolls += roll }
        override fun look(yaw: Double, pitch: Double) { looked = looked.first + yaw to looked.second + pitch }
        override fun zoom(factor: Float) { zooms += factor }
        override fun setThrottle(value: Float) { level = value }
        override fun act(action: PadAction) { actions += action }
        override fun stageHold(fraction: Float) { holds += fraction }
    }

    private var config = PadConfig()
    private val input = PadInput { config }
    private val target = Target()
    private val state = PadState()
    private var now = 1_000_000_000L

    private fun frame(mode: PadMode = PadMode.FLIGHT, layer: PadLayer = PadLayer.FLYING, millis: Long = 16) {
        now += millis * 1_000_000L
        input.tick(now, mode, layer, target)
    }

    /** What a panel on the map was given. */
    private class Panel(override var open: Boolean = false) : PadPanel {
        val keys = ArrayList<com.rm.apogee.game.MapKey>()
        var leaned = 0f
        override fun press(key: com.rm.apogee.game.MapKey) { keys += key }
        override fun release(key: com.rm.apogee.game.MapKey) {}
        override fun tick(dt: Double, x: Float, y: Float) { leaned = x }
    }

    @Test
    fun `a panel on the map has its buttons to itself, and the rest still work the map`() {
        val panel = Panel(open = true)
        fun map(millis: Long = 16) { now += millis * 1_000_000L; input.tick(now, PadMode.FLIGHT, PadLayer.MAP, target, panel) }
        map()
        for (button in PadInput.PANEL_KEYS.keys) { press(button, true); map(); map(); press(button, false); map() }
        assertEquals(PadInput.PANEL_KEYS.values.toList(), panel.keys)
        assertEquals("nothing else happened", emptyList<PadAction>(), target.actions)
        assertTrue(target.zooms.isEmpty() && target.rolls.isEmpty())
        // The left stick is the panel's, and the right one still turns the view.
        state.leftX = 1f; input.update(state); map()
        assertEquals(1f, panel.leaned, 0.01f)
        assertEquals(0.0, target.looked.first, 0.0)
        state.leftX = 0f; state.rightX = 1f; input.update(state); map()
        assertTrue(target.looked.first > 0.0)
        state.rightX = 0f
        press(PadButton.R2, true); map(); press(PadButton.R2, false)
        assertTrue(target.zooms.isNotEmpty())
        press(PadButton.X, true); map(); press(PadButton.X, false)
        assertEquals(listOf(PadAction.MAP_FOCUS), target.actions)
    }

    @Test
    fun `a button held as the panel closes does nothing more till it's let go`() {
        val panel = Panel(open = true)
        fun map() { now += 16_000_000L; input.tick(now, PadMode.FLIGHT, PadLayer.MAP, target, panel) }
        map()
        press(PadButton.L1, true); map()
        panel.open = false
        map(); map()
        assertTrue(target.rolls.isEmpty())
        press(PadButton.L1, false); map()
        press(PadButton.L1, true); map()
        assertEquals(listOf(-1f), target.rolls)
        // One down before it opens isn't a press in it.
        panel.open = true
        panel.keys.clear()
        map()
        assertTrue(panel.keys.isEmpty())
        assertEquals("and it stops what it was doing", 0f, target.rolls.last(), 0f)
    }

    @Test
    fun `the camera button changes the camera let go of, and the navball held`() {
        frame()
        press(PadButton.R3, true); frame(); press(PadButton.R3, false); frame()
        assertEquals(listOf(PadAction.CAMERA_MODE), target.actions)
        target.actions.clear()
        press(PadButton.R3, true); frame()
        repeat(100) { frame() }
        press(PadButton.R3, false); frame()
        assertEquals("on to the next while it's held", listOf(PadAction.NAV_FRAME, PadAction.NAV_FRAME), target.actions)
    }

    private fun press(button: PadButton, down: Boolean) {
        state.press(button, down)
        input.update(state)
    }

    @Test
    fun `a stick inside the dead zone steers nothing, and past it steers once per change`() {
        frame()
        state.leftX = 0.1f; state.leftY = -0.05f
        input.update(state)
        frame()
        assertTrue(target.steers.isEmpty())
        state.leftX = 0f; state.leftY = -1f
        input.update(state)
        frame(); frame(); frame()
        assertEquals(listOf(1f to 0f), target.steers)
        state.leftY = 0f
        input.update(state)
        frame()
        assertEquals(0f to 0f, target.steers.last())
    }

    @Test
    fun `R2 held all the way opens the throttle end to end in a second and a half`() {
        frame()
        state[PadButton.R2] = 1f
        input.update(state)
        repeat(15) { frame(millis = 100) }
        assertEquals(1f, target.throttle, 1e-3f)
        state[PadButton.R2] = 0f
        state[PadButton.L2] = 0.5f
        input.update(state)
        repeat(15) { frame(millis = 100) }
        assertEquals(0.5f, target.throttle, 1e-3f)
    }

    @Test
    fun `Select tapped works the gear, and held switches the lights`() {
        frame()
        press(PadButton.SELECT, true)
        frame()
        press(PadButton.SELECT, false)
        frame()
        assertEquals(listOf(PadAction.DEPLOY), target.actions)
        target.actions.clear()
        press(PadButton.SELECT, true)
        repeat(8) { frame(millis = 100) }
        press(PadButton.SELECT, false)
        frame()
        assertEquals(listOf(PadAction.LIGHTS), target.actions)
    }

    @Test
    fun `X tapped is SAS, and held is its list`() {
        frame()
        press(PadButton.X, true)
        frame()
        press(PadButton.X, false)
        frame()
        assertEquals(listOf(PadAction.SAS), target.actions)
        target.actions.clear()
        press(PadButton.X, true)
        repeat(8) { frame(millis = 100) }
        press(PadButton.X, false)
        frame()
        assertEquals(listOf(PadAction.SAS_LIST), target.actions)
    }

    @Test
    fun `the press that closes a menu does nothing in flight`() {
        config = config.copy(holdToStage = false)
        frame()
        frame(PadMode.MENU)
        press(PadButton.A, true)
        frame()
        frame()
        assertTrue(target.actions.isEmpty())
        press(PadButton.A, false)
        press(PadButton.A, true)
        frame()
        assertEquals(listOf(PadAction.STAGE), target.actions)
    }

    /** The craft has the controller, or with [menu] a card does. */
    private var menu = false
    private val owned = PadInput({ if (menu) PadMode.MENU else PadMode.FLIGHT }) { config }

    private fun ownedFrame(layer: PadLayer = PadLayer.FLYING, millis: Long = 100) {
        now += millis * 1_000_000L
        owned.tick(now, if (menu) PadMode.MENU else PadMode.FLIGHT, layer, target)
    }

    private fun hold(button: PadButton, amount: Float) { state[button] = amount; owned.update(state) }

    @Test
    fun `a button held from flight does nothing on a card till it's let go and pressed again`() {
        for (button in PadButton.entries) for (framed in listOf(true, false)) {
            menu = false; ownedFrame()
            hold(button, 1f)
            // The card can come up before the next frame.
            if (framed) ownedFrame()
            menu = true
            assertEquals("$button", false, owned.forMenus(button))
            ownedFrame()
            // A repeat.
            owned.update(state)
            assertEquals("$button", false, owned.forMenus(button))
            hold(button, 0f)
            assertEquals("$button let go", false, owned.forMenus(button))
            hold(button, 1f)
            assertEquals("$button again", true, owned.forMenus(button))
            hold(button, 0f)
        }
    }

    @Test
    fun `a button held from a menu does nothing in flight till it's let go and pressed again`() {
        config = config.copy(holdToStage = false)
        for (layer in PadLayer.entries) for (button in PadButton.entries) for (framed in listOf(true, false)) {
            menu = true; ownedFrame(layer)
            hold(button, 1f)
            if (framed) ownedFrame(layer)
            menu = false
            target.actions.clear(); target.zooms.clear(); target.rolls.clear(); target.level = 0.5f
            repeat(12) { ownedFrame(layer) }
            hold(button, 0f)
            ownedFrame(layer)
            val name = "$layer $button"
            assertEquals(name, emptyList<PadAction>(), target.actions)
            assertTrue(name, target.zooms.isEmpty() && target.rolls.isEmpty() && target.level == 0.5f)
            hold(button, 1f); repeat(2) { ownedFrame(layer) }
            hold(button, 0f); ownedFrame(layer)
            assertTrue("$name again", target.actions.isNotEmpty() || target.zooms.isNotEmpty() || target.rolls.isNotEmpty() || target.level != 0.5f)
        }
    }

    @Test
    fun `a trigger held a little from a menu leaves the throttle alone`() {
        menu = true; ownedFrame()
        hold(PadButton.R2, 0.3f); ownedFrame()
        menu = false; repeat(5) { ownedFrame() }
        assertEquals(0f, target.throttle, 0f)
    }

    @Test
    fun `a stick held from a menu steers as it closes`() {
        menu = true; ownedFrame()
        state.leftX = 1f; owned.update(state); ownedFrame()
        menu = false; ownedFrame()
        assertEquals(listOf(0f to 1f), target.steers)
    }

    @Test
    fun `a pulled controller's buttons are forgotten`() {
        ownedFrame()
        hold(PadButton.A, 1f); ownedFrame()
        menu = true; ownedFrame()
        owned.clear()
        assertEquals(false, owned.forMenus(PadButton.A))
        owned.update(state)
        assertEquals("pressed on the card", true, owned.forMenus(PadButton.A))
    }

    @Test
    fun `the screens get a stick held from flight, and not the D-pad or a button`() {
        val typed = ArrayList<String>()
        val menus = MenuPad { key, _ -> typed += key; true }
        var time = 0.0
        fun poll() { time += 500.0; owned.update(state); if (menu) menus.update(state, time, owned::forMenus) else menus.idle(state); ownedFrame() }
        for (button in listOf(PadButton.UP, PadButton.LEFT, PadButton.A, PadButton.B)) {
            menu = false; poll()
            state.press(button, true); poll()
            menu = true
            repeat(3) { poll() }
            state.press(button, false); poll()
            assertEquals("$button", emptyList<String>(), typed)
            state.press(button, true); poll()
            assertEquals("$button again", 1, typed.size)
            state.press(button, false); poll()
            typed.clear()
        }
        menu = false; poll()
        state.leftY = 1f; poll()
        menu = true; poll()
        assertEquals(listOf("Tab"), typed)
    }

    @Test
    fun `A has to be held a moment to stage, and a tap doesn't`() {
        frame()
        press(PadButton.A, true)
        frame()
        press(PadButton.A, false)
        frame(millis = 400)
        assertTrue(target.actions.isEmpty())

        press(PadButton.A, true)
        frame()
        frame(millis = 150)
        assertTrue(target.actions.isEmpty())
        assertTrue(target.holds.last() > 0.4f)
        frame(millis = 200)
        assertEquals(listOf(PadAction.STAGE), target.actions)
        frame(millis = 500)
        assertEquals("only once for one hold", 1, target.actions.size)
        assertEquals(0f, target.holds.last())
    }

    @Test
    fun `without the hold, A stages as it goes down`() {
        config = config.copy(holdToStage = false)
        frame()
        press(PadButton.A, true)
        press(PadButton.A, false)
        frame()
        assertEquals(listOf(PadAction.STAGE), target.actions)
    }

    @Test
    fun `a press happens once, even if it's let go before the frame`() {
        frame()
        press(PadButton.X, true)
        frame(); frame(); frame()
        press(PadButton.X, false)
        press(PadButton.Y, true)
        press(PadButton.Y, false)
        frame()
        // SAS waits for the button to come up, as holding it opens its list.
        assertEquals(setOf(PadAction.SAS, PadAction.MAP), target.actions.toSet())
        assertEquals(2, target.actions.size)
    }

    @Test
    fun `on foot the same buttons jump, grab and board`() {
        frame(layer = PadLayer.ON_FOOT)
        press(PadButton.A, true)
        press(PadButton.B, true)
        press(PadButton.X, true)
        frame(layer = PadLayer.ON_FOOT)
        assertEquals(listOf(PadAction.JUMP, PadAction.GRAB, PadAction.BOARD), target.actions)
    }

    @Test
    fun `nothing reaches the craft while a menu has the controller, and the stick lets go`() {
        frame()
        state.leftX = 1f
        input.update(state)
        frame()
        assertEquals(1, target.steers.size)
        press(PadButton.X, true)
        frame(PadMode.MENU)
        assertEquals(0f to 0f, target.steers.last())
        assertTrue(target.actions.isEmpty())
        // Still held when the menu closes: not a new press.
        frame()
        assertTrue(target.actions.isEmpty())
    }

    @Test
    fun `the shoulders roll and the D-pad zooms while they're held`() {
        frame()
        press(PadButton.R1, true)
        press(PadButton.UP, true)
        frame()
        assertEquals(listOf(1f), target.rolls)
        assertTrue(target.zooms.single() > 1f)
        press(PadButton.R1, false)
        frame()
        assertEquals(listOf(1f, 0f), target.rolls)
    }

    @Test
    fun `the look stick turns the camera, the other way up when inverted`() {
        frame()
        state.rightX = 1f; state.rightY = -1f
        input.update(state)
        frame(millis = 100)
        val (yaw, pitch) = target.looked
        assertTrue(yaw > 0.0 && pitch > 0.0)
        config = config.copy(invertLook = true)
        target.looked = 0.0 to 0.0
        frame(millis = 100)
        assertTrue(target.looked.second < 0.0)
    }

    @Test
    fun `time warp steps through the rates and stops at either end`() {
        val rates = listOf(0.0, 1.0, 2.0, 4.0, 10.0)
        assertEquals(2.0, PadInput.warpStep(1.0, true, rates)!!, 0.0)
        assertEquals(0.0, PadInput.warpStep(1.0, false, rates)!!, 0.0)
        assertNull(PadInput.warpStep(10.0, true, rates))
        assertNull(PadInput.warpStep(0.0, false, rates))
        assertEquals(10.0, PadInput.warpStep(5.0, true, rates)!!, 0.0)
    }

    @Test
    fun `the last button pressed is kept for the settings page`() {
        press(PadButton.R3, true)
        assertEquals(PadButton.R3, input.lastPressed)
        assertEquals(1, input.presses)
    }
}
