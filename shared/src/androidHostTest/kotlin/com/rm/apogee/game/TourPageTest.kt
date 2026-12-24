package com.rm.apogee.game

import com.rm.apogee.core.math.Quat
import com.rm.apogee.core.math.Vec3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** When the Grand Tour's page may open by itself. */
class TourPageTest {
    private fun flying(speed: Double = 0.0, height: Double = 0.0, destroyed: String? = null) = HudState().apply {
        connecting = false
        surfaceReady = true
        telemetry = FlightTelemetry(
            altitude = height, heightAboveGround = height, surfaceSpeed = speed, orbitalSpeed = 0.0, apoapsisAltitude = 0.0,
            periapsisAltitude = 0.0, timeToApoapsis = 0.0, throttle = 0.0, stage = 0, inOrbit = false, craftName = "",
            dynamicPressure = 0.0, rotation = Quat.identity(), up = Vec3.unitY(), prograde = null, destroyed = destroyed,
        )
    }

    private fun opens(hud: HudState, grounded: Boolean = true, afloat: Boolean = false, parked: Boolean = false): Boolean {
        val page = TourPage()
        return (0..50).any { page.opens(hud, grounded, afloat, parked, it * 0.1) }
    }

    @Test
    fun `it opens once the craft is down and still`() {
        val page = TourPage()
        val hud = flying()
        assertFalse(page.opens(hud, true, false, false, 10.0))
        assertFalse(page.opens(hud, true, false, false, 11.9))
        assertTrue(page.opens(hud, true, false, false, 12.1))
        assertFalse("in the air", opens(flying(), grounded = false))
        assertFalse("still rolling", opens(flying(speed = 4.0)))
        assertTrue("rocking on the sea", opens(flying(speed = 1.5), grounded = false, afloat = true))
        assertTrue("asleep on the ground", opens(flying(), grounded = false, parked = true))
        assertFalse("asleep in the air", opens(flying(height = 900.0), grounded = false, parked = true))
        assertFalse("under way", opens(flying(speed = 8.0), grounded = false, afloat = true))
    }

    @Test
    fun `it never opens over anything else`() {
        val busy = mapOf<String, HudState.() -> Unit>(
            "flight menu" to { exitMenuOpen = true },
            "program" to { programOpen = true },
            "logbook" to { logbookOpen = true },
            "craft list" to { craftListOpen = true },
            "warp picker" to { warpPickerOpen = true },
            "goal card" to { statusOpen = HudState.STATUS_GOAL },
            "chat" to { chatOpen = true },
            "map" to { mapMode = true },
            "loading" to { surfaceReady = false },
            "a lost link" to { linkLost = true },
            "a banner" to { banner = HudState.Banner("Feat", "Grand Tour", good = true, id = 1) },
            "warp" to { warpRequested = 5.0 },
            "someone else's craft" to { power = HudState.PowerReadout(1f, 1f, 0f, true, false, com.rm.apogee.core.world.Signal.DIRECT, 0, true, false, passenger = true) },
        )
        for ((name, set) in busy) assertFalse(name, opens(flying().apply(set)))
        assertFalse("the crash card", opens(flying(destroyed = "Hit the ground")))
        assertTrue(opens(flying()))
    }

    @Test
    fun `something opening starts the wait again`() {
        val page = TourPage()
        val hud = flying()
        assertFalse(page.opens(hud, true, false, false, 0.0))
        hud.exitMenuOpen = true
        assertFalse(page.opens(hud, true, false, false, 1.5))
        hud.exitMenuOpen = false
        assertFalse(page.opens(hud, true, false, false, 2.5))
        assertFalse(page.opens(hud, true, false, false, 4.4))
        assertTrue(page.opens(hud, true, false, false, 4.6))
    }

    @Test
    fun `back closes it before the Program under it`() {
        val hud = flying().apply { programOpen = true; tourOpen = true }
        assertTrue(hud.closePanel())
        assertEquals(false to true, hud.tourOpen to hud.programOpen)
        assertTrue(hud.closePanel())
        assertFalse(hud.panelOpen)
        hud.tourOpen = true
        assertTrue(hud.panelOpen)
        hud.reset()
        assertFalse(hud.panelOpen)
    }
}
