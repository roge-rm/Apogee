package com.rm.apogee.game.tutorial

import com.rm.apogee.core.craft.CraftStats
import com.rm.apogee.core.craft.Vessel
import com.rm.apogee.core.craft.VesselId
import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.orbit.CelestialBody
import com.rm.apogee.core.orbit.Descent
import com.rm.apogee.core.orbit.Trajectory
import com.rm.apogee.core.part.Engine
import com.rm.apogee.core.part.StockParts
import com.rm.apogee.core.world.Burns
import com.rm.apogee.core.world.Command
import com.rm.apogee.core.world.PlannedBurn
import com.rm.apogee.core.world.SasMode
import com.rm.apogee.core.world.World
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** To Luna flown from its own start through the real world, by a pilot who only does what each step says. */
class ToLunaTest {
    private val tutorial = Tutorials.byId("to-luna")!!

    @Test fun `flown as it says`() = Flight(tutorial).fly()

    @Test fun `flown sloppily`() = Flight(tutorial, pro = 875.0, reaction = 2.0, brakeEarly = 15.0).fly()

    @Test fun `flown on a burn cut short, straight into Luna`() = Flight(tutorial, short = 35.0, reaction = 1.0).fly()

    @Test fun `flown an orbit late, after taking a while over the map`() = Flight(tutorial, orbitsLate = 1).fly()

    @Test fun `flown past Luna without stopping, it says to start again`() {
        for (pro in listOf(830.0, 850.0, 900.0)) {
            val flight = Flight(tutorial, pro = pro)
            flight.fly(landing = false)
            flight.goPast()
            assertEquals("Too far off now. Leave and start To Luna again", flight.run.line.text)
        }
    }

    @Test fun `flown by the autopilots`() = Flight(tutorial, auto = true).fly()

    /**
     * One flight. The pilot plans [pro] m/s, [orbitsLate] orbits on, does everything [reaction]
     * seconds late, cuts the burn [short] m/s early, and starts to brake for the ground [brakeEarly] seconds before it has to.
     */
    private class Flight(
        tutorial: Tutorial, val pro: Double = 850.0, val reaction: Double = 0.5, val orbitsLate: Int = 0,
        val brakeEarly: Double = 3.0, val auto: Boolean = false, val short: Double = 0.0,
    ) {
        private val catalog = StockParts.catalog
        private val started = TutorialWorld.inOrbit(tutorial.start as TutorialStart.InOrbit, catalog, "me")
        val world: World = started.first
        val id = started.second
        val craft: Vessel = world.vessel(VesselId(id))!!
        val run = TutorialRun(tutorial)
        private var map = false
        private var clock = 0.0
        private var cutAt = Double.NaN
        private var ticks = 0
        private val body: CelestialBody get() = world.attractorFor(craft)
        private val step get() = if (run.finished) -1 else run.index
        private fun send(c: Command) = world.apply(c)
        private fun throttle(to: Double) = send(Command.SetThrottle(id, to))
        private fun left() = CraftStats.analyzeLive(craft).sumOf { it.deltaVVacuum }

        /** As the game works it out, from the world instead of the player's copy of it. */
        fun view(): TutorialView {
            val at = craft.body.position
            val orbit = world.orbitOf(craft)
            val up = at.normalized()
            val over = craft.body.linearVelocity.copy().subInPlace(body.surfaceVelocityAt(at, Vec3()))
            val burn = craft.plannedBurns.firstOrNull()
            val path = Trajectory.predict(world.system, body.id, at, craft.body.linearVelocity, world.time)
            val after = burn?.let { b -> Burns.after(b, orbit).let { Trajectory.predict(world.system, body.id, it.position, it.velocity, b.time) } }
            return TutorialView(
                agl = body.heightAboveTerrain(at, body.toBodyFixed(at, body.rotationAt(world.time)).normalizeInPlace()),
                altitude = body.altitudeOf(at), surfaceSpeed = over.length, verticalSpeed = over dot up,
                apoapsis = orbit.apoapsis - body.radius, periapsis = orbit.periapsis - body.radius,
                inOrbit = orbit.isBound && orbit.periapsis > body.radius + body.atmosphereHeight, inAir = false,
                stage = craft.currentStage, throttle = craft.control.throttle, sasEnabled = craft.control.sasEnabled,
                sasMode = craft.control.sasMode, mapMode = map, burnPlanned = burn != null, grounded = craft.touchingGround,
                body = body.id, targetBody = craft.control.targetBody, reaches = path.moonMet(world.system)?.bodyId ?: "",
                burnReaches = after?.moonMet(world.system)?.bodyId ?: "",
                burnPasses = after?.moonMet(world.system)?.let { it.orbit.periapsis - world.system.body(it.bodyId).radius } ?: Double.NaN,
                burnIn = burn?.let { Burns.startOf(it, Burns.duration(craft, it.deltaV)) - world.time } ?: Double.NaN, gear = craft.control.gear,
            )
        }

        private fun step(seconds: Double = 1.0 / 60.0) {
            var t = 0.0
            while (t < seconds - 1e-9) {
                world.step(1.0 / 60.0); t += 1.0 / 60.0; clock += 1.0 / 60.0
                if (++ticks % 15 == 0) run.tick(view(), clock)
            }
        }

        /** The map's Warp here, stopping short of [time] as it does. */
        private fun warp(time: Double) {
            step(0.5)
            while (craft.burning) step()
            while (world.time < time - 45.0 && world.advanceOnRails(time - 45.0 - world.time) > 0.0) Unit
        }

        /** Steps on through step [n], doing [each] all the while, for [limit] seconds at most. */
        private fun during(n: Int, limit: Double = 600.0, each: () -> Unit = {}) {
            var t = 0.0
            while (step == n && t < limit) { each(); step(); t += 1.0 / 60.0 }
            assertFalse("stuck on ${run.line.number}, ${tutorial(n)}: ${view()}", step == n)
        }

        private fun tutorial(n: Int) = run.tutorial.steps[n].text

        /** Burns full through step [n], cutting it [wait] seconds after [done]. */
        private fun burn(n: Int, wait: Double, done: () -> Boolean) {
            cutAt = Double.NaN
            val had = left()
            throttle(1.0)
            during(n) {
                if (cutAt.isNaN() && done()) cutAt = clock + wait
                if (clock >= cutAt) throttle(0.0)
            }
            throttle(0.0)
            spent(tutorial(n), had)
        }

        private fun spent(what: String, had: Double) = println("LUNA $name: ${"%.0f".format(had - left())} m/s, ${"%.0f".format(left())} left, $what")
        private val name = "pro $pro late $orbitsLate reaction $reaction auto $auto short $short"

        fun fly(landing: Boolean = true) {
            during(0) { map = true }
            send(Command.SetTarget(id, -1L, "luna"))
            during(1)
            val start = world.orbitOf(craft)
            var burn = PlannedBurn(world.time + start.timeToPeriapsis + orbitsLate * start.period)
            send(Command.PlanBurns(id, listOf(burn)))
            during(2)
            during(3) {
                if (burn.prograde < pro) { burn = burn.copy(prograde = minOf(pro, burn.prograde + 5.0)); send(Command.PlanBurns(id, listOf(burn))) }
            }
            map = false
            if (auto) send(Command.SetAutopilot(id, autoBurn = true, autoLand = false))
            else { send(Command.SetSas(id, true)); send(Command.SetSasMode(id, SasMode.PROGRADE)) }
            during(4)
            val full = left()
            warp(world.time + view().burnIn)
            during(5)
            if (!auto) {
                during(6) { if (view().burnIn < -reaction) throttle(1.0) }
                // Full until it's done, by the readout, then a moment more.
                cutAt = Double.NaN
                during(7) {
                    if (cutAt.isNaN() && world.burnRemaining(craft) < 1.0 + short) cutAt = clock + reaction * 0.2
                    if (clock >= cutAt) throttle(0.0)
                }
            } else { during(6); during(7) }
            spent("the burn to Luna, planned $pro", full)
            val way = Trajectory.predict(world.system, body.id, craft.body.position, craft.body.linearVelocity, world.time)
            println("LUNA $name: passes at ${way.about("luna")!!.let { (it.orbit.periapsis - 200_000.0) / 1000.0 }} km")
            if (!landing) return
            warp(way.segments.first().end)
            during(8)
            send(Command.SetSas(id, true)); send(Command.SetSasMode(id, SasMode.RETROGRADE))
            during(9)
            // A path straight into Luna is past this and the next already.
            if (view().periapsis > 0.0) warp(world.time + world.orbitOf(craft).timeToPeriapsis)
            step(45.0)
            if (step == 10) burn(10, reaction) { run.line.point == Control.THROTTLE_DOWN }
            step(3.0)
            if (step == 11) burn(11, 10.0 + reaction) { view().periapsis < 0.0 }
            println("LUNA $name: falling from ${view().altitude / 1000} km, low point ${view().periapsis / 1000} km")
            assertTrue("the big tank still has fuel in hand", CraftStats.analyzeLive(craft).first().deltaVVacuum > 300.0)
            send(Command.Stage(id))
            during(12)
            send(Command.SetGear(id, true))
            during(13)
            val lander = left()
            land()
            spent("down from ${"%.0f".format(lander)}", lander)
            assertTrue("finished: ${run.line}", run.finished)
            assertEquals("luna", craft.referenceBodyId)
            assertFalse("broke something", craft.broken.any { it })
            assertTrue("fuel left: ${left()}", left() > 150.0)
        }

        /** Coasts by Luna and out the other side without touching a thing. */
        fun goPast() {
            fun coast(where: String) {
                var n = 0
                while (body.id == where && n++ < 5_000) if (world.advanceOnRails(60.0) <= 0.0) step(1.0)
                step(8.0)
            }
            if (body.id == "terra") coast("terra")
            coast("luna")
            assertEquals("terra", body.id)
            println("LUNA $name: past it, ${view().apoapsis / 1000} by ${view().periapsis / 1000} km, ${run.line.text}")
        }

        /** Seconds until it has to brake, as the impact chip says it, or NaN while it doesn't show. */
        private fun brakeIn(): Double {
            val impact = Descent.predict(body, craft.body.position, craft.body.linearVelocity, world.time, craft.body.mass, 0.0) ?: return Double.NaN
            if (impact.time - world.time > 600.0) return Double.NaN
            val v = view()
            val g = body.gravityAt(craft.body.position, Vec3()).length
            val most = craft.activeEngines().sumOf { craft.defs[it].module<Engine>()!!.thrustVacuum } / craft.body.mass
            val stopping = v.surfaceSpeed * v.surfaceSpeed / (2.0 * (most * 0.9 - g))
            val falling = (-v.verticalSpeed).coerceAtLeast(1.0)
            return ((impact.time - world.time) * falling - stopping) / falling
        }

        /** Warps down, brakes when told to, then eases down with the throttle, slower as it gets lower. */
        private fun land() {
            step(0.5)
            while (brakeIn().let { it.isNaN() || it > 60.0 + brakeEarly } && world.advanceOnRails(10.0) > 0.0) Unit
            if (auto) {
                send(Command.SetAutopilot(id, autoBurn = false, autoLand = true))
                during(14, 1_500.0); during(15)
                return
            }
            var braking = false
            var t = 0.0
            while (!run.finished && t < 1_500.0) {
                val v = view()
                // Brakes when it's told, lets go once it's slow with a long way still to fall.
                if (brakeIn() < brakeEarly || v.agl < 1_000.0) braking = true
                else if (v.surfaceSpeed < 50.0 && brakeIn() > 20.0 + brakeEarly) braking = false
                val g = body.gravityAt(craft.body.position, Vec3()).length
                val most = craft.activeEngines().sumOf { craft.defs[it].module<Engine>()!!.thrustVacuum } / craft.body.mass
                val want = if (v.agl > 1_000.0) 40.0 else (v.agl / 15.0).coerceIn(2.0, 40.0)
                when {
                    v.grounded || !braking -> throttle(0.0)
                    else -> throttle(((g + (v.surfaceSpeed - want)) / most).coerceIn(0.0, 1.0))
                }
                // A person looks and changes it a few times a second.
                step(0.2); t += 0.2
            }
        }
    }
}
