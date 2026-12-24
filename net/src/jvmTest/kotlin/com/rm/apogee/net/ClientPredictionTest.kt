package com.rm.apogee.net

import com.rm.apogee.core.craft.StockCraft
import com.rm.apogee.core.craft.VesselId
import com.rm.apogee.core.part.StockParts
import com.rm.apogee.core.world.Command
import com.rm.apogee.core.world.VesselKinematics
import com.rm.apogee.core.world.World
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ClientPredictionTest {

    private val catalog = StockParts.catalog

    /** A server-side world with one craft on the pad, already throttled up. */
    private fun server(): Pair<World, VesselId> {
        val world = World.default(catalog)
        val vessel = world.spawnOnSurface(
            StockCraft.starterRocket(catalog),
            World.launchSites.first(),
        )
        return world to vessel.id
    }

    private fun kinematicsOf(world: World, id: VesselId): VesselKinematics {
        val vessel = world.vessel(id)!!
        return VesselKinematics(
            vessel = id.raw,
            referenceBodyId = vessel.referenceBodyId,
            position = vessel.body.position.copy(),
            rotation = vessel.body.orientation.copy(),
            velocity = vessel.body.linearVelocity.copy(),
            angularVelocity = vessel.body.angularVelocity.copy(),
            throttle = vessel.control.throttle,
        )
    }

    /**
     * A parked craft drawn at 90 Hz from 20 Hz snapshots, on a world hours in, stays put on its
     * ground. The craft and the ground must share one time: the surface moves at 175 m/s at the
     * equator, so any mismatch slides the craft metres.
     */
    @Test
    fun `a parked craft stays put on its ground when drawn between snapshots`() {
        // A millimetre: asleep on the server, so asleep in the replica, riding the ground exactly.
        val worst = onScreenDrift(keepAwake = false)
        assertTrue("the parked craft moved $worst m over its ground on screen", worst < 0.001)
    }

    /**
     * The same, awake, with the server ticking unevenly so each snapshot's age is off by up to
     * 10 ms. Each slip of the clock mustn't read as 175 m/s times the slip of error.
     */
    @Test
    fun `an awake craft on its pad stays on its ground when the server ticks unevenly`() {
        val worst = onScreenDrift(keepAwake = true)
        assertTrue("the craft was drawn $worst m from where the server has it on its ground", worst < 0.02)
    }

    /**
     * The worst distance, over 3 s at 90 Hz from 20 Hz snapshots, between where a craft on the pad
     * is drawn and where the server has it, measured on the ground. The server clock wobbles up to
     * 10 ms. Kept awake by force, the craft creeps a little on its brakes, so this compares with
     * where it is now.
     */
    private fun onScreenDrift(keepAwake: Boolean): Double {
        val world = World.default(catalog)
        world.syncClock(10_000.0)
        val rover = world.spawnOnSurface(StockCraft.rover(catalog), World.launchSites.first())
        rover.control.brakes = true
        // Long enough to settle and fall asleep.
        repeat(600) { world.step(1.0 / 60.0) }
        assertTrue("the server's rover should be asleep by now", rover.dormant)
        val terra = world.system.body("terra")
        fun onGround(position: com.rm.apogee.core.math.Vec3, time: Double) =
            terra.toBodyFixed(position, terra.rotationAt(time, com.rm.apogee.core.math.Quat.identity()))
        val start = world.time
        val prediction = ClientPrediction(catalog)
        prediction.adopt(rover.design, kinematicsOf(world, rover.id), world.time)
        prediction.applyControl(0.0, 0.0, 0.0, 0.0, sas = false, brakes = true)
        var snapshot = kinematicsOf(world, rover.id) to world.time
        var reconciled = snapshot.second
        var worst = 0.0
        for (frame in 1..270) {
            val now = start + frame / 90.0
            // The server runs in real time and sends every third tick.
            while (world.time + 1.0 / 60.0 <= now + 1e-9) {
                if (keepAwake) rover.wake()
                world.step(1.0 / 60.0)
                if (world.tick % 3 == 0L) snapshot = kinematicsOf(world, rover.id) to world.time
            }
            prediction.advance(1.0 / 90.0)
            if (snapshot.second != reconciled) {
                reconciled = snapshot.second
                val slip = 0.01 * kotlin.math.sin(frame * 1.7)
                prediction.reconcile(snapshot.first, now - snapshot.second + slip, snapshot.second)
            }
            val drawn = onGround(prediction.renderPosition()!!, prediction.renderTime()!!)
            worst = maxOf(worst, drawn.distanceTo(onGround(rover.body.position, world.time)))
        }
        return worst
    }

    /** A Jet Ski left at sea off the Cape until she's asleep, riding the swell. */
    private fun asleepAtSea(): Pair<World, VesselId> {
        val world = World.default(catalog)
        world.weatherConfig = com.rm.apogee.core.weather.WeatherConfig(intensity = com.rm.apogee.core.weather.WeatherIntensity.CALM)
        world.syncClock(10_000.0)
        val d = com.rm.apogee.core.orbit.SolarSystem.capeDirection(-3_000.0, 2_000.0)
        val ski = world.spawnOnSurface(
            StockCraft.jetSki(catalog),
            com.rm.apogee.core.world.LaunchSite("sea", "Sea", "terra", com.rm.apogee.core.orbit.SolarSystem.latitudeOf(d), com.rm.apogee.core.orbit.SolarSystem.longitudeOf(d)),
        )
        repeat(1200) { world.step(1.0 / 60.0) }
        assertTrue("the Jet Ski should be asleep on the water by now", ski.dormant && ski.buoyed)
        return world to ski.id
    }

    private fun snapshotOf(world: World, id: VesselId): VesselKinematics = world.snapshot().vessels.first { it.vessel == id.raw }

    /**
     * Asleep afloat, the replica isn't stepped, only carried on from each snapshot, and it's still
     * drawn where the server has it on the waves.
     */
    @Test
    fun `a craft asleep at sea is drawn riding the waves without being simulated`() {
        val (world, id) = asleepAtSea()
        val ski = world.vessel(id)!!
        val prediction = ClientPrediction(catalog)
        val first = snapshotOf(world, id)
        assertTrue("the snapshot should say she's asleep", first.asleep)
        prediction.adopt(ski.design, first, world.time)
        prediction.reconcile(first, 0.0, world.time)
        var snapshot = first to world.time
        var reconciled = snapshot.second
        val start = world.time
        var worst = 0.0
        for (frame in 1..270) {
            val now = start + frame / 90.0
            while (world.time + 1.0 / 60.0 <= now + 1e-9) {
                world.step(1.0 / 60.0)
                if (world.tick % 3 == 0L) snapshot = snapshotOf(world, id) to world.time
            }
            prediction.advance(1.0 / 90.0)
            if (snapshot.second != reconciled) {
                reconciled = snapshot.second
                prediction.reconcile(snapshot.first, now - snapshot.second, snapshot.second)
            }
            // On the ground, each at its own time.
            val terra = world.system.body("terra")
            val drawn = terra.toBodyFixed(prediction.renderPosition()!!, terra.rotationAt(prediction.renderTime()!!, com.rm.apogee.core.math.Quat.identity()))
            val there = terra.toBodyFixed(ski.body.position, terra.rotationAt(world.time, com.rm.apogee.core.math.Quat.identity()))
            worst = maxOf(worst, drawn.distanceTo(there))
        }
        assertTrue("drawn $worst m from where the server has her", worst < 0.05)
        assertTrue("the replica was stepped while she slept", prediction.stepsTaken == 0L)
    }

    /** Opening the throttle on a craft that's asleep afloat gets the replica stepping straight away. */
    @Test
    fun `taking the controls of a craft asleep at sea wakes the replica at once`() {
        val (world, id) = asleepAtSea()
        val ski = world.vessel(id)!!
        val prediction = ClientPrediction(catalog)
        val first = snapshotOf(world, id)
        prediction.adopt(ski.design, first, world.time)
        prediction.reconcile(first, 0.0, world.time)
        prediction.advance(0.5)
        val parkedAt = prediction.renderPosition()!!.copy()
        prediction.stage()
        prediction.applyControl(1.0, 0.0, 0.0, 0.0, sas = false)
        repeat(120) { prediction.advance(1.0 / 60.0) }
        assertTrue("the replica never stepped", prediction.stepsTaken > 0L)
        val moved = prediction.renderPosition()!!.distanceTo(parkedAt)
        assertTrue("she only moved $moved m in two seconds at full throttle", moved > 2.0)
    }

    /**
     * Between steps the predicted craft is carried along its velocity. Drawn only at 60 Hz steps, a
     * craft at 175 m/s would jump 2.9 m at a time.
     */
    @Test
    fun `between steps the craft is drawn where it is, not where it last stepped`() {
        val (world, id) = server()
        val prediction = ClientPrediction(catalog)
        prediction.adopt(world.vessel(id)!!.design, kinematicsOf(world, id), world.time)
        val start = prediction.renderPosition()!!.copy()
        val velocity = world.vessel(id)!!.body.linearVelocity.copy()
        prediction.advance(0.008)
        val half = prediction.renderPosition()!!
        val expected = start.copy().addScaledInPlace(velocity, 0.008)
        assertTrue("drawn ${half.distanceTo(expected)} m from where it should be", half.distanceTo(expected) < 0.01)
        assertTrue(kotlin.math.abs(prediction.renderTime()!! - (world.time + 0.008)) < 1e-9)
    }

    @Test
    fun `prediction reproduces the server when given the same inputs`() {
        val (world, id) = server()
        val design = world.vessel(id)!!.design

        val prediction = ClientPrediction(catalog)
        prediction.adopt(design, kinematicsOf(world, id))

        // The same commands on both sides.
        world.apply(Command.Stage(id.raw))
        world.apply(Command.SetThrottle(id.raw, 1.0))
        prediction.stage()
        prediction.applyControl(1.0, 0.0, 0.0, 0.0, sas = false)

        // Ten seconds with no corrections; at a thrust-to-weight of 1.4, five only nets about 50 m.
        // A frame at a time, since `advance` clamps how much time one call can make up.
        repeat(600) { world.step(1.0 / 60.0) }
        repeat(600) { prediction.advance(1.0 / 60.0) }

        val authoritative = world.vessel(id)!!.body.position
        val predicted = prediction.renderPosition()!!
        val error = authoritative.distanceTo(predicted)

        // Same deterministic code from the same state, so any divergence is a replica bug.
        assertTrue(
            "prediction drifted ${error}m from the server over 10s of identical input",
            error < 1.0,
        )
        assertTrue(
            "and it should actually have flown",
            authoritative.length > world.system.body("terra").radius + 150.0,
        )
    }

    /**
     * The replica is starved of commands so it drifts badly, then corrected and given the server's
     * controls. A snapshot alone can't keep a replica in step on different inputs.
     */
    @Test
    fun `reconciling resynchronises a diverged replica`() {
        val (world, id) = server()
        val design = world.vessel(id)!!.design

        val prediction = ClientPrediction(catalog)
        prediction.adopt(design, kinematicsOf(world, id))

        world.apply(Command.Stage(id.raw))
        world.apply(Command.SetThrottle(id.raw, 1.0))
        repeat(600) { world.step(1.0 / 60.0) }

        // The replica never got the commands, so it's still sitting on the pad.
        repeat(600) { prediction.advance(1.0 / 60.0) }
        val before = prediction.renderPosition()!!.distanceTo(world.vessel(id)!!.body.position)
        assertTrue("the replica should have diverged badly first, was ${before}m", before > 100.0)

        // The correction, and the inputs that go with it.
        prediction.reconcile(kinematicsOf(world, id), ageSeconds = 0.0)
        prediction.stage()
        prediction.applyControl(1.0, 0.0, 0.0, 0.0, sas = false)

        // Fly on together, and the smoothed offset bleeds off as they do.
        repeat(120) {
            world.step(1.0 / 60.0)
            prediction.advance(1.0 / 60.0)
        }

        val after = prediction.renderPosition()!!.distanceTo(world.vessel(id)!!.body.position)
        assertTrue(
            "reconciliation should bring the replica back into step " +
                "(${before}m -> ${after}m)",
            after < 5.0,
        )
    }

    @Test
    fun `a stale snapshot is caught up instead of rubber-banded`() {
        val (world, id) = server()
        val design = world.vessel(id)!!.design

        world.apply(Command.Stage(id.raw))
        world.apply(Command.SetThrottle(id.raw, 1.0))

        val prediction = ClientPrediction(catalog)
        prediction.adopt(design, kinematicsOf(world, id))
        prediction.stage()
        prediction.applyControl(1.0, 0.0, 0.0, 0.0, sas = false)

        // The server runs on, and the client sees a snapshot from 100 ms ago.
        repeat(600) { world.step(1.0 / 60.0) }
        val stale = kinematicsOf(world, id)
        repeat(6) { world.step(1.0 / 60.0) }

        repeat(606) { prediction.advance(1.0 / 60.0) }
        prediction.reconcile(stale, ageSeconds = 0.1)

        // Applied as is, a 100 ms old snapshot would put the craft behind. Caught up, it's close.
        val error = prediction.renderPosition()!!.distanceTo(world.vessel(id)!!.body.position)
        assertTrue("caught-up state was ${error}m off", error < 5.0)
    }

    @Test
    fun `a replica is rebuilt when the craft's structure changes`() {
        val (world, id) = server()
        val design = world.vessel(id)!!.design

        val prediction = ClientPrediction(catalog)
        assertTrue("nothing adopted yet", prediction.needsAdopting(design))

        prediction.adopt(design, kinematicsOf(world, id))
        assertTrue("same design needs no rebuild", !prediction.needsAdopting(design))

        // Separation leaves a different craft behind.
        val shorter = design.copy(parts = design.parts.take(4))
        assertTrue("a changed design must rebuild", prediction.needsAdopting(shorter))
    }

    /**
     * A replica is rebuilt unstaged and full, then takes the server's staging and tanks. A stage
     * fired locally isn't undone by older news from the server.
     */
    @Test
    fun `the replica takes the server's staging and fuel`() {
        val (world, id) = server()
        val craft = world.vessel(id)!!
        world.stage(craft)
        craft.control.throttle = 1.0
        repeat(300) { world.step(1.0 / 60.0) }

        val prediction = ClientPrediction(catalog)
        prediction.adopt(craft.design, kinematicsOf(world, id), world.time)
        val lit = craft.design.parts.indices.filter { craft.isActivated(it) }
        prediction.sync(craft.currentStage, lit, craft.flatResources())

        val replica = prediction.replica!!
        org.junit.Assert.assertEquals(craft.currentStage, replica.currentStage)
        assertTrue(lit.all { replica.isActivated(it) })
        org.junit.Assert.assertEquals(
            craft.flatResources().sum().toDouble(), replica.flatResources().sum().toDouble(), 1e-3,
        )

        prediction.stage()
        val ahead = replica.currentStage
        prediction.sync(craft.currentStage, lit, craft.flatResources())
        org.junit.Assert.assertEquals("a local stage is not undone by older news", ahead, replica.currentStage)
    }

    /** A replica rebuilt after a pause or a warp change starts with the server's chute state. */
    @Test
    fun `a replica built under an open chute has it open`() {
        val world = World.default(catalog)
        val full = StockCraft.starterRocket(catalog)
        val pod = com.rm.apogee.core.craft.CraftDesign(
            full.name, listOf(0, 1, 2).map { full.parts[it] },
            stages = listOf(com.rm.apogee.core.craft.Stage(listOf(1))),
        )
        val terra = world.system.body("terra")
        val up = com.rm.apogee.core.math.Vec3(1.0, 0.0, 0.0)
        val position = up.copy().mulInPlace(terra.radius + 3_000.0)
        val velocity = terra.surfaceVelocityAt(position, com.rm.apogee.core.math.Vec3()).addScaledInPlace(up, -60.0)
        val vessel = world.spawnAt(pod, "terra", position, velocity, com.rm.apogee.core.math.quatFromTo(com.rm.apogee.core.math.Vec3.unitY(), up))
        world.stage(vessel)
        repeat(60 * 5) { world.step(1.0 / 60.0) }
        val chute = vessel.defs.indexOfFirst { it.module<com.rm.apogee.core.part.Parachute>() != null }
        val server = vessel.legDeploy[chute]
        assertTrue("open on the server", server > 0.4)

        val state = kinematicsOf(world, vessel.id).copy(pose = com.rm.apogee.core.world.VesselPose.encode(vessel))
        val prediction = ClientPrediction(catalog)
        prediction.adopt(pod, state, world.time)
        prediction.sync(vessel.currentStage, vessel.design.parts.indices.filter { vessel.isActivated(it) }, null)
        val replica = prediction.replica!!
        assertEquals("open in the replica from the start", server, replica.legDeploy[chute], 0.01)
        // A drogue held high up stays held; the wire's rounding isn't the main starting to fill.
        repeat(60) { prediction.advance(1.0 / 60.0) }
        assertEquals("still the drogue", com.rm.apogee.core.part.Parachute.DROGUE_FULL, replica.legDeploy[chute], 1e-9)
    }

    /**
     * Staged with the stage below still burning, the server has it shove the craft above along. A
     * replica told about that stage feels the push too.
     */
    @Test
    fun `a burning stage below pushes the replica as it pushes the server's craft`() {
        fun run(withNeighbours: Boolean): Double {
            val world = World.default(catalog)
            val rocket = world.spawnInOrbit(
                StockCraft.starterRocket(catalog), "terra",
                com.rm.apogee.core.orbit.Orbit.circular(700_000.0, 3.5316000e12),
            )
            rocket.body.angularVelocity.setZero()
            world.apply(com.rm.apogee.core.world.Command.SetThrottle(rocket.id.raw, 1.0))
            world.stage(rocket)
            repeat(30) { world.step(1.0 / 60.0) }
            val before = world.vessels.map { it.id }.toSet()
            world.stage(rocket)
            world.apply(com.rm.apogee.core.world.Command.SetThrottle(rocket.id.raw, 0.0))
            val lower = world.vessels.first { it.id !in before }
            fun neighbours() = if (!withNeighbours) emptyList() else listOf(
                ClientPrediction.Neighbour(lower.id.raw, lower.design, kinematicsOf(world, lower.id), world.time, lower.currentStage, lower.activatedIndices()),
            )
            val prediction = ClientPrediction(catalog)
            prediction.adopt(rocket.design, kinematicsOf(world, rocket.id), world.time)
            prediction.sync(rocket.currentStage, rocket.activatedIndices(), rocket.flatResources())
            // A second of 20 Hz snapshots, measuring how far the replica strays between them.
            var worst = 0.0
            repeat(20) {
                prediction.reconcile(kinematicsOf(world, rocket.id), 0.0, world.time, neighbours())
                prediction.advance(3.0 / 60.0)
                repeat(3) { world.step(1.0 / 60.0) }
                // Both a snapshot on: where the replica got to on its own.
                val predicted = prediction.renderPosition(com.rm.apogee.core.math.Vec3())!!
                worst = maxOf(worst, predicted.distanceTo(rocket.body.position))
            }
            return worst
        }
        val without = run(false)
        val with = run(true)
        println("worst replica error over a second after a hot staging: without neighbours ${"%.2f".format(without)} m, with ${"%.2f".format(with)} m")
        assertTrue("the replica feels the push ($with m vs $without m)", with < without * 0.5)
    }

    /**
     * Lightning on the flown craft: the replica decides nothing itself, so it isn't struck while
     * the server's craft is; the server's systems and resources then bring the outage, the lost
     * charge and the limp stick, and its snapshot the hurt part.
     */
    @Test
    fun `a replica takes no strike of its own and has the server's after its update`() {
        val config = com.rm.apogee.core.weather.WeatherConfig(intensity = com.rm.apogee.core.weather.WeatherIntensity.WILD)
        val server = World.default(catalog).also { it.weatherConfig = config }
        val terra = server.system.body("terra")
        val weather = server.weatherFor(terra)!!
        fun flat(d: com.rm.apogee.core.math.Vec3): Boolean {
            val e = com.rm.apogee.core.math.Vec3(d.z, 0.0, -d.x).normalizeInPlace()
            val n = com.rm.apogee.core.math.Vec3().setTo(d).crossInPlace(e)
            return (0 until 4).all { k ->
                val a = k * Math.PI / 2
                val p = com.rm.apogee.core.math.Vec3().setTo(d).addScaledInPlace(e, kotlin.math.cos(a) * 20.0 / terra.radius)
                    .addScaledInPlace(n, kotlin.math.sin(a) * 20.0 / terra.radius).normalizeInPlace()
                kotlin.math.abs(terra.terrain!!.elevation(p) - terra.terrain!!.elevation(d)) <= 1.5
            }
        }
        val found = ArrayList<com.rm.apogee.core.weather.Strike>()
        val strike = (0 until 4_000).firstNotNullOfOrNull { i ->
            val lat = (com.rm.apogee.core.terrain.Noise.hash(3, i, 0, 0) - 0.5) * 1.2
            val lon = com.rm.apogee.core.terrain.Noise.hash(3, i, 1, 0) * 2 * Math.PI
            found.clear()
            weather.strikes(com.rm.apogee.core.math.Vec3(kotlin.math.cos(lat) * kotlin.math.cos(lon), kotlin.math.sin(lat), kotlin.math.cos(lat) * kotlin.math.sin(lon)), 3_000.0, 6_000.0, found)
            found.firstOrNull { terra.terrain!!.elevation(it.direction) >= 5.0 && flat(it.direction) }
        } ?: throw AssertionError("no strike over flat land")
        val tall = com.rm.apogee.core.craft.CraftDesign(
            "Tall",
            listOf(
                com.rm.apogee.core.craft.PlacedPart("tank-broad8", com.rm.apogee.core.math.Vec3.zero()),
                com.rm.apogee.core.craft.PlacedPart("tank-broad8", com.rm.apogee.core.math.Vec3(0.0, 8.0, 0.0), parentIndex = 0),
                com.rm.apogee.core.craft.PlacedPart("probe-mote", com.rm.apogee.core.math.Vec3(0.0, 12.2, 0.0), parentIndex = 1),
            ),
            emptyList(),
            catalog.contentHash,
        )
        server.syncClock(strike.time - 2_600.0)
        val d = strike.direction
        val craft = server.spawnOnSurface(tall, com.rm.apogee.core.world.LaunchSite("test", "", "terra", kotlin.math.asin(d.y), kotlin.math.atan2(d.z, d.x)))
        repeat(30 * 60) { server.step(1.0 / 60.0) }
        server.syncClock(strike.time - 3.0)
        val prediction = ClientPrediction(catalog)
        prediction.adopt(craft.design, kinematicsOf(server, craft.id), server.time, config)
        val replica = prediction.replica!!
        val charge = com.rm.apogee.core.part.ResourceType.ELECTRIC_CHARGE
        val chargeBefore = replica.amountOf(charge)
        val hits = ArrayList<com.rm.apogee.core.world.WorldEvent.LightningHit>()
        while (server.time < strike.time + 1.0) {
            server.step(1.0 / 60.0)
            hits += server.drainEvents().filterIsInstance<com.rm.apogee.core.world.WorldEvent.LightningHit>()
            prediction.advance(1.0 / 60.0)
        }
        assertTrue("the server's craft struck: ${hits.map { it.strikeId }}", hits.any { it.id == craft.id && it.strikeId == strike.id })
        assertTrue("out on the server", craft.stunned(server.time))
        assertTrue("charge gone on the server", craft.amountOf(charge) < 0.5 * chargeBefore)
        assertTrue("hurt on the server", craft.health.any { it < 1.0 })
        assertEquals("the replica not out", 0.0, replica.stunnedUntil, 0.0)
        assertTrue("its charge kept", replica.amountOf(charge) > 0.9 * chargeBefore)
        assertTrue("whole", replica.health.all { it == 1.0 })
        // The server's word, as each snapshot brings it.
        prediction.applyControl(0.0, 0.5, 0.0, 0.0, sas = true)
        prediction.syncSystems(server.systemsOf(craft))
        prediction.sync(craft.currentStage, craft.design.parts.indices.filter { craft.isActivated(it) }, craft.flatResources())
        assertEquals("out as long as the server's", craft.stunnedUntil - server.time, replica.stunnedUntil - server.time, 0.05)
        assertEquals("charge as the server's", craft.amountOf(charge), replica.amountOf(charge), 1e-3)
        assertEquals("the probe limp", 0.0, replica.control.pitch, 0.0)
        assertTrue("no input heard", !prediction.heard)
        val condition = com.rm.apogee.core.world.VesselCondition.decode(
            craft.defs.size, snapshotOf(server, craft.id).condition, com.rm.apogee.core.world.VesselCondition.Values(),
        )
        for (i in craft.defs.indices) assertEquals("part $i health in the snapshot", craft.health[i], condition.health[i].toDouble(), 0.01)
    }

    /**
     * A lander coming down on Luna by itself, its client joining or rebuilding its replica [joins]
     * seconds after its spot's picked, or before for less than 0. Messages take [LATE] ticks. How far apart the two spots
     * are at the end, and the furthest a snapshot moved the replica from a second after both had one, in metres. An [old] server doesn't say where its spot is.
     */
    private fun landingJoined(joins: Double, old: Boolean = false): Pair<Double, Double> {
        val dt = 1.0 / 60.0
        val server = World.default(catalog)
        val luna = server.system.body("luna")
        val fixed = com.rm.apogee.core.math.Vec3(1.0, 0.1, 0.2).normalized()
        val up = luna.rotationAt(server.time).rotate(fixed)
        val position = up * (luna.radius + luna.terrain!!.elevation(fixed) + 800.0)
        val motion = up * -20.0 + luna.spinAxis.cross(up).normalizeInPlace() * 24.0
        val craft = server.spawnAt(StockCraft.lander(catalog), "luna", position, luna.surfaceVelocityAt(position, com.rm.apogee.core.math.Vec3()) + motion, com.rm.apogee.core.math.quatFromTo(com.rm.apogee.core.math.Vec3.unitY(), motion.normalized() * -1.0))
        server.stage(craft)
        server.apply(Command.SetAutopilot(craft.id.raw, autoBurn = false, autoLand = true))
        var ticks = 0
        if (joins >= 0.0) {
            while (!craft.landSpotMoved && ticks++ < 6_000) server.step(dt)
            repeat((joins / dt).toInt()) { server.step(dt) }
        }
        val sent = ArrayDeque<Triple<VesselKinematics, com.rm.apogee.core.world.ServerMessage.CraftSystems, Pair<Double, List<Float>>>>()
        val prediction = ClientPrediction(catalog)
        var worst = 0.0
        var since = 0
        var held = 0
        var known: com.rm.apogee.core.world.ServerMessage.CraftSystems? = null
        ticks = 0
        while (craft.control.autoLand && ticks < 6_000) {
            if (ticks % 3 == 0) sent += Triple(kinematicsOf(server, craft.id), server.systemsOf(craft), server.time to craft.flatResources())
            server.step(dt)
            ticks++
            val local = prediction.replica
            if (prediction.isReady) prediction.advance(dt)
            if (sent.isNotEmpty() && server.time - sent.first().third.first >= LATE * dt - 1e-9) {
                val (state, systems, at) = sent.removeFirst()
                if (local == null) prediction.adopt(craft.design, state, at.first)
                val replica = prediction.replica!!
                val before = replica.body.position.copy()
                prediction.reconcile(state, server.time - at.first, at.first)
                since++
                if (craft.landSpotMoved && ++held > 20) worst = maxOf(worst, before.distanceTo(replica.body.position))
                prediction.sync(craft.currentStage, craft.design.parts.indices.filter { craft.isActivated(it) }, at.second)
                // Systems come four times a second.
                if (since % 5 == 0) known = systems
            }
            known?.let { prediction.syncSystems(if (old) it.copy(landSpot = 0) else it); prediction.syncPlan(emptyList(), autoBurn = false, autoLand = true, targetBody = "") }
            if (craft.touchingGround) break
        }
        val replica = prediction.replica!!
        return replica.control.keepPoint.normalized().distanceTo(craft.control.keepPoint.normalized()) * luna.radius to worst
    }

    @Test
    fun `a replica that joins or is rebuilt halfway down makes for the server's landing spot`() {
        for (joins in listOf(-1.0, 0.0, 6.0, 14.0)) {
            val (apart, worst) = landingJoined(joins)
            println("joined $joins s after: spots $apart m apart, corrected up to $worst m")
            assertTrue("joined $joins s after its spot's picked, the replica's is $apart m off", apart < 0.01)
            assertTrue("joined $joins s after, corrected by $worst m", worst < 0.05)
        }
        // From an older server it picks its own, near enough.
        val (apart, worst) = landingJoined(6.0, old = true)
        println("an older server: spots $apart m apart, corrected up to $worst m")
        assertTrue("from an older server, $apart m off and corrected by $worst m", apart > 0.0 && apart < 20.0 && worst < 0.5)
    }

    private companion object {
        /** How long a message takes to arrive, in ticks. */
        const val LATE = 6
    }
}
