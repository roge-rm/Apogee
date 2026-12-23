package com.rm.apogee.server

import com.rm.apogee.core.craft.CraftDesign
import com.rm.apogee.core.craft.PlacedPart
import com.rm.apogee.core.craft.Stage
import com.rm.apogee.core.craft.StockCraft
import com.rm.apogee.core.craft.Vessel
import com.rm.apogee.core.craft.VesselId
import com.rm.apogee.core.math.Quat
import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.math.quatFromTo
import com.rm.apogee.core.part.LandingLeg
import com.rm.apogee.core.part.StockParts
import com.rm.apogee.core.world.Command
import com.rm.apogee.core.world.World
import com.rm.apogee.net.GameClient
import com.rm.apogee.net.LoopbackTransportPair
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Who is told of a safe landing, and when. */
@OptIn(ExperimentalCoroutinesApi::class)
class SafeLandingMessageTest {
    private val catalog = StockParts.catalog

    private suspend fun step(server: GameServer) { server.stepOnce(); repeat(8) { yield() } }

    private suspend inline fun pumpUntil(server: GameServer, what: String, ticks: Int = 400, condition: () -> Boolean) {
        repeat(ticks) { if (condition()) return; step(server) }
        assertTrue("timed out waiting for: $what", condition())
    }

    private suspend fun TestScope.join(server: GameServer, name: String): GameClient {
        val link = LoopbackTransportPair()
        server.accept(link.serverSide, backgroundScope, host = true)
        val client = GameClient(link.clientSide, name, catalog.contentHash, "install-$name")
        client.connect(backgroundScope)
        pumpUntil(server, "$name's craft") { client.connected && client.controlledVessel != null }
        return client
    }

    private fun server(design: CraftDesign, keepsLogbooks: Boolean = true) = GameServer(
        World.default(catalog).also { it.keepsLogbooks = keepsLogbooks }, ServerConfig(starterCraft = { design }, allowWarp = true),
    )

    private fun craftOf(server: GameServer, client: GameClient): Vessel = server.world.vessel(VesselId(client.controlledVessel!!))!!

    /** Puts [craft] upright and still [height] metres over unit [up], or over where it is. */
    private fun lift(world: World, craft: Vessel, height: Double, up: Vec3 = craft.body.position.normalized()) {
        craft.wake()
        val body = world.attractorFor(craft)
        val ground = body.surfaceRadiusInBodyFrame(body.toBodyFixed(up, body.rotationAt(world.time)))
        craft.body.position.setTo(up).mulInPlace(ground + craft.contactRadius + height)
        craft.body.orientation.setTo(quatFromTo(craft.design.orientation.up, up))
        body.surfaceVelocityAt(craft.body.position, craft.body.linearVelocity)
        craft.body.angularVelocity.setZero()
        craft.touchingGround = false
        craft.countGrounded(false, 1.0)
        for (i in craft.defs.indices) if (craft.defs[i].hasModule<LandingLeg>()) craft.setLegDeploy(i, 1.0)
    }

    private fun slow(world: World, craft: Vessel, sink: Double) {
        if (craft.touchingGround || craft.dormant) return
        val up = craft.body.position.normalized()
        val fall = -(craft.body.linearVelocity.copy().subInPlace(world.attractorFor(craft).surfaceVelocityAt(craft.body.position, Vec3())) dot up)
        if (fall > sink) craft.body.linearVelocity.addScaledInPlace(up, fall - sink)
    }

    private fun told(client: GameClient): Int { var n = 0; while (client.safeLandings.poll() != null) n++; return n }

    @Test
    fun `a landing at 4x is told to its pilot alone, and one that folds a leg to nobody`() = runTest {
        for (breaks in listOf(false, true)) {
            val server = server(StockCraft.lander(catalog))
            val pilot = join(server, "Pilot")
            val craft = craftOf(server, pilot)
            lift(server.world, craft, 120.0)
            pilot.send(Command.SetWarp(4.0))
            pumpUntil(server, "4x") { server.effectiveWarp() == 4.0 }
            var hit = false
            repeat(25 * 60) {
                slow(server.world, craft, 3.0)
                if (breaks && !hit && craft.touchingGround) {
                    hit = true
                    val leg = craft.defs.indices.first { craft.defs[it].hasModule<LandingLeg>() }
                    server.world.impact(craft, leg, craft.defs[leg].crashTolerance * 1.05, craft.body.position.normalized())
                }
                step(server)
            }
            assertEquals(breaks, craft.defs.indices.any { craft.isBroken(it) })
            assertEquals("a leg folded: $breaks", if (breaks) 0 else 1, told(pilot))
        }
    }

    /** A pod on a heat shield, under a canopy. */
    private fun capsule() = CraftDesign(
        name = "Capsule",
        parts = listOf(
            PlacedPart("pod-halo", Vec3(0.0, 0.0, 0.0), Quat.identity(), parentIndex = -1),
            PlacedPart("chute-canopy", Vec3(0.0, 0.8, 0.0), Quat.identity(), parentIndex = 0),
        ),
        stages = listOf(Stage(listOf(1))), catalogHash = catalog.contentHash,
    )

    @Test
    fun `a landing under a chute at 4x is told`() = runTest {
        val server = server(capsule())
        val pilot = join(server, "Pilot")
        val craft = craftOf(server, pilot)
        lift(server.world, craft, 800.0)
        pilot.send(Command.Stage(craft.id.raw))
        pilot.send(Command.SetWarp(4.0))
        pumpUntil(server, "4x") { server.effectiveWarp() == 4.0 }
        repeat(60 * 60) { step(server) }
        assertTrue("broke", craft.defs.size == 2 && craft.defs.indices.none { craft.isBroken(it) })
        assertEquals(1, told(pilot))
    }

    @Test
    fun `out for a swim before a splashdown counts, climbing back in later plays nothing`() = runTest {
        val sea = com.rm.apogee.core.orbit.SolarSystem.capeDirection(-3_000.0, 500.0)
        for (swims in listOf(false, true)) {
            val server = server(capsule())
            val world = server.world
            val pilot = join(server, "Pilot")
            val craft = craftOf(server, pilot)
            lift(world, craft, 150.0, world.system.body("terra").rotationAt(world.time).rotate(sea, Vec3()))
            val crew = craft.crew.first { it.isNotEmpty() }.first()
            var out = false
            repeat(80 * 60) {
                slow(world, craft, 3.0)
                if (swims && !out && craft.buoyed) { out = true; pilot.send(Command.Eva(craft.id.raw, crew)) }
                step(server)
            }
            assertTrue("not afloat", craft.buoyed || craft.afloat)
            if (!swims) { assertEquals(1, told(pilot)); continue }
            assertTrue("still aboard", pilot.controlledVessel != craft.id.raw)
            assertEquals(0, told(pilot))
            // At the hatch, below the surface.
            val suit = craftOf(server, pilot)
            pumpUntil(server, "back aboard", 200) {
                suit.body.position.setTo(craft.body.position).addScaledInPlace(craft.body.position.normalized(), -2.0)
                suit.body.linearVelocity.setTo(craft.body.linearVelocity)
                pilot.send(Command.Board(suit.id.raw, craft.id.raw))
                pilot.controlledVessel == craft.id.raw
            }
            repeat(15 * 60) { step(server) }
            assertEquals(0, told(pilot))
        }
    }

    @Test
    fun `left in the air, a craft lands without its player hearing it`() = runTest {
        val server = server(StockCraft.lander(catalog))
        val pilot = join(server, "Pilot")
        val craft = craftOf(server, pilot)
        lift(server.world, craft, 150.0)
        repeat(120) { slow(server.world, craft, 3.0); step(server) }
        pilot.send(Command.SpawnCraft(StockCraft.lander(catalog), "cape"))
        pumpUntil(server, "the other craft") { pilot.controlledVessel != craft.id.raw }
        repeat(80 * 60) { slow(server.world, craft, 3.0); step(server) }
        assertTrue(craft.dormant)
        pilot.send(Command.SwitchVessel(craft.id.raw))
        pumpUntil(server, "back in it") { pilot.controlledVessel == craft.id.raw }
        repeat(10 * 60) { step(server) }
        assertEquals(0, told(pilot))
    }

    @Test
    fun `it's told where no logbook is kept, as in a tutorial`() = runTest {
        val server = server(StockCraft.lander(catalog), keepsLogbooks = false)
        val pilot = join(server, "Pilot")
        val craft = craftOf(server, pilot)
        lift(server.world, craft, 120.0)
        repeat(70 * 60) { slow(server.world, craft, 3.0); step(server) }
        assertNull(craft.trip)
        assertEquals(1, told(pilot))
    }
}
