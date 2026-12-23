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

    @Test
    fun `a load set down by a clamp has a log of its own and earns`() {
        val world = careerWorld()
        val truck = world.spawnFor(Command.SpawnCraft(StockCraft.baseCoreHauler(catalog), "cape"), "p1")
        run(world, 4.0)
        truck.log!!.landedOn.add("rubra")
        val had = world.vessels.map { it.id }
        world.stage(truck)
        val load = world.vessels.single { it.id !in had }
        assertEquals("p1", load.owner)
        assertEquals(listOf("rubra"), load.log!!.landedOn)
        assertEquals(load.defs.size, load.log!!.parts)
        load.log!!.landedOn.clear()
        assertEquals("not shared", listOf("rubra"), truck.log!!.landedOn)
        // Down on Luna by itself, with someone in it.
        world.assignOwner(load, "p1")
        putOver(world, load, "luna-mare", 1.0)
        load.log!!.airborne = true
        load.log!!.resting = false
        run(world, 20.0)
        assertTrue(world.program!!.careerOf("p1").visited("luna", Visit.LAND))
    }

    @Test
    fun `a load with no controls has no log`() {
        val world = careerWorld()
        val truck = world.spawnFor(Command.SpawnCraft(StockCraft.moduleHauler(catalog), "cape"), "p1")
        run(world, 4.0)
        val had = world.vessels.map { it.id }
        world.stage(truck)
        assertNull(world.vessels.single { it.id !in had }.log)
    }

    // --- rendezvous ------------------------------------------------------------------------------

    private fun met(world: World, owner: String = "p1") = Feat.RENDEZVOUS.id in feats(world, owner)

    /** Puts [craft] [metres] along from [other], drifting with it. */
    private fun putBeside(craft: Vessel, other: Vessel, metres: Double) {
        craft.body.position.setTo(other.body.position).addInPlace(Vec3(0.0, metres, 0.0))
        craft.body.linearVelocity.setTo(other.body.linearVelocity)
        craft.body.angularVelocity.setZero()
    }

    @Test
    fun `craft that were one only rendezvous once they've been apart, saves included`() {
        var world = careerWorld()
        val station = dock(world, orbiting(world, StockCraft.portTug(catalog)), orbiting(world, StockCraft.portTug(catalog), 30.0))
        val pieceId = undock(world, station).id
        run(world, 1.0)
        assertFalse("just undocked", met(world))
        world = reload(world)
        var piece = world.vessel(pieceId)!!
        putBeside(piece, world.vessel(station.id)!!, 40.0)
        run(world, 1.0)
        assertFalse("after a load", met(world))
        putBeside(piece, world.vessel(station.id)!!, 500.0)
        run(world, 1.0)
        putBeside(piece, world.vessel(station.id)!!, 40.0)
        run(world, 1.0)
        assertFalse("not far enough", met(world))
        putBeside(piece, world.vessel(station.id)!!, Program.APART_RANGE + 100.0)
        run(world, 1.0)
        world = reload(world)
        piece = world.vessel(pieceId)!!
        assertTrue(piece.log!!.partedFrom.isEmpty() && world.vessel(station.id)!!.log!!.partedFrom.isEmpty())
        putBeside(piece, world.vessel(station.id)!!, 40.0)
        run(world, 1.0)
        assertTrue("been apart and back", met(world))
    }

    @Test
    fun `a piece of a piece is no rendezvous with the first, and a third craft is`() {
        val world = careerWorld()
        val a = orbiting(world, StockCraft.portTug(catalog))
        val b = orbiting(world, StockCraft.portTug(catalog), 30.0)
        val c = orbiting(world, StockCraft.portTug(catalog), 60.0)
        fun small(craft: Vessel) = craft.defs.indices.first { craft.defs[it].id == "dock-port-small" }
        val bc = world.dockPorts(b, small(b), c, small(c))!!
        val all = world.dockPorts(a, ring(a), bc, ring(bc))!!
        fun split(craft: Vessel, port: String): Vessel {
            val had = world.vessels.map { it.id }
            assertTrue(world.undock(craft, craft.design.parts.indexOfFirst { it.dockedTo >= 0 && it.partId == port }))
            return world.vessels.single { it.id !in had }
        }
        val pair = split(all, "dock-port")
        // Whichever still has the other joint comes apart again.
        val double = listOf(all, pair).single { v -> v.design.parts.any { it.dockedTo >= 0 } }
        val first = if (double === all) pair else all
        val last = split(double, "dock-port-small")
        putBeside(double, first, 5_000.0)
        run(world, 1.0)
        putBeside(last, first, 40.0)
        run(world, 1.0)
        assertFalse("${last.log!!.partedFrom}", met(world))
        // Launched by itself, it counts straight away.
        orbiting(world, StockCraft.portTug(catalog)).also { putBeside(it, first, 45.0); it.body.position.addInPlace(Vec3(0.0, 0.0, 30.0)) }
        run(world, 1.0)
        assertTrue(met(world))
    }

    @Test
    fun `a piece someone else takes over is no rendezvous with what it came off`() {
        val world = careerWorld()
        val a = orbiting(world, StockCraft.portTug(catalog))
        val station = dock(world, a, orbiting(world, StockCraft.portTug(catalog), 30.0))
        val piece = undock(world, station)
        // As one nobody owned yet, which starts a log when it's claimed.
        piece.log = null
        piece.owner = ""
        world.assignOwner(piece, "p2")
        assertEquals(listOf(station.id.raw), piece.log!!.partedFrom)
        run(world, 1.0)
        assertFalse(met(world))
        assertFalse(met(world, "p2"))
    }

    @Test
    fun `what it came apart from is forgotten once it's gone`() {
        val world = careerWorld()
        val station = dock(world, orbiting(world, StockCraft.portTug(catalog)), orbiting(world, StockCraft.portTug(catalog), 30.0))
        val piece = undock(world, station)
        assertEquals(listOf(piece.id.raw), station.log!!.partedFrom)
        world.destroy(piece.id, "test")
        run(world, 1.0)
        assertTrue(station.log!!.partedFrom.isEmpty())
    }

    @Test
    fun `craft launched apart rendezvous and then dock, as ever`() {
        val world = careerWorld()
        val a = orbiting(world, StockCraft.portTug(catalog))
        val b = orbiting(world, StockCraft.portTug(catalog), 30.0)
        run(world, 1.0)
        assertTrue(met(world))
        assertFalse(Feat.DOCK_ORBIT.id in feats(world))
        dock(world, a, b)
        run(world, 1.0)
        assertTrue(Feat.DOCK_ORBIT.id in feats(world))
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
            is JsonObject -> JsonObject(e.filterKeys { it != "stepped" && it != "guests" && it != "partedFrom" }.mapValues { strip(it.value) })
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
