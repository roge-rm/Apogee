package com.rm.apogee.game

import com.rm.apogee.core.career.Program

/**
 * When the Grand Tour's page may open by itself over a flight: the craft down and still for
 * [SETTLED] seconds, and nothing else up. Main thread.
 */
class TourPage {
    private var stillSince = Double.NaN

    /** [now] in seconds, on any steady clock. [grounded], [afloat] and [parked] are the flown craft's. */
    fun opens(hud: HudState, grounded: Boolean, afloat: Boolean, parked: Boolean, now: Double): Boolean {
        val speed = hud.telemetry.surfaceSpeed
        // A platform or a balloon can be asleep in the air.
        val asleep = parked && minOf(hud.telemetry.heightAboveGround, hud.telemetry.altitude) < LOW
        val down = (grounded && speed < Program.REST) || ((afloat || asleep) && speed < DRIFTING)
        if (!down || !hud.nothingUp) { stillSince = Double.NaN; return false }
        if (stillSince.isNaN()) stillSince = now
        return now - stillSince >= SETTLED
    }

    companion object {
        const val SETTLED = 2.0

        /** On water, slower than this is only the sea moving it, in m/s. */
        const val DRIFTING = 3.0

        /** Asleep lower than this over the ground or the sea, a craft is down on it or a deck, in metres. */
        const val LOW = 30.0
    }
}
