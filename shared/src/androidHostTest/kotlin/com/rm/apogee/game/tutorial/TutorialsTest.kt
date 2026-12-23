package com.rm.apogee.game.tutorial

import com.rm.apogee.core.part.StockParts
import com.rm.apogee.core.world.World
import com.rm.apogee.core.world.SasMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class TutorialsTest {
    private val catalog = StockParts.catalog

    @Test
    fun `every tutorial has a unique id and some steps`() {
        val ids = Tutorials.all.map { it.id }
        assertEquals(ids.size, ids.toSet().size)
        for (t in Tutorials.all) assertTrue("${t.id} has no steps", t.steps.isNotEmpty())
    }

    @Test
    fun `every craft is sound and every site exists`() {
        for (t in Tutorials.all) {
            when (val start = t.start) {
                is TutorialStart.OnSite -> {
                    assertTrue("${t.id}: ${start.siteId}", World.launchSites.any { it.id == start.siteId })
                    assertEquals("${t.id}'s craft", emptyList<String>(), start.craft(catalog).validate(catalog))
                }
                is TutorialStart.InOrbit -> assertEquals("${t.id}'s craft", emptyList<String>(), start.craft(catalog).validate(catalog))
                TutorialStart.Builder -> {}
            }
        }
    }

    @Test
    fun `the words are short and plain`() {
        val us = Regex("\\b(color|center|meter|gray)\\b", RegexOption.IGNORE_CASE)
        for (t in Tutorials.all) for (line in t.steps.map { it.text } + t.title) {
            assertTrue("too long: $line", line.length <= 48)
            assertTrue("a dash: $line", !line.contains('-') && !line.contains('–') && !line.contains('—'))
            assertTrue("US spelling: $line", !us.containsMatchIn(line))
            assertTrue(line, !Regex("ksp|kerbal|kerbin", RegexOption.IGNORE_CASE).containsMatchIn(line))
        }
    }

    @Test
    fun `SAS comes before the engine's lit`() {
        for (id in listOf("first-flight", "orbit", "plane")) {
            val steps = Tutorials.byId(id)!!.steps
            assertEquals(id, Control.SAS, steps.first().point(TutorialView()))
        }
    }

    @Test
    fun `First flight goes from the pad to the ground`() {
        val run = TutorialRun(Tutorials.byId("first-flight")!!)
        val pad = TutorialView(stage = 0, grounded = true)
        var t = 0.0
        fun look(v: TutorialView) { run.tick(v, t); t += 1.3 }
        look(pad); look(pad)
        assertEquals("waits on the pad", Control.SAS, run.line.point)
        val held = pad.copy(sasEnabled = true)
        look(held); look(held)
        assertEquals(Control.THROTTLE, run.line.point)
        val up = held.copy(throttle = 1.0)
        look(up)
        assertEquals("nothing to light up once it's done", null, run.line.point)
        look(up)
        assertEquals(Control.STAGE, run.line.point)
        val lit = up.copy(stage = 1, grounded = false, agl = 50.0, verticalSpeed = 40.0)
        look(lit); look(lit)
        assertEquals(null, run.line.point)
        look(lit.copy(agl = 1_500.0)); look(lit.copy(agl = 1_500.0))
        val falling = lit.copy(agl = 4_000.0, verticalSpeed = -5.0)
        look(falling); look(falling)
        assertEquals(Control.STAGE, run.line.point)
        look(falling.copy(chute = "ARMED")); look(falling.copy(chute = "ARMED"))
        repeat(4) { look(held.copy(agl = 0.0)) }
        assertTrue(run.finished)
    }

    @Test
    fun `a control stops being lit up once pressing it again would undo it or drop a burning stage`() {
        val orbit = Tutorials.byId("orbit")!!.steps
        val dry = orbit.first { it.text.startsWith("Stage when") }
        assertEquals(null, dry.point(TutorialView(stageFuel = 0.4)))
        assertEquals(Control.STAGE, dry.point(TutorialView(stageFuel = 0.0)))
        val brake = Tutorials.byId("rover")!!.steps.last()
        assertEquals(Control.BRAKES, brake.point(TutorialView()))
        assertEquals(null, brake.point(TutorialView(brakes = true)))
        val launch = orbit.first { it.text == "Throttle up and stage" }
        assertEquals(Control.THROTTLE, launch.point(TutorialView()))
        assertEquals(Control.STAGE, launch.point(TutorialView(throttle = 1.0)))
    }

    @Test
    fun `To Luna goes on past steps already done, and can be landed on`() {
        val run = TutorialRun(Tutorials.byId("to-luna")!!)
        var now = 0.0
        fun look(v: TutorialView, times: Int = 1) = repeat(times) { run.tick(v, now); now += 2.0 }
        look(TutorialView(body = "terra", stage = 3))
        assertEquals(Control.MAP, run.line.point)
        // Burned for Luna without the map or a plan: straight to warping there.
        look(TutorialView(body = "terra", stage = 3, reaches = "luna"), 40)
        assertTrue(run.line.text, run.line.text.startsWith("On the map, tap IN"))
        // Landed at once, legs out and tank gone: every step left counts as done.
        look(TutorialView(body = "luna", stage = 4, gear = true, grounded = true, sasEnabled = true, sasMode = SasMode.RETROGRADE, periapsis = -190_000.0, apoapsis = 1_000.0), 40)
        assertTrue(run.line.text, run.finished)
    }

    @Test
    fun `To Luna lights up the list and the throttle when they're wanted`() {
        val steps = Tutorials.byId("to-luna")!!.steps
        fun step(words: String) = steps.first { words in it.text }
        assertEquals(Control.MAP, step("pick Prograde").point(TutorialView(mapMode = true)))
        assertEquals(Control.SAS_LIST, step("pick Prograde").point(TutorialView()))
        val burning = TutorialView(body = "luna", throttle = 1.0, apoapsis = 500_000.0, periapsis = 50_000.0)
        assertEquals(Control.THROTTLE_DOWN, step("you're in orbit").point(burning))
        assertEquals("not yet", null, step("suborbital").point(burning))
        assertEquals(Control.THROTTLE_DOWN, step("suborbital").point(burning.copy(periapsis = -120_000.0)))
        assertEquals(null, step("legs out").point(TutorialView(gear = true)))
        assertEquals("a burn into the ground isn't it", false, step("Slide PRO").check(TutorialView(burnReaches = "luna", burnPasses = -5_000.0), TutorialRun(Tutorials.byId("to-luna")!!)))
    }

    /** To Luna, shown one look at the craft after another. */
    private class Trip {
        val run = TutorialRun(Tutorials.byId("to-luna")!!)
        private var now = 0.0
        val text get() = run.line.text
        /** Looks at [v] five times a second for [seconds], and gives the steps shown. */
        fun look(v: TutorialView, seconds: Double = 10.0): Set<Int> {
            val seen = LinkedHashSet<Int>()
            val until = now + seconds
            while (now < until) { run.tick(v, now); seen += run.index; now += 0.2 }
            return seen
        }
    }

    private val planning = TutorialView(body = "terra", stage = 3, targetBody = "luna", burnPlanned = true, burnReaches = "luna", burnPasses = 90_000.0, burnIn = 400.0)
    private val coasting = TutorialView(body = "terra", stage = 3, targetBody = "luna", reaches = "luna")

    @Test
    fun `To Luna goes back to adding the burn when it's deleted`() {
        val trip = Trip()
        trip.look(planning)
        assertTrue(trip.text, "pick Prograde" in trip.text)
        val gone = planning.copy(burnPlanned = false, burnReaches = "", burnPasses = Double.NaN, burnIn = Double.NaN)
        // Gone for a moment while the path's worked out, it stays.
        trip.look(gone, 2.0)
        trip.look(planning, 1.0)
        trip.look(gone, 2.0)
        assertTrue(trip.text, "pick Prograde" in trip.text)
        assertEquals("back once, and it stays there", setOf(4, 2), trip.look(gone, 60.0))
        assertTrue(trip.text, "Add burn" in trip.text)
        // Under way the burn's no longer needed, and a new one goes on from there.
        trip.look(planning)
        assertTrue(trip.text, "pick Prograde" in trip.text)
        trip.look(planning.copy(sasEnabled = true, sasMode = SasMode.PROGRADE, burnIn = -5.0, throttle = 1.0))
        assertTrue(trip.text, "Cut the engine" in trip.text)
        assertEquals(setOf(7), trip.look(gone.copy(throttle = 1.0), 20.0))
        trip.look(gone)
        assertTrue(trip.text, "Add burn" in trip.text)
    }

    @Test
    fun `To Luna goes back to a new burn when it's flown past`() {
        val trip = Trip()
        trip.look(coasting, 40.0)
        assertTrue(trip.text, "tap IN" in trip.text)
        trip.look(TutorialView(body = "luna", stage = 3, targetBody = "luna", periapsis = 90_000.0, apoapsis = -1.0))
        assertTrue(trip.text, "pick Retrograde" in trip.text)
        val left = coasting.copy(reaches = "")
        assertEquals("a moment with no path", setOf(9), trip.look(left, 2.0))
        assertEquals("back once, and it stays there", setOf(9, 2), trip.look(left, 60.0))
        assertTrue(trip.text, "Add burn" in trip.text)
        trip.look(planning)
        assertTrue(trip.text, "pick Prograde" in trip.text)
        // On the way again, by itself or by a burn, it's back to coasting.
        assertEquals(8, trip.look(coasting, 40.0).last())
        trip.look(left)
        assertEquals("missed on the way too", 2, trip.run.index)
        trip.look(coasting, 40.0)
        trip.look(TutorialView(body = "luna", stage = 3, targetBody = "luna", periapsis = 90_000.0, apoapsis = -1.0))
        assertEquals("left, but coming round to it again", setOf(9, 8), trip.look(coasting, 60.0))
    }

    @Test
    fun `To Luna says to start again once Luna's flung the craft off`() {
        val short = coasting.copy(reaches = "", apoapsis = 9_000_000.0, periapsis = 100_000.0)
        val trip = Trip()
        trip.look(coasting, 40.0)
        trip.look(short)
        assertEquals("a burn that fell short can be added to", "Tap PE on your path and pick Add burn", trip.text)
        for (lost in listOf(short.copy(periapsis = -500_000.0), short.copy(apoapsis = 18_000_000.0), short.copy(apoapsis = -9_000_000.0), short.copy(body = "sol"))) {
            trip.look(lost)
            assertEquals("Too far off now. Leave and start To Luna again", trip.text)
            assertTrue(trip.text.length <= 48)
        }
        trip.look(coasting, 40.0)
        assertTrue("on the way there after all: ${trip.text}", "tap IN" in trip.text)
    }
}
