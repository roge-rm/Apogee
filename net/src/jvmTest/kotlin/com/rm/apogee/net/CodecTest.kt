package com.rm.apogee.net

import com.rm.apogee.core.craft.StockCraft
import com.rm.apogee.core.math.Quat
import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.part.StockParts
import com.rm.apogee.core.world.ClientMessage
import com.rm.apogee.core.world.Command
import com.rm.apogee.core.world.Protocol
import com.rm.apogee.core.world.ServerMessage
import com.rm.apogee.core.world.Snapshot
import com.rm.apogee.core.world.StructureUpdate
import com.rm.apogee.core.world.VesselKinematics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class CodecTest {
    private val tour = com.rm.apogee.core.career.GrandTour(
        listOf("luna", "rubra", "celer"), 9.1e6, 1.2e7, "Ada Mercer", "Lander", StockCraft.lander(StockParts.catalog),
    )

    /** A career and its message as 0.11.0 has them. */
    @kotlinx.serialization.Serializable
    private data class OldCareerState(
        val owner: String, val insight: Int = 0, val nodes: List<String> = emptyList(),
        val feats: Map<String, Int> = emptyMap(), val visits: List<String> = emptyList(),
    )

    @kotlinx.serialization.Serializable
    private data class OldCareer(val state: OldCareerState, val firsts: List<com.rm.apogee.core.career.WorldFirst> = emptyList())

    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @Test
    fun `an older client reads a career with a Grand Tour in it, and a newer one a career without`() {
        val format = kotlinx.serialization.protobuf.ProtoBuf { encodeDefaults = false }
        val first = com.rm.apogee.core.career.WorldFirst("luna", "land", "install-1", "Pilot", 1234.5)
        val state = com.rm.apogee.core.career.CareerState("install-1", 42, listOf("tanks"), mapOf("grand-tour" to 0), listOf("luna:land"), tour)
        val sent = format.encodeToByteArray(ServerMessage.Career.serializer(), ServerMessage.Career(state, listOf(first)))
        val old = OldCareer(OldCareerState("install-1", 42, listOf("tanks"), mapOf("grand-tour" to 0), listOf("luna:land")), listOf(first))
        assertEquals(old, format.decodeFromByteArray(OldCareer.serializer(), sent))
        val back = format.decodeFromByteArray(ServerMessage.Career.serializer(), format.encodeToByteArray(OldCareer.serializer(), old))
        assertEquals(ServerMessage.Career(state.copy(grandTour = null), listOf(first)), back)
    }

    /** A hello as 0.11.0 has it. */
    @kotlinx.serialization.Serializable
    private data class OldHello(
        val protocolVersion: Int, val catalogHash: String, val playerName: String, val clientId: String,
        val terrainGeneration: Int = 0, val systemHash: String = "", val stripe: Int = -1, val choosing: Boolean = false, val password: String = "",
    )

    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @Test
    fun `an older server reads a hello with a release in it, and a newer one a hello without`() {
        val format = kotlinx.serialization.protobuf.ProtoBuf { encodeDefaults = false }
        val hello = ClientMessage.Hello(Protocol.VERSION, "parts", "Pilot", "install-1", 9, "worlds", 2, true, "secret", release = Protocol.RELEASE)
        val old = OldHello(Protocol.VERSION, "parts", "Pilot", "install-1", 9, "worlds", 2, true, "secret")
        assertEquals(old, format.decodeFromByteArray(OldHello.serializer(), format.encodeToByteArray(ClientMessage.Hello.serializer(), hello)))
        assertEquals(hello.copy(release = 0), format.decodeFromByteArray(ClientMessage.Hello.serializer(), format.encodeToByteArray(OldHello.serializer(), old)))
        assertEquals(hello, Codec.decodeClientMessage(Codec.encode(hello)))
    }

    /** The first of a craft's systems, as an older client has them. */
    @kotlinx.serialization.Serializable
    private data class OldSystems(val vessel: Long, val charge: Float, val capacity: Float)

    @OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)
    @Test
    fun `an older client reads a craft's systems with a landing spot in them, and a newer one those without`() {
        val format = kotlinx.serialization.protobuf.ProtoBuf { encodeDefaults = false }
        fun sent(systems: ServerMessage.CraftSystems) = format.encodeToByteArray(ServerMessage.CraftSystems.serializer(), systems)
        val plain = ServerMessage.CraftSystems(7, charge = 12.5f, capacity = 30f, net = 0f, powered = true, signal = com.rm.apogee.core.world.Signal.DIRECT, relays = listOf(9), controllable = true, needsSignal = false, deployed = false)
        val landing = plain.copy(keepPoint = Vec3(1.0, 2.0, 3.0), landSpot = ServerMessage.CraftSystems.SPOT_HELD)
        assertEquals(OldSystems(7, 12.5f, 30f), format.decodeFromByteArray(OldSystems.serializer(), sent(landing)))
        assertEquals(0, format.decodeFromByteArray(ServerMessage.CraftSystems.serializer(), sent(plain)).landSpot)
    }

    @Test
    fun `every client message round-trips`() {
        val messages = listOf(
            ClientMessage.Hello(Protocol.VERSION, "abc123", "Pilot", "install-1"),
            ClientMessage.Hello(Protocol.VERSION, "abc123", "Pilot", "install-1", terrainGeneration = 7, systemHash = "0f1e2d3c4b5a6978"),
            ClientMessage.Hello(Protocol.VERSION, "abc123", "Pilot", "install-1", stripe = 4),
            ClientMessage.CommandMessage(Command.SetThrottle(7, 0.75)),
            ClientMessage.CommandMessage(Command.Unlock("tanks")),
            ClientMessage.CommandMessage(Command.SetAttitude(7, 0.1, -0.2, 0.3)),
            ClientMessage.CommandMessage(Command.SetSas(7, true)),
            ClientMessage.CommandMessage(Command.Stage(7)),
            ClientMessage.CommandMessage(Command.Chat("hello")),
            ClientMessage.CommandMessage(Command.SetTarget(7, -1, "luna")),
            ClientMessage.CommandMessage(
                Command.PlanBurns(7, listOf(com.rm.apogee.core.world.PlannedBurn(1234.5, 846.9, -3.0, 1.5))),
            ),
            ClientMessage.CommandMessage(Command.SetAutopilot(7, autoBurn = true, autoLand = false)),
            ClientMessage.CommandMessage(Command.WarpTo(99_999.0)),
            ClientMessage.CommandMessage(Command.Deploy(7, true)),
            ClientMessage.CommandMessage(Command.SetIndustry(7, drilling = true, refining = false)),
            ClientMessage.CommandMessage(Command.Unload(7, true)),
            ClientMessage.CommandMessage(Command.Eva(7, 42)),
            ClientMessage.CommandMessage(Command.Board(8, -1)),
            ClientMessage.CommandMessage(Command.TransferCrew(7, 42, 3)),
            ClientMessage.CommandMessage(Command.Jump(8)),
            ClientMessage.CommandMessage(Command.Grab(8, true)),
            ClientMessage.CommandMessage(Command.PlantFlag(8)),
            ClientMessage.CommandMessage(Command.SetBallast(7, -1)),
            ClientMessage.CommandMessage(Command.HoldDepth(7, true)),
            ClientMessage.CommandMessage(Command.SetFlaps(7, true)),
            ClientMessage.CommandMessage(Command.SetCruise(7, true)),
            ClientMessage.CommandMessage(Command.SetStationKeep(7, true)),
            ClientMessage.CommandMessage(Command.ToggleGroup(7, 2)),
            ClientMessage.CommandMessage(Command.Hook(7)),
            ClientMessage.CommandMessage(Command.Reel(7, -1)),
            ClientMessage.CommandMessage(Command.ReleaseLine(7)),
            ClientMessage.CommandMessage(
                Command.SpawnCraft(StockCraft.starterRocket(StockParts.catalog), "cape")
            ),
        )

        for (message in messages) {
            val decoded = Codec.decodeClientMessage(Codec.encode(message))
            assertEquals("round trip failed for ${message::class.simpleName}", message, decoded)
        }
    }

    @Test
    fun `every server message round-trips`() {
        val kinematics = VesselKinematics(
            vessel = 1,
            referenceBodyId = "terra",
            position = Vec3(1.0, 2.0, 3.0),
            rotation = Quat.fromAxisAngle(Vec3.unitY(), 0.4),
            velocity = Vec3(10.0, 20.0, 30.0),
            angularVelocity = Vec3(0.1, 0.0, -0.1),
            throttle = 0.5,
        )
        val messages = listOf(
            ServerMessage.Welcome(Protocol.VERSION, "abc123", "Test Server", 1),
            ServerMessage.Welcome(Protocol.VERSION, "abc123", "Test Server", 1, mode = com.rm.apogee.core.world.WorldSave.MODE_CAREER),
            ServerMessage.Career(
                com.rm.apogee.core.career.CareerState("install-1", insight = 42, nodes = listOf("tanks"), feats = mapOf("hop" to 0, "staging" to 2), visits = listOf("luna:orbit")),
                listOf(com.rm.apogee.core.career.WorldFirst("luna", "land", "install-1", "Pilot", 1234.5)),
            ),
            ServerMessage.Career(
                com.rm.apogee.core.career.CareerState("install-1", feats = mapOf("grand-tour" to 0), grandTour = tour),
                emptyList(),
            ),
            ServerMessage.Feat("Staging", "Gold", 35),
            ServerMessage.CareerRefused("Not unlocked yet: Vesper Vacuum Engine"),
            ServerMessage.Rejected("part catalogue mismatch"),
            ServerMessage.SnapshotMessage(Snapshot(42, 0.7, listOf(kinematics))),
            ServerMessage.StructureMessage(
                StructureUpdate(1, StockCraft.probe(StockParts.catalog), "Probe", 0, listOf(0))
            ),
            ServerMessage.StructureMessage(
                StructureUpdate(
                    1, StockCraft.probe(StockParts.catalog), "Probe", 0, listOf(0),
                    burns = listOf(com.rm.apogee.core.world.PlannedBurn(10.0, prograde = 5.0)),
                )
            ),
            // Someone out in a suit, in their colours.
            ServerMessage.StructureMessage(StructureUpdate(3, name = "Hugo Ibarra", crew = listOf(listOf(12L)), stripe = 6, visor = 2)),
            ServerMessage.ChatMessage("Pilot", "hello"),
            ServerMessage.CraftSystems(
                7, charge = 12.5f, capacity = 30f, net = -0.015f, powered = true,
                signal = com.rm.apogee.core.world.Signal.RELAYED, relays = listOf(9, 11),
                controllable = true, needsSignal = true, deployed = true,
                drilling = true, refining = true, drillState = com.rm.apogee.core.world.DrillState.DIGGING,
                survey = 0.4f, ore = 0.55f, water = 0.9f,
                ballast = 0.6f, ballastMode = 1, holdingDepth = 120f, crush = 0.85f,
                seabed = 14.5f, findBearing = -32f, findRange = 640f,
                cruiseHeight = 1_500f, cruiseHeading = 12.5f, mayCruise = false, groups = listOf(0, 1, -1, 0),
                hasWinch = true, canHook = "ground", hooked = true, reel = 1, taut = true,
                hasKeeper = true, keeping = true, keepPoint = Vec3(1.0, 2.0, 3.0), ballonet = 0.4f, lift = 1.02f,
                landSpot = ServerMessage.CraftSystems.SPOT_HELD,
            ),
            ServerMessage.SnapshotMessage(
                Snapshot(
                    43, 0.8, listOf(kinematics),
                    lines = listOf(
                        com.rm.apogee.core.world.SavedLine(1, 2, -1, -1, Vec3(), Vec3(1.0, 2.0, 3.0), "terra", 12.5, reel = 1, taut = true),
                        com.rm.apogee.core.world.SavedLine(1, 2, 5, 3, Vec3(0.1, 0.0, 0.2), Vec3(), "terra", 8.0),
                    ),
                ),
            ),
            ServerMessage.Surveyed(listOf("luna", "terra")),
            ServerMessage.Roster(
                listOf(
                    com.rm.apogee.core.crew.CrewMember(1, "Ada Mercer", "abc", com.rm.apogee.core.crew.CrewStatus.ABOARD, vessel = 7),
                    com.rm.apogee.core.crew.CrewMember(2, "Bram Holm", "abc", com.rm.apogee.core.crew.CrewStatus.LOST, lostAt = 12.5, lostWhere = "Luna", lostHow = "a hard landing"),
                ),
            ),
        )

        for (message in messages) {
            val decoded = Codec.decodeServerMessage(Codec.encode(message))
            assertEquals("round trip failed for ${message::class.simpleName}", message, decoded)
        }
    }

    @Test
    fun `vectors survive the round trip at full double precision`() {
        // The wire format mustn't narrow the core's doubles.
        val position = Vec3(6_400_000.000000123, -1.0e-7, 12_345.678901234)
        val message = ServerMessage.SnapshotMessage(
            Snapshot(
                1, 0.0,
                listOf(
                    VesselKinematics(
                        1, "terra", position, Quat.identity(),
                        Vec3.zero(), Vec3.zero(), 0.0,
                    )
                ),
            )
        )

        val decoded = Codec.decodeServerMessage(Codec.encode(message))
        val result = (decoded as ServerMessage.SnapshotMessage).snapshot.vessels.first().position
        assertEquals(position.x, result.x, 0.0)
        assertEquals(position.y, result.y, 0.0)
        assertEquals(position.z, result.z, 0.0)
    }

    @Test
    fun `a craft design is compact enough to send`() {
        val message = ClientMessage.CommandMessage(
            Command.SpawnCraft(StockCraft.starterRocket(StockParts.catalog), "cape")
        )
        val size = Codec.encode(message).size
        // A canary, not a hard budget: tens of KB for a 13-part rocket means the schema's wrong.
        assertTrue("craft design encoded to $size bytes", size < 8_000)
    }

    @Test
    fun `a logbook round-trips, and a quiet line reads as a feat to a client without them`() {
        val book = com.rm.apogee.core.career.Logbook(
            "p1",
            worlds = mapOf("luna" to com.rm.apogee.core.career.WorldEntry(com.rm.apogee.core.career.Reached.LANDED, 5.0)),
            bests = mapOf("walk" to com.rm.apogee.core.career.BestEntry(812.0, "Ada", 9.0)),
            flights = 3,
            longestTrip = com.rm.apogee.core.career.TripEntry(90.0, listOf("luna"), "Moth", 7.0),
        )
        assertEquals(ServerMessage.Logbook(book), Codec.decodeServerMessage(Codec.encode(ServerMessage.Logbook(book))))
        val line = ServerMessage.Feat("New best", "Longest walk, 812 m", 0, quiet = true)
        assertEquals(line, Codec.decodeServerMessage(Codec.encode(line)))
        assertEquals(ServerMessage.SafeLanding(7), Codec.decodeServerMessage(Codec.encode(ServerMessage.SafeLanding(7))))
        // A message of a type it doesn't know fails to decode, and GameClient drops it.
        val unknown = Codec.encode(ServerMessage.Logbook(book)).decodeToString(throwOnInvalidSequence = false).replaceFirst("logbook", "logbooq")
        assertTrue(runCatching { Codec.decodeServerMessage(unknown.encodeToByteArray()) }.isFailure)
    }
}
