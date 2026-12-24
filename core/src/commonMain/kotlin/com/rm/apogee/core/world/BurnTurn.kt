package com.rm.apogee.core.world

import com.rm.apogee.core.craft.Vessel
import com.rm.apogee.core.math.Math
import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.part.Engine
import com.rm.apogee.core.part.Rcs
import kotlin.math.acos
import kotlin.math.sqrt

/**
 * How long before a burn a craft has to leave warp, to turn onto it by SAS before it starts. Keeps
 * scratch space, so each world has its own.
 */
class BurnTurn {
    private val forward = Vec3()
    private val axis = Vec3()
    private val local = Vec3()
    private val centre = Vec3()
    private val arm = Vec3()
    private val offset = Vec3()

    /**
     * Seconds before a burn along [toward] (any length, world axes) to leave warp: [Burns.WINDOW],
     * or longer for [vessel] to turn onto it from where it points, up to [MOST]. [rcs] counts its
     * thruster blocks. Gimbals don't turn it until the engine's lit.
     */
    fun lead(vessel: Vessel, toward: Vec3, rcs: Boolean): Double {
        val seconds = seconds(vessel, toward, rcs)
        return if (seconds.isNaN()) Burns.WINDOW else (seconds * MARGIN + SETTLE).coerceIn(Burns.WINDOW, MOST)
    }

    /** Seconds SAS takes to turn [vessel] onto [toward], stopping any spin first. +inf with nothing to turn it, NaN with no direction. */
    fun seconds(vessel: Vessel, toward: Vec3, rcs: Boolean): Double {
        val size = toward.length
        if (!(size > 1e-9)) return Double.NaN
        vessel.forward(forward)
        val angle = acos(((forward dot toward) / size).coerceIn(-1.0, 1.0))
        axis.setTo(forward).crossInPlace(toward)
        if (axis.lengthSq < 1e-12 * size * size) {
            // Dead on or dead away, any way round will do.
            axis.setTo(forward).crossInPlace(if (kotlin.math.abs(forward.x) < 0.9) UNIT_X else UNIT_Y)
        }
        axis.normalizeInPlace()
        val spin = torqueAbout(vessel, rcs) * vessel.body.inverseInertiaAbout(axis)
        val turning = vessel.body.angularVelocity.length
        if (spin <= 1e-9) return if (angle < 0.02 && turning < TURNING) 0.0 else Double.POSITIVE_INFINITY
        // SAS spins up at full command to the rate it can brake at half of it, then follows that down.
        return 3.0 * sqrt(angle / (1.5 * spin)) + turning / spin
    }

    /**
     * The angle SAS can turn [vessel]'s nose through and stop in [seconds], in radians. [throttle]
     * counts its lit engines' gimbals at that throttle, in air at [pressure] atmospheres.
     */
    fun within(vessel: Vessel, seconds: Double, rcs: Boolean, throttle: Double = 0.0, pressure: Double = 0.0): Double {
        vessel.forward(forward)
        axis.setTo(forward).crossInPlace(if (kotlin.math.abs(forward.x) < 0.9) UNIT_X else UNIT_Y).normalizeInPlace()
        val spin = (torqueAbout(vessel, rcs) + gimbalTorque(vessel, throttle, pressure)) * vessel.body.inverseInertiaAbout(axis)
        return 1.5 * spin * (seconds / 3.0) * (seconds / 3.0)
    }

    /** What its wheels and thruster blocks turn [vessel] with about [axis], N m. */
    private fun torqueAbout(vessel: Vessel, rcs: Boolean): Double {
        vessel.body.orientation.inverseRotate(axis, local)
        vessel.centerOfMass(centre)
        var torque = 0.0
        for (i in vessel.defs.indices) {
            if (vessel.isBroken(i)) continue
            if (vessel.powered) torque += vessel.defs[i].module<com.rm.apogee.core.part.Command>()?.reactionTorque ?: 0.0
            val block = (if (rcs) vessel.defs[i].module<Rcs>() else null) ?: continue
            if (vessel.amountInGroupOf(i, block.propellant) <= 0.0) continue
            offset.setTo(local).crossInPlace(arm.setTo(vessel.design.parts[i].position).subInPlace(centre))
            torque += block.thrust * offset.length
        }
        return torque
    }

    /** What its lit engines' gimbals turn [vessel] with, end over end, at [throttle], N m. */
    private fun gimbalTorque(vessel: Vessel, throttle: Double, pressure: Double): Double {
        if (throttle <= 0.0) return 0.0
        vessel.centerOfMass(centre)
        var torque = 0.0
        for (i in vessel.activeEngines()) {
            val engine = vessel.defs[i].module<Engine>() ?: continue
            if (engine.gimbalRange <= 0.0 || engine.solid || vessel.isBroken(i) || vessel.amountInGroupOf(i, engine.propellant) <= 0.0) continue
            val thrust = (engine.thrustVacuum + (engine.thrustSeaLevel - engine.thrustVacuum) * pressure) * throttle
            val lever = kotlin.math.abs(arm.setTo(vessel.design.parts[i].position).subInPlace(centre) dot engine.thrustDirection)
            torque += thrust * kotlin.math.sin(Math.toRadians(engine.gimbalRange)) * lever
        }
        return torque
    }

    companion object {
        /** The most it leaves warp early, in seconds, however slowly it turns. */
        const val MOST = 600.0

        /** Turning faster than this, in rad/s, it isn't put back on rails, where nothing would stop it. */
        const val TURNING = 1e-3

        /** The turn is taken to need this many times what it does flown perfectly, plus [SETTLE] seconds. */
        private const val MARGIN = 1.25
        private const val SETTLE = 20.0

        private val UNIT_X = Vec3(1.0, 0.0, 0.0)
        private val UNIT_Y = Vec3(0.0, 1.0, 0.0)
    }
}
