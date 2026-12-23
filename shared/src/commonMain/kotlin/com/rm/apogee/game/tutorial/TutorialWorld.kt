package com.rm.apogee.game.tutorial

import com.rm.apogee.core.math.Math
import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.math.quatFromTo
import com.rm.apogee.core.orbit.Orbit
import com.rm.apogee.core.orbit.SolarSystem
import com.rm.apogee.core.part.PartCatalog
import com.rm.apogee.core.world.Command
import com.rm.apogee.core.world.World
import kotlin.math.pow
import kotlin.math.sqrt

/** A world of its own for a tutorial. It's never saved. */
object TutorialWorld {
    /** An empty world, with the Cape's buildings. */
    fun fresh(catalog: PartCatalog): World = World.default(catalog).apply { keepsLogbooks = false; ensureStructures() }

    /**
     * A world with [start]'s craft already in orbit, owned by [owner]. Returns the world and the
     * craft to fly.
     */
    fun inOrbit(start: TutorialStart.InOrbit, catalog: PartCatalog, owner: String): Pair<World, Long> {
        val world = fresh(catalog)
        val terra = world.system.body(SolarSystem.HOMEWORLD_ID)
        val orbit = orbitFor(start, world.system, world.time)
        val craft = world.spawnInOrbit(start.craft(catalog), terra.id, orbit)
        craft.body.angularVelocity.setZero()
        world.assignOwner(craft, owner)
        repeat(start.dropStages) { world.stage(craft) }
        if (start.legsUp) world.apply(Command.SetGear(craft.id.raw, down = false))
        // What it dropped goes, so it doesn't drift alongside.
        for (v in world.vessels.toList()) if (v !== craft) world.apply(Command.RemoveVessel(v.id.raw))
        start.partner?.let { partner ->
            val chased = start.chase?.let { chasedOrbit(it, start, orbit, world.time) }
            val velocity = (chased?.velocity ?: craft.body.linearVelocity).copy()
            val ahead = velocity.normalized()
            val position = chased?.position?.copy() ?: craft.body.position.copy().addScaledInPlace(ahead, start.partnerGap)
            // Its nose, and the ring on it, back toward the craft coming to dock.
            val facing = quatFromTo(Vec3.unitY(), ahead.copy().negateInPlace())
            val other = world.spawnAt(partner(catalog), terra.id, position, velocity, facing)
            world.assignOwner(other, owner)
        }
        return world to craft.id.raw
    }

    /** Where [chase]'s partner is at [time], to be met half way round from the low point of [orbit]. */
    private fun chasedOrbit(chase: TutorialStart.Chase, start: TutorialStart.InOrbit, orbit: Orbit, time: Double): Orbit {
        val low = orbit.stateAt(time + chase.burnIn)
        val radius = low.position.length - start.altitude + chase.altitude
        val flight = Math.PI * sqrt(((low.position.length + radius) / 2.0).pow(3) / orbit.mu)
        val there = low.position.normalized().negateInPlace().mulInPlace(radius)
        val along = low.velocity.normalized().negateInPlace().mulInPlace(sqrt(orbit.mu / radius))
        val now = Orbit(there, along, orbit.mu, time + chase.burnIn + flight).stateAt(time)
        return Orbit(now.position.copy(), now.velocity.copy(), orbit.mu, time)
    }

    /** The orbit [start] begins on, round Terra at [time]. */
    fun orbitFor(start: TutorialStart.InOrbit, system: SolarSystem, time: Double): Orbit {
        val terra = system.body(SolarSystem.HOMEWORLD_ID)
        val mu = terra.gravitationalParameter
        val low = terra.radius + start.altitude
        val high = terra.radius + start.highPoint
        val speed = sqrt(mu * (2.0 / low - 2.0 / (low + high)))
        val toward = start.toward
        // The low point's direction, and the way it's going there.
        val out: Vec3
        val along: Vec3
        val lowAt: Double
        if (toward == null) {
            out = Vec3(1.0, 0.0, 0.0)
            along = Vec3(0.0, 0.0, -1.0)
            lowAt = time + (start.chase?.burnIn ?: 0.0)
        } else {
            val moon = system.body(toward.bodyId).orbit!!
            lowAt = time + toward.burnIn
            // Half an ellipse out to the moon's orbit, so it leaves from the far side of where they meet.
            val flight = Math.PI * sqrt(((low + moon.semiMajorAxis) / 2.0).pow(3) / mu)
            out = moon.stateAt(lowAt + flight - toward.late).position.normalized().negateInPlace()
            along = moon.angularMomentum.normalized().cross(out)
        }
        val now = Orbit(out.mulInPlace(low), along.mulInPlace(speed), mu, lowAt).stateAt(time)
        return Orbit(now.position.copy(), now.velocity.copy(), mu, time)
    }
}
