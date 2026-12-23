package com.rm.apogee.input

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FlightKeysTest {
    private val rates = listOf(0.0, 1.0, 2.0, 4.0, 10.0)

    private fun warp(action: PadAction, from: Double, allowed: Boolean = true, canPause: Boolean = true) =
        FlightKeys.warpRate(action, from, allowed, canPause, rates)

    @Test
    fun `each key does its one thing, and steering keys are left alone`() {
        val wanted = mapOf(
            "Period" to PadAction.WARP_FASTER, "Comma" to PadAction.WARP_SLOWER, "KeyN" to PadAction.WARP_NORMAL,
            "KeyL" to PadAction.LIGHTS, "Digit1" to PadAction.GROUP_1, "Digit2" to PadAction.GROUP_2, "Digit3" to PadAction.GROUP_3,
            "KeyJ" to PadAction.DOCK, "KeyH" to PadAction.HOOK, "KeyK" to PadAction.WINCH,
            "Space" to PadAction.STAGE, "KeyT" to PadAction.SAS, "KeyB" to PadAction.BRAKES, "KeyG" to PadAction.DEPLOY,
        )
        for ((code, action) in wanted) assertEquals(code, action, FlightKeys.action(code, onFoot = false))
        val steering = listOf("KeyW", "KeyA", "KeyS", "KeyD", "KeyQ", "KeyE", "ArrowUp", "ArrowDown", "ArrowLeft", "ArrowRight", "ShiftLeft", "ControlLeft", "Escape")
        for (code in steering) for (onFoot in listOf(false, true)) assertNull(code, FlightKeys.action(code, onFoot))
    }

    @Test
    fun `on foot the stage, brake and gear keys jump, board and grab`() {
        assertEquals(PadAction.JUMP, FlightKeys.action("Space", onFoot = true))
        assertEquals(PadAction.BOARD, FlightKeys.action("KeyB", onFoot = true))
        assertEquals(PadAction.GRAB, FlightKeys.action("KeyG", onFoot = true))
        assertEquals(PadAction.LIGHTS, FlightKeys.action("KeyL", onFoot = true))
    }

    @Test
    fun `warp steps, stops at either end and goes back to normal`() {
        assertEquals(2.0, warp(PadAction.WARP_FASTER, 1.0)!!, 0.0)
        assertEquals(1.0, warp(PadAction.WARP_FASTER, 0.0)!!, 0.0)
        assertNull(warp(PadAction.WARP_FASTER, 10.0))
        assertEquals(4.0, warp(PadAction.WARP_SLOWER, 10.0)!!, 0.0)
        assertEquals(1.0, warp(PadAction.WARP_NORMAL, 10.0)!!, 0.0)
        assertEquals(1.0, warp(PadAction.WARP_NORMAL, 0.0)!!, 0.0)
        assertNull(warp(PadAction.WARP_NORMAL, 1.0))
    }

    @Test
    fun `no warp where the button isn't shown, and no pause for a guest`() {
        for (action in listOf(PadAction.WARP_FASTER, PadAction.WARP_SLOWER, PadAction.WARP_NORMAL)) {
            assertNull("$action", warp(action, 4.0, allowed = false))
        }
        assertEquals(0.0, warp(PadAction.WARP_SLOWER, 1.0)!!, 0.0)
        assertNull(warp(PadAction.WARP_SLOWER, 1.0, canPause = false))
        assertEquals(1.0, warp(PadAction.WARP_SLOWER, 2.0, canPause = false)!!, 0.0)
    }

    @Test
    fun `an action says which key it's on`() {
        assertEquals("T", FlightKeys.label(PadAction.SAS))
        assertEquals("Space", FlightKeys.label(PadAction.STAGE))
        assertEquals("Shift", FlightKeys.label(PadAction.THROTTLE_UP))
        assertNull(FlightKeys.label(PadAction.CRUISE))
    }
}
