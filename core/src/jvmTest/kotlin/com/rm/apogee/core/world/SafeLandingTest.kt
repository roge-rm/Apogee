package com.rm.apogee.core.world

import com.rm.apogee.core.career.Best
import com.rm.apogee.core.craft.CraftDesign
import com.rm.apogee.core.craft.StockCraft
import com.rm.apogee.core.craft.Vessel
import com.rm.apogee.core.math.quatFromTo
import com.rm.apogee.core.part.LandingLeg
import com.rm.apogee.core.part.StockParts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Which landings [WorldEvent.SafeLanding] tells of. */
class SafeLandingTest {
    private val catalog = StockParts.catalog
    private val dt = Aloft.DT

    /** What happened over a run: safe landings counted, and whether anything broke or came off. */
    private class Seen { var landed = 0; var broke = false }

    /** Runs [world] with [step], keeping [craft] from falling faster than [sink] as an engine would. */
    private fun run(world: World, craft: Vessel, seconds: Double, sink: Double = Double.MAX_VALUE, step: () -> Unit = { world.step(dt) }, each: (Int) -> Unit = {}): Seen {
        val seen = Seen()
        repeat((seconds / dt).toInt()) { tick ->
            each(tick)
            if (!craft.touchingGround && !craft.dormant) {
                val fall = -Aloft.climb(world, craft)
                if (fall > sink) craft.body.linearVelocity.addScaledInPlace(craft.body.position.normalized(), fall - sink)
            }
            step()
            for (event in world.drainEvents()) when (event) {
                is WorldEvent.SafeLanding -> if (event.id == craft.id) seen.landed++
                is WorldEvent.PartFailed -> if (event.id == craft.id) seen.broke = true
                is WorldEvent.PartDestroyed -> if (event.id == craft.id) seen.broke = true
                is WorldEvent.PartDetached -> if (event.id == craft.id) seen.broke = true
                else -> Unit
            }
        }
        return seen
    }

    private fun lift(craft: Vessel, height: Double) {
        craft.wake()
        val up = craft.body.position.normalized()
        craft.body.position.addScaledInPlace(up, height)
        craft.body.orientation.setTo(quatFromTo(craft.design.orientation.up, up))
        craft.touchingGround = false
        craft.countGrounded(false, 1.0)
    }

    /** [design] [height] metres over the Cape's pad, its legs down. */
    private fun over(world: World, height: Double, design: CraftDesign = StockCraft.lander(catalog)): Vessel {
        val craft = world.spawnOnSurface(design, World.launchSites.first { it.id == "cape" })
        world.assignOwner(craft, "p1")
        world.seatCrew(craft)
        for (i in craft.defs.indices) if (craft.defs[i].hasModule<LandingLeg>()) craft.setLegDeploy(i, 1.0)
        lift(craft, height)
        return craft
    }

    private fun drop(height: Double, sink: Double, seconds: Double = 90.0): Seen {
        val world = World.default(catalog)
        return run(world, over(world, height), seconds, sink)
    }

    @Test
    fun `a gentle landing from a flight is told once`() {
        val seen = drop(150.0, 2.0, 120.0)
        assertFalse(seen.broke)
        assertEquals(1, seen.landed)
    }

    @Test
    fun `a hop, or a craft that just settles, isn't`() {
        assertEquals(0, drop(40.0, 2.0).landed)
        assertEquals(0, drop(0.5, 2.0).landed)
    }

    @Test
    fun `a bouncing landing is told once, after the last bounce`() {
        val world = World.default(catalog)
        val craft = over(world, 150.0)
        var last = 0
        var at = -1
        var tick = 0
        repeat((130.0 / dt).toInt()) {
            tick++
            if (Aloft.climb(world, craft) < -2.0) craft.body.linearVelocity.addScaledInPlace(craft.body.position.normalized(), -Aloft.climb(world, craft) - 2.0)
            // Thrown up again every few seconds for a while.
            if (craft.touchingGround && tick < 100 * 60 && tick - last > 90) { craft.body.linearVelocity.addScaledInPlace(craft.body.position.normalized(), 8.0); last = tick }
            world.step(dt)
            if (world.drainEvents().any { it is WorldEvent.SafeLanding }) { assertEquals("twice", -1, at); at = tick }
        }
        assertTrue("last thrown at $last, told at $at", last > 0 && at > last + 60)
    }

    @Test
    fun `one that hits hard isn't`() {
        val seen = drop(200.0, 45.0)
        assertTrue(seen.broke)
        assertEquals(0, seen.landed)
    }

    /** A leg folding as it touches down, everything else whole. */
    @Test
    fun `a landing on a collapsed leg isn't, in a warp bubble at 4x`() {
        for (breaks in listOf(false, true)) {
            val world = World.default(catalog)
            val craft = over(world, 150.0)
            val bubble = world.openBubble(listOf(craft), "p1")
            bubble.rate = 4.0
            var hit = false
            val seen = run(world, craft, 40.0, 2.0, step = { world.advanceBubble(bubble, dt); world.step(dt) }) {
                if (breaks && !hit && craft.touchingGround) {
                    hit = true
                    val leg = craft.defs.indices.first { craft.defs[it].hasModule<LandingLeg>() }
                    world.impact(craft, leg, craft.defs[leg].crashTolerance * 1.05, craft.body.position.normalized())
                }
            }
            assertTrue(bubble.time - world.time > 60.0)
            assertEquals(breaks, seen.broke)
            assertEquals("a leg collapsed: $breaks", if (breaks) 0 else 1, seen.landed)
        }
    }

    @Test
    fun `a part lost just before touching down spoils it, and one lost well before doesn't`() {
        for ((height, told) in listOf(8.0 to 0, 60.0 to 1)) {
            val world = World.default(catalog)
            val craft = over(world, 150.0)
            var lost = false
            val seen = run(world, craft, 120.0, 2.0) {
                if (!lost && (it > 60) && Aloft.altitude(world, craft) - floor(world, craft) < height) {
                    lost = true
                    val part = craft.design.parts.indices.last { i -> !craft.defs[i].hasModule<LandingLeg>() && craft.design.parts.none { it.parentIndex == i } && craft.design.parts[i].parentIndex >= 0 }
                    world.failParts(craft, setOf(part), emptySet(), "test")
                }
            }
            assertTrue(lost)
            assertEquals("lost $height m up", told, seen.landed)
        }
    }

    /** Where [craft] would sit on the ground under it, over the datum. */
    private fun floor(world: World, craft: Vessel): Double {
        val body = world.attractorFor(craft)
        val under = body.toBodyFixed(craft.body.position, body.rotationAt(world.time)).normalizeInPlace()
        return body.surfaceRadiusInBodyFrame(under) - body.radius + craft.contactRadius
    }

    @Test
    fun `a splashdown is, once it's settled`() {
        val world = World.default(catalog)
        val craft = Aloft.spawn(world, StockCraft.sloop(catalog), 200.0)
        val seen = run(world, craft, 100.0, 3.0)
        assertTrue(craft.buoyed || craft.afloat)
        assertFalse(seen.broke)
        assertEquals(1, seen.landed)
    }

    @Test
    fun `founded in the air it hasn't landed, for the sound or the logbook`() {
        val world = World.default(catalog)
        val platform = Aloft.spawn(world, StockCraft.skyPlatform(catalog), 300.0)
        // It has touched something since taking off, so there's a hit to write down.
        world.apply(Command.SetStationKeep(platform.id.raw, true))
        val before = run(world, platform, 20.0)
        platform.trip!!.hit = 1.0
        platform.trip!!.top = 900.0
        platform.landing!!.airborne = true
        platform.landing!!.top = 900.0
        platform.wake()
        assertTrue(world.anchor(platform))
        val seen = run(world, platform, 20.0)
        assertEquals(0, before.landed + seen.landed)
        assertNull(world.logbooks.of("p1").best(Best.GENTLEST))
        // Let go, it still hasn't.
        world.unanchor(platform)
        assertEquals(0, run(world, platform, 10.0).landed)
        assertNull(world.logbooks.of("p1").best(Best.GENTLEST))
    }

    @Test
    fun `asleep in the air, it hasn't landed for either`() {
        val world = World.default(catalog)
        val platform = Aloft.spawn(world, StockCraft.skyPlatform(catalog), 300.0)
        world.apply(Command.SetStationKeep(platform.id.raw, true))
        run(world, platform, 1.0)
        platform.trip!!.hit = 1.0
        platform.trip!!.top = 900.0
        platform.landing!!.airborne = true
        platform.landing!!.top = 900.0
        platform.trip!!.started = world.time
        platform.trip!!.fromHome = true
        val seen = run(world, platform, 60.0)
        assertTrue("awake", platform.dormant)
        assertEquals(0, seen.landed)
        assertNull(world.logbooks.of("p1").best(Best.GENTLEST))
        assertNull("its flight isn't over", world.logbooks.of("p1").best(Best.LONGEST_FLIGHT))
        assertTrue(platform.trip!!.airborne)
    }

    @Test
    fun `a client's copy tells of none`() {
        val world = World.default(catalog).also { it.isReplica = true }
        assertEquals(0, run(world, over(world, 150.0), 90.0, 2.0).landed)
    }
}
