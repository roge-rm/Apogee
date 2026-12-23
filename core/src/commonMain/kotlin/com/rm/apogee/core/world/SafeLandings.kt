package com.rm.apogee.core.world

import com.rm.apogee.core.career.Logbooks
import com.rm.apogee.core.career.Program
import com.rm.apogee.core.craft.Vessel
import com.rm.apogee.core.craft.VesselId
import com.rm.apogee.core.math.Vec3

/** What [SafeLandings] keeps on a craft. Times are on the craft's own clock, NaN for not yet. */
class LandingWatch(internal var seenAt: Double) {
    /** Its altitude when last on the ground or water, NaN for not seen there, and its highest since. */
    internal var ground = Double.NaN
    internal var top = 0.0
    /** Off the ground, with no landing counted since. */
    internal var airborne = false
    internal var downAt = Double.NaN
    internal var wetAt = Double.NaN
    internal var restAt = Double.NaN
    /** When something last broke or came off. */
    internal var brokeAt = Double.NEGATIVE_INFINITY

    /** Moves the times it keeps by [shift], when its craft changes clocks. */
    fun retime(shift: Double) {
        seenAt += shift
        downAt += shift
        wetAt += shift
        restAt += shift
        brokeAt += shift
    }
}

/**
 * Raises [WorldEvent.SafeLanding] for each craft that lands safely: off the ground
 * ([Program.LIFTOFF]), down by [Logbooks.FALL], at rest ([Program.REST]) or a while in the sea
 * ([Program.SPLASHDOWN]), with nothing broken on the way. Nothing is saved, so a craft loaded on
 * the ground hasn't landed. World thread only.
 */
internal class SafeLandings {
    private val velocity = Vec3()

    /** Notes what broke, from [events] past the first [from]. */
    fun hear(world: World, events: List<WorldEvent>, from: Int) {
        for (i in from until events.size) when (val event = events[i]) {
            is WorldEvent.PartFailed -> broke(world, event.id)
            is WorldEvent.PartDestroyed -> broke(world, event.id)
            is WorldEvent.PartDetached -> broke(world, event.id)
            else -> Unit
        }
    }

    private fun broke(world: World, id: VesselId) {
        val vessel = world.vessel(id) ?: return
        vessel.landing?.brokeAt = world.clockOf(vessel)
    }

    fun look(world: World) {
        for (vessel in world.vessels) {
            // Founded, it's where it stays.
            if (vessel.anchored) { vessel.landing = null; continue }
            val had = vessel.landing
            // Asleep with its landing counted, nothing's happening.
            if (had != null && vessel.dormant && !had.airborne && !had.ground.isNaN()) continue
            if ((vessel.defs.size == 1 && vessel.defs[0].id == World.SUIT_PART) || world.isDebris(vessel)) continue
            val now = world.clockOf(vessel)
            val watch = had ?: LandingWatch(now).also { vessel.landing = it }
            if (landed(world, vessel, watch, now)) world.raise(WorldEvent.SafeLanding(vessel.id))
        }
    }

    /** Whether [vessel] has just finished landing safely. True once for each landing. */
    private fun landed(world: World, vessel: Vessel, watch: LandingWatch, now: Double): Boolean {
        val attractor = world.attractorFor(vessel)
        val altitude = attractor.altitudeOf(vessel.body.position)
        val wet = vessel.afloat || (vessel.buoyed && !vessel.touchingGround)
        val grounded = wet || vessel.touchingGround || vessel.groundedSeconds > 0.0
        if (grounded) watch.ground = altitude
        if (!watch.airborne) {
            // First seen in the air, it's flying from there, once it's had time to find its feet.
            if (grounded || (if (watch.ground.isNaN()) now - watch.seenAt < SETTLED else altitude - watch.ground <= Program.LIFTOFF)) return false
            watch.airborne = true
            watch.top = altitude
            watch.downAt = Double.NaN
        }
        watch.top = maxOf(watch.top, altitude)
        // Up again past a bounce, it hasn't come down yet.
        if (!grounded && !watch.ground.isNaN() && altitude - watch.ground > Program.LIFTOFF) watch.downAt = Double.NaN
        if (grounded && watch.downAt.isNaN()) watch.downAt = now
        if (!wet) watch.wetAt = Double.NaN else if (watch.wetAt.isNaN()) watch.wetAt = now
        val speed = attractor.surfaceVelocityAt(vessel.body.position, velocity).subInPlace(vessel.body.linearVelocity).length
        val still = grounded && (speed < Program.REST || (wet && now - watch.wetAt > Program.SPLASHDOWN))
        if (!still) watch.restAt = Double.NaN else if (watch.restAt.isNaN()) watch.restAt = now
        if (!still || now - watch.restAt < SETTLED) return false
        watch.airborne = false
        return watch.top - altitude >= Logbooks.FALL && watch.brokeAt < watch.downAt - BREAKING
    }

    private companion object {
        /** How long it has to stay at rest, past the top of a bounce, in seconds. */
        const val SETTLED = 1.0
        /** Something broken this long before it touched down, in seconds, was part of coming down. */
        const val BREAKING = 10.0
    }
}
