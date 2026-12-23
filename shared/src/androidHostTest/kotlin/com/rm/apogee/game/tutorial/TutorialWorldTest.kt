package com.rm.apogee.game.tutorial

import com.rm.apogee.core.craft.VesselId
import com.rm.apogee.core.orbit.Trajectory
import com.rm.apogee.core.part.StockParts
import com.rm.apogee.core.world.Burns
import com.rm.apogee.core.world.PlannedBurn
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TutorialWorldTest {
    private val catalog = StockParts.catalog

    private fun start(id: String) = Tutorials.byId(id)!!.start as TutorialStart.InOrbit

    @Test
    fun `coming home starts on the upper stage in orbit, owned, with nothing dropped beside it`() {
        val (world, id) = TutorialWorld.inOrbit(start("coming-home"), catalog, "me")
        val craft = world.vessel(VesselId(id))!!
        assertEquals("me", craft.owner)
        assertEquals("only the craft", 1, world.vessels.size)
        assertTrue("crewed", craft.crewAboard > 0)
        assertTrue("its upper stage, not the lifter", craft.defs.none { it.id == "engine-ember" })
        repeat(600) { world.step(1.0 / 60.0) }
        val orbit = world.orbitOf(craft)
        val terra = world.attractorFor(craft)
        assertTrue("still in orbit after ten seconds: ${orbit.periapsis - terra.radius}", orbit.periapsis - terra.radius > terra.atmosphereHeight)
    }

    @Test
    fun `to Luna starts eight minutes before a burn that meets it, legs up`() {
        val (world, id) = TutorialWorld.inOrbit(start("to-luna"), catalog, "me")
        val craft = world.vessel(VesselId(id))!!
        assertEquals("only the craft", 1, world.vessels.size)
        assertEquals(false, craft.control.gear)
        val orbit = world.orbitOf(craft)
        assertEquals(480.0, orbit.timeToPeriapsis, 5.0)
        // Any burn a little off what the step says meets it too, now or an orbit or two on.
        for (late in 0..2) for (pro in listOf(830.0, 850.0, 870.0, 900.0)) {
            val burn = PlannedBurn(world.time + orbit.timeToPeriapsis + late * orbit.period, prograde = pro)
            val after = Burns.after(burn, orbit)
            val met = Trajectory.predict(world.system, "terra", after.position, after.velocity, burn.time).moonMet(world.system)
            assertEquals("$pro m/s, $late orbits on", "luna", met?.bodyId)
        }
    }

    @Test
    fun `docking starts with a second probe close ahead`() {
        val (world, id) = TutorialWorld.inOrbit(start("docking"), catalog, "me")
        assertEquals(2, world.vessels.size)
        val craft = world.vessel(VesselId(id))!!
        val other = world.vessels.first { it !== craft }
        assertEquals("me", other.owner)
        repeat(600) { world.step(1.0 / 60.0) }
        val gap = craft.body.position.distanceTo(other.body.position)
        assertTrue("$gap m apart", gap in 20.0..100.0)
    }

    @Test
    fun `rendezvous starts fifteen minutes before a burn that passes close by the other craft`() {
        val (world, id) = TutorialWorld.inOrbit(start("rendezvous"), catalog, "me")
        assertEquals(2, world.vessels.size)
        val craft = world.vessel(VesselId(id))!!
        val other = world.vessels.first { it !== craft }
        val orbit = world.orbitOf(craft)
        assertEquals(900.0, orbit.timeToPeriapsis, 40.0)
        val target = world.orbitOf(other)
        fun passes(pro: Double, late: Int): Double {
            val burn = PlannedBurn(world.time + orbit.timeToPeriapsis + late * orbit.period, prograde = pro)
            val after = Burns.after(burn, orbit)
            val path = Trajectory.predict(world.system, "terra", after.position, after.velocity, burn.time)
            return Trajectory.closestApproach(path.segments.first()) { t, out -> out.setTo(target.stateAt(t).position) }.distance
        }
        // Any burn a tenth off what the step says is near enough.
        for (pro in listOf(22.5, 25.0, 27.5)) assertTrue("$pro m/s: ${passes(pro, 0)}", passes(pro, 0) < 3_000.0)
        // An orbit late, a bigger one still gets there.
        assertTrue("${(60..90).minOf { passes(it.toDouble(), 1) }}", (60..90).any { passes(it.toDouble(), 1) < 3_000.0 })
    }

    @Test
    fun `a tutorial's flight goes in no logbook`() {
        val (world, id) = TutorialWorld.inOrbit(start("coming-home"), catalog, "me")
        repeat(900) { world.step(1.0 / 60.0) }
        assertEquals(null, world.vessel(VesselId(id))!!.trip)
        assertEquals(com.rm.apogee.core.career.Logbook("me"), world.logbooks.of("me"))
    }

    @Test
    fun `a tutorial's safe landing is still told of`() {
        val world = TutorialWorld.fresh(catalog)
        val craft = world.spawnOnSurface(com.rm.apogee.core.craft.StockCraft.lander(catalog), com.rm.apogee.core.world.World.launchSites.first { it.id == "cape" })
        for (i in craft.defs.indices) if (craft.defs[i].hasModule<com.rm.apogee.core.part.LandingLeg>()) craft.setLegDeploy(i, 1.0)
        craft.wake()
        val up = craft.body.position.normalized()
        craft.body.position.addScaledInPlace(up, 120.0)
        craft.touchingGround = false
        craft.countGrounded(false, 1.0)
        var told = 0
        repeat(80 * 60) {
            val ground = world.attractorFor(craft).surfaceVelocityAt(craft.body.position)
            val fall = -(craft.body.linearVelocity.copy().subInPlace(ground) dot craft.body.position.normalized())
            if (!craft.touchingGround && !craft.dormant && fall > 2.0) craft.body.linearVelocity.addScaledInPlace(craft.body.position.normalized(), fall - 2.0)
            world.step(1.0 / 60.0)
            told += world.drainEvents().count { it is com.rm.apogee.core.world.WorldEvent.SafeLanding && it.id == craft.id }
        }
        assertEquals(1, told)
    }
}
