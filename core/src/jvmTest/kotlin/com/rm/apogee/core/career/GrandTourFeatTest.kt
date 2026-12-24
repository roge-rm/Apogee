package com.rm.apogee.core.career

import com.rm.apogee.core.craft.StockCraft
import com.rm.apogee.core.craft.Vessel
import com.rm.apogee.core.math.Quat
import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.math.quatFromTo
import com.rm.apogee.core.part.StockParts
import com.rm.apogee.core.world.Aloft
import com.rm.apogee.core.world.World
import com.rm.apogee.core.world.WorldEvent
import com.rm.apogee.core.world.WorldSave
import com.rm.apogee.core.world.WorldStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

/** Who earns the Grand Tour, for what, and what's kept of it. Craft are put down at each world, not flown there. */
class GrandTourFeatTest {
    private val catalog = StockParts.catalog
    private val dt = 1.0 / 60.0
    private val json = Json { classDiscriminator = "type" }
    private val seven = listOf("luna", "rubra", "celer", "crusta", "fornax", "aurantia", "cicatrix")

    private fun world() = World.default(catalog).also { it.program = Program() }
    private fun career(world: World, owner: String = "p1") = world.program!!.careerOf(owner)
    private fun medal(world: World, owner: String = "p1") = career(world, owner).grade(Feat.GRAND_TOUR)
    private fun crewOf(craft: Vessel): Long = craft.crew.first { it.isNotEmpty() }.first()
    private fun aboard(world: World, id: Long): Vessel = world.vessels.single { v -> v.crew.any { id in it } }

    private val earned = ArrayList<WorldEvent.FeatEarned>()

    private fun run(world: World, seconds: Double, until: () -> Boolean = { false }) {
        var t = 0.0
        while (t < seconds && !until()) {
            world.step(dt)
            t += dt
            world.drainEvents().filterIsInstance<WorldEvent.FeatEarned>().filterTo(earned) { it.title == Feat.GRAND_TOUR.title }
        }
    }

    private fun reload(world: World, edit: (JsonElement) -> JsonElement = { it }): World {
        val saved = edit(json.encodeToJsonElement(WorldSave.serializer(), world.save()))
        return World.default(catalog).also { it.restore(WorldStore.decode(saved.toString())) }
    }

    private fun lift(craft: Vessel) { craft.wake(); craft.touchingGround = false; craft.countGrounded(false, 1.0) }

    private var nextPad = 3

    /** Stands [craft] still over [bodyId]'s first site, or the Cape, [height] metres further up than it would rest. */
    private fun putOver(world: World, craft: Vessel, bodyId: String, height: Double) {
        val site = World.launchSites.first { if (bodyId == "terra") it.id == "cape" else it.bodyId == bodyId }
        val stand = world.spawnOnSurface(craft.design, site, pad = nextPad++)
        craft.referenceBodyId = site.bodyId
        craft.body.position.setTo(stand.body.position).addScaledInPlace(stand.body.position.normalized(), height)
        craft.body.orientation.setTo(quatFromTo(craft.design.orientation.up, stand.body.position.normalized()))
        craft.body.angularVelocity.setZero()
        world.attractorFor(craft).surfaceVelocityAt(craft.body.position, craft.body.linearVelocity)
        world.destroy(stand.id, World.RESET_REASON)
        lift(craft)
    }

    private fun tug(world: World, owner: String = "p1"): Vessel {
        val r = world.system.body("terra").radius + 200_000.0
        val craft = world.spawnAt(StockCraft.portTug(catalog), "terra", Vec3(r, 0.0, 0.0), Vec3(), Quat.identity())
        world.assignOwner(craft, owner)
        craft.ownerName = owner
        world.seatCrew(craft)
        putOver(world, craft, "terra", 0.5)
        run(world, 5.0)
        up(world, craft)
        assertTrue(world.logbooks.tripOf(crewOf(craft))!!.leftGround >= 0.0)
        return craft
    }

    /** Off the ground at the Cape. */
    private fun up(world: World, craft: Vessel) { putOver(world, craft, "terra", 60.0); run(world, 1.0) }

    private fun orbit(world: World, craft: Vessel, along: Double = 0.0) {
        val terra = world.system.body("terra")
        val r = terra.radius + 200_000.0
        craft.referenceBodyId = "terra"
        craft.body.position.setTo(Vec3(r, 0.0, along))
        craft.body.linearVelocity.setTo(Vec3(0.0, 0.0, sqrt(terra.gravitationalParameter / r)))
        craft.body.angularVelocity.setZero()
        lift(craft)
        run(world, 1.0)
    }

    /** Down on each of [worlds] in turn, up in between. */
    private fun visit(world: World, craft: Vessel, vararg worlds: String) {
        for (id in worlds) {
            orbit(world, craft)
            val who = craft.crew.filter { it.isNotEmpty() }.map { it.first() }
            putOver(world, craft, id, 0.2)
            run(world, 120.0) { who.all { world.logbooks.tripOf(it)?.up == false } }
            assertTrue("never landed on $id", who.all { world.logbooks.tripOf(it)?.up == false })
        }
        orbit(world, craft)
    }

    private fun home(world: World, craft: Vessel) { putOver(world, craft, "terra", 0.5); run(world, 20.0) }

    // --- what earns it ------------------------------------------------------------------------

    @Test
    fun `three worlds is bronze, five silver and seven gold, and a better one pays the difference`() {
        val world = world()
        val craft = tug(world)
        val before = career(world).insight
        for ((count, grade, pay) in listOf(Triple(3, Grade.BRONZE, 35), Triple(5, Grade.SILVER, 15), Triple(7, Grade.GOLD, 20))) {
            visit(world, craft, *seven.take(count).toTypedArray())
            home(world, craft)
            assertEquals(grade, medal(world))
            assertEquals(grade.title to pay, earned.last().let { it.grade to it.insight })
            val tour = career(world).grandTour!!
            assertEquals(seven.take(count), tour.worlds)
            assertEquals(grade, tour.grade)
            assertEquals(world.crew[crewOf(craft)]!!.name, tour.crew)
            assertEquals(craft.name, tour.craft)
            assertEquals(craft.design, tour.design)
            assertTrue("${tour.at} of ${world.time}", tour.at in world.time - 21.0..world.time)
            assertTrue("${tour.seconds}", tour.seconds > 0.0)
            up(world, craft)
        }
        assertEquals(3, earned.size)
        assertTrue(career(world).insight > before)

        // A shorter one later takes nothing away.
        val best = career(world).grandTour
        visit(world, craft, *seven.take(3).toTypedArray())
        home(world, craft)
        assertEquals(Grade.GOLD, medal(world))
        assertEquals(best, career(world).grandTour)
        assertEquals(3, earned.size)
    }

    @Test
    fun `two worlds isn't enough, and the same one twice is still one`() {
        val world = world()
        val craft = tug(world)
        visit(world, craft, "luna", "rubra", "luna", "rubra")
        assertEquals(listOf("luna", "rubra"), world.logbooks.tripOf(crewOf(craft))!!.worlds)
        home(world, craft)
        assertEquals(listOf("luna", "rubra"), world.logbooks.of("p1").longestTrip?.worlds)
        assertNull(medal(world))
        assertNull(career(world).grandTour)
    }

    @Test
    fun `a stop on Terra starts it again`() {
        val world = world()
        val craft = tug(world)
        visit(world, craft, "luna", "rubra")
        home(world, craft)
        up(world, craft)
        visit(world, craft, "celer", "crusta")
        home(world, craft)
        assertNull(medal(world))
    }

    @Test
    fun `someone who didn't set out from Terra doesn't count`() {
        val world = world()
        val craft = tug(world)
        world.logbooks.forget(crewOf(craft))
        visit(world, craft, "luna", "rubra", "celer")
        home(world, craft)
        assertEquals(Reached.RETURNED, world.logbooks.of("p1").worlds["celer"]?.most)
        assertNull(medal(world))
    }

    @Test
    fun `free play has no Grand Tour`() {
        val world = world().also { it.program = null }
        val craft = tug(world)
        visit(world, craft, "luna", "rubra", "celer")
        home(world, craft)
        assertEquals(3, world.logbooks.of("p1").longestTrip?.worlds?.size)
        assertTrue(earned.isEmpty())
    }

    // --- whose it is -----------------------------------------------------------------------------

    private fun dock(world: World, a: Vessel, b: Vessel): Vessel {
        fun ring(v: Vessel) = v.defs.indices.first { v.defs[it].id == "dock-port" }
        return world.dockPorts(a, ring(a), b, ring(b))!!
    }

    @Test
    fun `it goes with the crew member to another player's craft, and to their own player`() {
        val world = world()
        val far = tug(world)
        val traveller = crewOf(far)
        visit(world, far, "luna", "rubra")
        val taxi = tug(world, "p2")
        val driver = crewOf(taxi)
        orbit(world, far); orbit(world, taxi, 30.0)
        val station = dock(world, far, taxi)
        // Swap seats.
        val from = station.crew.indexOfFirst { traveller in it }
        val to = station.crew.indexOfFirst { driver in it }
        station.crew[to] = longArrayOf(traveller)
        station.crew[from] = longArrayOf(driver)
        val had = world.vessels.map { it.id }
        assertTrue(world.undock(station, station.design.parts.indexOfFirst { it.dockedTo >= 0 }))
        assertEquals(1, world.vessels.count { it.id !in had })
        orbit(world, aboard(world, driver)); orbit(world, aboard(world, traveller), 5_000.0)

        // The first craft home, with someone who only came up to meet it.
        val first = aboard(world, driver)
        home(world, first)
        assertNull(medal(world)); assertNull(medal(world, "p2"))
        world.destroy(first.id, World.REMOVED_REASON)

        val second = aboard(world, traveller)
        assertEquals("p2", second.owner)
        visit(world, second, "celer")
        home(world, second)
        assertEquals("the traveller's player", Grade.BRONZE, medal(world))
        assertNull("not the craft's", medal(world, "p2"))
        assertNull(career(world, "p2").grandTour)
        assertEquals(listOf("luna", "rubra", "celer"), career(world).grandTour!!.worlds)
        assertEquals(second.name, career(world).grandTour!!.craft)
        assertEquals("p1", earned.single().owner)
    }

    @Test
    fun `two players in one craft each get their own`() {
        val world = world()
        val a = tug(world)
        orbit(world, a)
        val b = tug(world, "p2")
        orbit(world, a); orbit(world, b, 30.0)
        val names = listOf(a, b).map { world.crew[crewOf(it)]!!.name }
        val station = dock(world, a, b)
        visit(world, station, "luna", "rubra", "celer")
        home(world, station)
        for ((player, name) in listOf("p1", "p2").zip(names)) {
            assertEquals(player, Grade.BRONZE, medal(world, player))
            assertEquals(name, career(world, player).grandTour!!.crew)
        }
        assertEquals(setOf("p1", "p2"), earned.map { it.owner }.toSet())
        assertEquals(2, earned.size)
    }

    @Test
    fun `lost on the way, it's over`() {
        val world = world()
        val craft = tug(world)
        val who = crewOf(craft)
        visit(world, craft, "luna", "rubra", "celer")
        world.destroy(craft.id, "test")
        assertNull(world.logbooks.tripOf(who))
        run(world, 1.0)
        assertNull(medal(world))
        // The next one starts with nothing of theirs.
        val next = tug(world)
        home(world, next)
        assertNull(medal(world))
    }

    // --- saves -------------------------------------------------------------------------------------

    @Test
    fun `saved and loaded on the way and after, and a revert takes it back`() {
        var world = world()
        var craft = tug(world)
        visit(world, craft, "luna", "rubra")
        world = reload(world)
        craft = world.vessel(craft.id)!!
        visit(world, craft, "celer")
        val before = world.save()
        home(world, craft)
        assertEquals(Grade.BRONZE, medal(world))
        val again = reload(world)
        assertEquals(career(world), career(again))
        assertNotNull(career(again).grandTour!!.design)

        world.restore(before)
        assertNull(medal(world)); assertNull(career(world).grandTour)
        home(world, world.vessel(craft.id)!!)
        assertEquals("and it can be done again", Grade.BRONZE, medal(world))
    }

    @Test
    fun `an older save loads, and a trip it never kept the start of doesn't count`() {
        val world = world()
        val craft = tug(world)
        visit(world, craft, "luna", "rubra")
        val older = reload(world) { JsonObject((it as JsonObject) - "crewTrips" - "logbooks") }
        assertNull(career(older).grandTour)
        val same = older.vessel(craft.id)!!
        visit(older, same, "celer")
        home(older, same)
        assertNull(medal(older))
        // The next one does.
        up(older, same)
        visit(older, same, "luna", "rubra", "celer")
        home(older, same)
        assertEquals(Grade.BRONZE, medal(older))
    }

    // --- where it's listed, and its page -------------------------------------------------------------

    @Test
    fun `it's listed and suggested once Touchdown and Home Again are done`() {
        val almost = Feat.entries.filter { it != Feat.GRAND_TOUR && it != Feat.HOME_AGAIN }.associate { it.id to Grade.GOLD.ordinal }
        val nodes = TechTree.stock.nodes.map { it.id }
        val waiting = CareerState("p1", nodes = nodes, feats = almost)
        assertFalse(NextFeats.listed(waiting, Feat.GRAND_TOUR))
        assertTrue(NextFeats.pick(waiting).none { it.feat == Feat.GRAND_TOUR })
        val ready = waiting.copy(feats = almost + (Feat.HOME_AGAIN.id to 0))
        assertTrue(NextFeats.listed(ready, Feat.GRAND_TOUR))
        assertEquals(listOf(NextFeat(Feat.GRAND_TOUR)), NextFeats.pick(ready))
        val done = ready.copy(feats = ready.feats + (Feat.GRAND_TOUR.id to 0))
        assertEquals(listOf(NextFeat(Feat.GRAND_TOUR, Grade.SILVER)), NextFeats.pick(done))
        assertTrue(NextFeats.listed(CareerState("p1"), Feat.HOP))
    }

    @Test
    fun `its page is due once for each medal, in each career`() {
        fun tour(worlds: Int) = GrandTour(seven.take(worlds))
        var shown = ToursShown.parse("")
        assertFalse(shown.due("career", null))
        assertTrue(shown.due("career", tour(3)))
        shown = ToursShown.parse(shown.with("career", tour(3)).toString())
        assertFalse(shown.due("career", tour(3)))
        assertFalse("four is still bronze", shown.due("career", tour(4)))
        assertTrue(shown.due("career", tour(5)))
        assertTrue("another career", shown.due("10.0.0.5:4777", tour(3)))
        shown = shown.with("career", tour(7))
        assertFalse(shown.due("career", tour(7)))
        // Reverted to bronze, silver is new again. Reverted to nothing, all of it is.
        assertTrue(shown.within("career", tour(3)).due("career", tour(5)))
        assertFalse(shown.within("career", tour(3)).due("career", tour(3)))
        assertTrue(shown.within("career", null).due("career", tour(3)))
        assertEquals("", shown.within("career", null).toString())
        assertFalse(shown.within("career", tour(7)).due("career", tour(7)))
    }

    // --- asleep in the air ----------------------------------------------------------------------------

    @Test
    fun `asleep in the air is no landing`() {
        for (bodyId in listOf("terra", "caligo")) {
            val world = world()
            val craft = Aloft.spawn(world, StockCraft.zeppelin(catalog), 1_500.0, bodyId)
            world.program!!.launched(craft)
            craft.log!!.airborne = true
            craft.log!!.resting = false
            craft.log!!.peak = 1_500.0
            craft.sleep(world.system.body(bodyId).rotationAt(world.time))
            assertTrue(craft.dormant)
            run(world, 2.0)
            assertTrue("woke up", craft.dormant)
            val state = career(world)
            assertTrue("$bodyId: ${state.feats} ${state.visits}", state.feats.keys.none { it == Feat.HOP.id || it == Feat.TOUCHDOWN.id })
            assertFalse(state.visited(bodyId, Visit.LAND))
            assertTrue("still flying", craft.log!!.airborne && !craft.log!!.resting)
        }
    }

    // --- times before the world began -----------------------------------------------------------------

    @Test
    fun `a trip that began before the world did still counts, saved and loaded, and a save's -1 is still not started`() {
        val world = world()
        val craft = tug(world)
        val who = crewOf(craft)
        visit(world, craft, "luna", "rubra", "celer")
        // Out of a bubble days ahead.
        val lead = 250_000.0
        craft.retime(-lead)
        world.logbooks.retime(craft, -lead)
        val loaded = reload(world)
        assertTrue("${loaded.logbooks.tripOf(who)!!.leftGround}", loaded.logbooks.tripOf(who)!!.leftGround < -200_000.0)
        val same = loaded.vessel(craft.id)!!
        home(loaded, same)
        assertEquals(Grade.BRONZE, medal(loaded))
        assertEquals(lead + loaded.time, career(loaded).grandTour!!.seconds, 60.0)

        // Not started, whatever clock it's moved to, and read so from a save that says -1.
        val never = json.decodeFromString(CrewTrip.serializer(), """{"leftGround":-1.0,"leftTerra":-1.0,"worlds":["luna","rubra","celer"],"up":true}""")
        assertEquals(CrewTrip().leftGround, never.leftGround, 0.0)
        val before = json.decodeFromString(TripLog.serializer(), """{"started":-1.0,"wetAt":-1.0,"toldAt":-1.0}""")
        for (shift in listOf(lead, -2 * lead, lead)) { never.retime(shift); before.retime(shift) }
        assertEquals(CrewTrip().leftGround, never.leftGround, 0.0)
        assertEquals(CrewTrip().leftTerra, never.leftTerra, 0.0)
        assertEquals(TripLog().started, before.started, 0.0)
        assertEquals(TripLog().wetAt, before.wetAt, 0.0)
        assertEquals(TripLog().toldAt, before.toldAt, 0.0)
        val old = reload(loaded) { all ->
            val trip = Json.parseToJsonElement("""{"leftGround":-1.0,"leftTerra":-1.0,"worlds":["luna","rubra","celer","crusta","fornax"],"ground":"luna","up":true}""")
            JsonObject((all as JsonObject) + ("crewTrips" to JsonObject(mapOf(who.toString() to trip))))
        }
        home(old, old.vessel(craft.id)!!)
        assertEquals("didn't start on Terra", Grade.BRONZE, medal(old))
    }

    // --- docked straight onto a base -------------------------------------------------------------------

    /** A tug pinned as a base over [bodyId], [height] metres up or in orbit with none. */
    private fun base(world: World, bodyId: String, height: Double?): Vessel {
        val r = world.system.body("terra").radius + 200_000.0
        val base = world.spawnAt(StockCraft.portTug(catalog), "terra", Vec3(r, 0.0, 500.0), Vec3(), Quat.identity())
        world.assignOwner(base, "p2")
        if (height != null) putOver(world, base, bodyId, height)
        if (height != null && height < 1.0) run(world, 5.0)
        base.anchor(world.attractorFor(base).rotationAt(world.time))
        return base
    }

    @Test
    fun `docked straight onto a base on the ground is a landing there, and one in the sky or in orbit isn't`() {
        val world = world()
        val craft = tug(world)
        val who = crewOf(craft)
        orbit(world, craft)
        fun meet(bodyId: String, height: Double?): Vessel {
            val base = base(world, bodyId, height)
            val now = aboard(world, who)
            now.referenceBodyId = base.referenceBodyId
            now.body.position.setTo(base.body.position).addScaledInPlace(base.body.position.normalized(), 30.0)
            now.body.linearVelocity.setTo(base.body.linearVelocity)
            lift(now)
            val joined = dock(world, base, now)
            assertTrue(joined.anchored)
            run(world, 1.0)
            return joined
        }
        // Undocked from where it took the crew in, and off again.
        fun leave(joined: Vessel) {
            assertTrue(world.undock(joined, joined.design.parts.indexOfFirst { it.dockedTo >= 0 }))
            orbit(world, aboard(world, who))
            world.vessels.filter { it.anchored }.forEach { world.destroy(it.id, World.RESET_REASON) }
        }
        for ((body, height) in listOf("luna" to 800.0, "terra" to null)) {
            leave(meet(body, height))
            assertEquals("$body $height", emptyList<String>(), world.logbooks.tripOf(who)!!.worlds.toList())
            assertNull(career(world).grade(Feat.TOUCHDOWN))
        }
        for (body in listOf("luna", "rubra", "celer")) {
            val joined = meet(body, 0.2)
            assertTrue(body, body in world.logbooks.tripOf(who)!!.worlds)
            assertEquals(body, Reached.LANDED, world.logbooks.of("p1").worlds[body]?.most)
            assertTrue(body, career(world).visited(body, Visit.LAND))
            assertEquals(Grade.BRONZE, career(world).grade(Feat.TOUCHDOWN))
            leave(joined)
        }
        meet("terra", 0.2)
        assertEquals("home on a base at the Cape", Grade.BRONZE, medal(world))
        assertEquals(listOf("luna", "rubra", "celer"), career(world).grandTour!!.worlds)
    }
}
