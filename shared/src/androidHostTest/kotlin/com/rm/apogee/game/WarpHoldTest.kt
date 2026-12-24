package com.rm.apogee.game

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Stopping the world while the graphics are gone, whatever the last snapshot says. */
class WarpHoldTest {
    @Test
    fun `lost twice in a row stops it both times and starts it again`() {
        val hold = WarpHold()
        repeat(2) {
            assertTrue(hold.hold())
            assertFalse("already stopped", hold.hold())
            assertTrue(hold.release())
        }
        assertFalse("nothing to start", hold.release())
    }

    @Test
    fun `a pause of the player's own is left alone`() {
        val hold = WarpHold()
        hold.asked(0.0)
        repeat(2) {
            assertFalse(hold.hold())
            assertFalse(hold.release())
        }
        hold.asked(1.0)
        assertTrue(hold.hold())
        hold.asked(0.0)
        assertFalse("paused while the graphics were gone", hold.release())
    }
}
