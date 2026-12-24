package com.rm.apogee.core.world

import com.rm.apogee.core.craft.CraftDesign
import com.rm.apogee.core.craft.StockCraft
import com.rm.apogee.core.craft.Vessel
import com.rm.apogee.core.math.Quat
import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.math.quatFromTo
import com.rm.apogee.core.part.StockParts
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** On moons too small for friction to hold a craft's jitter, one that's down sleeps, and one still moving doesn't. */
class LightRestTest {
    private val catalog = StockParts.catalog
    private val dt = 1.0 / 60.0

    /** [design] [height] m over [bodyId] at [direction], leaning [lean] degrees east and drifting [drift] m/s that way. */
    private fun over(world: World, design: CraftDesign, bodyId: String, direction: Vec3, height: Double, lean: Double = 0.0, drift: Double = 0.0): Vessel {
        val body = world.system.body(bodyId)
        val fixed = direction.normalized()
        val up = body.rotationAt(world.time).rotate(fixed)
        val east = body.spinAxis.cross(up).normalizeInPlace()
        val position = up * (body.radius + body.terrain!!.elevation(fixed) + height)
        val velocity = body.surfaceVelocityAt(position, Vec3()) + east * drift
        val a = Math.toRadians(lean)
        val craft = world.spawnAt(design, bodyId, position, velocity, quatFromTo(Vec3.unitY(), up * kotlin.math.cos(a) + east * kotlin.math.sin(a)))
        craft.body.angularVelocity.setTo(body.angularVelocity(Vec3()))
        craft.control.gear = true
        return craft
    }

    private fun fixedPosition(world: World, craft: Vessel): Vec3 =
        world.attractorFor(craft).let { it.toBodyFixed(craft.body.position, it.rotationAt(world.time), Vec3()) }

    /** Steps until it sleeps, checking it had really stopped by then. Returns when, or NaN. */
    private fun sleepsAt(world: World, craft: Vessel, limit: Double): Double {
        val trail = ArrayDeque<Vec3>()
        var t = 0.0
        while (t < limit) {
            world.step(dt); t += dt
            trail.addLast(fixedPosition(world, craft))
            if (trail.size > 180) trail.removeFirst()
            if (craft.dormant) {
                assertTrue("asleep off the ground", craft.touchingGround)
                val moved = trail.maxOf { it.distanceTo(trail.last()) }
                assertTrue("asleep on ${craft.referenceBodyId} still moving, $moved m in the last 3 s", moved < 0.1)
                return t
            }
        }
        return Double.NaN
    }

    @Test
    fun `a craft set down on each small moon sleeps`() {
        for (moon in MOONS) for (direction in PLACES) for (design in listOf(StockCraft.lander(catalog), StockCraft.moduleTug(catalog))) {
            val world = World.default(catalog)
            val craft = over(world, design, moon, direction, 8.0)
            val at = sleepsAt(world, craft, 400.0)
            println("${design.name} on $moon: asleep after $at s")
            assertFalse("${design.name} never slept on $moon", at.isNaN())
        }
    }

    @Test
    fun `one falling over, sliding or bouncing isn't put to sleep part way`() {
        for (moon in MOONS) for ((lean, drift, height) in listOf(Triple(35.0, 0.0, 6.0), Triple(0.0, 1.5, 6.0), Triple(5.0, 0.0, 14.0))) {
            val world = World.default(catalog)
            val craft = over(world, StockCraft.lander(catalog), moon, PLACES.first(), height, lean, drift)
            // sleepsAt fails if it was moving in the seconds before.
            sleepsAt(world, craft, 240.0)
        }
    }

    private companion object {
        val MOONS = listOf("timor", "pavor", "fons", "portitor", "ultima")
        val PLACES = listOf(Vec3(1.0, 0.1, 0.2), Vec3(-0.3, 0.2, 1.0))
    }
}
