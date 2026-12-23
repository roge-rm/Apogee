package com.rm.apogee.game.tutorial

import com.rm.apogee.core.craft.CraftStats
import com.rm.apogee.core.craft.Vessel
import com.rm.apogee.core.craft.VesselId
import com.rm.apogee.core.orbit.Orbit
import com.rm.apogee.core.orbit.Trajectory
import com.rm.apogee.core.part.Engine
import com.rm.apogee.core.part.ResourceType
import com.rm.apogee.core.part.StockParts
import com.rm.apogee.core.world.Burns
import com.rm.apogee.core.world.Command
import com.rm.apogee.core.world.NavFrame
import com.rm.apogee.core.world.PlannedBurn
import com.rm.apogee.core.world.SasMode
import com.rm.apogee.core.world.World
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/** Rendezvous flown from its own start through the real world, by a pilot who only does what each step says. */
class RendezvousTest {
    private companion object { val CHARGE = ResourceType.ELECTRIC_CHARGE }

    private val tutorial = Tutorials.byId("rendezvous")!!

    @Test fun `flown as it says`() = Flight(tutorial).fly()

    @Test fun `flown sloppily, the burn a tenth over and braking late`() = Flight(tutorial, off = 1.1, reaction = 1.5, brakeLate = 2.0).fly()

    @Test fun `flown sloppily, the burn a tenth under and braking late`() = Flight(tutorial, off = 0.9, reaction = 1.5, brakeLate = 2.0).fly()

    @Test fun `flown right past it, and back`() = Flight(tutorial, overshoot = true).fly()

    @Test fun `flown an orbit late, with a bigger burn`() = Flight(tutorial, orbitsLate = 1).fly()

    /**
     * One flight. The burn gives [off] times what was planned, everything's done [reaction] seconds
     * late, and it brakes [brakeLate] seconds after it should. [overshoot] coasts past it twice:
     * at the closest approach and closing in.
     */
    private class Flight(
        tutorial: Tutorial, val off: Double = 1.0, val reaction: Double = 0.5, val brakeLate: Double = 0.0,
        val overshoot: Boolean = false, val orbitsLate: Int = 0,
    ) {
        private val catalog = StockParts.catalog
        private val started = TutorialWorld.inOrbit(tutorial.start as TutorialStart.InOrbit, catalog, "me")
        val world: World = started.first
        val id = started.second
        val craft: Vessel = world.vessel(VesselId(id))!!
        val other: Vessel = world.vessels.first { it !== craft }
        val run = TutorialRun(tutorial)
        private var map = false
        private var clock = 0.0
        private var ticks = 0
        private var targeted = false
        private var frame = NavFrame.AUTO
        private val body get() = world.attractorFor(craft)
        private val step get() = if (run.finished) -1 else run.index
        private val seen = StringBuilder()
        private fun send(c: Command) = world.apply(c)
        private fun throttle(to: Double) = send(Command.SetThrottle(id, to))
        private fun left() = CraftStats.analyzeLive(craft).sumOf { it.deltaVVacuum }
        private fun hold(mode: SasMode) { send(Command.SetSas(id, true)); send(Command.SetSasMode(id, mode)) }

        /** As the game works it out, from the world instead of the player's copy of it. */
        fun view(): TutorialView {
            val at = craft.body.position
            val orbit = world.orbitOf(craft)
            val burn = craft.plannedBurns.firstOrNull()
            val to = other.body.position - at
            val past = craft.body.linearVelocity - other.body.linearVelocity
            val near = if (targeted) approach(burn) else null
            return TutorialView(
                altitude = body.altitudeOf(at), apoapsis = orbit.apoapsis - body.radius, periapsis = orbit.periapsis - body.radius,
                inOrbit = true, inAir = false, stage = craft.currentStage, throttle = craft.control.throttle,
                sasEnabled = craft.control.sasEnabled, sasMode = craft.control.sasMode, mapMode = map, burnPlanned = burn != null,
                body = body.id, targetName = if (targeted) other.name else null,
                targetDistance = if (targeted) to.length else 0.0, closingSpeed = if (targeted) past dot to.normalized() else 0.0,
                relativeSpeed = if (targeted) past.length else 0.0, navTarget = targeted && frame == NavFrame.TARGET,
                passes = near?.distance ?: Double.NaN, passesIn = near?.let { it.time - world.time } ?: Double.NaN,
                burnIn = burn?.let { Burns.startOf(it, Burns.duration(craft, it.deltaV)) - world.time } ?: Double.NaN,
                burnLeft = burn?.let { world.burnRemaining(craft) } ?: Double.NaN,
            )
        }

        fun approach(burn: PlannedBurn?): Trajectory.Approach {
            val path = Trajectory.predict(world.system, body.id, craft.body.position, craft.body.linearVelocity, world.time)
            val after = burn?.takeIf { it.time >= world.time - 60.0 && it.time <= path.segments.first().end }?.let { b ->
                Burns.after(b, path.segments.first().orbit).let { Trajectory.predict(world.system, body.id, it.position, it.velocity, b.time) }
            } ?: path
            val target = Orbit(other.body.position.copy(), other.body.linearVelocity.copy(), body.gravitationalParameter, world.time)
            return Trajectory.closestApproach(after.segments.first()) { t, out -> out.setTo(target.stateAt(t).position) }
        }

        private fun step(seconds: Double = 1.0 / 60.0) {
            var t = 0.0
            while (t < seconds - 1e-9) {
                world.step(1.0 / 60.0); t += 1.0 / 60.0; clock += 1.0 / 60.0
                if (++ticks % 15 == 0) { val before = step; run.tick(view(), clock); if (step != before) seen.append(' ').append(step + 1) }
            }
        }

        /** The map's Warp here, stopping short of [time] as it does. */
        private fun warp(time: Double) {
            step(0.5)
            while (craft.burning) step()
            while (world.time < time - 45.0 && world.advanceOnRails(time - 45.0 - world.time) > 0.0) Unit
        }

        /** Steps on through step [n], doing [each] all the while, for [limit] seconds at most. */
        private fun during(n: Int, limit: Double = 300.0, each: () -> Unit = {}) {
            var t = 0.0
            while (step == n && t < limit) { each(); step(); t += 1.0 / 60.0 }
            assertFalse("stuck on ${run.line}: ${view()}", step == n)
        }

        private val name = "off $off reaction $reaction brake late $brakeLate overshoot $overshoot late $orbitsLate"
        private fun say(what: String) = println("MEET $name: $what, ${"%.0f".format(left())} m/s left, ${"%.0f of %.0f".format(craft.amountOf(CHARGE), craft.capacityOf(CHARGE))} charge at ${"%.0f".format(world.time)} s, ${view().let { "%.0f m at %.1f m/s, passes %.0f m in %.0f s".format(it.targetDistance, it.relativeSpeed, it.passes, it.passesIn) }}")

        fun fly() {
            val had = left()
            map = true
            step(1.0)
            send(Command.SetTarget(id, other.id.raw, "")); targeted = true
            say("start")
            during(0)
            val start = world.orbitOf(craft)
            var burn = PlannedBurn(world.time + start.timeToPeriapsis)
            if (orbitsLate > 0) {
                val until = burn.time + 60.0
                while (world.time < until && world.advanceOnRails(until - world.time) > 0.0) Unit
                burn = PlannedBurn(world.time + world.orbitOf(craft).timeToPeriapsis)
            }
            send(Command.PlanBurns(id, listOf(burn)))
            during(1)
            // Held to one side until it passes near enough, looking a few times a second.
            during(2) {
                if (ticks % 6 == 0 && !(burn.prograde >= 25.0 && approach(burn).distance < 2_900.0)) {
                    burn = burn.copy(prograde = burn.prograde + 1.0); send(Command.PlanBurns(id, listOf(burn)))
                }
            }
            say("planned ${burn.prograde}")
            map = false
            hold(SasMode.PROGRADE)
            during(3)
            warp(world.time + view().burnIn)
            val most = craft.activeEngines().sumOf { craft.defs[it].module<Engine>()!!.thrustVacuum }
            while (view().burnIn > 0.0) step()
            throttle(1.0)
            // Until the readout says so, or a tenth short or over.
            fun rest() = if (craft.plannedBurns.isEmpty()) 0.0 else world.burnRemaining(craft)
            var burning = 0.0
            while (rest() > maxOf(0.0, burn.prograde * (1.0 - off)) && burning < 60.0) { step(); burning += 1.0 / 60.0 }
            val done = left()
            while (done - left() < burn.prograde * (off - 1.0)) step()
            throttle(0.0)
            // Cut short, there's still some of it to do. This pilot takes it off instead.
            if (craft.plannedBurns.isNotEmpty()) send(Command.PlanBurns(id, emptyList()))
            during(4)
            say("burned")
            warp(world.time + approach(null).let { it.time - world.time })
            during(5)
            say("arrived")
            frame = NavFrame.TARGET; send(Command.SetNavFrame(id, frame))
            during(6)
            if (overshoot) step(100.0)
            close(most)
            say("done, spent ${"%.0f".format(had - left())}, steps$seen")
            assertTrue("finished: ${run.line}", run.finished)
            assertTrue("beside it", view().let { it.targetDistance < 60.0 && it.relativeSpeed < 1.5 })
            assertFalse("broke something", craft.broken.any { it })
            assertTrue("still has power", craft.amountOf(CHARGE) > 20.0)
            assertTrue("fuel left: ${left()}", left() > 300.0)
            assertTrue("half its fuel to spare: ${left()} of $had", left() > had / 2.0)
        }

        /** Does what the step says, looking five times a second: stops, closes in, stops again, over as often as it's told to. */
        private fun close(most: Double) {
            var t = 0.0
            var past = overshoot
            var coasting = false
            var turning = 0.0
            var was = -1
            while (!run.finished && t < 2_400.0) {
                val v = view()
                val now = step
                if (now != was) { turning = 0.0; was = now }
                turning += 0.2
                val mode = if (now == 8) SasMode.TARGET else SasMode.RETROGRADE
                if (craft.control.sasMode != mode && turning > reaction) hold(mode)
                // Pointed the right way before it burns.
                val nose = craft.forward(com.rm.apogee.core.math.Vec3())
                val way = if (now == 8) (other.body.position - craft.body.position).normalized() else (other.body.linearVelocity - craft.body.linearVelocity).normalized()
                val lined = (nose dot way) > 0.97
                val g = most / craft.body.mass
                val pace = (v.targetDistance / 15.0).coerceIn(1.5, 9.0)
                // Room to stop in 30 m short of it.
                val room = v.targetDistance - 30.0 - v.relativeSpeed * v.relativeSpeed / g + v.closingSpeed * brakeLate
                if (past && now == 9) coasting = true
                if (coasting && v.targetDistance > 420.0 && v.closingSpeed < 0.0) { past = false; coasting = false }
                val want = !coasting && when (now) {
                    7 -> v.relativeSpeed > 0.8
                    8 -> v.closingSpeed < pace
                    9 -> v.relativeSpeed > 0.6 && (room < 0.0 || v.closingSpeed < 0.0)
                    else -> false
                }
                // Full while there's a lot to lose, a nudge at the end.
                val lose = if (now == 8) abs(pace - v.closingSpeed) else v.relativeSpeed
                throttle(if (want && lined) (lose / (g * 0.4)).coerceIn(0.05, 1.0) else 0.0)
                step(0.2); t += 0.2
            }
            throttle(0.0)
            println("MEET $name: closing took ${t.toInt()} s")
        }
    }
}
