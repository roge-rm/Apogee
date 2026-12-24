package com.rm.apogee.core.world

import com.rm.apogee.core.craft.CraftDesign
import com.rm.apogee.core.craft.StockCraft
import com.rm.apogee.core.craft.Vessel
import com.rm.apogee.core.math.Quat
import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.math.quatFromTo
import com.rm.apogee.core.orbit.Orbit
import com.rm.apogee.core.part.StockParts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Warp ahead of an auto burn stops early enough for the craft to turn onto it, and no earlier. */
class AutoBurnWarpTest {
    private val catalog = StockParts.catalog
    private val dt = 1.0 / 60.0

    /** [design] in a high orbit, pointing [away] degrees off prograde, with a prograde burn [ahead] seconds on, on auto. */
    private fun waiting(design: CraftDesign, away: Double, ahead: Double): Pair<World, Vessel> {
        val world = World.default(catalog)
        val craft = world.spawnInOrbit(design, "terra", Orbit.circular(20_000_000.0, world.system.body("terra").gravitationalParameter))
        world.stage(craft)
        val out = craft.body.position.normalized()
        val along = craft.body.linearVelocity.normalized()
        val a = Math.toRadians(away)
        craft.body.orientation.setTo(quatFromTo(craft.forward(), along * kotlin.math.cos(a) + out * kotlin.math.sin(a)) * craft.body.orientation)
        world.apply(Command.PlanBurns(craft.id.raw, listOf(PlannedBurn(world.time + ahead, prograde = 60.0))))
        world.apply(Command.SetAutopilot(craft.id.raw, autoBurn = true, autoLand = false))
        return world to craft
    }

    private fun startOf(craft: Vessel) = Burns.startOf(craft.plannedBurns.first(), craft.burnDuration)

    /**
     * Flies on at the fastest warp allowed, [slice] seconds of rails at a time, until the engine
     * lights. Reports when it first left the rails for it and when it lit, in seconds before its start.
     */
    private fun toLight(world: World, craft: Vessel, slice: Double): Pair<Double, Double> {
        var left = Double.NaN
        var start = startOf(craft)
        while (craft.control.throttle <= 0.0) {
            craft.plannedBurns.firstOrNull()?.let { start = startOf(craft) }
            assertTrue("never lit: ${craft.control.autopilotNote}", world.time < start + 900.0 && craft.plannedBurns.isNotEmpty())
            val rate = world.maxWarp()
            val moved = if (rate > World.PHYSICS_WARP) world.advanceOnRails(slice) else 0.0
            if (moved <= 1e-3) { if (left.isNaN() && start - world.time < BurnTurn.MOST + 1.0) left = start - world.time; world.step(dt) }
        }
        return left to start - world.time
    }

    @Test
    fun `a heavy craft leaves warp in time to turn, and lights on time`() {
        for (slice in listOf(2.0, 20_000.0)) {
            val (world, craft) = waiting(StockCraft.moonshot(catalog), 150.0, 1_500.0)
            val (left, lit) = toLight(world, craft, slice)
            println("Moonshot, slices of $slice s: off rails $left s before, lit $lit s before, lead ${craft.burnLead}")
            assertTrue("off rails only $left s before", left > 120.0)
            assertTrue("off rails $left s before", left < BurnTurn.MOST + 1.0)
            assertEquals("lit late or early", 0.0, lit, 1.0)
        }
    }

    @Test
    fun `one that already points along its burn, or turns fast, keeps a minute`() {
        for ((design, away) in listOf(StockCraft.lander(catalog) to 150.0, StockCraft.moonshot(catalog) to 0.0)) {
            val (world, craft) = waiting(design, away, 1_500.0)
            val (left, lit) = toLight(world, craft, 5.0)
            println("${design.name} from $away: off rails $left s before, lit $lit s before")
            assertEquals("off rails", Burns.WINDOW, left, 6.0)
            assertEquals("lit late or early", 0.0, lit, 1.0)
        }
    }

    @Test
    fun `it isn't put back on rails part way round`() {
        val (world, craft) = waiting(StockCraft.moonshot(catalog), 150.0, 1_500.0)
        world.advanceOnRails(1_500.0 - 550.0)
        while (startOf(craft) - world.time > 500.0) world.step(dt)
        craft.body.angularVelocity.setTo(0.0, 0.004, 0.0)
        assertFalse("it would freeze still turning", world.maxWarp() > World.PHYSICS_WARP)
    }

    @Test
    fun `warping to a burn by hand stops as early`() {
        val (world, craft) = waiting(StockCraft.moonshot(catalog), 150.0, 1_500.0)
        val heavy = world.burnLead(craft, craft.plannedBurns.first())
        assertTrue("$heavy s", heavy > 120.0 && heavy <= BurnTurn.MOST)
        val (small, light) = waiting(StockCraft.lander(catalog), 150.0, 1_500.0)
        assertEquals(Burns.WINDOW, small.burnLead(light, light.plannedBurns.first()), 1e-9)
    }
}
