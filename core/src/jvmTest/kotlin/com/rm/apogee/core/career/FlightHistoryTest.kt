package com.rm.apogee.core.career

import com.rm.apogee.core.craft.CraftDesign
import com.rm.apogee.core.craft.StockCraft
import com.rm.apogee.core.craft.Vessel
import com.rm.apogee.core.math.Quat
import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.math.quatFromTo
import com.rm.apogee.core.part.StockParts
import com.rm.apogee.core.world.Command
import com.rm.apogee.core.world.World
import com.rm.apogee.core.world.WorldSave
import com.rm.apogee.core.world.WorldStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

/** What a flight has done, kept through taking off again, docking, undocking, spacewalks and saves. */
class FlightHistoryTest {
    private val catalog = StockParts.catalog
    private val dt = 1.0 / 60.0
    private val json = Json { classDiscriminator = "type" }

    private fun careerWorld(): World = World.default(catalog).also { it.program = Program() }
    private fun run(world: World, seconds: Double) = repeat((seconds / dt).toInt()) { world.step(dt) }
    private fun feats(world: World, owner: String = "p1") = world.program!!.careerOf(owner).feats

    private fun reload(world: World, edit: (JsonElement) -> JsonElement = { it }): World {
        val saved = edit(json.encodeToJsonElement(WorldSave.serializer(), world.save()))
        return World.default(catalog).also { it.restore(WorldStore.decode(saved.toString())) }
    }

    /** [design] orbiting Terra 200 km up, [along] metres along from the others. */
    private fun orbiting(world: World, design: CraftDesign, along: Double = 0.0, owner: String = "p1"): Vessel {
        val terra = world.system.body("terra")
        val r = terra.radius + 200_000.0
        val craft = world.spawnAt(design, "terra", Vec3(r, 0.0, along), Vec3(0.0, 0.0, sqrt(terra.gravitationalParameter / r)), Quat.identity())
        world.assignOwner(craft, owner)
        craft.ownerName = owner
        return craft
    }

    /** Stands [craft] still over [site], [height] metres further up than it would rest. */
    private fun putOver(world: World, craft: Vessel, siteId: String, height: Double) {
        val site = World.launchSites.first { it.id == siteId }
        val stand = world.spawnOnSurface(craft.design, site, pad = 3)
        craft.referenceBodyId = site.bodyId
        craft.body.position.setTo(stand.body.position).addScaledInPlace(stand.body.position.normalized(), height)
        craft.body.orientation.setTo(quatFromTo(craft.design.orientation.up, stand.body.position.normalized()))
        craft.body.angularVelocity.setZero()
        world.attractorFor(craft).surfaceVelocityAt(craft.body.position, craft.body.linearVelocity)
        world.destroy(stand.id, World.RESET_REASON)
        craft.wake()
    }

    private fun ring(craft: Vessel) = craft.defs.indices.first { craft.defs[it].id == "dock-port" }

    private fun dock(world: World, a: Vessel, b: Vessel): Vessel = world.dockPorts(a, ring(a), b, ring(b))!!

    /** Undocks what docked to [station], and returns it. */
    private fun undock(world: World, station: Vessel): Vessel {
        val had = world.vessels.map { it.id }
        assertTrue(world.undock(station, station.design.parts.indexOfFirst { it.dockedTo >= 0 }))
        return world.vessels.single { it.id !in had }
    }

    private fun stepOut(world: World, craft: Vessel): Vessel =
        world.eva(craft.id.raw, craft.crew.first { it.isNotEmpty() }.first())!!

    private fun empty(craft: Vessel) { for (i in craft.crew.indices) craft.crew[i] = LongArray(0) }

    // --- coming back -------------------------------------------------------------------------

    @Test
    fun `landed on Luna, saved and loaded, off again and home is a return visit`() {
        var world = careerWorld()
        var craft = world.spawnOnSurface(StockCraft.lander(catalog), World.launchSites.first { it.id == "luna-mare" })
        world.assignOwner(craft, "p1")
        putOver(world, craft, "luna-mare", 30.0)
        world.stage(craft)
        run(world, 60.0)
        assertTrue(world.program!!.careerOf("p1").visited("luna", Visit.LAND))
        world = reload(world)
        craft = world.vessel(craft.id)!!
        assertEquals(listOf("luna"), craft.log!!.landedOn)
        world.apply(Command.SetSas(craft.id.raw, true))
        world.apply(Command.SetThrottle(craft.id.raw, 1.0))
        var t = 0.0
        while (t < 60.0 && !craft.log!!.airborne) { world.step(dt); t += dt }
        assertTrue("never took off", craft.log!!.airborne)
        world.apply(Command.SetThrottle(craft.id.raw, 0.0))
        world = reload(world)
        craft = world.vessel(craft.id)!!
        putOver(world, craft, "cape", 1.0)
        val before = world.program!!.careerOf("p1")
        assertFalse(before.visited("luna", Visit.RETURN))
        run(world, 20.0)
        assertTrue("no return: ${craft.log!!.landedOn}, resting ${craft.log!!.resting}, crew ${craft.crewAboard}", world.program!!.careerOf("p1").visited("luna", Visit.RETURN))
        assertTrue(craft.log!!.landedOn.isEmpty())
    }

    @Test
    fun `a launch from home forgets where the last flight landed`() {
        val world = careerWorld()
        val craft = world.spawnFor(Command.SpawnCraft(StockCraft.sounder(catalog), "cape"), "p1")
        craft.log!!.landedOn.add("luna")
        world.stage(craft)
        world.apply(Command.SetSas(craft.id.raw, true))
        world.apply(Command.SetThrottle(craft.id.raw, 1.0))
        run(world, 15.0)
        assertTrue(craft.log!!.airborne)
        assertTrue(craft.log!!.landedOn.isEmpty())
    }

    @Test
    fun `a save keeps the flight as it was when saved`() {
        val world = careerWorld()
        val craft = orbiting(world, StockCraft.probe(catalog))
        val save = world.save()
        craft.log!!.landedOn.add("luna")
        repeat(2) {
            world.restore(save)
            val again = world.vessel(craft.id)!!
            assertTrue(again.log!!.landedOn.isEmpty())
            again.log!!.landedOn.add("luna")
        }
    }

    // --- docking and undocking ------------------------------------------------------------------

    @Test
    fun `docked, one player's landings are shared, and undocked each has its own copy`() {
        val world = careerWorld()
        val a = orbiting(world, StockCraft.portTug(catalog))
        val b = orbiting(world, StockCraft.portTug(catalog), 30.0)
        a.log!!.landedOn.add("rubra")
        b.log!!.landedOn.add("luna")
        val station = dock(world, a, b)
        assertEquals(setOf("rubra", "luna"), station.log!!.landedOn.toSet())
        val piece = undock(world, station)
        assertEquals("p1", piece.owner)
        assertEquals(setOf("rubra", "luna"), piece.log!!.landedOn.toSet())
        piece.log!!.landedOn.clear()
        assertEquals(2, station.log!!.landedOn.size)
        // And it earns: down on Luna by itself.
        putOver(world, piece, "luna-mare", 1.0)
        piece.log!!.airborne = true
        piece.log!!.resting = false
        run(world, 20.0)
        assertTrue(world.program!!.careerOf("p1").visited("luna", Visit.LAND))
    }

    @Test
    fun `another player's craft docks and undocks with its own flight, saved in between`() {
        var world = careerWorld()
        val a = orbiting(world, StockCraft.portTug(catalog))
        val b = orbiting(world, StockCraft.portTug(catalog), 30.0, owner = "p2")
        a.log!!.landedOn.add("rubra")
        b.log!!.landedOn.add("luna")
        val id = dock(world, a, b).id
        world = reload(world)
        val station = world.vessel(id)!!
        assertEquals(listOf(if (station.owner == "p1") "rubra" else "luna"), station.log!!.landedOn)
        val piece = undock(world, station)
        assertEquals(setOf("p1", "p2"), setOf(station.owner, piece.owner))
        for (craft in listOf(station, piece)) {
            assertEquals(listOf(if (craft.owner == "p1") "rubra" else "luna"), craft.log!!.landedOn)
            assertTrue(craft.log!!.guests.isEmpty())
        }
        // Home, it pays its own player only.
        putOver(world, piece, "cape", 1.0)
        run(world, 20.0)
        val other = if (piece.owner == "p1") "p2" else "p1"
        val landed = if (piece.owner == "p1") "rubra" else "luna"
        assertTrue(world.program!!.careerOf(piece.owner).visited(landed, Visit.RETURN))
        assertTrue(world.program!!.careerOf(other).visits.none { it.endsWith(Visit.RETURN.id) })
    }

    @Test
    fun `a dropped stage has no log and earns nothing`() {
        val world = careerWorld()
        val craft = orbiting(world, StockCraft.sounder(catalog))
        repeat(2) { world.stage(craft) }
        run(world, 1.0)
        val dropped = world.vessels.filter { it !== craft }
        assertTrue(dropped.isNotEmpty())
        for (stage in dropped) assertNull(stage.log)
    }

    // --- spacewalks -------------------------------------------------------------------------------

    @Test
    fun `floating beside your own craft in a suit is no rendezvous, for the suit or the craft`() {
        val world = careerWorld()
        val pod = orbiting(world, StockCraft.probe(catalog))
        val suit = stepOut(world, pod)
        // Different owners, so each is seen by itself.
        suit.owner = "p2"
        run(world, 1.0)
        assertFalse("the craft earned it", Feat.RENDEZVOUS.id in feats(world, "p1"))
        assertFalse("the suit earned it", Feat.RENDEZVOUS.id in feats(world, "p2"))
    }

    @Test
    fun `climbing back into the craft you left is no rescue, even after a save, and another craft is`() {
        var world = careerWorld()
        val pod = orbiting(world, StockCraft.probe(catalog))
        val suitId = stepOut(world, pod).id
        world = reload(world)
        assertNotNull(world.boardCraft(suitId.raw, pod.id.raw))
        assertFalse(Feat.RESCUE.id in feats(world))
        // Out again, and into someone else's.
        val suit = stepOut(world, world.vessel(pod.id)!!)
        val other = orbiting(world, StockCraft.probe(catalog), owner = "p2")
        empty(other)
        other.body.position.setTo(suit.body.position).addInPlace(Vec3(0.0, 0.0, 2.0))
        assertEquals(other, world.boardCraft(suit.id.raw, other.id.raw))
        assertTrue(Feat.RESCUE.id in feats(world))
    }

    @Test
    fun `picked up after the craft they left was destroyed is a rescue`() {
        val world = careerWorld()
        val pod = orbiting(world, StockCraft.probe(catalog))
        val suit = stepOut(world, pod)
        world.destroy(pod.id, "test")
        val other = orbiting(world, StockCraft.probe(catalog), owner = "p2")
        empty(other)
        other.body.position.setTo(suit.body.position).addInPlace(Vec3(0.0, 0.0, 2.0))
        assertNotNull(world.boardCraft(suit.id.raw, other.id.raw))
        assertTrue(Feat.RESCUE.id in feats(world))
    }

    @Test
    fun `whatever joined or came off the craft they left is still that craft`() {
        for (apart in listOf(false, true)) for (left in 0..1) {
            val world = careerWorld()
            val tugs = listOf(orbiting(world, StockCraft.portTug(catalog)), orbiting(world, StockCraft.portTug(catalog), 30.0))
            val suit = stepOut(world, tugs[left])
            val station = dock(world, tugs[0], tugs[1])
            val into = if (apart) undock(world, station) else station
            empty(into)
            val seat = into.defs.indices.first { com.rm.apogee.core.crew.Crew.seatsIn(into.defs[it]) > 0 }
            val size = into.defs[seat].boundsHalfExtents.let { maxOf(it.x, it.y, it.z) }
            suit.body.position.setTo(into.partPositionWorld(seat, Vec3())).addInPlace(Vec3(size + 1.0, 0.0, 0.0))
            assertEquals(into, world.boardCraft(suit.id.raw, into.id.raw))
            assertFalse("apart $apart, left $left", Feat.RESCUE.id in feats(world))
        }
    }

    // --- older saves --------------------------------------------------------------------------------

    @Test
    fun `a save from before these were kept still loads`() {
        val world = careerWorld()
        val pod = orbiting(world, StockCraft.probe(catalog))
        pod.log!!.landedOn.add("luna")
        val suit = stepOut(world, pod)
        fun strip(e: JsonElement): JsonElement = when (e) {
            is JsonObject -> JsonObject(e.filterKeys { it != "stepped" && it != "guests" }.mapValues { strip(it.value) })
            is JsonArray -> JsonArray(e.map { strip(it) })
            else -> e
        }
        val old = reload(world, ::strip)
        assertEquals(listOf("luna"), old.vessel(pod.id)!!.log!!.landedOn)
        assertTrue(old.vessel(suit.id)!!.log!!.stepped.isEmpty())
        run(old, 1.0)
        assertNotNull(old.boardCraft(suit.id.raw, pod.id.raw))
    }
}
