package com.rm.apogee.core.career

import com.rm.apogee.core.craft.StockCraft
import com.rm.apogee.core.craft.Vessel
import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.orbit.SolarSystem
import com.rm.apogee.core.part.StockParts
import com.rm.apogee.core.world.Command
import com.rm.apogee.core.world.World
import com.rm.apogee.core.world.Wonders
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Feats that go by where a craft is on its world, earned in a warp bubble well ahead of everyone else. */
class WarpClockFeatsTest {
    private val catalog = StockParts.catalog
    private val dt = 1.0 / 60.0

    private fun world() = World.default(catalog).also { it.program = Program() }
    private fun World.grade(feat: Feat) = program!!.careerOf("p1").grade(feat)
    private fun World.launch(design: com.rm.apogee.core.craft.CraftDesign, site: String): Vessel =
        spawnFor(Command.SpawnCraft(design, site), "p1").also { step(dt) }

    /** [craft] in a bubble [seconds] ahead. Only the world is stepped after, so it's looked at from outside. */
    private fun World.ahead(craft: Vessel, seconds: Double) {
        val bubble = openBubble(listOf(craft), "p1")
        repeat((seconds / dt).toInt()) { advanceBubble(bubble, dt) }
        assertEquals(seconds, leadOf(craft), 0.1)
    }

    @Test fun `a runway is still there`() {
        val world = world()
        val jet = world.launch(StockCraft.sparrow(catalog), "airfield")
        world.ahead(jet, 120.0)
        jet.log!!.apply { airborne = true; resting = false; fromRunway = true; aboveAir = true; peak = 500.0; flown = 101_000.0 }
        repeat(20) { world.step(dt) }
        assertEquals(Grade.GOLD, world.grade(Feat.LONG_HAUL))
        assertEquals(Grade.BRONZE, world.grade(Feat.FIRST_FLIGHT))
        assertEquals(Grade.BRONZE, world.grade(Feat.GLIDE_HOME))
    }

    @Test fun `so is the harbour`() {
        val world = world()
        val boat = world.launch(StockCraft.skiff(catalog), "harbour")
        world.ahead(boat, 120.0)
        boat.log!!.apply { resting = false; sailed = 1_600.0; wetAt = 0.0; airborne = true }
        repeat(20) { world.step(dt) }
        assertEquals("${boat.log}", Grade.BRONZE, world.grade(Feat.SEAWORTHY))
    }

    @Test fun `and a vent`() {
        val world = world()
        val terra = world.system.body("terra")
        val chimneys = Wonders.byId("chimneys")!!.direction
        val sub = world.launch(StockCraft.nautilus(catalog), "harbour")
        world.ahead(sub, 120.0)
        val down = chimneys.copy().mulInPlace(terra.radius + terra.terrain!!.elevation(chimneys) + 20.0)
        terra.rotationAt(world.clockOf(sub)).rotate(down, sub.body.position)
        sub.log!!.resting = false
        repeat(10) { world.step(dt) }
        assertEquals("${world.depthOf(sub)} m down", Grade.BRONZE, world.grade(Feat.VENTS))
        assertTrue("wonder:chimneys" in world.program!!.careerOf("p1").visits)
    }
}
