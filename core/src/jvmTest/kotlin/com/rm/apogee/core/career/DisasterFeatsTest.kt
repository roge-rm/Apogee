package com.rm.apogee.core.career

import com.rm.apogee.core.craft.CraftDesign
import com.rm.apogee.core.craft.StockCraft
import com.rm.apogee.core.craft.Vessel
import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.math.quatFromTo
import com.rm.apogee.core.orbit.SolarSystem
import com.rm.apogee.core.part.StockParts
import com.rm.apogee.core.weather.AirSample
import com.rm.apogee.core.weather.Weather
import com.rm.apogee.core.weather.WeatherConfig
import com.rm.apogee.core.weather.WeatherIntensity
import com.rm.apogee.core.world.Command
import com.rm.apogee.core.world.LaunchSite
import com.rm.apogee.core.world.World
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The feats for coming through bad weather and quakes, each earned in the simulation's own, and not
 * when it misses, when someone dies or when nobody is flying.
 */
class DisasterFeatsTest {
    private val catalog = StockParts.catalog
    private val dt = 1.0 / 60.0
    private val cape = World.launchSites.first { it.id == "cape" }

    private fun world(intensity: WeatherIntensity, time: Double = 0.0): World = World.default(catalog).also {
        it.weatherConfig = WeatherConfig(intensity = intensity)
        it.program = Program()
        it.syncClock(time)
    }

    private fun World.feats(owner: String = "p1") = program!!.careerOf(owner).feats
    private fun World.crewed(design: CraftDesign, site: LaunchSite): Vessel =
        spawnOnSurface(design, site, legsOut = true).also { assignOwner(it, "p1"); seatCrew(it) }

    private fun site(body: String, d: Vec3) = LaunchSite("s", "S", body, SolarSystem.latitudeOf(d), SolarSystem.longitudeOf(d))

    private fun World.run(seconds: Double, each: () -> Unit = {}) = repeat((seconds / dt).toInt()) { each(); step(dt) }

    /** Everyone aboard but one is lost. */
    private fun loseOne(v: Vessel) {
        val seat = v.crew.indices.first { v.crew[it].isNotEmpty() }
        v.crew[seat] = v.crew[seat].copyOf(v.crew[seat].size - 1)
    }

    // --- quakes ----------------------------------------------------------------------

    /** Sits on the pad through a quake [km] off, with [during] called once it's shaking. */
    private fun quake(design: CraftDesign, km: Double, magnitude: Double, pilots: Boolean = true, seconds: Double = 90.0, during: (World, Vessel) -> Unit = { _, _ -> }): World {
        val world = world(WeatherIntensity.CALM)
        val craft = world.crewed(design, cape)
        world.run(3.0)
        val terra = world.system.body("terra")
        world.weatherFor(terra)!!.quakeModel.force(SolarSystem.capeDirection(km * 1_000.0, 0.0), world.time + 1.0, magnitude, 3_000.0)
        var hit = false
        var worst = 0.0
        world.run(seconds) {
            val q = world.quakesFor(terra)!!
            q.shake(terra.toBodyFixed(craft.body.position, terra.rotationAt(world.time)).normalizeInPlace(), world.time, Vec3())
            worst = maxOf(worst, q.level() / 9.8 * 100)
            if (!pilots) world.setHumanPilots(emptySet())
            if (!hit && (craft.log?.quakeWorst ?: 0.0) > 0.0) { hit = true; during(world, craft) }
        }
        println("quake $km km, $magnitude: ${world.feats()} worst $worst of g%, parts ${craft.defs.size} of ${design.parts.size}, up ${(craft.body.orientation.rotate(craft.design.orientation.up) dot craft.body.position.normalized())} there ${world.vessel(craft.id) != null}")
        return world
    }

    @Test fun `a rocket still standing after a quake stood fast`() {
        val small = quake(StockCraft.prospector(catalog), 3.0, 7.0)
        assertTrue("${small.feats()}", Feat.STAND_FAST.id in small.feats())
        assertEquals("the harder shaking is the better medal", Grade.GOLD.ordinal, quake(StockCraft.prospector(catalog), 3.0, 8.0).feats()[Feat.STAND_FAST.id])
    }

    @Test fun `no Stand Fast far from the quake, unflown, with someone lost or knocked down`() {
        assertFalse("far off", Feat.STAND_FAST.id in quake(StockCraft.prospector(catalog), 900.0, 6.5).feats())
        assertFalse("nobody flying", Feat.STAND_FAST.id in quake(StockCraft.prospector(catalog), 3.0, 7.0, pilots = false).feats())
        assertFalse("one lost", Feat.STAND_FAST.id in quake(StockCraft.prospector(catalog), 3.0, 7.0) { _, v -> loseOne(v) }.feats())
        assertFalse("a part broken", Feat.STAND_FAST.id in quake(StockCraft.prospector(catalog), 3.0, 7.0) { _, v -> v.breakPart(v.defs.size - 1) }.feats())
        assertFalse("toppled", Feat.STAND_FAST.id in quake(StockCraft.moonshot(catalog), 4.0, 8.5).feats())
    }

    @Test fun `of two craft in one quake, the one being flown pays its own owner`() {
        val world = world(WeatherIntensity.CALM)
        val parked = world.crewed(StockCraft.prospector(catalog), cape)
        val flown = world.crewed(StockCraft.prospector(catalog), site("terra", SolarSystem.capeDirection(60.0, 0.0)))
        world.assignOwner(flown, "p2")
        world.run(3.0)
        world.weatherFor(world.system.body("terra"))!!.quakeModel.force(SolarSystem.capeDirection(3_000.0, 0.0), world.time + 1.0, 7.0, 3_000.0)
        world.run(90.0) { world.setHumanPilots(setOf(flown.id.raw)) }
        assertTrue("${world.feats("p2")}", Feat.STAND_FAST.id in world.feats("p2"))
        assertFalse("${parked.id}", Feat.STAND_FAST.id in world.feats("p1"))
    }

    @Test fun `a quake half over when saved still counts once loaded`() {
        var save: com.rm.apogee.core.world.WorldSave? = null
        quake(StockCraft.prospector(catalog), 3.0, 7.0) { w, _ -> save = w.save() }
        val text = kotlinx.serialization.json.Json.encodeToString(com.rm.apogee.core.world.WorldSave.serializer(), save!!)
        val world = World(SolarSystem.defaultSystem(), catalog).also { it.program = Program() }
        world.restore(kotlinx.serialization.json.Json.decodeFromString(com.rm.apogee.core.world.WorldSave.serializer(), text))
        assertFalse(Feat.STAND_FAST.id in world.feats())
        assertTrue("${world.vessels.first().log}", world.vessels.first().log!!.quakeWorst > 0.0)
        world.run(20.0)
        assertTrue("${world.feats()}", Feat.STAND_FAST.id in world.feats())
    }

    // --- tsunamis --------------------------------------------------------------------

    private val shoal = SolarSystem.capeDirection(-4_000.0, 2_500.0)

    /** A trawler off the Cape as a tsunami comes in. */
    private fun wave(strength: Double, pilots: Boolean = true, during: (World, Vessel) -> Unit = { _, _ -> }): Pair<World, Double> {
        val origin = SolarSystem.capeDirection(-60_000.0, -40_000.0)
        val finder = Weather(SolarSystem.defaultSystem().body("terra"), WeatherConfig(intensity = WeatherIntensity.CALM))
        finder.tsunamiModel.force(origin, 0.0, strength, 600.0)
        val arrival = finder.tsunamiModel.arrivalAt(origin, shoal)
        val world = world(WeatherIntensity.CALM, arrival - 60.0)
        world.weatherFor(world.system.body("terra"))!!.tsunamiModel.force(origin, 0.0, strength, 600.0)
        val boat = world.crewed(StockCraft.trawler(catalog), site("terra", shoal))
        world.apply(Command.SetSas(boat.id.raw, true))
        world.apply(Command.Stage(boat.id.raw))
        var most = 0.0
        var least = 1.0
        var hit = false
        world.run(900.0) {
            if (!pilots) world.setHumanPilots(emptySet())
            // Slow ahead, so she's never asleep.
            else world.apply(Command.SetThrottle(boat.id.raw, 0.2))
            most = maxOf(most, boat.log?.waveWorst ?: 0.0)
            least = minOf(least, boat.body.orientation.rotate(boat.design.orientation.up) dot boat.body.position.normalized())
            if (!hit && most > 0.0) { hit = true; during(world, boat) }
        }
        println("tsunami of $strength: arrival $arrival, most $most, ${world.feats()} afloat ${boat.buoyed}, lowest ${"%.2f".format(least)} up, touching ${boat.touchingGround}, broken ${boat.broken.count { it }}, worst ${boat.log?.waveWorst}, asleep ${boat.dormant} riding ${boat.afloat} at ${world.system.body("terra").altitudeOf(boat.body.position)}, bed ${finder.let { SolarSystem.defaultSystem().body("terra").terrain!!.elevation(shoal) }}, gone ${boat.log?.sailed}, crew ${boat.crewAboard}, there ${world.vessel(boat.id) != null}")
        return world to most
    }

    @Test fun `a boat a tsunami passes under rode the wave`() {
        val (world, most) = wave(0.3)
        assertTrue("highest $most", most >= Program.WAVE_LEAST)
        assertEquals(Feat.RIDE_THE_WAVE.gradeFor(most).ordinal, world.feats()[Feat.RIDE_THE_WAVE.id])
    }

    @Test fun `no Ride the Wave from a ripple, unflown or with someone lost`() {
        assertFalse("a ripple", Feat.RIDE_THE_WAVE.id in wave(0.05).first.feats())
        assertFalse("nobody flying", Feat.RIDE_THE_WAVE.id in wave(0.3, pilots = false).first.feats())
        assertFalse("one lost", Feat.RIDE_THE_WAVE.id in wave(0.3) { _, v -> v.crew.indices.forEach { v.crew[it] = LongArray(0) } }.first.feats())
    }

    @Test fun `no Ride the Wave for the rest once one is lost to it`() {
        var lost = false
        assertFalse(Feat.RIDE_THE_WAVE.id in wave(0.3) { _, v -> if (v.crewAboard < 2) v.crew[v.crew.indexOfFirst { it.isNotEmpty() }] += 99L; loseOne(v); lost = true }.first.feats())
        assertTrue(lost)
    }

    // --- hail and hurricanes -----------------------------------------------------------

    /** The Sparrow [east] metres down the runway's line, above the worst of the downdraughts, flown in to land heading west. */
    private fun approach(world: World, east: Double, pilots: Boolean = true, during: (Vessel) -> Unit = {}): Vessel {
        val terra = world.system.body("terra")
        val up = terra.rotationAt(world.time).rotate(SolarSystem.capeDirection(east, Pilot.CENTRELINE))
        val position = up.copy().mulInPlace(terra.radius + HIGH)
        val velocity = terra.surfaceVelocityAt(position, Vec3())
        val west = velocity.copy().normalizeInPlace().mulInPlace(-1.0)
        velocity.addScaledInPlace(west, 120.0)
        val jet = world.spawnAt(StockCraft.sparrow(catalog), "terra", position, velocity, quatFromTo(Vec3.unitY(), west))
        world.assignOwner(jet, "p1"); world.seatCrew(jet)
        world.apply(Command.Stage(jet.id.raw))
        val pilot = Pilot(world, jet)
        var t = 0.0
        var hail = 0.0
        while (t < 600.0) {
            if (!pilots) world.setHumanPilots(emptySet())
            if (pilot.cape().first > 9_000.0) { pilot.fly(pilot.toRunway(-1.0), HIGH); pilot.throttle((0.6 + (130.0 - pilot.speed()) * 0.05).coerceIn(0.0, 1.0)) }
            else if (pilot.land(-1.0, 2_000.0) && pilot.speed() < 0.3) break
            if (world.vessel(jet.id) == null) { println("lost at $t s: ${world.drainEvents()}"); break }
            if (jet.air.hail > 0.3) hail += dt
            during(jet)
            world.step(dt); t += dt
        }
        world.run(2.0)
        println("landed in $t s at ${pilot.cape()}, ${pilot.speed()} m/s, wind ${jet.air.wind.length}, hail for $hail s, broken ${jet.broken.count { it }}, ${world.feats()}")
        return jet
    }

    /** When hail falls on the runway's line on Normal, and how far east, a storm at a time. */
    private val hailing: Sequence<Pair<Double, Double>> = sequence {
        val terra = SolarSystem.defaultSystem().body("terra")
        val w = Weather(terra, WeatherConfig(intensity = WeatherIntensity.NORMAL))
        var t = 6 * 3_600.0
        while (true) {
            val east = (8..24).firstOrNull { e ->
                fun at(east: Double) = w.hailAt(SolarSystem.capeDirection(east, Pilot.CENTRELINE), HIGH, t + (e * 1_000.0 + 3_000.0 - east) / 130.0)
                at(e * 1_000.0) > 0.35 && at(e * 1_000.0 - 700.0) > 0.35 && at(e * 1_000.0 + 700.0) > 0.35
            }
            if (east != null) { yield(t to east * 1_000.0); t += 2 * 3_600.0 }
            t += 600.0
        }
    }

    /** The first of those the Sparrow gets down from. */
    private val hail: Pair<Double, Double> by lazy {
        hailing.take(8).first { (t, east) -> val w = world(WeatherIntensity.NORMAL, t); approach(w, east + 3_000.0); Feat.HAIL_RUN.id in w.feats() }
    }

    @Test fun `flown through hail on Normal and landed is a Hail Run`() {
        val (t, east) = hail
        val world = world(WeatherIntensity.NORMAL, t)
        approach(world, east + 3_000.0)
        assertTrue("${world.feats()}", Feat.HAIL_RUN.id in world.feats())
    }

    @Test fun `no Hail Run in clear air, unflown or with the crew lost on the way`() {
        val (t, east) = hail
        val clear = world(WeatherIntensity.CALM, t)
        approach(clear, east + 3_000.0)
        assertFalse(Feat.HAIL_RUN.id in clear.feats())
        val alone = world(WeatherIntensity.NORMAL, t)
        approach(alone, east + 3_000.0, pilots = false)
        assertFalse(Feat.HAIL_RUN.id in alone.feats())
        val lost = world(WeatherIntensity.NORMAL, t)
        approach(lost, east + 3_000.0) { v -> if (v.log!!.hailSeconds > 5.0) v.crew.indices.forEach { v.crew[it] = LongArray(0) } }
        assertFalse(Feat.HAIL_RUN.id in lost.feats())
    }

    /** Times a hurricane is over the runway with its wind along it, then the first the Sparrow gets down in. */
    private val hurricane: Double by lazy {
        val terra = SolarSystem.defaultSystem().body("terra")
        val w = Weather(terra, WeatherConfig(intensity = WeatherIntensity.EXTREME))
        val d = SolarSystem.capeDirection(1_500.0, Pilot.CENTRELINE)
        val p = d.copy().mulInPlace(terra.radius + terra.terrain!!.elevation(d) + 5.0)
        val east = SolarSystem.capeDirection(2_500.0, Pilot.CENTRELINE).subInPlace(d).normalizeInPlace()
        val air = AirSample()
        generateSequence(0.0) { it + 900.0 }
            .filter { t -> w.hurricaneModel.calm(d, t) > 0.0 && w.sample(p, t, air).wind.length in 11.5..17.0 && (air.wind dot east) > air.wind.length * 0.85 }
            .take(8).first { t -> val x = world(WeatherIntensity.EXTREME, t); approach(x, 12_000.0); Feat.STORM_LANDING.id in x.feats() }
    }

    @Test fun `a plane put down in a hurricane's wind is a Storm Landing`() {
        val world = world(WeatherIntensity.EXTREME, hurricane)
        println("hurricane at ${hurricane / 3_600} h")
        val jet = approach(world, 12_000.0)
        assertTrue("${world.feats()} ${jet.log}", Feat.STORM_LANDING.id in world.feats())
    }

    @Test fun `no Storm Landing in the same wind with no hurricane, or unflown`() {
        val windy = world(WeatherIntensity.CALM, hurricane)
        windy.steadyWind = Vec3(0.0, 0.0, 14.0)
        approach(windy, 12_000.0)
        assertFalse(Feat.STORM_LANDING.id in windy.feats())
        val alone = world(WeatherIntensity.EXTREME, hurricane)
        approach(alone, 12_000.0, pilots = false)
        assertFalse(Feat.STORM_LANDING.id in alone.feats())
    }

    /** [jet] over the spot it was parked at, [height] metres up and going [speed] m/s. */
    private fun put(world: World, jet: Vessel, spot: Vec3, height: Double, speed: Double) {
        val terra = world.system.body("terra")
        val at = terra.rotationAt(world.time).rotate(spot)
        jet.wake()
        jet.body.position.setTo(at).addScaledInPlace(at.normalized(), height)
        terra.surfaceVelocityAt(jet.body.position, jet.body.linearVelocity).addScaledInPlace(jet.forward(), speed)
    }

    @Test fun `no Storm Landing for touching down in one and landing out of it`() {
        // A minute of hurricane over the runway, found without flying in it.
        val terra = SolarSystem.defaultSystem().body("terra")
        val w = Weather(terra, WeatherConfig(intensity = WeatherIntensity.EXTREME))
        val airfield = World.launchSites.first { it.id == "airfield" }
        val d = SolarSystem.surfaceDirection(airfield.latitude, airfield.longitude)
        val p = d.copy().mulInPlace(terra.radius + terra.terrain!!.elevation(d) + 3.0)
        val air = AirSample()
        val blowing = generateSequence(0.0) { it + 900.0 }.first { t -> w.hurricaneModel.calm(d, t) > 0.0 && w.sample(p, t, air).wind.length in 14.0..18.0 }
        fun landing(stops: Boolean): World {
            val world = world(WeatherIntensity.EXTREME, blowing)
            val jet = world.crewed(StockCraft.sparrow(catalog), airfield)
            val spot = terra.toBodyFixed(jet.body.position, terra.rotationAt(world.time)).copy()
            put(world, jet, spot, 0.0, if (stops) 0.0 else 30.0)
            jet.log!!.apply { airborne = true; resting = false; peak = 100.0 }
            world.run(0.5)
            if (stops) { world.run(5.0); return world }
            assertTrue("touched down in it: ${jet.log}", jet.log!!.stormWind >= Program.STORM_WIND && Feat.STORM_LANDING.id !in world.feats())
            put(world, jet, spot, 100.0, 60.0)
            world.run(0.5)
            world.weatherConfig = WeatherConfig(intensity = WeatherIntensity.CALM)
            put(world, jet, spot, 0.0, 0.0)
            world.run(5.0)
            assertTrue("landed: ${jet.log}", jet.log!!.resting)
            return world
        }
        assertTrue(Feat.STORM_LANDING.id in landing(stops = true).feats())
        assertFalse(Feat.STORM_LANDING.id in landing(stops = false).feats())
    }

    // --- dust --------------------------------------------------------------------------

    /** Somewhere level on Rubra with dust over it for the next ten minutes. */
    private val dusty: Pair<Double, Vec3> by lazy {
        val rubra = SolarSystem.defaultSystem().body("rubra")
        val terrain = rubra.terrain!!
        val w = Weather(rubra, WeatherConfig(intensity = WeatherIntensity.EXTREME))
        val air = AirSample()
        var t = 0.0
        while (true) {
            for (k in 0 until 300) {
                val d = SolarSystem.surfaceDirection(kotlin.math.asin(-0.8 + 1.6 * ((k * 0.618034) % 1.0)), 2.0 * Math.PI * ((k * 0.414214) % 1.0))
                fun thick(at: Double) = w.sample(d.copy().mulInPlace(rubra.radius + terrain.elevation(d) + 2.0), at, air).dust
                if (thick(t) < 0.25 || thick(t + 600.0) < 0.25) continue
                val h = terrain.elevation(d)
                val level = (0 until 8).all { a ->
                    val e = Vec3.unitY().crossInPlace(d).normalizeInPlace(); val n = d.copy().crossInPlace(e)
                    (1..12).all { r ->
                        val q = d.copy().addScaledInPlace(e, r * 100.0 / rubra.radius * kotlin.math.cos(a * Math.PI / 4)).addScaledInPlace(n, r * 100.0 / rubra.radius * kotlin.math.sin(a * Math.PI / 4)).normalizeInPlace()
                        kotlin.math.abs(terrain.elevation(q) - h) < 4.0 + r * 4.0
                    }
                }
                if (level) return@lazy t to d
            }
            t += 3_600.0
        }
        @Suppress("UNREACHABLE_CODE") error("")
    }

    private fun drive(intensity: WeatherIntensity, pilots: Boolean = true, stop: Boolean = true, during: (Vessel) -> Unit = {}): World {
        val (t, d) = dusty
        val world = world(intensity, t)
        val rover = world.crewed(StockCraft.rover(catalog), site("rubra", d))
        val driver = Driver(world, rover, sense = Driver.ROVER)
        world.run(2.0)
        val heading = driver.heading()
        var s = 0.0
        while (s < 900.0 && (rover.log?.driven ?: 0.0) < 1_100.0) {
            if (!pilots) world.setHumanPilots(emptySet())
            // Round a wide circle, so it stays on level ground.
            driver.drive(heading + s * 2.0, cruise = 5.0, most = 0.6)
            during(rover)
            world.step(dt); s += dt
        }
        println("dust ${rover.air.dust}: drove ${rover.log?.driven}, ${rover.log?.dustDriven} in it in $s s, ${driver.speed()} m/s, power ${rover.powered}")
        if (!stop) return world
        driver.throttle(0.0)
        world.apply(Command.SetBrakes(rover.id.raw, true))
        world.run(15.0) { if (!pilots) world.setHumanPilots(emptySet()) }
        println("  ${driver.speed()} m/s, ${world.feats()}")
        return world
    }

    @Test fun `a kilometre through a storm on Rubra and a stop is a Dust Drive`() {
        assertTrue(Feat.DUST_DRIVE.id in drive(WeatherIntensity.EXTREME).feats())
    }

    @Test fun `no Dust Drive in clear air, before stopping, unflown or with someone lost`() {
        val clear = drive(WeatherIntensity.CALM).feats()
        assertTrue("only the drive: $clear", Feat.ROVER_OFF_WORLD.id in clear && Feat.DUST_DRIVE.id !in clear)
        assertFalse("still going", Feat.DUST_DRIVE.id in drive(WeatherIntensity.EXTREME, stop = false).feats())
        assertFalse("nobody driving", Feat.DUST_DRIVE.id in drive(WeatherIntensity.EXTREME, pilots = false).feats())
        assertFalse("crew lost", Feat.DUST_DRIVE.id in drive(WeatherIntensity.EXTREME) { v -> if (v.log!!.dustDriven > 500.0) v.crew.indices.forEach { v.crew[it] = LongArray(0) } }.feats())
    }

    /** The first two aboard, the second put there if there's only the one. */
    private fun two(v: Vessel): Pair<Long, Long> {
        if (v.crewAboard < 2) v.crew[v.crew.indexOfFirst { it.isNotEmpty() }] += 99L
        return v.crew.flatMap { it.toList() }.let { it[0] to it[1] }
    }

    /** A kilometre in dust with [change] made to who's aboard once it's been in it, before driving most of it. */
    private fun crewed(change: (World, Vessel) -> Unit): World {
        val (t, d) = dusty
        val world = world(WeatherIntensity.EXTREME, t)
        val rover = world.crewed(StockCraft.rover(catalog), site("rubra", d))
        two(rover)
        world.run(2.0)
        change(world, rover)
        val driver = Driver(world, rover, sense = Driver.ROVER)
        val heading = driver.heading()
        rover.log!!.dustDriven += 950.0
        var s = 0.0
        while (s < 60.0 && rover.log!!.dustDriven < 1_010.0) { driver.drive(heading + s * 2.0, cruise = 5.0, most = 0.6); world.step(dt); s += dt }
        assertTrue("drove ${rover.log!!.dustDriven}", rover.log!!.dustDriven >= 1_000.0)
        driver.throttle(0.0)
        world.apply(Command.SetBrakes(rover.id.raw, true))
        world.run(15.0)
        return world
    }

    private fun Vessel.lose(id: Long) = crew.indices.forEach { i -> crew[i] = crew[i].filter { it != id }.toLongArray() }

    @Test fun `someone who gets out safely doesn't cost a Dust Drive, and someone who got in and died does`() {
        assertTrue("one out in a suit", Feat.DUST_DRIVE.id in crewed { world, rover ->
            val out = world.crewOf("p1").first { it.id in rover.crew.flatMap { seat -> seat.toList() } }.id
            val other = rover.crew.flatMap { it.toList() }.first { it != out }
            assertTrue("$other", world.eva(rover.id.raw, out) != null)
            assertEquals(1, rover.crewAboard)
        }.feats())
        assertFalse("boarded in the dust, and lost", Feat.DUST_DRIVE.id in crewed { world, rover ->
            val (first, second) = two(rover)
            rover.log!!.hitCrew = listOf(first)
            world.run(0.5)
            rover.lose(second)
        }.feats())
    }

    private companion object {
        const val HIGH = 1_500.0
    }
}
