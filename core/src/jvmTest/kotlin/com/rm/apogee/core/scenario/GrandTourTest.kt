package com.rm.apogee.core.scenario

import com.rm.apogee.core.career.CareerRules
import com.rm.apogee.core.career.CareerState
import com.rm.apogee.core.career.Program
import com.rm.apogee.core.career.TechTree
import com.rm.apogee.core.craft.CraftStats
import com.rm.apogee.core.craft.Vessel
import com.rm.apogee.core.math.Quat
import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.orbit.CelestialBody
import com.rm.apogee.core.orbit.Orbit
import com.rm.apogee.core.orbit.StateVector
import com.rm.apogee.core.orbit.Trajectory
import com.rm.apogee.core.part.ResourceType
import com.rm.apogee.core.part.StockParts
import com.rm.apogee.core.world.AttitudeController
import com.rm.apogee.core.world.Burns
import com.rm.apogee.core.world.Command
import com.rm.apogee.core.world.PlannedBurn
import com.rm.apogee.core.world.SasMode
import com.rm.apogee.core.world.World
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Most of a grand tour: from the pad to Pavor and Timor and home, one craft and one crew
 * member, nothing refuelled. Set GRAND_TOUR to fly it. Every burn is a planned one the autopilot flies, and every landing off
 * Terra is the auto land's.
 */
class GrandTourTest {
    private val catalog = StockParts.catalog
    private val dt = 1.0 / 60.0

    private lateinit var world: World
    private lateinit var craft: Vessel
    /** Seconds a player would sit through, at the fastest warp the game allows at each moment. */
    private var real = 0.0
    private var burns = 0
    private val began = System.nanoTime()
    private var given = 0.0
    private val notes = ArrayList<String>()

    private val system get() = world.system
    private val body: CelestialBody get() = world.attractorFor(craft)
    private fun state() = StateVector(craft.body.position.copy(), craft.body.linearVelocity.copy())
    private fun altitude() = body.altitudeOf(craft.body.position)
    private fun up() = craft.body.position.normalized()
    private fun overGround(): Vec3 = craft.body.linearVelocity - body.surfaceVelocityAt(craft.body.position)
    private fun high(): Double = body.heightAboveTerrain(
        craft.body.position, body.toBodyFixed(craft.body.position, body.rotationAt(world.time)).normalizeInPlace(),
    )

    private fun left(): Double = CraftStats.analyzeLive(craft).sumOf { it.deltaVVacuum }

    private fun note(what: String) {
        val stages = CraftStats.analyzeLive(craft).map { it.deltaVVacuum }.filter { it > 0.5 }.map { it.toInt() }
        val line = "%-34s day %6.2f  real %5.0f s  %-6s %5.1f t  dv left %5.0f %s  charge %.0f".format(
            what, world.time / 86_400.0, real, craft.referenceBodyId, craft.body.mass / 1_000.0, left(), stages,
            craft.amountOf(ResourceType.ELECTRIC_CHARGE),
        )
        notes += line
        println(line)
    }

    /** One tick, at [pace] times real speed for the count. */
    private fun tick(pace: Double) {
        world.step(dt)
        real += dt / pace
        val events = world.drainEvents()
        assertTrue("lost the craft: ${events.map { it.toString().take(140) }}\n${notes.joinToString("\n")}", world.vessel(craft.id) != null)
    }

    /** On to [until], on rails wherever they're allowed. */
    private fun coast(until: Double, slice: Double = 1_000.0, stop: () -> Boolean = { false }) {
        while (world.time < until - 1e-3 && !stop()) {
            val rate = world.maxWarp()
            assertTrue("slow: ${until - world.time} s to go, by ${craft.referenceBodyId}, ${high().toInt()} m up, warp $rate", System.nanoTime() - began < 300e9)
            val moved = if (rate > World.PHYSICS_WARP) world.advanceOnRails(minOf(until - world.time, minOf(rate * 0.2, slice))) else 0.0
            if (moved > 1e-3) real += moved / rate else tick(rate.coerceIn(1.0, World.PHYSICS_WARP))
        }
    }

    /** Flies [burn] by autopilot, the coast to it included. */
    private fun fly(burn: PlannedBurn, name: String) {
        world.apply(Command.PlanBurns(craft.id.raw, listOf(burn)))
        world.apply(Command.SetAutopilot(craft.id.raw, autoBurn = true, autoLand = false))
        coast(burn.time + 2_400.0) {
            // The last fraction of a metre a second, which it can't turn onto in time.
            if (craft.control.throttle <= 0.0 && world.burnRemaining(craft) < 1.0 && world.time > burn.time) world.apply(Command.PlanBurns(craft.id.raw, emptyList()))
            craft.plannedBurns.isEmpty() || !craft.control.autoBurn
        }
        assertTrue("the $name burn never finished: ${craft.control.autopilotNote}, ${world.burnRemaining(craft)} m/s left; ${craft.defs.size} parts, engines ${craft.activeEngines()}, broken ${craft.defs.indices.filter { craft.isBroken(it) }.map { craft.defs[it].id }}, on ${craft.referenceBodyId} ${high().toInt()} m up, stage ${craft.currentStage}, ${left()} left, ${world.time - burn.time} s", craft.plannedBurns.isEmpty())
        burns++
        given += burn.deltaV
        note("$name, ${burn.deltaV.toInt()} m/s")
    }

    /** [change] of velocity at [at] as a planned burn at [time]. */
    private fun burnOf(time: Double, at: StateVector, change: Vec3): PlannedBurn {
        val prograde = at.velocity.normalized()
        val normal = at.position.cross(prograde).normalizeInPlace()
        val radial = prograde.cross(normal).normalizeInPlace()
        return PlannedBurn(time, change dot prograde, change dot normal, change dot radial)
    }

    // --- the sums a player does by nudging a burn on the map --------------------------------

    /** The speeds at each end of the path from [r1] to [r2] in [t] seconds, going round [normal] the right way. Null for none. */
    private fun path(r1: Vec3, r2: Vec3, t: Double, mu: Double, normal: Vec3): Pair<Vec3, Vec3>? {
        val l1 = r1.length
        val l2 = r2.length
        var turn = acos(((r1 dot r2) / (l1 * l2)).coerceIn(-1.0, 1.0))
        if ((r1.cross(r2) dot normal) < 0.0) turn = 2.0 * PI - turn
        val a = sin(turn) * sqrt(l1 * l2 / (1.0 - cos(turn)))
        if (abs(a) < 1e-6 || a.isNaN()) return null
        fun c(z: Double) = if (z > 1e-6) (1.0 - cos(sqrt(z))) / z else if (z < -1e-6) (kotlin.math.cosh(sqrt(-z)) - 1.0) / -z else 0.5
        fun s(z: Double) = if (z > 1e-6) (sqrt(z) - sin(sqrt(z))) / (z * sqrt(z)) else if (z < -1e-6) (kotlin.math.sinh(sqrt(-z)) - sqrt(-z)) / (-z * sqrt(-z)) else 1.0 / 6.0
        fun y(z: Double) = l1 + l2 + a * (z * s(z) - 1.0) / sqrt(c(z))
        fun time(z: Double): Double { val yy = y(z); return if (yy < 0.0) -1.0 else ((yy / c(z)).let { it * sqrt(it) } * s(z) + a * sqrt(yy)) / sqrt(mu) }
        var low = -100.0
        var high = 4.0 * PI * PI - 1e-6
        repeat(90) { val z = 0.5 * (low + high); if (time(z) < t) low = z else high = z }
        val z = 0.5 * (low + high)
        if (abs(time(z) - t) > 1e-3 * t) return null
        val yy = y(z)
        val f = 1.0 - yy / l1
        val g = a * sqrt(yy / mu)
        val gd = 1.0 - yy / l2
        return (r2 - r1 * f) * (1.0 / g) to (r2 * gd - r1) * (1.0 / g)
    }

    private class Crossing(val leave: Double, val arrive: Double, val out: Vec3, val into: Double, val cost: Double)

    /** The cheapest crossing leaving [from] for [to] after [after], capture or not. */
    private fun crossing(from: String, to: String, after: Double, days: Double, flights: ClosedFloatingPointRange<Double>, capture: Boolean): Crossing {
        val sol = system.body("sol")
        val a = system.body(from)
        val b = system.body(to)
        val normal = a.orbit!!.angularMomentum.normalized()
        var best: Crossing? = null
        fun look(leave: Double, flight: Double) {
            val r1 = system.positionOf(from, leave)
            val r2 = system.positionOf(to, leave + flight)
            val (v1, v2) = path(r1, r2, flight, sol.gravitationalParameter, normal) ?: return
            val out = v1 - system.velocityOf(from, leave)
            val into = (v2 - system.velocityOf(to, leave + flight)).length
            fun deep(speed: Double, w: CelestialBody) = (w.radius * 1.2).let { r -> sqrt(speed * speed + 2.0 * w.gravitationalParameter / r) - sqrt(2.0 * w.gravitationalParameter / r) }
            val cost = deep(out.length, a) + if (capture) deep(into, b) else 0.0
            if (best == null || cost < best!!.cost) best = Crossing(leave, leave + flight, out, into, cost)
        }
        var d = 0.0
        while (d < days) {
            var f = flights.start
            while (f <= flights.endInclusive) { look(after + d * 86_400.0, f * 86_400.0); f += 2.0 }
            d += 2.0
        }
        return best!!
    }

    /** The burn out of [orbit] onto the way out at [out] (inertial, far from the body), at the cheapest point of the next turn from [from]. */
    private fun ejection(orbit: Orbit, out: Vec3, from: Double): PlannedBurn {
        val far = out.length
        val s = out.normalized()
        var best: PlannedBurn? = null
        for (k in 0 until 720) {
            val t = from + orbit.period * k / 720.0
            val at = orbit.stateAt(t)
            val r = at.position.normalized()
            val d = sqrt(1.0 + 4.0 * orbit.mu / (at.position.length * far * far * (1.0 + (r dot s)).coerceAtLeast(1e-6)))
            val v = (s * (d + 1.0) + r * (d - 1.0)) * (far / 2.0)
            // Not one that dives through the body first.
            if ((v dot r) < -0.02 * v.length) continue
            val burn = burnOf(t, at, v - at.velocity)
            if (best == null || burn.deltaV < best!!.deltaV) best = burn
        }
        return best!!
    }

    /** [start] nudged along each axis, less and less, for the lowest [score]. */
    private fun nudged(start: PlannedBurn, first: Double, last: Double = 0.01, score: (PlannedBurn) -> Double): PlannedBurn {
        var best = start
        var least = score(best)
        var step = first
        while (step > last) {
            var better = false
            for (k in 0 until 6) {
                val d = if (k % 2 == 0) step else -step
                val b = when (k / 2) { 0 -> best.copy(prograde = best.prograde + d); 1 -> best.copy(normal = best.normal + d); else -> best.copy(radial = best.radial + d) }
                val s = score(b)
                if (s < least) { least = s; best = b; better = true }
            }
            if (!better) step *= 0.5
        }
        return best
    }

    /** Heads for [to], there at [arrive], from out round the star. */
    private fun aim(to: String, arrive: Double, name: String) {
        val at = world.time + 1_000.0
        val here = world.orbitOf(craft).stateAt(at)
        val sol = system.body("sol")
        val (v1, _) = path(here.position, system.positionOf(to, arrive), arrive - at, sol.gravitationalParameter, here.position.cross(here.velocity).normalized())!!
        fly(burnOf(at, here, v1 - here.velocity), name)
    }

    /** From well inside [body]'s reach, the low point brought to [low] metres up, and the orbit near the plane of [pole] if given. */
    private fun trimArrival(low: Double, pole: Vec3?, name: String) {
        val orbit = world.orbitOf(craft)
        val at = world.time + 1_000.0
        val b = body
        fun score(it: PlannedBurn): Double {
            val o = Burns.after(it, orbit)
            // What turning into the plane costs later, slow at the top of the first orbit.
            val tilt = if (pole == null) 0.0 else acos((o.angularMomentum.normalized() dot pole).coerceIn(-1.0, 1.0)) * 200.0
            return abs(o.periapsis - b.radius - low) / 200.0 + tilt + it.deltaV
        }
        val starts = ArrayList<PlannedBurn>().apply { add(PlannedBurn(at)) }
        for (push in listOf(5.0, 20.0, 60.0)) for (k in 0 until 12) starts += PlannedBurn(at, normal = push * cos(k * PI / 6), radial = push * sin(k * PI / 6))
        val burn = starts.map { nudged(it, 8.0, 0.005, ::score) }.minByOrNull(::score)!!
        fly(burn, name)
    }

    /** To [moon] from an orbit round the same world: across, and stopped beside it a little outside its reach. */
    private fun toMoon(moon: String) {
        val parent = body
        val target = system.body(moon)
        val orbit = world.orbitOf(craft)
        val pole = target.orbit!!.angularMomentum.normalized()
        // Off to the sunny side of it or not, it only has to be close.
        val beside = target.sphereOfInfluence * 1.5
        var side = 1.0
        fun spot(t: Double): StateVector {
            val m = target.orbit!!.stateAt(t)
            return StateVector(m.position + m.velocity.normalized() * (beside * side), m.velocity.copy())
        }
        val month = target.orbit!!.period
        val round = if (orbit.isBound) minOf(orbit.period, 2.0 * month) else month
        var least = Double.MAX_VALUE
        var leave = 0.0
        var arrive = 0.0
        var best = 1.0
        for (way in listOf(1.0, -1.0)) for (i in 0 until 60) for (j in 1..60) {
            side = way
            val t1 = world.time + 500.0 + round * i / 60.0
            val t2 = t1 + month * 1.6 * j / 60.0
            val a = orbit.stateAt(t1)
            val b = spot(t2)
            val (v1, v2) = path(a.position, b.position, t2 - t1, parent.gravitationalParameter, pole) ?: continue
            val o = Orbit(a.position, v1, parent.gravitationalParameter, t1)
            if (o.periapsis < parent.radius + maxOf(parent.atmosphereHeight, 20_000.0)) continue
            val cost = (v1 - a.velocity).length + (b.velocity - v2).length
            if (cost >= least) continue
            // Not one that comes through the moon on the way.
            if ((0..60).any { k -> (t2 - (t2 - t1) * 0.3 * k / 60.0).let { t -> (o.stateAt(t).position - target.orbit!!.stateAt(t).position).length < target.sphereOfInfluence } }) continue
            least = cost; leave = t1; arrive = t2; best = way
        }
        side = best
        fun go(at: Double, name: String) {
            val a = world.orbitOf(craft).stateAt(at)
            val (v1, _) = path(a.position, spot(arrive).position, arrive - at, parent.gravitationalParameter, pole)!!
            val burn = burnOf(at, a, v1 - a.velocity)
            if (burn.deltaV > 0.3) fly(burn, name)
        }
        go(leave, "to $moon")
        for (share in listOf(0.4, 0.8)) go(leave + (arrive - leave) * share, "$moon correction")
        val there = world.orbitOf(craft).stateAt(arrive)
        fly(burnOf(arrive, there, spot(arrive).velocity - there.velocity), "beside $moon")
        // In, at a walking pace for a spacecraft.
        val at = world.time + 200.0
        val here = world.orbitOf(craft).stateAt(at)
        val m = target.orbit!!.stateAt(at)
        val across = m.position - here.position
        val inward = m.velocity + across.normalized() * 12.0 - here.velocity
        fly(burnOf(at, here, inward), "in to $moon")
        coast(world.time + 5_000.0, 10.0) { craft.referenceBodyId == moon }
        assertEquals("never got to $moon", moon, craft.referenceBodyId)
    }

    // --- up and down ------------------------------------------------------------------------

    /** Lands by auto land, letting go of a stage that runs dry on the way. */
    private fun land(where: String) {
        val before = left()
        world.apply(Command.SetAutopilot(craft.id.raw, autoBurn = false, autoLand = true))
        val start = world.time
        while (world.time - start < 4_000.0) {
            tick(World.PHYSICS_WARP)
            if (craft.control.autoLand) continue
            if (craft.control.autopilotNote == "Landed") break
            // Spent: the next stage, and the auto land put back on.
            assertTrue("auto land gave up at $where: ${craft.control.autopilotNote}", craft.currentStage <= GrandTourCraft.LANDER)
            world.stage(craft)
            world.apply(Command.SetAutopilot(craft.id.raw, autoBurn = false, autoLand = true))
        }
        assertEquals("never landed on $where, ${high()} m up", "Landed", craft.control.autopilotNote)
        repeat(600) { tick(1.0) }
        val tilt = Math.toDegrees(acos((craft.forward() dot up()).coerceIn(-1.0, 1.0)))
        assertFalse("broke landing on $where", craft.broken.any { it })
        // On its side is no trouble where the wheels can stand it up again.
        val weight = body.gravityAt(craft.body.position).length * craft.body.mass
        assertTrue("fell over on $where, $tilt degrees", tilt < 35.0 || weight < 2_000.0)
        val stage = CraftStats.analyzeLive(craft)
        note("landed on $where, ${(before - left()).toInt()} m/s, tilt ${"%.1f".format(tilt)}")
        assertTrue("nothing left on $where: $stage", left() > 0.0)
    }

    /** Straight up off a moonlet and out of its reach. */
    private fun leave(moon: String) {
        val before = left()
        craft.wake()
        craft.control.rcsEnabled = true
        val pilot = AttitudeController()
        val out = system.body(moon)
        val start = world.time
        while (sqrt(2.0 * out.gravitationalParameter / craft.body.position.length) * 1.15 > (overGround() dot up())) {
            pilot.steer(craft, up())
            val upright = craft.forward() dot up()
            craft.control.throttle = if (upright > 0.9) 0.2 else 0.0
            assertTrue("still lying on $moon, $upright", world.time - start < 600.0)
            tick(1.0)
        }
        idle()
        coast(world.time + 20_000.0, 10.0) { craft.referenceBodyId != moon }
        assertEquals("rubra", craft.referenceBodyId)
        note("off $moon, ${(before - left()).toInt()} m/s")
    }

    /** Hands off, until SAS has stopped it turning. */
    private fun settle() {
        world.apply(Command.SetSas(craft.id.raw, true))
        world.apply(Command.SetSasMode(craft.id.raw, SasMode.HOLD))
        craft.control.rcsEnabled = false
        val start = world.time
        while (world.time - start < 120.0 && (craft.body.angularVelocity.length > 0.002 || world.time - start < 5.0)) tick(World.PHYSICS_WARP)
    }

    private fun idle() {
        craft.control.throttle = 0.0
        craft.control.pitch = 0.0; craft.control.yaw = 0.0; craft.control.roll = 0.0
    }

    /** When, within [within] seconds after [from], going up in the plane that holds [out] tilts least to the equator. Null direction for never. */
    private fun liftOff(out: Vec3, from: Double, within: Double): Pair<Double, Vec3> {
        val b = body
        val fixed = b.toBodyFixed(craft.body.position, b.rotationAt(world.time)).normalizeInPlace()
        var best = from to Vec3.unitY()
        var most = -2.0
        for (k in 0..400) {
            val t = from + within * k / 400.0
            val p = b.rotationAt(t).rotate(fixed)
            val n = p.cross(out).normalizeInPlace()
            if (abs(p dot out.normalized()) > 0.95) continue
            if ((n dot b.spinAxis) < 0.0) n.negateInPlace()
            val east = n dot b.spinAxis
            if (east > most) { most = east; best = t to n }
        }
        return best
    }

    /** From the ground to a circle [target] metres up in the plane square to [pole]. */
    private fun climb(pole: Vec3, target: Double, turnFrom: Double, turnEnd: Double, name: String) {
        val b = body
        val before = left()
        val pilot = AttitudeController()
        val start = world.time
        var phase = 0
        craft.wake()
        craft.control.sasEnabled = true
        fun along() = pole.cross(up()).normalizeInPlace()
        while (phase < 3) {
            assertTrue("$name took too long, ${altitude()} m up", world.time - start < 3_000.0)
            val orbit = world.orbitOf(craft)
            val aim: Vec3
            when (phase) {
                0 -> {
                    val lean = PI / 2.0 * sqrt(((altitude() - turnFrom) / (turnEnd - turnFrom)).coerceIn(0.0, 1.0))
                    aim = up() * cos(lean) + along() * sin(lean)
                    craft.control.throttle = 1.0
                    if (orbit.apoapsis > b.radius + target) { craft.control.throttle = 0.0; phase = 1 }
                }
                1 -> {
                    aim = along()
                    val top = sqrt(b.gravitationalParameter * (2.0 / orbit.apoapsis - 1.0 / orbit.semiMajorAxis))
                    val need = sqrt(b.gravitationalParameter / orbit.apoapsis) - top
                    if (orbit.timeToApoapsis < Burns.duration(craft, need).coerceAtMost(200.0) / 2.0 + 2.0) phase = 2
                }
                else -> {
                    val r = craft.body.position
                    val want = along() * sqrt(b.gravitationalParameter / r.length) - craft.body.linearVelocity
                    val most = craft.activeEngines().sumOf { craft.defs[it].module<com.rm.apogee.core.part.Engine>()!!.thrustVacuum } / craft.body.mass
                    aim = if (want.length > 40.0) want.normalized() else along()
                    craft.control.throttle = if ((craft.forward() dot aim) > 0.95) (want.length / (most * 0.5)).coerceIn(0.02, 1.0) else 0.0
                    if (want.length < 2.0 || (want.length < 40.0 && orbit.periapsis > b.radius + maxOf(b.atmosphereHeight, 0.8 * target))) phase = 3
                }
            }
            pilot.steer(craft, aim)
            val feeds = craft.design.parts.indices.filter { i -> craft.design.parts.getOrNull(craft.design.parts[i].parentIndex)?.partId == "decoupler-feed" }
            if (feeds.isNotEmpty() && feeds.all { craft.amountInPart(it, ResourceType.PROPELLANT) < 1e-6 }) world.stage(craft)
            if (craft.propellantAvailableToActiveEngines(ResourceType.PROPELLANT) <= 1e-6) {
                assertTrue("$name: spent, ${altitude()} m up", craft.currentStage <= GrandTourCraft.LANDER)
                world.stage(craft)
            }
            tick(1.0)
        }
        idle()
        settle()
        note("$name, ${(before - left()).toInt()} m/s, ${((world.orbitOf(craft).periapsis - b.radius) / 1_000).toInt()} km")
        assertFalse("broke on the way up", craft.broken.any { it })
    }

    // --- the trip ---------------------------------------------------------------------------

    @Test
    fun `it can launch late in a career`() {
        val design = GrandTourCraft.design(catalog)
        assertTrue("won't validate: ${design.validate(catalog)}", design.validate(catalog).isEmpty())
        assertNull(CareerRules.refusal(TechTree.stock, CareerState("p1", nodes = GrandTourCraft.NODES), design, "cape", catalog))
        val stats = CraftStats.analyze(design, catalog)
        println("${CareerRules.massOf(design, catalog) / 1_000.0} t, ${design.parts.size} parts, off at ${stats.liftoffTwr}, " + stats.stages.map { it.deltaVVacuum.toInt() })
    }

    @Test
    fun `Pavor and Timor in one trip, and home`() {
        // A couple of minutes long, so only when asked for.
        org.junit.Assume.assumeTrue(System.getenv("GRAND_TOUR") != null)
        world = World.default(catalog)
        world.program = Program().also { it.restore(listOf(CareerState("p1", nodes = GrandTourCraft.NODES)), emptyList()) }
        val out = crossing("terra", "rubra", 5.0 * 86_400.0, 230.0, 50.0..100.0, capture = true)
        craft = world.spawnFor(Command.SpawnCraft(GrandTourCraft.design(catalog), "cape"), "p1")
        world.apply(Command.SetSas(craft.id.raw, true))
        val who = craft.crew.flatMap { it.toList() }.single()
        repeat(300) { tick(1.0) }
        note("on the pad; crossing costs ${out.cost.toInt()}, in at ${out.into.toInt()} m/s")

        // Up on the day, into the plane that points the way out.
        val (when1, pole) = liftOff(out.out, out.leave - 25_000.0, system.body("terra").rotationPeriod)
        world.skipTo(when1)
        real += when1 / 1.0e6
        world.stage(craft)
        climb(pole, 100_000.0, 500.0, 50_000.0, "Terra orbit")
        assertEquals("the crossing stage is next", GrandTourCraft.CROSSING, craft.currentStage)

        // The stage up is nearly dry, and too long to turn with. Off it comes.
        world.stage(craft)
        fly(ejection(world.orbitOf(craft), out.out, world.time + 1_200.0), "to Rubra")
        coast(world.time + 1.0e6) { craft.referenceBodyId == "sol" }
        aim("rubra", out.arrive, "correction")
        coast(world.time + 0.6 * (out.arrive - world.time))
        aim("rubra", out.arrive, "correction")
        coast(out.arrive + 1.0e6) { craft.referenceBodyId == "rubra" }
        assertEquals("rubra", craft.referenceBodyId)
        val rubra = body
        val moons = system.body("timor").orbit!!.angularMomentum.normalized()
        trimArrival(90_000.0, moons, "aim past Rubra")

        // Caught, out to about where Pavor goes round.
        run {
            val o = world.orbitOf(craft)
            val t = world.time + o.timeToPeriapsis
            val at = o.stateAt(t)
            val far = system.body("pavor").orbit!!.semiMajorAxis
            val r = at.position.length
            val want = sqrt(rubra.gravitationalParameter * (2.0 / r - 2.0 / (r + far)))
            fly(PlannedBurn(t, prograde = want - at.velocity.length), "caught at Rubra")
        }
        toMoon("pavor")
        // Too tall to land on, if it's still there.
        if (craft.currentStage <= GrandTourCraft.LANDER) world.stage(craft)
        land("pavor")
        leave("pavor")
        toMoon("timor")
        land("timor")
        assertEquals(listOf("pavor", "timor"), world.logbooks.tripOf(who)!!.worlds)

        // The wait for the way home.
        val back = crossing("rubra", "terra", world.time + 3.0 * 86_400.0, 230.0, 50.0..100.0, capture = false)
        note("waiting; home costs ${back.cost.toInt()}, in at ${back.into.toInt()} m/s")
        leave("timor")
        fly(PlannedBurn(world.time + 1_000.0, prograde = 40.0), "clear of timor")
        fly(PlannedBurn(world.time + world.orbitOf(craft).timeToApoapsis, prograde = 40.0), "a circle outside it")
        coast(back.leave - 0.5 * world.orbitOf(craft).period, 50_000.0)
        fly(ejection(world.orbitOf(craft), back.out, world.time + 1_200.0), "for home")
        coast(world.time + 1.0e6) { craft.referenceBodyId == "sol" }
        aim("terra", back.arrive, "correction")
        coast(world.time + 0.6 * (back.arrive - world.time))
        aim("terra", back.arrive, "correction")
        coast(back.arrive + 1.0e6) { craft.referenceBodyId == "terra" }
        trimArrival(32_000.0, null, "aim for the air")
        coast(world.time + world.orbitOf(craft).timeToPeriapsis - 4_000.0)
        trimArrival(32_000.0, null, "aim again")

        // Coming in from Rubra uses up the whole shield, so the last of the propellant slows it first.
        run {
            val o = world.orbitOf(craft)
            val at = world.time + o.timeToPeriapsis - 300.0
            val slow = (0..240).map { PlannedBurn(at, prograde = -700.0, radial = -1_200.0 + 10.0 * it) }
                .minByOrNull { abs(Burns.after(it, o).periapsis - body.radius - 30_000.0) + it.deltaV }!!
            fly(slow, "slowed for the air")
        }

        // In, on the shield alone, and down on the chute.
        val spare = left()
        coast(world.time + 50_000.0, 10.0) { altitude() < 150_000.0 }
        while (craft.currentStage <= GrandTourCraft.LANDER + 1) world.stage(craft)
        assertTrue("the capsule never came off", craft.defs.none { it.id == "tank-broad4" })
        world.apply(Command.SetSas(craft.id.raw, true))
        world.apply(Command.SetSasMode(craft.id.raw, SasMode.RETROGRADE))
        var hottest = 0.0
        var fastest = 0.0
        while (!(altitude() < 5_000.0 && overGround().length < 250.0)) {
            tick(World.PHYSICS_WARP)
            hottest = maxOf(hottest, craft.temperature[0] / craft.defs[0].heatLimit)
            fastest = maxOf(fastest, overGround().length)
            assertTrue("came down too fast: ${overGround().length} m/s", altitude() > 0.0)
        }
        val ablator = craft.amountOf(ResourceType.ABLATOR)
        world.stage(craft)
        val book = { world.logbooks.of("p1").longestTrip }
        var t = 0.0
        while (book() == null && t < 1_500.0) { tick(World.PHYSICS_WARP); t += dt }
        note("home, ${spare.toInt()} m/s unused; in at ${fastest.toInt()} m/s, capsule at ${"%.2f".format(hottest)} of its limit, $ablator ablator left")
        println("$burns planned burns, ${given.toInt()} m/s; trip ${book()}")
        println("feats ${world.program!!.careerOf("p1").feats}, visits ${world.program!!.careerOf("p1").visits}, crew ${world.crew[who]}")
        assertEquals(listOf("pavor", "timor"), book()!!.worlds)
        assertEquals("the trip is over", emptyList<String>(), world.logbooks.tripOf(who)!!.worlds)
        assertEquals("the crew member is alive", com.rm.apogee.core.crew.CrewStatus.ABOARD, world.crew[who]!!.status)
    }

    @Test
    fun `down to Rubra and back up to orbit on one tank`() {
        org.junit.Assume.assumeTrue(System.getenv("GRAND_TOUR") != null)
        val design = GrandTourCraft.lander(catalog)
        assertNull(CareerRules.refusal(TechTree.stock, CareerState("p1", nodes = GrandTourCraft.NODES), design, "cape", catalog))
        world = World.default(catalog)
        val rubra = system.body("rubra")
        craft = world.spawnInOrbit(design, "rubra", Orbit.circular(rubra.radius + 90_000.0, rubra.gravitationalParameter))
        world.stage(craft)
        note("in orbit of Rubra")
        // Down to where the air is, timed for level ground: this lander is tall, and falls over on a slope.
        val o = world.orbitOf(craft)
        val low = PlannedBurn(world.time + 2_700.0)
        val slow = (0..200).map { low.copy(prograde = -it.toDouble()) }.first { Burns.after(it, o).periapsis < rubra.radius + 8_000.0 }
        fly(slow, "down from orbit")
        land("rubra")
        val pole = world.orbitOf(craft).stateAt(world.time).let { it.position.cross(rubra.surfaceVelocityAt(it.position)).normalized() }
        climb(pole, 90_000.0, 300.0, 45_000.0, "Rubra orbit")
        assertTrue("not in orbit", world.orbitOf(craft).periapsis > rubra.radius + rubra.atmosphereHeight)
    }
}
