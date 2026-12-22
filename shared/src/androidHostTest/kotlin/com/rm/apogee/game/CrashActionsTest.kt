package com.rm.apogee.game

import com.rm.apogee.game.CrashAction.FLY_ANOTHER
import com.rm.apogee.game.CrashAction.LEAVE
import com.rm.apogee.game.CrashAction.LOAD
import com.rm.apogee.game.CrashAction.RESTART
import com.rm.apogee.game.CrashAction.REVERT
import org.junit.Assert.assertEquals
import org.junit.Test

class CrashActionsTest {
    private fun hud(set: HudState.() -> Unit) = CrashAction.of(HudState().apply(set))

    @Test
    fun `a launch in your own world can be reverted or loaded`() {
        assertEquals(listOf(REVERT, LEAVE), hud { canRewind = true; canRevert = true })
        assertEquals(
            listOf(REVERT, LOAD, FLY_ANOTHER, LEAVE),
            hud { canRewind = true; canRevert = true; savePoint = "14:05"; ownedCraft = 2 },
        )
    }

    @Test
    fun `a craft picked up in flight has no launch to revert to`() {
        assertEquals(listOf(LOAD, LEAVE), hud { canRewind = true; savePoint = "14:05" })
        assertEquals(listOf(LEAVE), hud { canRewind = true })
    }

    @Test
    fun `nothing is rewound with others in the game`() {
        assertEquals(
            listOf(FLY_ANOTHER, LEAVE),
            hud { canRewind = false; canRevert = true; savePoint = "14:05"; ownedCraft = 1 },
        )
    }

    @Test
    fun `a tutorial can be started over`() {
        assertEquals(listOf(RESTART, LEAVE), hud { canRestart = true; savePoint = "14:05" })
    }

    @Test
    fun `leaving the world clears them`() {
        val hud = HudState().apply { canRewind = true; canRevert = true; canRestart = true }
        hud.reset()
        assertEquals(listOf(LEAVE), CrashAction.of(hud))
    }
}
