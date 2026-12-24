package com.rm.apogee.core.career

import com.rm.apogee.core.craft.StockCraft
import com.rm.apogee.core.craft.Vessel
import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.orbit.SolarSystem
import com.rm.apogee.core.part.StockParts
import com.rm.apogee.core.world.Command
import com.rm.apogee.core.world.LaunchSite
import com.rm.apogee.core.world.World
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The distance feats' medals, what their golds ask for, and older logs and careers. */
class DistanceFeatsTest {
    private val catalog = StockParts.catalog
    private val dt = 1.0 / 60.0

    private fun world() = World.default(catalog).also { it.program = Program() }
    private fun World.grade(feat: Feat) = program!!.careerOf("p1").grade(feat)
    private fun World.rover(): Vessel = spawnFor(Command.SpawnCraft(StockCraft.rover(catalog), "cape"), "p1").also { step(dt) }

    private fun World.drive(rover: Vessel, seconds: Double) {
        val driver = Driver(this, rover, sense = Driver.ROVER)
        val heading = driver.heading()
        repeat((seconds / dt).toInt()) { driver.drive(heading, cruise = 6.0); step(dt) }
    }

    @Test fun `Road Trip is three and six kilometres, and nine of them fast for gold`() {
        val world = world(); val rover = world.rover()
        rover.log!!.driven = 2_900.0
        world.drive(rover, 5.0)
        assertNull(world.grade(Feat.ROAD_TRIP))
        rover.log!!.driven = 2_999.0
        world.drive(rover, 3.0)
        assertEquals(Grade.BRONZE, world.grade(Feat.ROAD_TRIP))
        rover.log!!.driven = 30_000.0
        world.drive(rover, 1.0)
        assertEquals("slow, however far", Grade.SILVER, world.grade(Feat.ROAD_TRIP))
        assertEquals("never over the speed", 0.0, rover.log!!.drivenFast, 0.0)
        rover.log!!.drivenFast = 9_000.0
        world.drive(rover, 1.0)
        assertEquals(Grade.GOLD, world.grade(Feat.ROAD_TRIP))
    }

    @Test fun `an old career keeps its medal, and an old log earns none without driving on`() {
        for (had in listOf(Grade.BRONZE, Grade.GOLD)) {
            val world = world(); val rover = world.rover()
            world.program!!.restore(listOf(CareerState("p1", insight = 7, feats = mapOf(Feat.ROAD_TRIP.id to had.ordinal))), emptyList())
            rover.log!!.rules = 0
            rover.log!!.driven = 19_000.0
            world.drive(rover, 20.0)
            assertEquals(had, world.grade(Feat.ROAD_TRIP))
            assertEquals("no insight either", 7, world.program!!.careerOf("p1").insight)
        }
        val world = world(); val rover = world.rover()
        val log = kotlinx.serialization.json.Json.decodeFromString(FlightLog.serializer(), """{"driven":9500.0,"flown":90000.0,"sailed":49000.0,"underSail":950.0,"floated":19000.0}""")
        rover.log = log
        world.drive(rover, 5.0)
        assertNull("not from its old distance", world.grade(Feat.ROAD_TRIP))
        assertTrue("${log.driven}", log.driven in 2_700.0..2_800.0)
        assertTrue(log.flown < Program.LONG_HAUL && log.sailed < Program.SEAWORTHY && log.underSail < Program.UNDER_SAIL && log.floated < Program.LONG_FLOAT)
        world.drive(rover, 60.0)
        assertEquals("but on from there", Grade.BRONZE, world.grade(Feat.ROAD_TRIP))
    }

    @Test fun `Blue Water counts only over deep sea`() {
        fun sail(east: Double, north: Double): World {
            val d = SolarSystem.capeDirection(east, north)
            val world = world()
            val boat = world.spawnOnSurface(StockCraft.coaster(catalog), LaunchSite("s", "S", "terra", SolarSystem.latitudeOf(d), SolarSystem.longitudeOf(d)))
            world.assignOwner(boat, "p1"); world.seatCrew(boat)
            world.apply(Command.Stage(boat.id.raw)); world.apply(Command.SetThrottle(boat.id.raw, 1.0))
            world.step(dt)
            boat.log!!.sailed = 60_000.0
            boat.log!!.deepSailed = 1_900.0
            repeat(3_600) { world.step(dt) }
            return world
        }
        assertEquals(Grade.BRONZE, sail(-8_000.0, 5_000.0).grade(Feat.BLUE_WATER))
        assertNull(sail(-4_000.0, 2_500.0).grade(Feat.BLUE_WATER))
    }

    @Test fun `Long Float's gold waits for setting down`() {
        val world = world()
        // Auto land needs its unlock.
        world.program!!.restore(listOf(CareerState("p1", nodes = TechTree.stock.nodes.map { it.id })), emptyList())
        val terra = world.system.body("terra")
        val up = terra.rotationAt(world.time).rotate(SolarSystem.capeDirection(1_500.0, -400.0))
        val position = up.copy().mulInPlace(terra.radius + 250.0)
        val balloon = world.spawnAt(StockCraft.skylark(catalog), "terra", position, terra.surfaceVelocityAt(position, Vec3()), com.rm.apogee.core.math.quatFromTo(Vec3.unitY(), up))
        world.assignOwner(balloon, "p1"); world.seatCrew(balloon)
        repeat(60) { world.step(dt) }
        balloon.log!!.floated = 12_500.0
        repeat(60) { world.step(dt) }
        assertEquals(Grade.SILVER, world.grade(Feat.LONG_FLOAT))
        world.apply(Command.SetAutopilot(balloon.id.raw, autoBurn = false, autoLand = true))
        var t = 0.0
        while (t < 900.0 && world.grade(Feat.LONG_FLOAT) != Grade.GOLD) { world.step(dt); t += dt }
        assertEquals("$t s ${balloon.control.autopilotNote} ${balloon.touchingGround} ${balloon.buoyed} ${balloon.log}", Grade.GOLD, world.grade(Feat.LONG_FLOAT))
        assertTrue(balloon.touchingGround || balloon.groundedSeconds > 0.0)
    }

    @Test fun `in a warp bubble the distance is by the craft's own clock`() {
        val world = world(); val rover = world.rover()
        world.drive(rover, 20.0)
        val before = rover.log!!.driven
        val bubble = world.openBubble(listOf(rover), "p1")
        val driver = Driver(world, rover, sense = Driver.ROVER)
        val heading = driver.heading()
        var went = 0.0
        repeat(300) {
            driver.drive(heading, cruise = 6.0)
            world.step(dt)
            repeat(4) { world.advanceBubble(bubble, dt); went += driver.speed() * dt }
        }
        assertEquals(went, rover.log!!.driven - before, went * 0.15)
    }

    @Test fun `a career with feats this version doesn't know still works`() {
        val text = """{"owner":"p1","insight":30,"feats":{"hop":0,"not-yet-made":2}}"""
        val state = kotlinx.serialization.json.Json.decodeFromString(CareerState.serializer(), text)
        assertEquals(Grade.BRONZE, state.grade(Feat.HOP))
        assertNull(Feat.byId("not-yet-made"))
        assertFalse(NextFeats.pick(state).isEmpty())
        val program = Program().also { it.restore(listOf(state), emptyList()) }
        assertEquals("kept for a newer one", 2, program.careerOf("p1").feats["not-yet-made"])
    }
}
