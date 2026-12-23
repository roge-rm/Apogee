package com.rm.apogee.core.career

import com.rm.apogee.core.craft.CraftDesign
import com.rm.apogee.core.craft.StockCraft
import com.rm.apogee.core.craft.Vessel
import com.rm.apogee.core.math.Quat
import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.math.quatFromTo
import com.rm.apogee.core.part.StockParts
import com.rm.apogee.core.world.Command
import com.rm.apogee.core.world.Wonders
import com.rm.apogee.core.world.World
import com.rm.apogee.core.world.WorldEvent
import com.rm.apogee.core.world.WorldSave
import com.rm.apogee.core.world.WorldStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

/** What each player's logbook keeps, when it says so, and what it leaves out. */
class LogbookTest {
    private val catalog = StockParts.catalog
    private val dt = 1.0 / 60.0
    private val json = Json { classDiscriminator = "type" }

    private fun world() = World.default(catalog)
    private fun book(world: World, owner: String = "p1") = world.logbooks.of(owner)

    /** Steps [world] and returns what the logbook said. */
    private fun run(world: World, seconds: Double): List<WorldEvent.Noted> {
        val said = ArrayList<WorldEvent.Noted>()
        repeat((seconds / dt).toInt()) { world.step(dt); said += world.drainEvents().filterIsInstance<WorldEvent.Noted>() }
        return said
    }

    private fun reload(world: World, edit: (JsonElement) -> JsonElement = { it }): World {
        val saved = edit(json.encodeToJsonElement(WorldSave.serializer(), world.save()))
        return World.default(catalog).also { it.restore(WorldStore.decode(saved.toString())) }
    }

    private fun own(world: World, craft: Vessel, owner: String = "p1") = craft.also { world.assignOwner(it, owner); it.ownerName = owner; world.seatCrew(it) }

    /** Going straight up at [up] m/s, [height] metres over Terra's pole, so it tops out and falls back. */
    private fun thrown(world: World, height: Double, up: Double = 100.0, owner: String = "p1"): Vessel {
        val r = world.system.body("terra").radius + height
        return own(world, world.spawnAt(StockCraft.probe(catalog), "terra", Vec3(0.0, r, 0.0), Vec3(0.0, up, 0.0), Quat.identity()), owner)
    }

    /** Moved off whatever it stood on. */
    private fun lift(craft: Vessel) { craft.wake(); craft.touchingGround = false; craft.countGrounded(false, 1.0) }

    /** Never the same one twice, so nothing's put down on top of another. */
    private var nextPad = 3

    /** Stands [craft] still over [site], [height] metres further up than it would rest. */
    private fun putOver(world: World, craft: Vessel, siteId: String, height: Double) {
        val site = World.launchSites.first { it.id == siteId }
        val stand = world.spawnOnSurface(craft.design, site, pad = nextPad++)
        craft.referenceBodyId = site.bodyId
        craft.body.position.setTo(stand.body.position).addScaledInPlace(stand.body.position.normalized(), height)
        craft.body.orientation.setTo(quatFromTo(craft.design.orientation.up, stand.body.position.normalized()))
        craft.body.angularVelocity.setZero()
        world.attractorFor(craft).surfaceVelocityAt(craft.body.position, craft.body.linearVelocity)
        world.destroy(stand.id, World.RESET_REASON)
        lift(craft)
    }

    private fun lander(world: World): Vessel = own(world, world.spawnOnSurface(StockCraft.lander(catalog), World.launchSites.first { it.id == "cape" }))

    // --- what's kept ------------------------------------------------------------------------

    @Test
    fun `off to Luna and home is a trip, saved and loaded on the way`() {
        var world = world()
        var craft = lander(world)
        run(world, 5.0)
        assertEquals("sitting on the pad is no flight", 0, book(world).flights)
        putOver(world, craft, "cape", 60.0)
        run(world, 1.0)
        assertEquals(1, book(world).flights)
        putOver(world, craft, "luna-mare", 20.0)
        world.stage(craft)
        val said = run(world, 60.0)
        assertEquals(Reached.LANDED, book(world).worlds["luna"]?.most)
        assertEquals("one line for getting there: $said", 1, said.size)
        assertEquals("Luna", said[0].title)
        assertEquals(craft.body.mass, book(world).best(Best.HEAVIEST)!!.value, 1.0)
        assertEquals(craft.name, book(world).best(Best.HEAVIEST)!!.craft)
        val at = book(world).worlds["luna"]!!.at
        assertTrue("$at", at > 0.0)

        val before = book(world)
        world = reload(world)
        craft = world.vessel(craft.id)!!
        assertEquals(before, book(world))
        putOver(world, craft, "luna-mare", 60.0)
        run(world, 1.0)
        putOver(world, craft, "cape", 1.0)
        run(world, 20.0)
        val done = book(world)
        assertEquals(WorldEntry(Reached.RETURNED, at), done.worlds["luna"])
        assertEquals("still the one flight", 1, done.flights)
        assertEquals(listOf("luna"), done.longestTrip?.worlds)
        assertEquals(done.longestTrip!!.seconds, done.fastestTrip!!.seconds, 0.0)
        assertEquals(done.longestTrip!!.seconds, done.best(Best.LONGEST_FLIGHT)!!.value, 0.0)
        assertTrue("${done.longestTrip}", done.longestTrip!!.seconds in 60.0..110.0)
        assertEquals(done, book(reload(world)))
    }

    @Test
    fun `a rover and a boat have their own speeds`() {
        val world = world()
        val rover = world.spawnFor(Command.SpawnCraft(StockCraft.rover(catalog), "cape"), "p1")
        val boat = world.spawnFor(Command.SpawnCraft(StockCraft.skiff(catalog), "harbour"), "p2")
        world.apply(Command.Stage(boat.id.raw))
        val driver = Driver(world, rover, sense = Driver.ROVER)
        val sailor = Driver(world, boat, sense = Driver.BOAT)
        var fastest = 0.0
        repeat((30.0 / dt).toInt()) {
            driver.drive(driver.heading(), cruise = 9.0)
            sailor.throttle(1.0)
            world.step(dt)
            fastest = maxOf(fastest, driver.speed())
        }
        driver.throttle(0.0); sailor.throttle(0.0)
        world.apply(Command.SetBrakes(rover.id.raw, true))
        run(world, 15.0)
        val wheels = book(world).best(Best.WHEELS)
        assertNotNull("no speed on wheels, $fastest m/s", wheels)
        assertTrue("${wheels!!.value} of $fastest", wheels.value in fastest * 0.8..fastest)
        assertTrue("${book(world, "p2").bests}", book(world, "p2").best(Best.WATER)!!.value > 2.0)
        assertNull(book(world).best(Best.WATER))
        assertNull(book(world, "p2").best(Best.WHEELS))
        assertEquals("neither flew", 0, book(world).flights + book(world, "p2").flights)
    }

    @Test
    fun `an aeroplane's flight counts as one, and its take-off run isn't driving`() {
        val world = world()
        val jet = world.spawnFor(Command.SpawnCraft(StockCraft.sparrow(catalog), "airfield"), "p1")
        val pilot = Pilot(world, jet)
        world.apply(Command.Stage(jet.id.raw))
        pilot.throttle(1.0)
        var up = false
        repeat((180.0 / dt).toInt()) { tick ->
            if (!up) { pilot.rotate(if (pilot.speed() > 50.0) 10.0 else null); up = pilot.height() > 10.0 }
            else { pilot.fly(pilot.toRunway(1.0), if (tick * dt < 100.0) 200.0 else 120.0); pilot.throttle(0.5) }
            world.step(dt)
        }
        val high = pilot.height()
        assertTrue("never flew, $high m", high > 50.0)
        val log = jet.trip!!
        assertEquals(1, book(world).flights)
        assertTrue("flown ${log.flown} m", log.flown > 3_000.0)
        val bests = book(world).bests
        assertNull("$bests", bests[Best.WHEELS.id])
        assertTrue("$bests", (bests[Best.AIRCRAFT_FASTEST.id]?.value ?: 0.0) > 50.0)
        assertTrue("$bests", (bests[Best.AIRCRAFT_HIGHEST.id]?.value ?: 0.0) > 50.0)
    }

    @Test
    fun `a walk is measured in the walker's name`() {
        val world = world()
        val craft = own(world, world.spawnOnSurface(StockCraft.lander(catalog), World.launchSites.first { it.id == "luna-mare" }))
        run(world, 5.0)
        val suit = world.eva(craft.id.raw, craft.crew.first { it.isNotEmpty() }.first())!!
        repeat((20.0 / dt).toInt()) { world.step(dt); if (suit.touchingGround) world.apply(Command.SetAttitude(suit.id.raw, 1.0, 0.0, 0.0)) }
        val from = suit.trip!!.walked
        run(world, 20.0)
        world.apply(Command.SetAttitude(suit.id.raw, 0.0, 0.0, 0.0))
        run(world, 15.0)
        val walk = book(world).best(Best.WALK)
        assertNotNull("walked ${suit.trip?.walked}, $from before", walk)
        assertTrue("$walk", walk!!.value in 10.0..120.0)
        assertEquals(suit.name, walk.craft)
        assertEquals("a walk is no flight", 0, book(world).flights)
    }

    @Test
    fun `a dive counts once back at the top`() {
        val world = world()
        val d = com.rm.apogee.core.terrain.Seabed.capeDirection(-8_000.0, 12_000.0)
        val site = com.rm.apogee.core.world.LaunchSite("sea", "Sea", "terra",
            com.rm.apogee.core.orbit.SolarSystem.latitudeOf(d), com.rm.apogee.core.orbit.SolarSystem.longitudeOf(d))
        val sub = own(world, world.spawnOnSurface(StockCraft.minnow(catalog), site))
        run(world, 5.0)
        world.apply(Command.SetBallast(sub.id.raw, 1))
        var deepest = 0.0
        repeat((90.0 / dt).toInt()) { world.step(dt); deepest = maxOf(deepest, world.depthOf(sub)) }
        assertTrue("only $deepest m", deepest > 10.0)
        assertNull(book(world).best(Best.DEEPEST))
        world.apply(Command.SetBallast(sub.id.raw, -1))
        var t = 0.0
        while (t < 600.0 && book(world).best(Best.DEEPEST) == null) { world.step(dt); t += dt; deepest = maxOf(deepest, world.depthOf(sub)) }
        assertEquals(deepest, book(world).best(Best.DEEPEST)?.value ?: -1.0, 1.0)
    }

    @Test
    fun `two players keep separate books`() {
        val world = world()
        thrown(world, 300_000.0, owner = "p1")
        run(world, 12.0)
        assertTrue(book(world, "p1").bests.isNotEmpty())
        assertTrue(book(world, "p2").bests.isEmpty())
        thrown(world, 500_000.0, owner = "p2").let { it.body.position.setTo(Vec3(0.0, 0.0, it.body.position.y)); it.body.linearVelocity.setTo(Vec3(0.0, 0.0, 100.0)) }
        val mine = book(world, "p1").best(Best.FASTEST)
        run(world, 12.0)
        assertTrue(book(world, "p2").best(Best.FARTHEST)!!.value > 490_000.0)
        assertTrue(book(world, "p1").best(Best.FARTHEST)!!.value < 310_000.0)
        assertEquals(mine, book(world, "p1").best(Best.FASTEST))
        val again = reload(world)
        for (p in listOf("p1", "p2")) assertEquals(book(world, p), book(again, p))
    }

    // --- what isn't ----------------------------------------------------------------------------

    @Test
    fun `a revert takes back what was done since`() {
        val world = world()
        val craft = thrown(world, 300_000.0)
        run(world, 15.0)
        val before = book(world)
        val save = world.save()
        thrown(world, 900_000.0)
        putOver(world, craft, "luna-mare", 1.0)
        run(world, 20.0)
        assertTrue(book(world).best(Best.FARTHEST)!!.value > 800_000.0)
        assertNotNull(book(world).worlds["luna"])
        world.restore(save)
        assertEquals(before, book(world))
        run(world, 1.0)
        assertTrue(book(world).best(Best.FARTHEST)!!.value < 310_000.0)
        assertNull(book(world).worlds["luna"])
    }

    @Test
    fun `a craft lost while its speed is still climbing leaves no best`() {
        val world = world()
        // Straight down, faster all the way.
        val craft = thrown(world, 300_000.0, up = -100.0)
        run(world, 30.0)
        assertTrue(!craft.trip!!.pending[Best.FASTEST.ordinal].isNaN())
        world.destroy(craft.id, "test")
        run(world, 15.0)
        assertNull(book(world).best(Best.FASTEST))
    }

    @Test
    fun `a world that keeps none writes nothing`() {
        val world = world().also { it.keepsLogbooks = false }
        val craft = thrown(world, 300_000.0)
        val said = run(world, 15.0)
        putOver(world, craft, "luna-mare", 1.0)
        assertTrue((said + run(world, 20.0)).isEmpty())
        assertNull(craft.trip)
        assertEquals(Logbook("p1"), book(world))
    }

    @Test
    fun `a day skipped to launch in the morning isn't part of a flight`() {
        val world = world()
        val craft = lander(world)
        run(world, 5.0)
        putOver(world, craft, "cape", 60.0)
        run(world, 1.0)
        assertEquals(1, book(world).flights)
        world.skipTo(world.time + 80_000.0)
        putOver(world, craft, "cape", 0.5)
        run(world, 20.0)
        val longest = book(world).best(Best.LONGEST_FLIGHT)
        assertNotNull(longest)
        assertTrue("${longest!!.value} s", longest.value < 60.0)
    }

    // --- telling -------------------------------------------------------------------------------

    @Test
    fun `a first flight's bests aren't told, a later one's are once, when it stops climbing`() {
        val world = world()
        val first = thrown(world, 300_000.0)
        assertEquals(emptyList<WorldEvent.Noted>(), run(world, 45.0))
        assertTrue(book(world).bests.size >= 2)
        world.destroy(first.id, World.RESET_REASON)

        val second = thrown(world, 600_000.0)
        // Farther already, and still going up.
        assertEquals(emptyList<WorldEvent.Noted>(), run(world, 9.0))
        assertTrue(book(world).best(Best.FARTHEST)!!.value > 590_000.0)
        val said = run(world, 60.0)
        assertEquals("$said", 1, said.size)
        assertEquals("p1", said[0].owner)
        assertTrue("$said", said[0].text.startsWith(Best.FARTHEST.title))
        // Farther again on the same flight, written down and not told.
        second.body.position.setTo(second.body.position.normalized().mulInPlace(second.body.position.length + 300_000.0))
        second.body.linearVelocity.setTo(second.body.position.normalized().mulInPlace(100.0))
        assertEquals(emptyList<WorldEvent.Noted>(), run(world, 60.0).filter { Best.FARTHEST.title in it.text })
        assertTrue(book(world).best(Best.FARTHEST)!!.value > 890_000.0)
    }

    // --- older saves -----------------------------------------------------------------------------

    @Test
    fun `an older save fills its logbook from what it has`() {
        val place = Wonders.byBody.getValue("luna").first()
        val world = world()
        val craft = own(world, world.spawnOnSurface(StockCraft.lander(catalog), World.launchSites.first { it.id == "cape" }))
        world.restore(world.save().let { save ->
            val text = JsonObject((json.encodeToJsonElement(WorldSave.serializer(), save) as JsonObject) +
                ("wondersFound" to json.parseToJsonElement("""{"p1":["${place.id}"]}""")) +
                ("surveyed" to json.parseToJsonElement("""["rubra"]""")))
            WorldStore.decode(text.toString())
        })
        assertNotNull(world.vessel(craft.id))
        val older = reload(world) { JsonObject((it as JsonObject) - "logbooks") }
        val book = book(older)
        assertEquals(Reached.PASSED, book.worlds["luna"]?.most)
        assertEquals(Reached.ORBITED, book.worlds["rubra"]?.most)
        assertEquals(-1.0, book.worlds["rubra"]!!.at, 0.0)
        assertTrue(book.bests.isEmpty())
        assertEquals(setOf(place.id), older.wondersFoundBy("p1"))
        // And it plays on from there.
        run(older, 1.0)
        assertEquals(book.worlds, book(reload(older)).worlds)
    }

    @Test
    fun `an older career fills it from its visits, with when a world was first reached`() {
        val world = world().also { it.program = Program() }
        val craft = lander(world)
        run(world, 5.0)
        putOver(world, craft, "luna-mare", 1.0)
        craft.log!!.airborne = true
        craft.log!!.resting = false
        run(world, 20.0)
        assertTrue(world.program!!.careerOf("p1").visited("luna", Visit.LAND))
        val book = book(reload(world) { JsonObject((it as JsonObject) - "logbooks") })
        assertEquals(Reached.LANDED, book.worlds["luna"]?.most)
        assertTrue("${book.worlds}", book.worlds["luna"]!!.at > 0.0)
    }

    // --- speed far out ---------------------------------------------------------------------------

    @Test
    fun `standing still far from Terra isn't fast`() {
        val terra = world().system.body("terra")
        for (far in listOf(world().system.body("luna").orbit!!.semiMajorAxis, terra.sphereOfInfluence * 0.98)) {
            val world = world()
            // Out the other way from Luna.
            val out = world.system.positionOf("luna", world.time).subInPlace(world.system.positionOf("terra", world.time)).normalizeInPlace().mulInPlace(-far)
            own(world, world.spawnAt(StockCraft.probe(catalog), "terra", out, Vec3(), Quat.identity()))
            run(world, 30.0)
            val fastest = book(world).best(Best.FASTEST)?.value ?: 0.0
            assertTrue("$fastest m/s, $far m out", fastest < 5.0)
        }
    }

    @Test
    fun `speed never jumps on the way up`() {
        val world = world()
        val terra = world.system.body("terra")
        val craft = own(world, world.spawnAt(StockCraft.probe(catalog), "terra", Vec3(terra.radius + 40_000.0, 0.0, 0.0), Vec3(), Quat.identity()))
        var last = Double.NaN
        var up = 40_000.0
        while (up < terra.atmosphereHeight * 2.5) {
            craft.body.position.setTo(Vec3(terra.radius + up, 0.0, 0.0))
            craft.body.linearVelocity.setTo(Vec3(0.0, 0.0, 2_000.0))
            world.logbooks.look(world)
            val speed = craft.trip!!.lastSpeed
            if (!last.isNaN()) assertTrue("$last to $speed m/s at $up m", kotlin.math.abs(speed - last) < 8.0)
            last = speed
            up += 1_000.0
        }
        assertEquals("over the world itself by now", 2_000.0, last, 1.0)
    }

    // --- someone else's warp ----------------------------------------------------------------------

    @Test
    fun `someone else's warp changes no one's times`() {
        val world = world()
        val outside = lander(world)
        val inside = own(world, world.spawnOnSurface(StockCraft.lander(catalog), World.launchSites.first { it.id == "cape" }, pad = 2), "p2")
        val high = thrown(world, 900_000.0, up = 60.0, owner = "p3")
        run(world, 5.0)
        val bubble = world.openBubble(listOf(inside), "p2")
        bubble.rate = 4.0
        fun both(seconds: Double) = repeat((seconds / dt).toInt()) { world.advanceBubble(bubble, dt); world.step(dt) }
        both(2.0)
        putOver(world, outside, "cape", 60.0)
        putOver(world, inside, "cape", 60.0)
        inside.body.position.addScaledInPlace(inside.body.position.normalized(), 200.0)
        // Its speed was best ten seconds ago in the bubble, not on its own clock.
        assertNull(book(world, "p3").best(Best.FASTEST))
        both(1.0)
        assertTrue(outside.trip!!.started >= 0.0)
        assertEquals(world.time, outside.trip!!.started, 1.1)
        assertEquals(bubble.time, inside.trip!!.started, 4.1)
        for (craft in listOf(outside, inside)) putOver(world, craft, "cape", 0.5)
        both(15.0)
        assertTrue("$high", bubble.time - world.time > 40.0)
        assertTrue("${book(world).best(Best.LONGEST_FLIGHT)}", book(world).best(Best.LONGEST_FLIGHT)!!.value in 0.0..12.0)
        assertTrue("${book(world, "p2").best(Best.LONGEST_FLIGHT)}", book(world, "p2").best(Best.LONGEST_FLIGHT)!!.value in 0.0..30.0)
    }

    // --- the crew's trips ---------------------------------------------------------------------------

    private fun crewOf(craft: Vessel): Long = craft.crew.first { it.isNotEmpty() }.first()

    /** A tug with one aboard, just up from the Cape. */
    private fun tug(world: World, owner: String = "p1"): Vessel {
        val r = world.system.body("terra").radius + 200_000.0
        val craft = own(world, world.spawnAt(StockCraft.portTug(catalog), "terra", Vec3(r, 0.0, 0.0), Vec3(), Quat.identity()), owner)
        putOver(world, craft, "cape", 0.5)
        run(world, 5.0)
        putOver(world, craft, "cape", 60.0)
        run(world, 1.0)
        assertTrue(world.logbooks.tripOf(crewOf(craft))!!.leftGround >= 0.0)
        return craft
    }

    private fun toOrbit(world: World, craft: Vessel, along: Double) {
        val terra = world.system.body("terra")
        val r = terra.radius + 200_000.0
        craft.referenceBodyId = "terra"
        craft.body.position.setTo(Vec3(r, 0.0, along))
        craft.body.linearVelocity.setTo(Vec3(0.0, 0.0, sqrt(terra.gravitationalParameter / r)))
        craft.body.angularVelocity.setZero()
        lift(craft)
    }

    private fun down(world: World, craft: Vessel, siteId: String) { putOver(world, craft, siteId, 0.5); run(world, 20.0) }

    private fun dock(world: World, a: Vessel, b: Vessel): Vessel {
        fun ring(v: Vessel) = v.defs.indices.first { v.defs[it].id == "dock-port" }
        return world.dockPorts(a, ring(a), b, ring(b))!!
    }

    private fun undock(world: World, station: Vessel): Vessel {
        val had = world.vessels.map { it.id }
        assertTrue(world.undock(station, station.design.parts.indexOfFirst { it.dockedTo >= 0 }))
        return world.vessels.single { it.id !in had }
    }

    private fun aboard(world: World, id: Long): Vessel = world.vessels.single { v -> v.crew.any { id in it } }

    @Test
    fun `a taxi that docked to a craft back from Luna hasn't been there`() {
        val world = world()
        val far = tug(world)
        val traveller = crewOf(far)
        down(world, far, "luna-mare")
        toOrbit(world, far, 0.0)
        val taxi = tug(world)
        val driver = crewOf(taxi)
        toOrbit(world, taxi, 30.0)
        toOrbit(world, far, 0.0)
        val piece = undock(world, dock(world, far, taxi))
        assertNotNull(piece.trip)
        run(world, 1.0)
        down(world, aboard(world, driver), "cape")
        assertEquals(Reached.LANDED, book(world).worlds["luna"]?.most)
        assertNull(book(world).longestTrip)
        down(world, aboard(world, traveller), "cape")
        assertEquals(Reached.RETURNED, book(world).worlds["luna"]?.most)
        assertEquals(listOf("luna"), book(world).longestTrip?.worlds)
    }

    @Test
    fun `docked, a landing is everyone's aboard, whoever owns the craft`() {
        val world = world()
        val a = tug(world)
        toOrbit(world, a, 0.0)
        val b = tug(world, "p2")
        val mine = crewOf(a)
        val theirs = crewOf(b)
        toOrbit(world, a, 0.0); toOrbit(world, b, 30.0)
        val station = dock(world, a, b)
        down(world, station, "luna-mare")
        for (id in listOf(mine, theirs)) assertEquals(listOf("luna"), world.logbooks.tripOf(id)!!.worlds)
        for (p in listOf("p1", "p2")) assertEquals(p, Reached.LANDED, book(world, p).worlds["luna"]?.most)
        toOrbit(world, station, 0.0)
        run(world, 1.0)
        undock(world, station)
        run(world, 1.0)
        down(world, aboard(world, theirs), "cape")
        assertEquals(Reached.RETURNED, book(world, "p2").worlds["luna"]?.most)
        assertEquals(listOf("luna"), book(world, "p2").longestTrip?.worlds)
        assertEquals("still up there", Reached.LANDED, book(world).worlds["luna"]?.most)
        assertNull(book(world).longestTrip)
    }

    @Test
    fun `moved to another craft in orbit, the trip goes with them`() {
        val world = world()
        val far = tug(world)
        val traveller = crewOf(far)
        val left = world.logbooks.tripOf(traveller)!!.leftGround
        down(world, far, "luna-mare")
        toOrbit(world, far, 0.0)
        val taxi = tug(world)
        toOrbit(world, far, 0.0); toOrbit(world, taxi, 30.0)
        val driver = crewOf(taxi)
        val station = dock(world, far, taxi)
        // Swap seats.
        val from = station.crew.indexOfFirst { traveller in it }
        val to = station.crew.indexOfFirst { driver in it }
        station.crew[to] = Vessel.NO_CREW
        assertTrue(world.transferCrew(station.id.raw, traveller, to))
        station.crew[from] = longArrayOf(driver)
        undock(world, station)
        run(world, 1.0)
        down(world, aboard(world, driver), "cape")
        assertNull("the craft that landed there, without them", book(world).longestTrip)
        down(world, aboard(world, traveller), "cape")
        val trip = book(world).longestTrip!!
        assertEquals(listOf("luna"), trip.worlds)
        assertEquals(world.time - left, trip.seconds, 21.0)
    }

    @Test
    fun `out on Luna and back aboard, saved and loaded, is one trip, and a revert takes it back`() {
        var world = world()
        var craft = tug(world)
        val id = crewOf(craft)
        val left = world.logbooks.tripOf(id)!!.leftGround
        val before = world.save()
        down(world, craft, "luna-mare")
        val suit = world.eva(craft.id.raw, id)!!
        run(world, 5.0)
        world = reload(world)
        assertEquals(listOf("luna"), world.logbooks.tripOf(id)!!.worlds)
        craft = world.vessel(craft.id)!!
        val back = world.vessel(suit.id)!!
        val seat = craft.defs.indices.first { com.rm.apogee.core.crew.Crew.seatsIn(craft.defs[it]) > 0 }
        val size = craft.defs[seat].boundsHalfExtents.let { maxOf(it.x, it.y, it.z) }
        back.body.position.setTo(craft.partPositionWorld(seat, Vec3())).addInPlace(craft.body.position.normalized().mulInPlace(size + 1.0))
        assertNotNull(world.boardCraft(suit.id.raw, craft.id.raw))
        toOrbit(world, craft, 0.0)
        run(world, 1.0)
        down(world, craft, "cape")
        assertEquals(listOf("luna"), book(world).longestTrip?.worlds)
        assertEquals(world.time - left, book(world).longestTrip!!.seconds, 21.0)
        assertTrue("over", world.logbooks.tripOf(id)!!.worlds.isEmpty())
        world.restore(before)
        assertEquals(left, world.logbooks.tripOf(id)!!.leftGround, 0.0)
        assertTrue(world.logbooks.tripOf(id)!!.worlds.isEmpty())
        assertNull(book(world).longestTrip)
    }

    @Test
    fun `down on Luna in a suit counts, for someone a craft brought`() {
        val world = world()
        val craft = tug(world)
        val id = crewOf(craft)
        putOver(world, craft, "luna-mare", 6.0)
        run(world, 0.2)
        val suit = world.eva(craft.id.raw, id)!!
        world.destroy(craft.id, World.RESET_REASON)
        run(world, 15.0)
        assertTrue("${suit.touchingGround}", world.vessel(suit.id) != null)
        assertEquals(listOf("luna"), world.logbooks.tripOf(id)!!.worlds)
        assertEquals(Reached.LANDED, book(world).worlds["luna"]?.most)
        world.destroy(suit.id, "test")
        assertNull("lost, so it's over", world.logbooks.tripOf(id))
        assertNull(book(world).longestTrip)
    }

    @Test
    fun `a piece nobody owns yet keeps when it set out`() {
        val world = world()
        val craft = tug(world)
        val piece = world.spawnAt(StockCraft.probe(catalog), "terra", craft.body.position.copy().mulInPlace(1.1), Vec3(), Quat.identity(), seat = false)
        piece.owner = ""
        world.logbooks.cameOff(world, craft, piece, undocked = false)
        assertTrue(craft.trip!!.started >= 0.0)
        assertEquals(craft.trip!!.started, piece.trip!!.started, 0.0)
        assertTrue(piece.trip!!.fromHome)
    }

    @Test
    fun `reading a logbook doesn't make one`() {
        val world = world()
        assertEquals(Logbook("p9"), world.logbooks.of("p9"))
        assertNull(world.logbooks.find("p9"))
        assertTrue(world.logbooks.all.isEmpty())
    }
}
