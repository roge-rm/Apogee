package com.rm.apogee.input

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeldKeyTest {
    private val key = HeldKey()
    private val hold = PadInput.HOLD_NANOS

    @Test
    fun `let go quickly is a tap`() {
        assertTrue(key.press(0L))
        assertFalse(key.held(hold / 2))
        assertTrue(key.release())
        assertFalse("not held once it's up", key.held(hold * 2))
    }

    @Test
    fun `held works once, however long and however it repeats, and isn't a tap`() {
        key.press(0L)
        assertFalse("the keyboard repeating", key.press(hold / 2))
        assertTrue(key.held(hold))
        assertFalse(key.held(hold * 2))
        assertFalse(key.press(hold * 2))
        assertFalse(key.release())
        assertTrue("ready again", key.press(hold * 3))
    }

    @Test
    fun `losing the keyboard isn't a tap`() {
        key.press(0L)
        key.clear()
        assertFalse(key.held(hold * 2))
        assertFalse(key.release())
    }
}
