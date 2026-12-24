package com.rm.apogee.server

import com.rm.apogee.core.craft.StockCraft

import com.rm.apogee.core.craft.VesselId
import com.rm.apogee.core.part.StockParts
import com.rm.apogee.core.world.Command
import com.rm.apogee.core.world.World
import com.rm.apogee.net.GameClient
import com.rm.apogee.net.LoopbackTransportPair
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class GameServerTest {

    private val catalog = StockParts.catalog

    /**
     * Steps the server until [condition] holds. Wait on the real condition; a fixed count of
     * `yield()`s breaks when the number of coroutines in flight changes.
     */
    private suspend fun pumpUntil(
        server: GameServer,
        what: String,
        maxTicks: Int = 400,
        condition: () -> Boolean,
    ) {
        repeat(maxTicks) {
            if (condition()) return
            server.stepOnce()
            repeat(SETTLE_YIELDS) { yield() }
        }
        if (!condition()) throw AssertionError("timed out waiting for: $what")
    }

    /**
     * Connects a client and waits for the handshake to finish either way. Pass runTest's
     * `backgroundScope`: a client never finishes on its own, so the test scope would hang.
     */
    private suspend fun joinClient(
        server: GameServer,
        scope: CoroutineScope,
        name: String,
        catalogHash: String = catalog.contentHash,
        // One identity per name unless a test passes its own.
        clientId: String = "install-$name",
        terrainGeneration: Int = com.rm.apogee.core.terrain.TerrainField.GENERATION,
        systemHash: String = com.rm.apogee.core.orbit.SolarSystem.DEFAULT_HASH,
        stripe: Int = -1,
        host: Boolean = false,
    ): GameClient {
        val link = LoopbackTransportPair()
        server.accept(link.serverSide, scope, host = host)
        val client = GameClient(link.clientSide, name, catalogHash, clientId, terrainGeneration, systemHash, stripe)
        client.connect(scope)
        pumpUntil(server, "$name's handshake to resolve") {
            client.connected || client.rejectionReason != null
        }
        return client
    }

    @Test
    fun `a player choosing their craft gets none handed out, is offered the host's, and flies what they pick`() = runTest {
        val world = World.default(catalog)
        val offer = listOf(StockCraft.starterRocket(catalog), StockCraft.sparrow(catalog))
        val server = GameServer(world, ServerConfig(offeredCraft = { offer }, starterSite = "cape"))
        val link = LoopbackTransportPair()
        server.accept(link.serverSide, backgroundScope)
        val client = GameClient(link.clientSide, "Guest", catalog.contentHash, "install-Guest", choosing = true)
        client.connect(backgroundScope)
        pumpUntil(server, "the offer") { client.connected && client.offered.size == offer.size }
        assertEquals(offer.size, client.offeredCount)
        assertEquals("cape", client.offeredSite)
        assertEquals("no rocket handed out", null, client.controlledVessel)
        assertTrue(world.vessels.none { it.owner == "install-Guest" })
        // Their pick, a plane, goes where planes go.
        client.send(com.rm.apogee.core.world.Command.SpawnCraft(client.offered[1], "airfield"))
        pumpUntil(server, "the plane") { client.controlledVessel != null }
        assertEquals("Sparrow", world.vessel(VesselId(client.controlledVessel!!))!!.design.name)
        assertEquals("airfield", nearestSite(world.vessel(VesselId(client.controlledVessel!!))!!.body.position))
    }

    @Test
    fun `in own time, a player far from everyone warps alone and comes back onto everyone's time`() = runTest {
        val (server, host, guest) = twoPlayers(WarpPolicy.BUBBLES)
        val world = server.world
        // The guest's craft up in a high orbit, far from the host on the pad.
        val craft = world.vessel(VesselId(guest.controlledVessel!!))!!
        val mu = world.system.body("terra").gravitationalParameter
        val orbit = com.rm.apogee.core.orbit.Orbit.circular(2_000_000.0, mu)
        craft.body.position.setTo(orbit.position)
        craft.body.linearVelocity.setTo(orbit.velocity)
        craft.wake()
        repeat(5) { server.stepOnce(); repeat(SETTLE_YIELDS) { yield() } }

        guest.send(Command.SetWarp(1_000.0))
        pumpUntil(server, "the guest ahead") { world.leadOf(craft) > 100.0 }
        assertNull("nobody was asked", host.latestSnapshot?.vote)
        assertEquals("the world itself at real time", 1.0, server.effectiveWarp(), 0.0)
        pumpUntil(server, "the guest told they're ahead") { (guest.latestSnapshot?.vessels?.firstOrNull { it.vessel == craft.id.raw }?.lead ?: 0.0) > 100.0 }
        assertTrue("and their view runs ahead", guest.viewLead > 100.0)

        guest.send(Command.SetWarp(1.0))
        pumpUntil(server, "back on everyone's time") { world.bubbles.isEmpty() }
        assertEquals(0.0, world.leadOf(craft), 0.0)
        assertTrue("still in orbit round Terra", craft.body.position.length > 1_900_000.0)
    }

    @Test
    fun `in own time, near someone else it's asked of everyone`() = runTest {
        val (server, host, guest) = twoPlayers(WarpPolicy.BUBBLES)
        guest.send(Command.SetWarp(1_000.0))
        pumpUntil(server, "the host asked") { host.latestSnapshot?.vote != null }
        assertTrue("no bubble on the pad beside the host", server.world.bubbles.isEmpty())
    }

    /** A player whose link has stopped: says hello, then never takes another byte. */
    private class StalledTransport(hello: com.rm.apogee.core.world.ClientMessage.Hello) : com.rm.apogee.net.Transport {
        override val incoming = kotlinx.coroutines.flow.flow {
            emit(com.rm.apogee.net.Packet(com.rm.apogee.net.Channel.CONTROL, com.rm.apogee.net.Codec.encode(hello)))
            kotlinx.coroutines.awaitCancellation()
        }
        override suspend fun send(packet: com.rm.apogee.net.Packet) = kotlinx.coroutines.awaitCancellation()
        override fun close() {}
    }

    @Test
    fun `a player on a link that's stopped doesn't hold up the world for everyone else`() = runTest {
        val world = World.default(catalog)
        val server = GameServer(world, ServerConfig())
        server.accept(
            StalledTransport(com.rm.apogee.core.world.ClientMessage.Hello(
                com.rm.apogee.core.world.Protocol.VERSION, catalog.contentHash, "Stuck", "install-Stuck",
                terrainGeneration = com.rm.apogee.core.terrain.TerrainField.GENERATION,
                systemHash = com.rm.apogee.core.orbit.SolarSystem.DEFAULT_HASH,
            )),
            backgroundScope,
        )
        val bob = joinClient(server, backgroundScope, "Bob")
        pumpUntil(server, "Bob's craft") { bob.controlledVessel != null }
        val before = world.tick
        val seen = bob.latestSnapshot?.tick ?: 0L
        repeat(120) { server.stepOnce(); repeat(SETTLE_YIELDS) { yield() } }
        assertTrue("the world went on", world.tick >= before + 120)
        pumpUntil(server, "Bob to keep getting snapshots") { (bob.latestSnapshot?.tick ?: 0L) > seen + 60 }
    }

    /** Which launch site [position] (Terra-centred) is nearest. */
    private fun nearestSite(position: com.rm.apogee.core.math.Vec3): String {
        val out = position.copy().normalizeInPlace()
        return World.launchSites.filter { it.bodyId == "terra" }.maxBy { site ->
            val up = com.rm.apogee.core.math.Vec3(
                kotlin.math.cos(site.latitude) * kotlin.math.cos(site.longitude),
                kotlin.math.sin(site.latitude),
                kotlin.math.cos(site.latitude) * kotlin.math.sin(site.longitude),
            )
            out dot up
        }.id
    }

    @Test
    fun `a host picking a site starts there afresh, and joiners start there but keep their own craft`() = runTest {
        val world = World.default(catalog)
        val server = GameServer(world, ServerConfig(freshFlightFor = "install-Host", starterSite = "airfield"))
        val host = joinClient(server, backgroundScope, "Host")
        pumpUntil(server, "the host's craft") { host.controlledVessel != null }
        val guest = joinClient(server, backgroundScope, "Guest")
        pumpUntil(server, "the guest's craft") { guest.controlledVessel != null }
        val guestCraft = guest.controlledVessel!!
        assertEquals("airfield", nearestSite(world.vessel(VesselId(host.controlledVessel!!))!!.body.position))
        assertEquals("airfield", nearestSite(world.vessel(VesselId(guestCraft))!!.body.position))
        // The guest comes back to the same craft.
        val again = joinClient(server, backgroundScope, "Guest")
        pumpUntil(server, "the guest's craft again") { again.controlledVessel != null }
        assertEquals(guestCraft, again.controlledVessel)
    }

    /**
     * A crash that strips parts off. The client sees what the world has: its craft, smaller, the
     * pieces as craft of their own, and none that are gone.
     */
    @Test
    fun `a crash that breaks the craft up reaches the client`() = runTest {
        val world = World.default(catalog)
        val server = GameServer(world, ServerConfig())
        val client = joinClient(server, backgroundScope, "Pilot")
        pumpUntil(server, "a craft") { client.controlledVessel != null }
        val id = client.controlledVessel!!
        val rocket = world.vessel(VesselId(id))!!
        val partsBefore = rocket.design.parts.size
        val up = rocket.body.position.copy().normalizeInPlace()
        rocket.body.position.addScaledInPlace(up, 1.0)
        rocket.body.linearVelocity.addScaledInPlace(up, -60.0)
        rocket.wake()
        repeat(240) {
            server.stepOnce()
            repeat(SETTLE_YIELDS) { yield() }
        }
        // The last pieces might come off in the last ticks, so let the client hear.
        pumpUntil(server, "the client to catch up") {
            client.vessel(id)?.design?.parts?.size == world.vessel(VesselId(id))?.design?.parts?.size &&
                world.vessels.map { it.id.raw }.toSet() == client.vessels.map { it.id }.toSet()
        }
        val survivor = world.vessel(VesselId(id))
        assertNotNull("the pod survives as the craft", survivor)
        assertTrue(survivor!!.design.parts.size < partsBefore)
        assertEquals(survivor.design.parts.size, client.vessel(id)?.design?.parts?.size)
        assertEquals(
            world.vessels.map { it.id.raw }.toSet(),
            client.vessels.map { it.id }.toSet(),
        )
        val kinds = client.partEvents.map { it.kind }.toSet()
        assertTrue("the client heard the blows: $kinds", com.rm.apogee.core.world.PartEventKind.IMPACT in kinds)
        assertTrue("and what they destroyed", com.rm.apogee.core.world.PartEventKind.DESTROYED in kinds)
        assertTrue(
            "and saw the pod was hurt",
            client.vessel(id)!!.latest!!.condition.isNotEmpty(),
        )
    }

    /** The stripe a player picked is kept with the world, and their suits show it to everyone. */
    @Test
    fun `a player's suit stripe reaches the world and the other players`() = runTest {
        val world = World.default(catalog)
        val server = GameServer(world, ServerConfig())
        val alice = joinClient(server, backgroundScope, "Alice", stripe = 5)
        assertEquals(5, world.stripes["install-Alice"])
        pumpUntil(server, "a craft") { alice.controlledVessel != null }
        val rocket = world.vessel(VesselId(alice.controlledVessel!!))!!
        val pilot = rocket.crew.first { it.isNotEmpty() }.first()
        val suit = world.eva(rocket.id.raw, pilot)!!
        suit.ownerName = "Alice"
        val bob = joinClient(server, backgroundScope, "Bob")
        pumpUntil(server, "Bob to see Alice's suit") { bob.vessel(suit.id.raw)?.stripe == 5 }
        assertEquals(com.rm.apogee.core.crew.Crew.visorOf(world.crew.getValue(pilot)), bob.vessel(suit.id.raw)!!.visor)
    }

    /** Pause and warp belong to the solo player; once anyone else is on, time is everyone's. */
    @Test
    fun `alone a player pauses and warps at once`() = runTest {
        val world = World.default(catalog)
        val server = GameServer(world, ServerConfig(allowWarp = true))
        val first = joinClient(server, backgroundScope, "Solo", clientId = "install-solo")
        pumpUntil(server, "a craft") { first.controlledVessel != null }
        first.send(Command.SetWarp(0.0))
        pumpUntil(server, "the pause") { server.paused }
        val paused = world.time
        repeat(10) { server.stepOnce(); repeat(SETTLE_YIELDS) { yield() } }
        assertEquals("paused, the clock stands still", paused, world.time, 0.0)

        first.send(Command.SetWarp(4.0))
        pumpUntil(server, "the warp") { server.requestedWarp == 4.0 && !server.paused }
        val before = world.time
        server.stepOnce()
        assertEquals("four steps a tick", before + 4.0 / 60.0, world.time, 1e-9)

        // Someone arriving ends it.
        joinClient(server, backgroundScope, "Guest", clientId = "install-guest")
        repeat(3) { server.stepOnce(); repeat(SETTLE_YIELDS) { yield() } }
        assertEquals("back to real time", 1.0, server.requestedWarp, 0.0)
    }

    @Test
    fun `held while out of sight, a game stands still and carries on as it was`() = runTest {
        val world = World.default(catalog)
        val server = GameServer(world, ServerConfig(allowWarp = true))
        val solo = joinClient(server, backgroundScope, "Solo", host = true)
        pumpUntil(server, "a craft") { solo.controlledVessel != null }
        server.held = true
        val at = world.time
        repeat(30) { server.stepOnce(); repeat(SETTLE_YIELDS) { yield() } }
        assertEquals("the clock stands still", at, world.time, 0.0)
        server.held = false
        repeat(30) { server.stepOnce(); repeat(SETTLE_YIELDS) { yield() } }
        assertTrue("and goes on", world.time > at)
        // The player's own pause isn't the hold's to undo.
        solo.send(Command.SetWarp(0.0))
        pumpUntil(server, "paused") { server.paused }
        server.held = true
        server.held = false
        assertTrue(server.paused)
    }

    @Test
    fun `two players of the same name are told apart`() = runTest {
        val server = GameServer(World.default(catalog), ServerConfig())
        joinClient(server, backgroundScope, "Pilot", clientId = "install-a")
        joinClient(server, backgroundScope, "Pilot", clientId = "install-b")
        pumpUntil(server, "both in") { server.playerCount == 2 }
        assertNotNull(server.sessionNamed("Pilot"))
        assertNotNull(server.sessionNamed("Pilot 2"))
    }

    @Test
    fun `a game with a password lets in only those who have it`() = runTest {
        val server = GameServer(World.default(catalog), ServerConfig(password = "luna"))
        val host = joinClient(server, backgroundScope, "Host", host = true)
        pumpUntil(server, "the host in, no password asked") { host.connected }
        fun guest(password: String): GameClient {
            val link = LoopbackTransportPair()
            server.accept(link.serverSide, backgroundScope)
            return GameClient(link.clientSide, "Guest", catalog.contentHash, "install-guest", password = password).also { it.connect(backgroundScope) }
        }
        val without = guest("")
        pumpUntil(server, "turned away") { without.rejectionReason != null }
        assertTrue(without.needsPassword)
        val wrong = guest("terra")
        pumpUntil(server, "turned away again") { wrong.rejectionReason != null }
        assertTrue(wrong.needsPassword)
        val right = guest("luna")
        pumpUntil(server, "let in") { right.connected }
    }

    @Test
    fun `the host can send a player out, and they stay out`() = runTest {
        val (server, host, guest) = twoPlayers()
        pumpUntil(server, "both listed") { host.latestSnapshot?.players?.size == 2 }
        assertTrue("the host marked", host.latestSnapshot!!.players.single { it.name == "Host" }.host)
        // A guest can't send anyone out.
        guest.send(Command.Kick("install-Host"))
        repeat(10) { server.stepOnce(); repeat(SETTLE_YIELDS) { yield() } }
        assertEquals(2, server.playerCount)
        host.send(Command.Kick("install-Guest"))
        pumpUntil(server, "sent out") { guest.rejectionReason != null && server.playerCount == 1 }
        val again = joinClient(server, backgroundScope, "Guest")
        assertNotNull("and kept out", again.rejectionReason)
    }

    @Test
    fun `a client whose link drops knows it's lost`() = runTest {
        val server = GameServer(World.default(catalog), ServerConfig())
        val link = LoopbackTransportPair()
        val session = server.accept(link.serverSide, backgroundScope)
        val client = GameClient(link.clientSide, "Guest", catalog.contentHash, "install-guest")
        client.connect(backgroundScope)
        pumpUntil(server, "in") { client.connected }
        assertFalse(client.lost)
        server.disconnect(session)
        link.clientSide.close()
        pumpUntil(server, "lost") { client.lost }
    }

    @Test
    fun `a player back on a new link takes over from their old one at once`() = runTest {
        val (server, host, guest) = twoPlayers()
        pumpUntil(server, "the guest's craft") { guest.controlledVessel != null }
        val craft = guest.controlledVessel!!
        // The old link is never closed, as when Wi-Fi drops.
        val back = joinClient(server, backgroundScope, "Guest")
        pumpUntil(server, "back in") { back.controlledVessel != null }
        assertEquals("their own craft", craft, back.controlledVessel)
        assertEquals("not as a second player", 2, server.playerCount)
        assertEquals("nor renamed", 1, host.latestSnapshot!!.players.count { it.name == "Guest" })
    }

    /** Two players in, the host first. */
    private suspend fun kotlinx.coroutines.test.TestScope.twoPlayers(
        policy: WarpPolicy = WarpPolicy.TOGETHER,
        guestCraft: Boolean = true,
    ): Triple<GameServer, GameClient, GameClient> {
        val server = GameServer(World.default(catalog), ServerConfig(allowWarp = true, warp = policy))
        val host = joinClient(server, backgroundScope, "Host", host = true)
        pumpUntil(server, "the host's craft") { host.controlledVessel != null }
        val guest = if (guestCraft) joinClient(server, backgroundScope, "Guest") else {
            // With nothing to fly: away from the start.
            val link = LoopbackTransportPair()
            server.accept(link.serverSide, backgroundScope)
            GameClient(link.clientSide, "Guest", catalog.contentHash, "install-Guest", choosing = true).also { it.connect(backgroundScope) }
        }
        pumpUntil(server, "the guest in") { guest.connected && server.playerCount == 2 }
        return Triple(server, host, guest)
    }

    @Test
    fun `with others in, warp waits until everyone allows`() = runTest {
        val (server, host, guest) = twoPlayers()
        host.send(Command.SetWarp(100.0))
        pumpUntil(server, "the guest to be asked") { guest.latestSnapshot?.vote?.waiting?.contains("install-Guest") == true }
        assertEquals("not yet", 1.0, server.requestedWarp, 0.0)
        assertTrue("and told", guest.chatHistory().any { it.from.isEmpty() && "asks to warp" in it.text })
        guest.send(Command.AnswerWarp(guest.latestSnapshot!!.vote!!.id, true))
        pumpUntil(server, "the warp") { server.requestedWarp == 100.0 }
        pumpUntil(server, "the vote gone") { guest.latestSnapshot?.vote == null }

        // Anyone can stop it, without asking.
        guest.send(Command.SetWarp(1.0))
        pumpUntil(server, "stopped") { server.requestedWarp == 1.0 }
        assertTrue(host.chatHistory().any { "stopped warp" in it.text })
    }

    @Test
    fun `one no and there's no warp`() = runTest {
        val (server, host, guest) = twoPlayers()
        host.send(Command.WarpTo(1e6, "Luna arrival"))
        pumpUntil(server, "the guest to be asked") { guest.latestSnapshot?.vote != null }
        assertEquals("Luna arrival", guest.latestSnapshot!!.vote!!.label)
        guest.send(Command.AnswerWarp(guest.latestSnapshot!!.vote!!.id, false))
        pumpUntil(server, "the vote gone") { host.latestSnapshot?.vote == null }
        repeat(10) { server.stepOnce(); repeat(SETTLE_YIELDS) { yield() } }
        assertEquals(1.0, server.requestedWarp, 0.0)
        assertTrue(host.chatHistory().any { "said no" in it.text })
    }

    @Test
    fun `a player away counts as allowing after a moment`() = runTest {
        val (server, host, _) = twoPlayers(guestCraft = false)
        host.send(Command.SetWarp(100.0))
        repeat(60) { server.stepOnce(); repeat(SETTLE_YIELDS) { yield() } }
        assertEquals("not straight away", 1.0, server.requestedWarp, 0.0)
        pumpUntil(server, "the warp, five seconds on") { server.requestedWarp == 100.0 }
    }

    @Test
    fun `only the host pauses a shared game`() = runTest {
        val (server, host, guest) = twoPlayers()
        guest.send(Command.SetWarp(0.0))
        repeat(10) { server.stepOnce(); repeat(SETTLE_YIELDS) { yield() } }
        assertFalse("the guest can't", server.paused)
        host.send(Command.SetWarp(0.0))
        pumpUntil(server, "the host can") { server.paused }
        assertEquals(0.0, server.effectiveWarp(), 0.0)
        host.send(Command.SetWarp(1.0))
        pumpUntil(server, "and carry on") { !server.paused }
    }

    @Test
    fun `with the host's say, only the host warps, and at once`() = runTest {
        val (server, host, guest) = twoPlayers(WarpPolicy.HOST)
        guest.send(Command.SetWarp(100.0))
        repeat(10) { server.stepOnce(); repeat(SETTLE_YIELDS) { yield() } }
        assertEquals("the guest can't", 1.0, server.requestedWarp, 0.0)
        assertNull(guest.latestSnapshot?.vote)
        host.send(Command.SetWarp(100.0))
        pumpUntil(server, "the host can, without asking") { server.requestedWarp == 100.0 }
    }

    @Test
    fun `someone arriving or the asker leaving ends a vote`() = runTest {
        val (server, host, guest) = twoPlayers()
        host.send(Command.SetWarp(100.0))
        pumpUntil(server, "asked") { guest.latestSnapshot?.vote != null }
        joinClient(server, backgroundScope, "Third")
        pumpUntil(server, "called off by the arrival") { guest.latestSnapshot?.vote == null }

        guest.send(Command.SetWarp(100.0))
        pumpUntil(server, "asked again") { host.latestSnapshot?.vote != null }
        server.sessionNamed("Guest")?.let { server.disconnect(it) }
        pumpUntil(server, "dropped with the asker") { host.latestSnapshot?.vote == null }
    }

    @Test
    fun `with others in, craft standing on the ground let an agreed warp run at physics warp`() = runTest {
        val (server, host, guest) = twoPlayers()
        host.send(Command.SetWarp(100.0))
        pumpUntil(server, "asked") { guest.latestSnapshot?.vote != null }
        guest.send(Command.AnswerWarp(guest.latestSnapshot!!.vote!!.id, true))
        pumpUntil(server, "agreed") { server.requestedWarp == 100.0 }
        pumpUntil(server, "running") { server.effectiveWarp() > 1.0 }
        assertEquals("", host.latestSnapshot?.heldBy)
    }

    @Test
    fun `with others in, a craft in the air holds an agreed warp to real time`() = runTest {
        val (server, host, guest) = twoPlayers()
        host.send(Command.SetWarp(100.0))
        pumpUntil(server, "asked") { guest.latestSnapshot?.vote != null }
        guest.send(Command.AnswerWarp(guest.latestSnapshot!!.vote!!.id, true))
        pumpUntil(server, "agreed") { server.requestedWarp == 100.0 }
        // The guest lifts off, so their craft wants physics time.
        val craft = server.world.vessel(VesselId(guest.controlledVessel!!))!!
        craft.wake()
        guest.send(Command.Stage(craft.id.raw))
        guest.send(Command.SetThrottle(craft.id.raw, 1.0))
        pumpUntil(server, "off the pad and held") { !server.world.resting(craft) && server.world.maxWarp() <= World.PHYSICS_WARP }
        assertEquals(1.0, server.effectiveWarp(), 0.0)
        pumpUntil(server, "and who for") { host.latestSnapshot?.heldBy == "Guest" }
    }

    @Test
    fun `a dedicated server never pauses`() = runTest {
        val server = GameServer(World.default(catalog), ServerConfig())
        val client = joinClient(server, backgroundScope, "Solo")
        client.send(Command.SetWarp(0.0))
        repeat(5) { server.stepOnce(); repeat(SETTLE_YIELDS) { yield() } }
        assertEquals(1.0, server.effectiveWarp(), 0.0)
    }

    /** A player can take their own craft away, and nobody else's. */
    @Test
    fun `players remove their own craft only`() = runTest {
        val world = World.default(catalog)
        val server = GameServer(world, ServerConfig())
        val alice = joinClient(server, backgroundScope, "Alice", clientId = "install-alice")
        val bob = joinClient(server, backgroundScope, "Bob", clientId = "install-bob")
        pumpUntil(server, "craft for both") { alice.controlledVessel != null && bob.controlledVessel != null }
        val alices = alice.controlledVessel!!
        bob.send(Command.RemoveVessel(alices))
        repeat(5) { server.stepOnce(); repeat(SETTLE_YIELDS) { yield() } }
        assertNotNull("Bob cannot remove Alice's craft", world.vessel(VesselId(alices)))
        alice.send(Command.RemoveVessel(alices))
        pumpUntil(server, "Alice's craft to go") { world.vessel(VesselId(alices)) == null }
        pumpUntil(server, "Alice to be flying nothing") { alice.controlledVessel == null }
    }

    /**
     * Two devices with no name set both arrive as "Pilot". Each gets a craft of its own, matched on
     * identity, not name.
     */
    @Test
    fun `two players sharing a name get a craft each`() = runTest {
        val server = GameServer(World.default(catalog), ServerConfig())
        val first = joinClient(server, backgroundScope, "Pilot", clientId = "install-one")
        val second = joinClient(server, backgroundScope, "Pilot", clientId = "install-two")

        pumpUntil(server, "both to be given craft") {
            first.controlledVessel != null && second.controlledVessel != null
        }
        assertNotEquals(
            "both Pilots were handed the same craft",
            first.controlledVessel,
            second.controlledVessel,
        )
    }

    /** And the other way round: the same install coming back gets its craft again. */
    @Test
    fun `the same install is given its craft back`() = runTest {
        val server = GameServer(World.default(catalog), ServerConfig())
        val first = joinClient(server, backgroundScope, "Pilot", clientId = "install-one")
        pumpUntil(server, "the first craft") { first.controlledVessel != null }
        val original = first.controlledVessel

        // Same device, different name: the name is only a label.
        val again = joinClient(server, backgroundScope, "Commander", clientId = "install-one")
        pumpUntil(server, "the craft to come back") { again.controlledVessel != null }

        assertEquals("a returning install lost its craft", original, again.controlledVessel)
    }

    @Test
    fun `a client completes the handshake and is given a craft`() = runTest {
        val server = GameServer.default(catalog)
        val client = joinClient(server, backgroundScope, "Pilot")

        assertTrue("handshake should have completed", client.connected)
        assertNull(client.rejectionReason)
        assertNotNull("client should be given a vessel to fly", client.controlledVessel)
        assertEquals(1, server.playerCount)
    }

    @Test
    fun `a client with a different part catalogue is refused`() = runTest {
        val server = GameServer.default(catalog)
        val client = joinClient(server, backgroundScope, "Pilot", catalogHash = "not-the-same")

        assertFalse("should not be connected", client.connected)
        // Both are this release, so there's no telling which is older.
        assertEquals(com.rm.apogee.core.world.VersionCheck.UPDATE_BOTH, client.rejectionReason)
        assertEquals(0, server.playerCount)
    }

    /** Same parts, different ground: the client would drive over hills the server doesn't have. */
    @Test
    fun `a client on different terrain is refused`() = runTest {
        val server = GameServer.default(catalog)
        val client = joinClient(
            server, backgroundScope, "Pilot",
            terrainGeneration = com.rm.apogee.core.terrain.TerrainField.GENERATION - 1,
        )

        assertFalse("should not be connected", client.connected)
        assertEquals(com.rm.apogee.core.world.VersionCheck.UPDATE_GAME, client.rejectionReason)
        assertEquals(0, server.playerCount)
    }

    /** What the server answers a raw hello from another release with. */
    @Test
    fun `a refused game is told which side to update`() = runTest {
        val server = GameServer.default(catalog)
        val version = com.rm.apogee.core.world.Protocol.VERSION
        val release = com.rm.apogee.core.world.Protocol.RELEASE
        suspend fun answer(protocol: Int, parts: String, sentRelease: Int): String {
            val link = LoopbackTransportPair()
            server.accept(link.serverSide, backgroundScope)
            link.clientSide.send(com.rm.apogee.net.Packet(com.rm.apogee.net.Channel.CONTROL, com.rm.apogee.net.Codec.encode(com.rm.apogee.core.world.ClientMessage.Hello(
                protocol, parts, "Pilot", "install-raw", com.rm.apogee.core.terrain.TerrainField.GENERATION, server.world.system.contentHash, release = sentRelease,
            ))))
            var reply: com.rm.apogee.net.Packet? = null
            backgroundScope.launch { reply = link.clientSide.incoming.first() }
            pumpUntil(server, "the server to answer") { reply != null }
            val packet = reply!!
            return ((packet.message ?: com.rm.apogee.net.Codec.decodeServerMessage(packet.bytes)) as com.rm.apogee.core.world.ServerMessage.Rejected).reason
        }
        val check = com.rm.apogee.core.world.VersionCheck
        assertEquals("older protocol", check.UPDATE_GAME, answer(version - 1, catalog.contentHash, 0))
        assertEquals("newer protocol", check.UPDATE_SERVER, answer(version + 1, catalog.contentHash, release + 1))
        assertEquals("0.11.0 with other parts", check.UPDATE_GAME, answer(version, "other", 0))
        assertEquals("a later release with other parts", check.UPDATE_SERVER, answer(version, "other", release + 1))
        assertEquals(0, server.playerCount)
    }

    /**
     * In a career each player gets their own career, no craft, and can't launch what they haven't
     * unlocked.
     */
    @Test
    fun `a career refuses what a player hasn't unlocked, and each player has their own`() = runTest {
        val server = GameServer.default(catalog)
        server.world.program = com.rm.apogee.core.career.Program()
        val alice = joinClient(server, backgroundScope, "Alice")
        pumpUntil(server, "Alice's career to arrive") { alice.career != null }
        assertEquals(com.rm.apogee.core.world.WorldSave.MODE_CAREER, alice.mode)
        assertTrue("handed a craft", alice.vessels.none { it.owner == "install-Alice" })
        // The stock rocket needs a vacuum engine she hasn't got.
        alice.send(Command.SpawnCraft(com.rm.apogee.core.craft.StockCraft.starterRocket(catalog), "cape"))
        pumpUntil(server, "the launch to be refused") { alice.refusals.isNotEmpty() }
        assertTrue(alice.refusals.peek()!!.contains("Not unlocked"))
        // Unlocking spends her insight, not Bob's.
        val bob = joinClient(server, backgroundScope, "Bob")
        pumpUntil(server, "Bob's career to arrive") { bob.career != null }
        val before = alice.career!!.insight
        alice.send(Command.Unlock("tanks"))
        pumpUntil(server, "Alice's unlock to arrive") { alice.career?.has("tanks") == true }
        assertTrue(alice.career!!.insight < before)
        repeat(20) { server.stepOnce(); yield() }
        assertFalse(bob.career!!.has("tanks"))
    }

    /** A feat reaches the player who pulled it off, as a banner and in their career, and nobody else. */
    @Test
    fun `a feat is told to its owner alone`() = runTest {
        val server = GameServer.default(catalog)
        server.world.program = com.rm.apogee.core.career.Program()
        val alice = joinClient(server, backgroundScope, "Alice")
        val bob = joinClient(server, backgroundScope, "Bob")
        pumpUntil(server, "careers to arrive") { alice.career != null && bob.career != null }
        // Two of Alice's craft side by side in orbit: a rendezvous.
        val world = server.world
        val terra = world.system.body("terra")
        val r = terra.radius + 200_000.0
        val v = com.rm.apogee.core.math.Vec3(0.0, 0.0, kotlin.math.sqrt(terra.gravitationalParameter / r))
        for (z in listOf(0.0, 20.0)) {
            val craft = world.spawnAt(
                com.rm.apogee.core.craft.StockCraft.sounder(catalog), "terra",
                com.rm.apogee.core.math.Vec3(r, 0.0, z), v.copy(), com.rm.apogee.core.math.Quat.identity(),
            )
            world.assignOwner(craft, "install-Alice")
        }
        // Orbit first (they're in one), and the rendezvous with it.
        pumpUntil(server, "Alice's rendezvous to arrive") { alice.feats.any { it.title == "Rendezvous" } }
        pumpUntil(server, "Alice's career to show it") { alice.career?.feats?.containsKey("rendezvous") == true }
        repeat(20) { server.stepOnce(); yield() }
        assertTrue(bob.feats.isEmpty())
        assertFalse(bob.career!!.feats.containsKey("rendezvous"))
    }

    /** A Grand Tour's details reach the player whose crew made it, with its craft for a picture, and nobody else. */
    @Test
    fun `a Grand Tour is sent to its owner alone`() = runTest {
        val server = GameServer.default(catalog)
        val world = server.world
        world.program = com.rm.apogee.core.career.Program()
        val alice = joinClient(server, backgroundScope, "Alice")
        val bob = joinClient(server, backgroundScope, "Bob")
        pumpUntil(server, "careers to arrive") { alice.career != null && bob.career != null }
        val craft = world.spawnOnSurface(StockCraft.lander(catalog), World.launchSites.first { it.id == "cape" })
        world.assignOwner(craft, "install-Alice")
        world.seatCrew(craft)
        val who = craft.crew.first { it.isNotEmpty() }.first()
        pumpUntil(server, "the crew to be down at the Cape", maxTicks = 2_000) { world.logbooks.tripOf(who)?.ground == "terra" }
        world.logbooks.tripOf(who)!!.apply {
            leftGround = 0.0
            worlds.addAll(listOf("luna", "rubra", "celer"))
            up = true
        }
        // Down from a flight, with them home from three worlds.
        craft.wake()
        craft.trip!!.airborne = true
        pumpUntil(server, "Alice's Grand Tour to arrive", maxTicks = 2_000) { alice.career?.grandTour != null }
        assertEquals(listOf("luna", "rubra", "celer"), alice.career!!.grandTour!!.worlds)
        assertEquals(craft.design, alice.career!!.grandTour!!.design)
        repeat(20) { server.stepOnce(); yield() }
        assertNull(bob.career!!.grandTour)
        assertFalse(bob.career!!.feats.containsKey("grand-tour"))
    }

    /** Set out in the world's first hours and warped days on alone, a trip still counts, as long as it was for whoever flew it. */
    @Test
    fun `a trip flown in a warp bubble counts, with its own length and the world's day`() = runTest {
        val (server, _, guest) = twoPlayers(WarpPolicy.BUBBLES)
        val world = server.world
        world.program = com.rm.apogee.core.career.Program()
        world.skipTo(3_600.0)
        val craft = world.vessel(VesselId(guest.controlledVessel!!))!!
        world.program!!.launched(craft)
        world.seatCrew(craft)
        val who = craft.crew.first { it.isNotEmpty() }.first()
        suspend fun pump(what: String, until: () -> Boolean) = pumpUntil(server, what, maxTicks = 3_000, condition = until)
        fun trip() = world.logbooks.tripOf(who)
        var pad = 3
        // Still over [bodyId]'s first site, [height] metres further up than it would rest.
        fun putOver(bodyId: String, height: Double) {
            val site = World.launchSites.first { if (bodyId == "terra") it.id == "cape" else it.bodyId == bodyId }
            val stand = world.spawnOnSurface(craft.design, site, pad = pad++)
            craft.referenceBodyId = site.bodyId
            craft.body.position.setTo(stand.body.position).addScaledInPlace(stand.body.position.normalized(), height)
            craft.body.orientation.setTo(stand.body.orientation)
            craft.body.angularVelocity.setZero()
            world.attractorFor(craft).surfaceVelocityAt(craft.body.position, craft.body.linearVelocity)
            world.destroy(stand.id, World.RESET_REASON)
            craft.wake(); craft.touchingGround = false; craft.countGrounded(false, 1.0)
        }
        suspend fun orbit() {
            val orbit = com.rm.apogee.core.orbit.Orbit.circular(2_000_000.0, world.system.body("terra").gravitationalParameter)
            craft.referenceBodyId = "terra"
            craft.body.position.setTo(orbit.position)
            craft.body.linearVelocity.setTo(orbit.velocity)
            craft.body.angularVelocity.setZero()
            craft.wake(); craft.touchingGround = false; craft.countGrounded(false, 1.0)
            repeat(30) { server.stepOnce(); repeat(SETTLE_YIELDS) { yield() } }
        }
        pump("the crew to be down at the Cape") { trip()?.ground == "terra" }
        putOver("terra", 60.0)
        pump("lift-off") { trip()!!.up }
        val left = world.time
        orbit()
        // Three days on alone, then Luna.
        guest.send(Command.SetWarp(100_000.0))
        pump("three days ahead") { world.leadOf(craft) > 3 * 86_400.0 }
        var lead = 0.0
        fun leading() { if (world.leadOf(craft) > 0.0) lead = world.leadOf(craft) }
        for (body in listOf("luna", "rubra", "celer")) {
            putOver(body, 0.2)
            pump("a landing on $body") { leading(); body in trip()!!.worlds }
            if (body == "luna") {
                assertTrue("still in the bubble", world.leadOf(craft) > 0.0)
                guest.send(Command.SetWarp(1.0))
                pump("back on the world's clock") { leading(); world.bubbles.isEmpty() }
            }
            orbit()
        }
        assertTrue("$lead s ahead", lead > 3 * 86_400.0)
        putOver("terra", 0.5)
        pump("home") { !trip()!!.up }

        val owner = craft.owner
        val took = lead + world.time - left
        val tour = world.program!!.careerOf(owner).grandTour
        assertNotNull("no Grand Tour", tour)
        assertEquals(listOf("luna", "rubra", "celer"), tour!!.worlds)
        assertEquals("its length", took, tour.seconds, 5.0)
        assertEquals("the world's day", world.time, tour.at, 5.0)
        val book = world.logbooks.of(owner)
        assertEquals(took, book.longestTrip!!.seconds, 5.0)
        assertEquals(took, book.fastestTrip!!.seconds, 5.0)
        assertEquals(took, book.best(com.rm.apogee.core.career.Best.LONGEST_FLIGHT)!!.value, 5.0)
        for ((id, entry) in book.worlds) assertTrue("$id first reached at ${entry.at}, now ${world.time}", entry.at in left..world.time)
        for ((id, entry) in book.bests) assertTrue("$id set at ${entry.at}, now ${world.time}", entry.at in 0.0..world.time)
        pump("the guest told") { guest.career?.grandTour?.worlds?.size == 3 }
    }

    /** In free play each player is sent their own logbook, and only its owner is told of a new best. */
    @Test
    fun `each player gets their own logbook, and a new best is told quietly to its owner alone`() = runTest {
        val server = GameServer.default(catalog)
        val alice = joinClient(server, backgroundScope, "Alice")
        val bob = joinClient(server, backgroundScope, "Bob")
        pumpUntil(server, "logbooks to arrive") { alice.logbook != null && bob.logbook != null }
        assertEquals("install-Alice", alice.logbook!!.owner)
        assertEquals("install-Bob", bob.logbook!!.owner)
        val world = server.world
        val r = world.system.body("terra").radius
        fun thrown(height: Double) = world.spawnAt(
            StockCraft.probe(catalog), "terra", com.rm.apogee.core.math.Vec3(r + height, 0.0, 0.0),
            com.rm.apogee.core.math.Vec3(50.0, 0.0, 0.0), com.rm.apogee.core.math.Quat.identity(),
        ).also { world.assignOwner(it, "install-Alice") }
        thrown(300_000.0)
        pumpUntil(server, "Alice's first best", maxTicks = 1_200) { alice.logbook!!.bests.size >= 2 }
        assertTrue("nothing told on a first flight", alice.feats.isEmpty())
        thrown(600_000.0)
        pumpUntil(server, "Alice's new best to be told", maxTicks = 2_400) { alice.feats.isNotEmpty() }
        assertTrue(alice.feats.all { it.quiet && it.insight == 0 })
        assertTrue(bob.feats.isEmpty())
        assertTrue(bob.logbook!!.bests.isEmpty())
    }

    /** A probe racing outward beats its own distance many times a second. */
    @Test
    fun `a logbook that keeps changing is sent every few seconds, and the last of it always is`() = runTest {
        val server = GameServer.default(catalog)
        val alice = joinClient(server, backgroundScope, "Alice")
        pumpUntil(server, "her logbook") { alice.logbook != null }
        val world = server.world
        val craft = world.spawnAt(
            StockCraft.probe(catalog), "terra", com.rm.apogee.core.math.Vec3(0.0, world.system.body("terra").radius + 300_000.0, 0.0),
            com.rm.apogee.core.math.Vec3(0.0, 3_000_000.0, 0.0), com.rm.apogee.core.math.Quat.identity(),
        )
        world.assignOwner(craft, "install-Alice")
        val sent = ArrayList<Int>()
        var made = 0
        var had = alice.logbook
        var was = world.logbooks.find("install-Alice")
        repeat(180) { tick ->
            server.stepOnce(); repeat(SETTLE_YIELDS) { yield() }
            if (alice.logbook !== had) { had = alice.logbook; sent += tick }
            world.logbooks.find("install-Alice").let { if (it !== was) { was = it; made++ } }
        }
        // Here each step is one of the rounds the server counts four of a second, so one goes out every 16.
        // They're counted, since a busy machine can deliver one several steps late.
        assertTrue("changed $made times, sent at $sent", made > sent.size && sent.size > 1)
        assertTrue("sent at $sent", sent.size <= 180 / 16 + 1)
        world.destroy(craft.id, World.RESET_REASON)
        repeat(400) { server.stepOnce(); repeat(SETTLE_YIELDS) { yield() } }
        assertEquals(world.logbooks.find("install-Alice"), alice.logbook)
    }

    /** A feat earned before its owner joins is told once they have. */
    @Test
    fun `a feat earned while its owner is away is told when they join`() = runTest {
        val server = GameServer.default(catalog)
        server.world.program = com.rm.apogee.core.career.Program()
        val world = server.world
        val terra = world.system.body("terra")
        val r = terra.radius + 200_000.0
        val v = com.rm.apogee.core.math.Vec3(0.0, 0.0, kotlin.math.sqrt(terra.gravitationalParameter / r))
        for (z in listOf(0.0, 20.0)) {
            val craft = world.spawnAt(
                com.rm.apogee.core.craft.StockCraft.sounder(catalog), "terra",
                com.rm.apogee.core.math.Vec3(r, 0.0, z), v.copy(), com.rm.apogee.core.math.Quat.identity(),
            )
            world.assignOwner(craft, "install-Carol")
        }
        // Nobody's here, but the feats are earned all the same.
        repeat(30) { server.stepOnce(); yield() }
        assertTrue(world.program!!.careerOf("install-Carol").feats.containsKey("rendezvous"))
        val carol = joinClient(server, backgroundScope, "Carol")
        pumpUntil(server, "Carol's rendezvous to be told") { carol.feats.any { it.title == "Rendezvous" } }
    }

    /** Same parts and ground, different planets. */
    @Test
    fun `a client with a different solar system is refused`() = runTest {
        val server = GameServer.default(catalog)
        val client = joinClient(server, backgroundScope, "Pilot", systemHash = "0123456789abcdef")

        assertFalse("should not be connected", client.connected)
        assertTrue(
            "reason: ${client.rejectionReason}",
            client.rejectionReason == com.rm.apogee.core.world.VersionCheck.UPDATE_BOTH,
        )
        assertEquals(0, server.playerCount)
    }

    /** A felled tree is gone for players already there and for ones who join later. */
    @Test
    fun `a felled tree is gone for every player`() = runTest {
        val server = GameServer.default(catalog)
        val there = joinClient(server, backgroundScope, "Alice")
        server.world.fell(123_456L)
        pumpUntil(server, "the fall to reach Alice") { 123_456L in there.felledScatter }

        val late = joinClient(server, backgroundScope, "Bob")
        pumpUntil(server, "the fall to reach Bob on joining") { 123_456L in late.felledScatter }
        assertTrue(late.felledRevision > 0)
    }

    @Test
    fun `a player joining is told what's been surveyed, with nothing knocked down`() = runTest {
        val server = GameServer.default(catalog)
        server.world.surveyed += "rubra"
        val client = joinClient(server, backgroundScope, "Alice")
        pumpUntil(server, "the survey to reach Alice") { "rubra" in client.surveyed }
    }

    /** A player watching someone else's aircraft sees its control surfaces where the server has them. */
    @Test
    fun `another player sees the same control surface deflection`() = runTest {
        val server = GameServer.default(catalog)
        val watcher = joinClient(server, backgroundScope, "Watcher")
        val pilot = joinClient(server, backgroundScope, "Pilot")
        val plane = server.world.spawnOnSurface(
            com.rm.apogee.core.craft.StockCraft.aeroplane(catalog),
            com.rm.apogee.core.world.World.launchSites.first(),
        )
        server.world.assignOwner(plane, pilot.clientId)
        server.sessionNamed("Pilot")!!.controlledVessel = plane.id
        plane.control.pitch = 0.6
        plane.control.roll = -0.3
        val values = com.rm.apogee.core.world.VesselPose.Values()
        pumpUntil(server, "the watcher to receive the plane's pose") {
            val seen = watcher.vessel(plane.id.raw)?.latest ?: return@pumpUntil false
            val defs = seen.let { plane.defs }
            com.rm.apogee.core.world.VesselPose.decode(defs, seen.pose, values) &&
                values.deflection.any { kotlin.math.abs(it) > 0.1 }
        }
        var compared = 0
        for (i in plane.defs.indices) {
            if (plane.defs[i].module<com.rm.apogee.core.part.AeroSurface>()?.controllable != true) continue
            assertEquals(
                "surface $i",
                plane.surfaceDeflection[i], values.deflection[i],
                com.rm.apogee.core.world.VesselPose.RESOLUTION * 2,
            )
            compared++
        }
        assertTrue("expected surfaces to compare, got $compared", compared >= 3)
    }

    @Test
    fun `switching craft and disconnecting update which human pilots hold warp`() = runTest {
        val world = World.default(catalog)
        val server = GameServer(world, ServerConfig(allowWarp = true))
        val pilot = joinClient(server, backgroundScope, "Pilot")
        val orbiter = world.vessel(VesselId(pilot.controlledVessel!!))!!
        val body = world.attractorFor(orbiter)
        val orbit = com.rm.apogee.core.orbit.Orbit.circular(body.radius + 250_000.0, body.gravitationalParameter)
        orbiter.wake()
        orbiter.body.position.setTo(orbit.position)
        orbiter.body.linearVelocity.setTo(orbit.velocity)
        val plane = world.spawnOnSurface(StockCraft.sparrow(catalog), World.launchSites.first { it.id == "airfield" })
        world.assignOwner(plane, pilot.clientId)
        plane.control.throttle = 1.0
        plane.control.sasEnabled = true
        server.stepOnce()
        assertEquals("unattended aircraft doesn't hold the orbiter back", 100.0, world.maxWarp(), 0.0)
        assertEquals("abandoned throttle released", 0.0, plane.control.throttle, 0.0)

        pilot.send(Command.SwitchVessel(plane.id.raw))
        pumpUntil(server, "at the plane's controls") { pilot.controlledVessel == plane.id.raw }
        // A pilot in the air must still be protected from someone else's warp.
        plane.wake()
        plane.body.position.addScaledInPlace(plane.body.position.normalized(), 1_000.0)
        server.stepOnce()
        assertEquals(4.0, world.maxWarp(), 0.0)

        pilot.send(Command.SwitchVessel(orbiter.id.raw))
        pumpUntil(server, "back in orbit") { pilot.controlledVessel == orbiter.id.raw }
        assertEquals(100.0, world.maxWarp(), 0.0)
        server.disconnect(server.sessionNamed("Pilot")!!)
        server.stepOnce()
        assertEquals("a disconnected pilot no longer holds warp", 1_000_000.0, world.maxWarp(), 0.0)
    }

    /**
     * A fresh flight clears away the craft flown last time and starts a new one, leaving anything
     * else the player owns (a base, say) alone.
     */
    @Test
    fun `a fresh flight replaces the craft flown last time, and only that one`() = runTest {
        val world = com.rm.apogee.core.world.World.default(catalog)
        val first = GameServer(world)
        val client = joinClient(first, backgroundScope, "Pilot")
        pumpUntil(first, "the first flight's craft") { client.controlledVessel != null }
        val flown = client.controlledVessel!!
        // A base the player also owns, parked somewhere else.
        val base = world.spawnOnSurface(
            com.rm.apogee.core.craft.StockCraft.rover(catalog),
            com.rm.apogee.core.world.World.launchSites.first(), pad = 3,
        ).also { it.owner = client.clientId }

        val second = GameServer(world, ServerConfig(freshFlight = true))
        val again = joinClient(second, backgroundScope, "Pilot", clientId = client.clientId)
        pumpUntil(second, "the second flight's craft") { again.controlledVessel != null }

        assertNotEquals("a new craft, not the old one", flown, again.controlledVessel)
        assertNull("the last flight's craft is gone", world.vessel(VesselId(flown)))
        assertNotNull("the parked base is not", world.vessel(base.id))
    }

    @Test
    fun `two clients in one world see each other's craft`() = runTest {
        val server = GameServer.default(catalog)
        val alice = joinClient(server, backgroundScope, "Alice")
        val bob = joinClient(server, backgroundScope, "Bob")

        pumpUntil(server, "both clients to see both craft") {
            alice.vessels.count { it.owner != World.WORLD_OWNER } == 2 && bob.vessels.count { it.owner != World.WORLD_OWNER } == 2
        }

        assertEquals(2, server.playerCount)
        assertNotNull(
            "Alice should know the structure of Bob's craft",
            alice.vessel(bob.controlledVessel!!)?.design,
        )
        assertNotNull(
            "and Bob should know Alice's",
            bob.vessel(alice.controlledVessel!!)?.design,
        )
    }

    @Test
    fun `one client's throttle moves its craft for the other to see`() = runTest {
        val server = GameServer.default(catalog)
        val alice = joinClient(server, backgroundScope, "Alice")
        val bob = joinClient(server, backgroundScope, "Bob")
        pumpUntil(server, "both clients to see both craft") {
            alice.vessels.count { it.owner != World.WORLD_OWNER } == 2 && bob.vessels.count { it.owner != World.WORLD_OWNER } == 2
        }

        val aliceVessel = alice.controlledVessel!!
        val startAltitude = server.world.vessel(VesselId(aliceVessel))!!.body.position.length

        alice.send(Command.Stage(aliceVessel))
        alice.send(Command.SetThrottle(aliceVessel, 1.0))
        pumpUntil(server, "the server to apply Alice's throttle") {
            server.world.vessel(VesselId(aliceVessel))?.control?.throttle == 1.0
        }

        repeat(400) { server.stepOnce() }
        repeat(SETTLE_YIELDS) { yield() }

        val endAltitude = server.world.vessel(VesselId(aliceVessel))!!.body.position.length
        assertTrue(
            "Alice's craft should have climbed ($startAltitude -> $endAltitude)",
            endAltitude > startAltitude + 5.0,
        )

        // Bob gets it without ever having asked, and sees it climb.
        pumpUntil(server, "Bob to see Alice's craft climb") {
            (bob.vessel(aliceVessel)?.latest?.position?.length ?: 0.0) > startAltitude + 5.0
        }
        assertTrue("and not asleep", bob.vessel(aliceVessel)?.latest?.asleep == false)
    }

    /** Out on EVA into another player's empty seat, so aboard and along for the ride. */
    @Test
    fun `a player who boards another's craft rides as a passenger`() = runTest {
        val world = World.default(catalog)
        val server = GameServer(world, ServerConfig())
        val alice = joinClient(server, backgroundScope, "Alice", clientId = "install-alice")
        val bob = joinClient(server, backgroundScope, "Bob", clientId = "install-bob")
        pumpUntil(server, "craft for both") { alice.controlledVessel != null && bob.controlledVessel != null }
        val alices = world.vessel(VesselId(alice.controlledVessel!!))!!
        val bobs = world.vessel(VesselId(bob.controlledVessel!!))!!
        // Alice steps out, leaving her pod empty.
        alice.send(Command.Eva(alices.id.raw, alices.crew.first { it.isNotEmpty() }.first()))
        pumpUntil(server, "Alice on EVA") { alice.controlledVessel != alices.id.raw }
        // Bob steps out, and up beside Alice's pod.
        val bobCrew = bobs.crew.first { it.isNotEmpty() }.first()
        bob.send(Command.Eva(bobs.id.raw, bobCrew))
        pumpUntil(server, "Bob on EVA") { bob.controlledVessel != bobs.id.raw }
        val suit = world.vessel(VesselId(bob.controlledVessel!!))!!
        val pod = alices.defs.indexOfFirst { it.id == "pod-halo" }
        suit.body.position.setTo(alices.partPositionWorld(pod)).addScaledInPlace(alices.body.position.normalized().cross(com.rm.apogee.core.math.Vec3.unitY()).normalizeInPlace(), 1.2)
        suit.body.linearVelocity.setTo(alices.body.linearVelocity)
        bob.send(Command.Board(suit.id.raw, alices.id.raw))
        pumpUntil(server, "Bob aboard Alice's craft") { bob.controlledVessel == alices.id.raw }
        assertEquals(alices.id.raw, world.crew.getValue(bobCrew).vessel)
        bob.send(Command.SetThrottle(alices.id.raw, 1.0))
        repeat(5) { server.stepOnce(); repeat(SETTLE_YIELDS) { yield() } }
        assertEquals("a passenger worked the throttle", 0.0, alices.control.throttle, 0.0)
    }

    @Test
    fun `a client can't fly a craft it doesn't own`() = runTest {
        val server = GameServer.default(catalog)
        val alice = joinClient(server, backgroundScope, "Alice")
        val bob = joinClient(server, backgroundScope, "Bob")
        pumpUntil(server, "both clients to be flying something") {
            alice.controlledVessel != null && bob.controlledVessel != null
        }

        val alicesVessel = VesselId(alice.controlledVessel!!)

        // Bob tries to throttle up Alice's rocket.
        bob.send(Command.SetThrottle(alicesVessel.raw, 1.0))
        repeat(20) { server.stepOnce(); repeat(SETTLE_YIELDS) { yield() } }

        assertEquals(
            "an unauthorised command must be discarded",
            0.0,
            server.world.vessel(alicesVessel)!!.control.throttle,
            0.0,
        )
    }

    /** The server tells the pilot what's left in the tanks, for the HUD and the replica. */
    @Test
    fun `the pilot is told what is left in the tanks`() = runTest {
        val server = GameServer.default(catalog)
        val client = joinClient(server, backgroundScope, "Pilot")
        pumpUntil(server, "the client to know its craft") {
            client.controlledVessel?.let { client.vessel(it)?.fuel } != null
        }
        val id = client.controlledVessel!!
        val full = client.vessel(id)!!.fuel!!.sum()

        client.send(Command.Stage(id))
        client.send(Command.SetThrottle(id, 1.0))
        pumpUntil(server, "the burn to show in the tanks", maxTicks = 600) {
            (client.vessel(id)?.fuel?.sum() ?: full) < full * 0.97f
        }
        val server0 = server.world.vessel(VesselId(id))!!
        assertEquals(
            "the client's figures are the server's",
            server0.flatResources().sum().toDouble(), client.vessel(id)!!.fuel!!.sum().toDouble(), full * 0.02,
        )
    }

    /** Every device works out the same weather from the config sent in the welcome. */
    @Test
    fun `a client is told what the weather is made of`() = runTest {
        val wild = com.rm.apogee.core.weather.WeatherConfig(intensity = com.rm.apogee.core.weather.WeatherIntensity.WILD)
        val server = GameServer(World.default(catalog), ServerConfig(weatherIntensity = com.rm.apogee.core.weather.WeatherIntensity.WILD))
        val client = joinClient(server, backgroundScope, "Pilot")
        assertEquals(wild, client.weather)
        assertEquals(wild, server.world.weatherConfig)
    }

    @Test
    fun `staging is reflected back to the client`() = runTest {
        val server = GameServer.default(catalog)
        val client = joinClient(server, backgroundScope, "Pilot")
        // controlledVessel arrives in the welcome, but the structure is a separate message, so
        // wait for that too.
        pumpUntil(server, "the client to know its craft's structure") {
            client.controlledVessel?.let { client.vessel(it) != null } == true
        }

        val vesselId = client.controlledVessel!!
        assertEquals(0, client.vessel(vesselId)!!.currentStage)

        client.send(Command.Stage(vesselId))
        // A plain stage changes no part list, so the server must send structure for it too.
        pumpUntil(server, "the stage change to reach the client") {
            client.vessel(vesselId)!!.currentStage == 1
        }

        assertTrue(
            "the lit engine should be marked activated",
            client.vessel(vesselId)!!.activatedParts.isNotEmpty(),
        )
    }

    @Test
    fun `two players spawn on separate pads`() = runTest {
        val server = GameServer.default(catalog)
        val alice = joinClient(server, backgroundScope, "Alice")
        val bob = joinClient(server, backgroundScope, "Bob")
        pumpUntil(server, "both to be flying something") {
            alice.controlledVessel != null && bob.controlledVessel != null
        }

        val one = server.world.vessel(VesselId(alice.controlledVessel!!))!!
        val two = server.world.vessel(VesselId(bob.controlledVessel!!))!!
        val separation = one.body.position.distanceTo(two.body.position)

        // Both at one point would put one craft inside the other.
        assertTrue(
            "craft should spawn clear of each other, were ${separation}m apart",
            separation > 20.0,
        )
        assertTrue(
            "but still at the same launch site, were ${separation}m apart",
            separation < 200.0,
        )
    }

    /** A craft left on the pad from before a restart keeps it; a new player's goes beside it. */
    @Test
    fun `a new player's craft goes beside one left on the pad, not into it`() = runTest {
        val server = GameServer.default(catalog)
        val parked = server.world.spawnOnSurface(
            com.rm.apogee.core.craft.StockCraft.starterRocket(catalog),
            com.rm.apogee.core.world.World.launchSites.first(),
        )
        val client = joinClient(server, backgroundScope, "Newcomer")
        pumpUntil(server, "the newcomer to be flying something") { client.controlledVessel != null }

        val mine = server.world.vessel(VesselId(client.controlledVessel!!))!!
        val separation = mine.body.position.distanceTo(parked.body.position)
        assertTrue("clear of the parked craft, were ${separation}m apart", separation > 20.0)
        assertTrue("and close by, were ${separation}m apart", separation < 100.0)
    }

    /** Log off in flight, come back, and you're still up there in the same craft. */
    @Test
    fun `a returning player gets their own craft back`() = runTest {
        val server = GameServer.default(catalog)
        val alice = joinClient(server, backgroundScope, "Alice")
        pumpUntil(server, "Alice to be flying something") { alice.controlledVessel != null }

        val hers = VesselId(alice.controlledVessel!!)
        // Fly it up, then leave.
        server.world.apply(Command.Stage(hers.raw))
        server.world.apply(Command.SetThrottle(hers.raw, 1.0))
        repeat(600) { server.stepOnce() }
        val altitude = server.world.vessel(hers)!!.body.position.length
        alice.close()
        pumpUntil(server, "Alice to be noticed gone") { server.playerCount == 0 }

        val backAgain = joinClient(server, backgroundScope, "Alice")
        pumpUntil(server, "Alice to be flying again") { backAgain.controlledVessel != null }

        assertEquals(
            "she should be given the same craft, not a fresh one on the pad",
            hers.raw,
            backAgain.controlledVessel,
        )
        // Near where she left it: the world doesn't pause, so it keeps climbing while she's away.
        val now = server.world.vessel(hers)!!.body.position.length
        assertEquals("she should rejoin near where she left off", altitude, now, 100.0)
        assertTrue(
            "and certainly not back on the launch pad",
            now > server.world.system.body("terra").radius + 100.0,
        )
        assertEquals("with no second craft spawned", 1, server.world.vessels.count { it.owner != World.WORLD_OWNER })
    }

    @Test
    fun `a different player gets their own craft`() = runTest {
        val server = GameServer.default(catalog)
        val alice = joinClient(server, backgroundScope, "Alice")
        val bob = joinClient(server, backgroundScope, "Bob")
        pumpUntil(server, "both to be flying") {
            alice.controlledVessel != null && bob.controlledVessel != null
        }

        assertTrue(
            "two players must not be handed the same craft",
            alice.controlledVessel != bob.controlledVessel,
        )
        assertEquals(2, server.world.vessels.count { it.owner != World.WORLD_OWNER })
    }

    @Test
    fun `a full server refuses with a reason`() = runTest {
        val server = GameServer(
            world = com.rm.apogee.core.world.World.default(catalog),
            config = ServerConfig(maxPlayers = 1),
        )
        val alice = joinClient(server, backgroundScope, "Alice")
        pumpUntil(server, "Alice to connect") { alice.connected }

        val bob = joinClient(server, backgroundScope, "Bob")

        assertFalse("Bob should not get in", bob.connected)
        assertNotNull("and should be told why", bob.rejectionReason)
        assertTrue(
            "the reason should say full, not something vague: ${bob.rejectionReason}",
            bob.rejectionReason!!.contains("full", ignoreCase = true),
        )
        assertEquals(1, server.playerCount)
    }

    @Test
    fun `chat reaches every connected client`() = runTest {
        val server = GameServer.default(catalog)
        val alice = joinClient(server, backgroundScope, "Alice")
        val bob = joinClient(server, backgroundScope, "Bob")
        pumpUntil(server, "both clients to be flying something") {
            alice.controlledVessel != null && bob.controlledVessel != null
        }

        alice.send(Command.Chat("hello from the pad"))
        pumpUntil(server, "the chat line to reach Bob") {
            bob.chatHistory().any { it.text == "hello from the pad" }
        }
        val line = bob.chatHistory().last()
        assertEquals("Alice", line.from)
        assertEquals("in Alice's colour", com.rm.apogee.core.crew.Crew.stripeFor("install-Alice", null), line.stripe)
        // A blank line isn't passed on.
        alice.send(Command.Chat("   "))
        repeat(20) { server.stepOnce(); repeat(SETTLE_YIELDS) { yield() } }
        assertEquals(1L, bob.chatCount)
    }

    @Test
    fun `each player's craft carry their name and colour`() = runTest {
        val server = GameServer.default(catalog)
        val alice = joinClient(server, backgroundScope, "Alice")
        val bob = joinClient(server, backgroundScope, "Bob")
        pumpUntil(server, "Bob to see Alice's craft") {
            alice.controlledVessel?.let { bob.vessel(it) } != null
        }
        val hers = bob.vessel(alice.controlledVessel!!)!!
        assertEquals("Alice", hers.ownerName)
        assertEquals(com.rm.apogee.core.crew.Crew.stripeFor("install-Alice", null), hers.ownerStripe)
    }

    private companion object {
        /** Yields per pumped tick, to let both sides' coroutines drain. */
        const val SETTLE_YIELDS = 8
    }

    /**
     * Docked, both players are in the one craft and choose who flies it; the server holds to that.
     * Undocked, each is back in their own.
     */
    @Test
    fun `two players dock, choose who flies, and undock back into their own craft`() = runTest {
        val server = GameServer.default(catalog)
        val alice = joinClient(server, backgroundScope, "Alice")
        val bob = joinClient(server, backgroundScope, "Bob")
        pumpUntil(server, "both flying") { alice.controlledVessel != null && bob.controlledVessel != null }
        val site = com.rm.apogee.core.world.World.launchSites.first().id
        val tug = com.rm.apogee.core.craft.StockCraft.portTug(catalog)
        val aliceOld = alice.controlledVessel; val bobOld = bob.controlledVessel
        alice.send(Command.SpawnCraft(tug, site))
        bob.send(Command.SpawnCraft(tug, site))
        pumpUntil(server, "both in tugs") {
            alice.controlledVessel != aliceOld && bob.controlledVessel != bobOld &&
                alice.controlledVessel != null && bob.controlledVessel != null
        }
        val a = server.world.vessel(VesselId(alice.controlledVessel!!))!!
        val b = server.world.vessel(VesselId(bob.controlledVessel!!))!!
        val ring = a.defs.indices.first { a.defs[it].id == "dock-port" }
        val whole = server.world.dockPorts(a, ring, b, ring)!!
        pumpUntil(server, "both in the docked craft") {
            alice.controlledVessel == whole.id.raw && bob.controlledVessel == whole.id.raw
        }
        pumpUntil(server, "both asked who flies") { alice.dockedWith != null && bob.dockedWith != null }
        assertEquals("Bob", alice.dockedWith!!.other)
        assertEquals("either, until they say", "", alice.dockedWith!!.pilot)

        // Bob hands it to Alice, so his throttle is refused and hers goes through.
        bob.send(Command.SetDockPilot(whole.id.raw, alice.clientId))
        pumpUntil(server, "the choice to reach Alice") { alice.dockedWith?.pilot == alice.clientId }
        bob.send(Command.SetThrottle(whole.id.raw, 0.9))
        repeat(20) { server.stepOnce(); repeat(SETTLE_YIELDS) { yield() } }
        assertEquals("Bob is a passenger", 0.0, whole.control.throttle, 0.0)
        alice.send(Command.SetThrottle(whole.id.raw, 0.4))
        pumpUntil(server, "Alice's throttle") { whole.control.throttle == 0.4 }

        // Apart again, each back in their own.
        val joint = whole.defs.indices.first { whole.design.parts[it].dockedFrom != null }
        alice.send(Command.Undock(whole.id.raw, joint))
        pumpUntil(server, "each back in their own craft") {
            alice.controlledVessel != null && bob.controlledVessel != null && alice.controlledVessel != bob.controlledVessel
        }
        assertEquals(alice.clientId, server.world.vessel(VesselId(alice.controlledVessel!!))!!.owner)
        assertEquals(bob.clientId, server.world.vessel(VesselId(bob.controlledVessel!!))!!.owner)
    }
}
