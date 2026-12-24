package com.rm.apogee.core.world

import com.rm.apogee.core.craft.StockCraft
import com.rm.apogee.core.craft.Vessel
import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.math.quatFromTo
import com.rm.apogee.core.orbit.Orbit
import com.rm.apogee.core.part.ResourceType
import com.rm.apogee.core.part.StockParts
import com.rm.apogee.core.scenario.GrandTourCraft
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/** A stage that runs dry during an auto burn, with other craft in the world, in a bubble and on a replica. */
class AutoBurnStagingTest {
    private val catalog = StockParts.catalog
    private val dt = 1.0 / 60.0

    /** A crossing stage and lander in orbit on the first of them, nearly dry, with a burn due now, and two more craft after it. */
    private fun burning(world: World = World.default(catalog)): Pair<World, Vessel> {
        val mu = world.system.body("terra").gravitationalParameter
        val craft = world.spawnInOrbit(GrandTourCraft.crossing(catalog), "terra", Orbit.circular(1_500_000.0, mu))
        world.spawnInOrbit(StockCraft.moteProbe(catalog), "terra", Orbit.circular(2_500_000.0, mu))
        world.spawnInOrbit(StockCraft.moteProbe(catalog), "terra", Orbit.circular(2_600_000.0, mu))
        craft.body.orientation.setTo(quatFromTo(craft.forward(), craft.body.linearVelocity.normalized()))
        world.stage(craft)
        val engine = craft.activeEngines().first()
        val fuel = craft.amountInGroupOf(engine, ResourceType.PROPELLANT)
        craft.drainFromGroupOf(engine, ResourceType.PROPELLANT, fuel - 150.0)
        world.apply(Command.PlanBurns(craft.id.raw, listOf(PlannedBurn(world.time + 1.0, prograde = 300.0))))
        world.apply(Command.SetAutopilot(craft.id.raw, autoBurn = true, autoLand = false))
        return world to craft
    }

    private fun pieceOf(world: World, craft: Vessel) = world.vessels.last().also { assertTrue("nothing came off", it.id.raw > craft.id.raw + 2) }

    @Test
    fun `it stages part way through and finishes the burn`() {
        val (world, craft) = burning()
        val stage = craft.currentStage
        var t = 0.0
        while (craft.plannedBurns.isNotEmpty() && t < 400.0) {
            world.step(dt); t += dt
            if (craft.currentStage > stage && world.vessels.size == 4) {
                val piece = world.vessels.last()
                assertTrue("the dropped stage is ${piece.body.position.distanceTo(craft.body.position)} m off", t > 60.0 || piece.body.position.distanceTo(craft.body.position) < 3_000.0)
            }
        }
        assertTrue("never staged", craft.currentStage > stage)
        assertTrue("the burn never finished: ${craft.control.autopilotNote}", craft.plannedBurns.isEmpty())
        pieceOf(world, craft)
    }

    @Test
    fun `two worlds with the same craft stage on the same tick and end the same`() {
        val (a, one) = burning()
        val (b, two) = burning(World.default(catalog).also { it.isReplica = true })
        repeat(1_200) {
            a.step(dt); b.step(dt)
            assertEquals("stage at tick $it", one.currentStage, two.currentStage)
        }
        assertEquals(a.vessels.map { it.id }, b.vessels.map { it.id })
        assertEquals(0.0, one.body.position.distanceTo(two.body.position), 0.0)
        assertEquals(0.0, pieceOf(a, one).body.position.distanceTo(pieceOf(b, two).body.position), 0.0)
    }

    @Test
    fun `in a bubble the dropped stage stays with it`() {
        val (world, craft) = burning()
        val bubble = world.openBubble(listOf(craft), "p1")
        bubble.rate = World.PHYSICS_WARP
        val stage = craft.currentStage
        var ticks = 0
        while (craft.currentStage == stage && ticks < 2_000) { world.step(dt); world.advanceBubble(bubble, dt); ticks++ }
        val piece = pieceOf(world, craft)
        assertSame("left out of the bubble", bubble, world.bubbles[piece.id.raw])
        // Three more steps of a 7 km/s orbit in that same tick would leave it hundreds of metres behind.
        val apart = piece.body.position.distanceTo(craft.body.position)
        assertTrue("$apart m apart", apart < 40.0)
        val drift = Vec3().setTo(piece.body.linearVelocity).subInPlace(craft.body.linearVelocity).length
        assertTrue("$drift m/s apart", drift < 10.0)
    }
}
