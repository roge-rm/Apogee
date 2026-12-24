package com.rm.apogee.core.world

import com.rm.apogee.core.craft.CraftDesign
import com.rm.apogee.core.craft.CraftOrientation
import com.rm.apogee.core.craft.PlacedPart
import com.rm.apogee.core.craft.Vessel
import com.rm.apogee.core.craft.VesselId
import com.rm.apogee.core.math.Quat
import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.math.quatFromTo
import com.rm.apogee.core.orbit.CelestialBody
import com.rm.apogee.core.orbit.Orbit
import com.rm.apogee.core.orbit.SolarSystem
import com.rm.apogee.core.orbit.StateVector
import com.rm.apogee.core.part.AeroSurface
import com.rm.apogee.core.part.Decoupler
import com.rm.apogee.core.part.LandingLeg
import com.rm.apogee.core.part.PartCatalog
import com.rm.apogee.core.physics.ContactReport
import com.rm.apogee.core.physics.CraftContact
import com.rm.apogee.core.physics.GroundContact
import com.rm.apogee.core.terrain.TerrainField
import com.rm.apogee.core.weather.Climate
import com.rm.apogee.core.weather.Strike
import com.rm.apogee.core.weather.Weather
import com.rm.apogee.core.weather.WeatherConfig
import com.rm.apogee.core.concurrentSetOf
import com.rm.apogee.core.math.Math
import kotlin.concurrent.Volatile

/** Where a craft can be put on the ground. */
@kotlinx.serialization.Serializable
data class LaunchSite(
    val id: String,
    val displayName: String,
    val bodyId: String,
    /** Radians. */
    val latitude: Double,
    val longitude: Double,
) {
    /** A pad on a founded base, instead of one of the fixed sites. */
    val onBase: Boolean get() = id.startsWith(BASE_SITE_PREFIX)

    companion object {
        /** Site ids for base pads: this, the base's vessel id, a colon and the pad's part index. */
        const val BASE_SITE_PREFIX = "base:"
    }
}

/** Something worth telling the presentation layer about. */
sealed interface WorldEvent {
    data class VesselSpawned(val id: VesselId) : WorldEvent
    data class VesselStructureChanged(val id: VesselId) : WorldEvent
    data class VesselDestroyed(val id: VesselId, val reason: String) : WorldEvent

    /** [absorbed] docked onto [keeper] and is now part of it. */
    data class Docked(val keeper: VesselId, val absorbed: VesselId, val position: Vec3, val bodyId: String) : WorldEvent

    /** [spawned] undocked from [from] and is a craft of its own again. */
    data class Undocked(val from: VesselId, val spawned: VesselId, val position: Vec3, val bodyId: String) : WorldEvent

    /**
     * A winch on [a] hooked onto [b] (null for the ground), or let go ([hooked] false), and whether it
     * [snapped] doing it.
     */
    data class Winched(val a: VesselId, val b: VesselId?, val hooked: Boolean, val snapped: Boolean = false) : WorldEvent

    /** A tow hitch coupled ([coupled]) or let go. */
    data class Hitched(val a: VesselId, val b: VesselId, val coupled: Boolean, val position: Vec3, val bodyId: String) : WorldEvent

    /** A tree or shrub knocked down, for good. */
    data class ScatterFelled(val scatterId: Long) : WorldEvent

    /**
     * Refuelling [id] from a base stopped because of [reason]: it's full, the base is dry or dark,
     * or there's nothing to fill it from.
     */
    data class RefuelStopped(val id: VesselId, val reason: String) : WorldEvent
    data class Staged(val id: VesselId, val stage: Int) : WorldEvent
    data class Touchdown(val id: VesselId, val impactSpeed: Double) : WorldEvent
    /**
     * [bodyId] has been surveyed by [id]'s scanner, so its ore and water are on everyone's map now.
     */
    data class Surveyed(val id: VesselId, val bodyId: String) : WorldEvent

    /** One of [owner]'s crew died: [how]. */
    data class CrewLost(val crewId: Long, val name: String, val owner: String, val how: String) : WorldEvent

    /** A craft passed out of one body's pull into another's. */
    data class BodyChanged(val id: VesselId, val from: String, val to: String) : WorldEvent

    /**
     * [owner]'s career got credited with a feat ([grade] blank for an ungraded one) or a visit,
     * worth [insight], earned by craft [vessel].
     */
    data class FeatEarned(val owner: String, val title: String, val grade: String, val insight: Int, val vessel: VesselId) : WorldEvent

    /** Something new in [owner]'s logbook. */
    data class Noted(val owner: String, val title: String, val text: String) : WorldEvent

    /** [id] came down from a flight and is at rest, or settled in the sea, with nothing broken. */
    data class SafeLanding(val id: VesselId) : WorldEvent

    /** A part failed but the craft flies on, like a leg collapsing or a chute tearing away. */
    data class PartFailed(
        val id: VesselId,
        val partIndex: Int,
        val reason: String,
    ) : WorldEvent

    /**
     * A part hit hard enough to hurt it: [damage] of its health taken, at [position] in its
     * attractor's frame. For sound and effects.
     */
    data class Impact(
        val id: VesselId,
        val partIndex: Int,
        val partId: String,
        val speed: Double,
        val damage: Double,
        val position: Vec3,
        val bodyId: String,
        /** Into the sea instead of onto something solid. */
        val water: Boolean = false,
    ) : WorldEvent

    /** A part destroyed outright (hit, burnt or blown up) at [position] in its attractor's frame. */
    data class PartDestroyed(
        val id: VesselId,
        val partIndex: Int,
        val partId: String,
        val cause: String,
        val position: Vec3,
        val bodyId: String,
    ) : WorldEvent

    /**
     * A part torn off whole, taking whatever hangs from it as debris. At [position] in its
     * attractor's frame.
     */
    data class PartDetached(
        val id: VesselId,
        val partIndex: Int,
        val partId: String,
        val cause: String,
        val position: Vec3,
        val bodyId: String,
    ) : WorldEvent

    /** A tank going up with [energy] kg of propellant, at [position] around body [bodyId]. */
    data class Explosion(val bodyId: String, val position: Vec3, val energy: Double) : WorldEvent

    /**
     * Lightning struck a craft. [partIndex] is what it knocked out, or -1 for none. Strikes that hit
     * nothing need no event: every client works them out from the weather.
     */
    data class LightningHit(
        val id: VesselId,
        val strikeId: Long,
        val partIndex: Int,
    ) : WorldEvent
}

/**
 * The simulation. The server runs the authoritative copy and each client runs another to predict
 * its own craft.
 *
 * Same start, commands and ticks give the same result on one machine (fixed order and timestep, no
 * wall clock), for tests and replays. Not lockstep: devices differ in floating point.
 */
class World(
    val system: SolarSystem,
    val catalog: PartCatalog,
) {
    /** Seconds since the universe began. */
    var time: Double = 0.0
        private set

    /**
     * Sets a replica's clock. It has to match the server's, since time sets how far the planet has
     * turned and so where the ground is. Never used on an authoritative world.
     */
    fun syncClock(time: Double) {
        this.time = time
        hailCheckedTo.clear()
    }

    /**
     * A client's copy, set by its prediction. It leaves what lightning and hail do to craft to the
     * server, whose craft updates bring it.
     */
    var isReplica: Boolean = false

    var tick: Long = 0
        private set

    /**
     * The careers in this world, or null for a sandbox, where everything is unlocked and nothing is
     * watched. See [com.rm.apogee.core.career.Program].
     */
    var program: com.rm.apogee.core.career.Program? = null

    /** Every player's logbook, in free play and in a career. */
    val logbooks = com.rm.apogee.core.career.Logbooks()

    /** Off for a tutorial, whose flights aren't written down. */
    var keepsLogbooks: Boolean = true

    private val safeLandings = SafeLandings()

    private val logging: Boolean get() = keepsLogbooks && !isReplica

    /** A world event from outside this class, like the career's feats. */
    internal fun raise(event: WorldEvent) {
        pendingEvents.add(event)
    }

    /** Events the career and [safeLandings] have already seen, from the start of [pendingEvents]. */
    private var careerSeen = 0

    /**
     * The career, logbooks and landings watching what happened since they last looked, and every
     * craft too if [look] is set.
     */
    private fun watchCareer(look: Boolean) {
        if (look) lookForWonders()
        if (!isReplica) {
            safeLandings.hear(this, pendingEvents, careerSeen)
            if (look) safeLandings.look(this)
        }
        if (look && logging) logbooks.look(this)
        val program = program ?: run { careerSeen = pendingEvents.size; return }
        val fresh = if (careerSeen < pendingEvents.size) pendingEvents.subList(careerSeen, pendingEvents.size).toList() else emptyList()
        program.observe(this, fresh, look)
        careerSeen = pendingEvents.size
    }

    /**
     * [owner] spends insight on tech node [node]. Returns null if it worked, or the reason it
     * didn't.
     */
    fun unlock(owner: String, node: String): String? {
        val program = program ?: return "Not a career"
        return program.unlock(owner, node)
    }

    /**
     * What the weather is made from: the seed and how lively it is, or null for still air. A replica
     * takes the server's. A bare world is still so tests don't depend on the wind.
     */
    var weatherConfig: WeatherConfig? = null
        set(value) {
            if (field == value) return
            val changed = field != null
            field = value
            weathers.clear()
            moonquakes.clear()
            bindSeas()
            if (changed) resettleAfloat()
        }

    /**
     * The sea was just remade for new weather, so everything floating free is set down asleep at its
     * balance on it, or boats saved in a calm can roll over in bigger waves.
     */
    private fun resettleAfloat() {
        for (vessel in vesselsById.values) {
            if (vessel.anchored || walking.walkerOf(vessel) != null || isDebris(vessel)) continue
            val attractor = attractorFor(vessel)
            if (!floatsOnSea(vessel, attractor)) continue
            // Only over sea and clear of the bottom, not on a beach.
            attractor.rotationAt(tickEnd, scratchRotation)
            attractor.toBodyFixed(vessel.body.position, scratchRotation, scratchSea).normalizeInPlace()
            if (attractor.terrain?.isOcean(scratchSea) != true) continue
            if (vessel.body.position.length - vessel.contactRadius < attractor.solidRadiusInBodyFrame(scratchSea)) continue
            if (!vessel.dormant) vessel.sleep(scratchRotation)
            settleAfloat(vessel, attractor)
        }
    }

    /**
     * A steady wind everywhere there's air, replacing the weather: x toward east, y toward north,
     * m/s. Null for normal weather. For tests and tuning.
     */
    var steadyWind: Vec3? = null
    private val scratchEast = Vec3()
    private val scratchNorth = Vec3()

    /**
     * Gives each body's ocean its sea: its moon's tides, plus waves from the weather if there is
     * any. Server and replicas each do this and agree, since it only depends on the config.
     */
    private fun bindSeas() {
        for (body in system.bodies.values) {
            val ocean = body.ocean ?: continue
            val moon = system.bodies.values.firstOrNull { it.parentId == body.id && it.orbit != null }
            ocean.sea = com.rm.apogee.core.sea.Sea(body, moon, weatherFor(body), weatherConfig?.seed ?: 0)
        }
    }

    init {
        bindSeas()
    }

    private val weathers = HashMap<String, Weather>()

    private val navDirections = NavDirections()
    private val holdScratch = Vec3()

    /**
     * Where SAS holds the nose for a navball marker, in inertial axes, worked out the way the navball
     * draws it. Null for plain attitude hold or a marker with nothing to point at.
     */
    private fun holdDirection(vessel: Vessel, attractor: CelestialBody): Vec3? {
        val control = vessel.control
        if (!control.sasEnabled || control.sasMode == SasMode.HOLD) return null
        val target = vessel(VesselId(control.target))?.takeIf { it.referenceBodyId == vessel.referenceBodyId }
        val body = if (target == null) targetBodyFor(vessel, attractor, time, targetPosition, targetVelocity) else false
        Navigation.compute(
            vessel.body.position, vessel.body.linearVelocity, attractor, control.navFrame,
            target?.body?.position ?: targetPosition.takeIf { body }, target?.body?.linearVelocity ?: targetVelocity.takeIf { body },
            navDirections,
        )
        navDirections.hasBurn = control.sasMode == SasMode.BURN && burnRemaining(vessel, attractor, navDirections.burn) > Burns.DONE
        if (navDirections.hasBurn) navDirections.burn.normalizeInPlace()
        return if (navDirections.forMode(control.sasMode, holdScratch)) holdScratch else null
    }

    private val targetPosition = Vec3()
    private val targetVelocity = Vec3()

    private val lampScratch = Vec3()

    /** Whether it's dark where [vessel] is: after dusk, or deep enough in the sea. */
    fun darkAt(vessel: Vessel): Boolean {
        val attractor = attractorFor(vessel)
        val sun = system.sunDirection(attractor.id, vessel.body.position, time, lampScratch)
        return (vessel.body.position.normalized() dot sun) < LAMP_DUSK ||
            (attractor.ocean != null && attractor.altitudeOf(vessel.body.position) < -LAMP_DEPTH)
    }

    /**
     * Which of [vessel]'s lamps are lit now, by part index: switched on, whole, and with power.
     * Null for none.
     */
    fun litLamps(vessel: Vessel): List<Int>? {
        var dark: Boolean? = null
        var lit: ArrayList<Int>? = null
        for (i in vessel.defs.indices) {
            val lamp = vessel.defs[i].module<com.rm.apogee.core.part.Lamp>() ?: continue
            if (vessel.isBroken(i)) continue
            // An isotope glows whatever the switch and the battery say.
            val on = lamp.self || (vessel.powered && vessel.lampOn(i, dark ?: darkAt(vessel).also { dark = it }))
            if (on) (lit ?: ArrayList<Int>().also { lit = it }).add(i)
        }
        return lit
    }

    /**
     * Where [vessel]'s target body or place is relative to [attractor] at [at], into [position] and
     * [velocity]. False if it has none, or only the world it's at.
     */
    fun targetBodyFor(vessel: Vessel, attractor: CelestialBody, at: Double, position: Vec3, velocity: Vec3): Boolean {
        val id = vessel.control.targetBody
        Wonders.targeted(id)?.let { return Wonders.locate(it, system, attractor, at, position, velocity) }
        if (id.isEmpty() || id == attractor.id || id !in system.bodies) return false
        position.setTo(system.positionOf(id, at)).subInPlace(system.positionOf(attractor.id, at))
        velocity.setTo(system.velocityOf(id, at)).subInPlace(system.velocityOf(attractor.id, at))
        return true
    }

    // --- planned burns ------------------------------------------------------------

    /** Whether [vessel] can hold its height and heading: in a career, once its owner has Cruise Control. */
    fun mayCruise(vessel: Vessel): Boolean {
        val program = program ?: return true
        return vessel.owner.isBlank() || program.allows(vessel.owner, com.rm.apogee.core.career.TechTree.CRUISE)
    }

    private val cruise = Cruise()
    private val rotors = Rotors()
    private val aerostatics = Aerostatics()
    private val keeper = StationKeeping()
    private val keeperSteered = HashSet<VesselId>()

    /** Whether [vessel] carries a working keeper core. */
    fun hasKeeper(vessel: Vessel): Boolean =
        vessel.defs.indices.any { vessel.defs[it].module<com.rm.apogee.core.part.StationKeeper>() != null && !vessel.isBroken(it) }

    /**
     * Turns [vessel]'s keeper core on, holding it where it is now, or off. Needs a working core,
     * something to hold the craft with, and to be off the ground or afloat.
     */
    private fun setStationKeep(vessel: Vessel, on: Boolean) {
        val control = vessel.control
        if (!on) {
            if (control.keeping) control.ballast = 0
            control.keeping = false
            return
        }
        val attractor = attractorFor(vessel)
        val means = keeper.means(vessel, attractor, vessel.buoyed)
        val reason = when {
            !hasKeeper(vessel) -> "No keeper core"
            !vessel.powered -> "No power"
            means == null -> "Nothing to hold it with"
            vessel.touchingGround && !vessel.buoyed -> "Lift off first"
            else -> ""
        }
        control.autopilotNote = reason
        if (reason.isNotEmpty()) return
        control.keeping = true
        control.cruise = false
        control.autoLand = false
        control.autoBurn = false
        control.holdDepth = false
        control.sasEnabled = true
        control.sasMode = SasMode.HOLD
        attractor.toBodyFixed(vessel.body.position, attractor.rotationAt(time), control.keepPoint)
        control.keepTrim = control.throttle
        vessel.heightIntegral = 0.0
        vessel.wake()
    }

    /** One tick of the keeper core holding [vessel] where it was asked to. */
    private fun flyKeeper(vessel: Vessel, attractor: CelestialBody, dt: Double) {
        val control = vessel.control
        val means = keeper.means(vessel, attractor, vessel.buoyed)
        val keeperPart = vessel.defs.indices.firstOrNull { vessel.defs[it].module<com.rm.apogee.core.part.StationKeeper>() != null && !vessel.isBroken(it) }
        val draw = keeperPart?.let { vessel.defs[it].module<com.rm.apogee.core.part.StationKeeper>()!!.draw } ?: 0.0
        val reason = when {
            keeperPart == null -> "No keeper core"
            means == null -> "Nothing to hold it with"
            !vessel.powered || !vessel.drawCharge(draw * dt) -> "No power"
            else -> ""
        }
        if (reason.isNotEmpty()) {
            control.keeping = false
            control.ballast = 0
            control.autopilotNote = reason
            return
        }
        // When the stick is let go it holds wherever it is then.
        val steered = control.hasAttitudeInput
        if (steered) keeperSteered.add(vessel.id)
        else if (keeperSteered.remove(vessel.id)) {
            attractor.toBodyFixed(vessel.body.position, attractor.rotationAt(time), control.keepPoint)
        }
        keeper.fly(vessel, attractor, attractor.rotationAt(time, scratchKeeperRotation), means!!, steered, dt)
    }

    private val scratchKeeperRotation = com.rm.apogee.core.math.Quat()

    /** Whether [vessel] has wings to cruise on. */
    private fun winged(vessel: Vessel): Boolean = vessel.defs.any { it.module<AeroSurface>() != null }

    /**
     * Turns [vessel]'s height and heading hold on at its height and heading now, or off. Only for a
     * winged craft in the air, at least [Cruise.LOWEST] up.
     */
    private fun setCruise(vessel: Vessel, on: Boolean) {
        val control = vessel.control
        if (!on) { control.cruise = false; return }
        val attractor = attractorFor(vessel)
        val reason = when {
            !mayCruise(vessel) -> "Cruise Control not available"
            !winged(vessel) -> "No wings to cruise on"
            vessel.touchingGround || attractor.atmosphere == null || groundClearance(vessel, attractor) < Cruise.LOWEST -> "Too low to cruise"
            else -> ""
        }
        control.autopilotNote = reason
        if (reason.isNotEmpty()) return
        control.cruise = true
        control.sasEnabled = true
        control.sasMode = SasMode.HOLD
        control.cruiseHeight = attractor.altitudeOf(vessel.body.position)
        control.cruiseHeading = cruise.track(vessel, attractor)
        control.cruiseTrim = cruise.attack(vessel, attractor).coerceIn(-Cruise.MAX_ATTACK, Cruise.MAX_ATTACK)
        vessel.wake()
    }

    /** How high [vessel] is above the ground under it, or the sea, in metres. */
    /**
     * A plane or rotorcraft that took off with its gear down folds it up once it's climbing past
     * [GEAR_UP] over the ground. Touching down again arms it; the player's switch disarms it.
     */
    private fun raiseGearAfterTakeoff(vessel: Vessel, attractor: CelestialBody) {
        if (!vessel.control.gear) return
        if (vessel.touchingGround) {
            if (!vessel.gearRaiseArmed && vessel.gearFolds) vessel.gearRaiseArmed = true
            return
        }
        if (!vessel.gearRaiseArmed || vessel.control.autoLand) return
        val up = scratchGearUp.setTo(vessel.body.position).normalizeInPlace()
        val climb = (vessel.body.linearVelocity dot up) - (attractor.surfaceVelocityAt(vessel.body.position, scratchGearGround) dot up)
        if (climb <= 0.0 || groundClearance(vessel, attractor) < GEAR_UP) return
        vessel.gearRaiseArmed = false
        val kind = com.rm.apogee.core.craft.CraftKind.of(vessel.design, catalog)
        if (kind == com.rm.apogee.core.craft.CraftKind.PLANE || kind == com.rm.apogee.core.craft.CraftKind.ROTORCRAFT) vessel.control.gear = false
    }

    private val scratchGearUp = Vec3()
    private val scratchGearGround = Vec3()

    private fun groundClearance(vessel: Vessel, attractor: CelestialBody): Double {
        val altitude = attractor.altitudeOf(vessel.body.position)
        val terrain = attractor.terrain ?: return altitude
        val up = attractor.toBodyFixed(vessel.body.position, attractor.rotationAt(time)).normalizeInPlace()
        return altitude - maxOf(terrain.elevation(up), 0.0)
    }

    /** Cruising craft whose stick was held last tick. Letting go picks up the new heading and height. */
    private val cruiseSteered = HashSet<VesselId>()

    /**
     * One tick of [vessel]'s height and heading hold, before SAS. The stick overrides it, and on
     * letting go it holds the heading and height it has then.
     */
    private fun flyCruise(vessel: Vessel, attractor: CelestialBody, dt: Double) {
        val control = vessel.control
        if (vessel.touchingGround || !vessel.powered || attractor.atmosphere == null) {
            control.cruise = false
            control.autopilotNote = if (!vessel.powered) "No power" else ""
            return
        }
        if (control.hasAttitudeInput) { cruiseSteered.add(vessel.id); return }
        if (cruiseSteered.remove(vessel.id)) {
            control.cruiseHeight = attractor.altitudeOf(vessel.body.position)
            control.cruiseHeading = cruise.track(vessel, attractor)
        }
        control.sasEnabled = true
        cruise.fly(vessel, attractor, dt)
    }

    /**
     * Switches [vessel]'s action group [group] on, or off if it's on. Switched on, its engines light
     * even if they haven't been staged.
     */
    private fun toggleGroup(vessel: Vessel, group: Int) {
        if (group !in 1..Vessel.GROUPS) return
        if (vessel.design.parts.none { it.group == group }) return
        val on = vessel.groupStates[group] != 1
        vessel.groupStates[group] = if (on) 1 else -1
        if (on) {
            for (i in vessel.design.parts.indices) {
                if (vessel.design.parts[i].group == group && vessel.defs[i].module<com.rm.apogee.core.part.Engine>() != null) vessel.activated[i] = true
            }
        }
        vessel.wake()
    }

    /**
     * Whether [vessel] can fly itself, doing burns and landings: in a career, once its owner has
     * the autopilot.
     */
    fun mayAutopilot(vessel: Vessel): Boolean {
        val program = program ?: return true
        return vessel.owner.isBlank() || program.allows(vessel.owner, com.rm.apogee.core.career.TechTree.AUTOPILOT)
    }

    /**
     * What's left of [vessel]'s next burn, in world axes, into [out], and its size in m/s. 0 with
     * none planned. Before its window opens it's the whole burn, from the orbit now.
     */
    fun burnRemaining(vessel: Vessel, attractor: CelestialBody = attractorFor(vessel), out: Vec3 = Vec3()): Double {
        val burn = vessel.plannedBurns.firstOrNull() ?: return 0.0.also { out.setZero() }
        if (vessel.burnVector.x.isNaN()) Burns.vectorOf(burn, orbitAbout(vessel, attractor), out)
        else out.setTo(vessel.burnVector).subInPlace(vessel.burnApplied)
        return out.length
    }

    private fun orbitAbout(vessel: Vessel, attractor: CelestialBody) =
        Orbit(vessel.body.position.copy(), vessel.body.linearVelocity.copy(), attractor.gravitationalParameter, time)

    /** Before the tick: what the craft's velocity was, to measure what it gives toward a burn. */
    private val burnBefore = Vec3()

    /**
     * Opens [vessel]'s next burn window when it's due, counts this tick's change of velocity less
     * gravity toward it, and crosses it off when it's done.
     */
    private fun trackBurn(vessel: Vessel, attractor: CelestialBody, dt: Double) {
        val burn = vessel.plannedBurns.firstOrNull() ?: return
        val start = Burns.startOf(burn, vessel.burnDuration)
        if (vessel.burnVector.x.isNaN()) {
            if (tickEnd < start - Burns.WINDOW) return
            // Fixed in space from here on. A burn chasing the orbit's turning axes spirals.
            Burns.vectorOf(burn, orbitAbout(vessel, attractor), vessel.burnVector)
            vessel.burnApplied.setZero()
            vessel.burnDuration = Burns.duration(vessel, burn.deltaV)
            return
        }
        attractor.gravityAt(vessel.body.position, scratchBurn).mulInPlace(dt)
        vessel.burnApplied.addInPlace(vessel.body.linearVelocity).subInPlace(burnBefore).subInPlace(scratchBurn)
        scratchBurn.setTo(vessel.burnVector).subInPlace(vessel.burnApplied)
        // Nothing left, or past it, so it's done.
        if (scratchBurn.length < Burns.DONE || (scratchBurn dot vessel.burnVector) < 0.0) {
            vessel.plannedBurns.removeAt(0)
            vessel.resetBurn()
            vessel.burnDuration = vessel.plannedBurns.firstOrNull()?.let { Burns.duration(vessel, it.deltaV) } ?: 0.0
            if (vessel.control.autoBurn) {
                vessel.control.throttle = 0.0
                vessel.control.autoBurn = false
            }
            pendingEvents.add(WorldEvent.VesselStructureChanged(vessel.id))
        }
    }

    private val scratchBurn = Vec3()

    /** Craft to stage at the end of this tick, in the order they were stepped. See [autoBurn]. */
    private val stagesDue = ArrayList<Vessel>()

    /**
     * Fires the stages auto burns asked for this tick. Staging adds craft, which can't be done while
     * they're being gone through, and the pieces have to start where the rest are.
     */
    private fun fireStagesDue() {
        if (stagesDue.isEmpty()) return
        for (i in stagesDue.indices) stagesDue[i].let { if (vesselsById[it.id] === it && it.control.autoBurn) stage(it) }
        stagesDue.clear()
    }

    /**
     * Flies [vessel]'s next burn: turns onto it, waits, burns full, eases off at the end and cuts.
     * Gives up, saying why, with nothing to burn with.
     */
    private fun autoBurn(vessel: Vessel, attractor: CelestialBody) {
        val control = vessel.control
        val burn = vessel.plannedBurns.firstOrNull()
        if (burn == null || !mayAutopilot(vessel)) {
            control.autoBurn = false
            control.throttle = 0.0
            return
        }
        solidNote(vessel)?.let { note ->
            control.autoBurn = false
            control.throttle = 0.0
            control.autopilotNote = note
            return
        }
        control.sasEnabled = true
        control.rcsEnabled = true
        control.sasMode = SasMode.BURN
        val left = burnRemaining(vessel, attractor, scratchAuto)
        val start = Burns.startOf(burn, vessel.burnDuration)
        if (time < start) vessel.burnLead = burnTurn.lead(vessel, scratchAuto, rcs = true)
        if (vessel.burnVector.x.isNaN() || time < start || left < Burns.DONE) { control.throttle = 0.0; return }
        val thrust = litThrust(vessel)
        // Stage burnt out part way: on to the next if it has an engine, at the end of the tick, when
        // every craft has moved and none is being stepped.
        if (thrust <= 0.0 && nextStageLights(vessel)) {
            stagesDue.add(vessel)
            return
        }
        if (thrust <= 0.0) {
            control.throttle = 0.0
            control.autoBurn = false
            control.autopilotNote = "No engine to burn with"
            return
        }
        val facing = vessel.forward(scratchFacing) dot scratchAuto.mulInPlace(1.0 / left)
        val burning = control.throttle > 0.0
        val aligned = facing > (if (burning) ALIGNED_BURNING else ALIGNED_START)
        if (!aligned) { control.throttle = 0.0; return }
        // Full, easing off over the last half second's worth.
        val most = thrust / vessel.body.mass
        control.throttle = (left / (most * AUTO_TAPER)).coerceIn(AUTO_LEAST_THROTTLE, 1.0)
    }

    // --- auto-land ------------------------------------------------------------------

    /**
     * Lands [vessel] by itself: coasts until stopping would take all the height left, then brakes
     * to a metre a second at the ground, legs out, and cuts once it stands. Returns the way to hold
     * the nose, or null to leave it to SAS. Gives up, saying why, with too little engine.
     */
    private fun autoLand(vessel: Vessel, attractor: CelestialBody, dt: Double): Vec3? {
        val control = vessel.control
        if (!mayAutopilot(vessel)) { control.autoLand = false; return null }
        solidNote(vessel)?.let { note ->
            control.autoLand = false
            control.throttle = 0.0
            control.autopilotNote = note
            return null
        }
        if (!vessel.landStarted) {
            // Set up on the first tick, so the server and the player's copy start alike: where a
            // rotorcraft or airship comes down (straight under it now), its starting trims, and
            // nothing else flying it.
            vessel.landStarted = true
            vessel.landBraking = false
            vessel.landSpeed = 0.0
            vessel.landDownFor = 0.0
            vessel.landSink = 0.0
            vessel.landSpotChosen = false
            vessel.landSpotMoved = false
            vessel.landGround = null
            vessel.landToldTaken = false
            vessel.landStripSet = false
            vessel.landHeading = Double.NaN
            vessel.landOutbound = false
            vessel.landCrab = 0.0
            vessel.landTurn = 0.0
            vessel.landStickPitch = 0.0
            vessel.landStickRoll = 0.0
            attractor.toBodyFixed(vessel.body.position, attractor.rotationAt(time), control.keepPoint)
            control.keepTrim = control.throttle
            control.cruise = false
            control.keeping = false
            // Air craft pick their spot now. A rocket picks when it starts braking, since from orbit
            // it can't know yet.
            if (flownOnAir(vessel, attractor)) chooseSpot(vessel, attractor, HOVER_SPOT_REACH)
            // A plane picks a runway or clear strip to line up on.
            if (attractor.atmosphere != null && com.rm.apogee.core.craft.CraftKind.of(vessel.design, catalog) == com.rm.apogee.core.craft.CraftKind.PLANE) chooseStrip(vessel, attractor)
        }
        if (!vessel.landToldTaken) takeToldSpot(vessel)
        // Air craft land the way they fly, not on their engines.
        airLanding(vessel, attractor, dt)?.let { outcome ->
            if (outcome == Landing.Outcome.LANDED) {
                control.autoLand = false
                control.autopilotNote = "Landed"
            }
            return null
        }
        val body = vessel.body
        control.sasEnabled = true
        control.rcsEnabled = true
        control.sasMode = SasMode.HOLD
        attractor.surfaceVelocityAt(body.position, landVelocity).negateInPlace().addInPlace(body.linearVelocity)
        landUp.setTo(body.position).normalizeInPlace()
        val vertical = landVelocity dot landUp
        landSide.setTo(landVelocity).addScaledInPlace(landUp, -vertical)
        val g = attractor.gravityAt(body.position, landScratch).length
        if (vessel.touchingGround) {
            // Once it has touched on a small moon it stops steering for its spot. Going back after a
            // bounce takes minutes.
            if (g < LIGHT_GRAVITY) {
                vessel.landSpotChosen = true
                vessel.landSpotMoved = false
                vessel.landGround = null
            }
            control.throttle = 0.0
            if (landVelocity.length < LANDED_SPEED) {
                control.autoLand = false
                control.autopilotNote = "Landed"
            }
            return null
        }
        val thrust = litThrustHere(vessel, attractor)
        val most = thrust / body.mass
        if (thrust <= 0.0 || most < LAND_LEAST_TWR * g) {
            control.throttle = 0.0
            control.autoLand = false
            control.autopilotNote = if (thrust <= 0.0) "No engine to land with" else "Too little thrust to land here"
            return null
        }
        val height = clearance(vessel, attractor)
        if (height < LEGS_OUT) lowerLegs(vessel)
        val speed = landVelocity.length
        // Coast, nose into the fall, until stopping would take all the height left.
        if (!vessel.landBraking) {
            val stopping = speed * speed / (2.0 * (LAND_BRAKE_SHARE * most - g).coerceAtLeast(0.1))
            val falls = if (vertical > 0.0) 0.0 else maxOf(stopping, fallBraking(vessel, attractor, g, -vertical, landSide.length))
            if (vertical > 0.0 || height > falls * LAND_MARGIN + LAND_FLARE) {
                control.throttle = 0.0
                return if (speed > 1.0) landDirection.setTo(landVelocity).negateInPlace().normalizeInPlace()
                    else landDirection.setTo(landUp)
            }
            vessel.landBraking = true
        }
        // Fast over the ground from orbit: full thrust against the motion, nose never below the
        // horizon, until the sideways speed is nearly gone.
        if (landSide.length > sideKilled(g) && (g >= LIGHT_GRAVITY || height > LAND_SPOT_HOLD)) {
            landDirection.setTo(landVelocity).negateInPlace().normalizeInPlace()
            val rise = maxOf(LAND_LEAST_RISE, riseToClear(vessel, attractor, g, most, height, -vertical, landSide.length))
            if ((landDirection dot landUp) < rise) {
                landDirection.setTo(landSide).mulInPlace(-kotlin.math.sqrt(1.0 - rise * rise) / landSide.length).addScaledInPlace(landUp, rise)
            }
            val facing = vessel.forward(scratchFacing) dot landDirection
            // On a small moon it's only a few m/s, so it eases off rather than overdo it.
            control.throttle = if (facing <= LAND_ALIGNED) 0.0 else if (g < LIGHT_GRAVITY) (speed / most).coerceAtMost(1.0) else 1.0
            return landDirection
        }
        // Picked once it knows where it's coming down, going slowly or with little height left.
        if (!vessel.landSpotChosen && vessel.landTold == 0 && (landSide.length < LAND_SPOT_SLOW || height < LAND_SPOT_LAST)) chooseGround(vessel, attractor, g, most, height, -vertical)
        seekGround(vessel, attractor)
        // Down no faster than it could still stop from, so it falls freely high up and spends no
        // propellant there. Eases to a metre a second at the ground.
        val canStop = kotlin.math.sqrt(2.0 * (LAND_BRAKE_SHARE * most - g).coerceAtLeast(0.5) * height.coerceAtLeast(0.0)) * LAND_CURVE
        // How far it can lean and still come upright: more with more height, and its gimbals help, as
        // the engine is lit to hold it up.
        val agile = burnTurn.within(vessel, LAND_LEAN_TIME, rcs = true, throttle = (g / most).coerceAtMost(1.0), pressure = pressureAt(vessel, attractor))
        val leanTime = (1.0 + height / LAND_LEAN_HEIGHT).coerceAtMost(LAND_LEAN_LONGER)
        val mostLean = (agile * leanTime * leanTime).coerceIn(LAND_LEAST_LEAN, if (g >= LIGHT_GRAVITY) LAND_MOST_LEAN else if (height > LAND_SPOT_HOLD) LAND_LIGHT_LEAN else if (height < LAND_SPOT_STRAIGHT && !vessel.landSpotMoved) LAND_LOW_LEAN else LAND_MOST_LEAN)
        val slow = agile < LAND_MOST_LEAN
        // How hard leaning over takes off its drift while it's held up, m/s².
        val across = LAND_SIDE_COUNTED * g * kotlin.math.tan(mostLean)
        // More gently for a craft slow to turn, which would swing on past.
        val sideGain = LAND_SIDE_GAIN * (agile / LAND_MOST_LEAN).coerceIn(if (g < LIGHT_GRAVITY) LAND_LEAST_GAIN else LAND_SLOW_GAIN, 1.0)
        val spotGain = minOf(LAND_SPOT_GAIN, LAND_SPOT_SHARE * sideGain)
        towardSpot(vessel, attractor, landDrift, across, spotGain, slow)
        // On a small moon, once it's over its spot it stops steering for it and only takes its drift
        // off. Swinging back and forth over it takes minutes.
        if (g < LIGHT_GRAVITY && vessel.landSpotMoved && height < LAND_SPOT_HOLD && landToSpot.length < LAND_SPOT_NEAR * 1.5) vessel.landSpotMoved = false
        val want = -minOf(maxOf(LAND_TOUCHDOWN, minOf(canStop, LAND_TOUCHDOWN + height * LAND_PACE)), sinkWhileAstray(vessel, g, height, -vertical, across, spotGain, slow || g < LIGHT_GRAVITY))
        // Near the ground it keeps its engine lit, to steer by and so as not to drop from a hover.
        val lift = (g + LAND_GAIN * (want - vertical)).coerceAtLeast(if (height < LAND_LIT_BELOW) LAND_KEPT_LIT * g else 0.0)
        // Falling fast on purpose: engines into the fall, so the air doesn't turn it and it's ready
        // to brake. A slow craft can't come round in the time that's left.
        if (lift <= 0.0 && vertical < -LAND_FALLING) {
            landDirection.setTo(landVelocity).negateInPlace().normalizeInPlace()
            leanLimited(landDirection)
            // One slow to turn holds itself with its gimbals once the air has it swinging.
            val facing = vessel.forward(scratchFacing) dot landDirection
            val holds = burnTurn.within(vessel, LAND_LEAN_TIME, rcs = true) < LAND_MOST_LEAN
            control.throttle = if (holds && facing < LAND_SWINGING && facing > LAND_ALIGNED * 0.5) LAND_HOLDING_THROTTLE else 0.0
            return landDirection
        }
        // Take off its drift, less a gentle drift toward its chosen spot.
        landScratch.setTo(landDrift).subInPlace(landSide)
        if (g < LIGHT_GRAVITY) {
            // A crawl isn't worth leaning over for where it weighs so little.
            val astray = landScratch.length
            landScratch.mulInPlace(if (astray > LAND_CRAWL) 1.0 - LAND_CRAWL / astray else 0.0)
        }
        if (vertical < -LAND_FALLING) {
            // Falling fast, straight against its motion does that too. Leaned over further, the air
            // could tip it right over.
            landDirection.setTo(landScratch).addScaledInPlace(landUp, -vertical).normalizeInPlace()
            leanLimited(landDirection)
            // Any push that's mostly up helps stop it, so it doesn't wait to line up.
            control.throttle = if ((vessel.forward(scratchFacing) dot landUp) > LAND_UPRIGHT) (lift / ((landDirection dot landUp) * most)).coerceIn(0.0, 1.0) else 0.0
            return landDirection
        }
        landDirection.setTo(landUp).mulInPlace(lift)
        landScratch.mulInPlace(sideGain)
        val sideways = landScratch.length
        if (sideways > LAND_SIDE_SHARE * most) landScratch.mulInPlace(LAND_SIDE_SHARE * most / sideways)
        landDirection.addInPlace(landScratch)
        val need = landDirection.length
        if (need < 1e-6) { control.throttle = 0.0; return landDirection.setTo(landUp) }
        landDirection.mulInPlace(1.0 / need)
        // Never lean far: tipped well over near the ground it can't recover in time. At the limit
        // it pushes up only as hard as the descent needs, since drift isn't worth climbing for.
        var push = need
        val leanUp = kotlin.math.cos(mostLean)
        if ((landDirection dot landUp) < leanUp) {
            leanLimited(landDirection, leanUp)
            push = lift / leanUp
        }
        val facing = vessel.forward(scratchFacing) dot landDirection
        val nose = scratchFacing dot landUp
        // Still coming round, any push that's mostly up helps slow the fall, and lets it steer.
        control.throttle = if (facing > LAND_ALIGNED) (push / most).coerceIn(0.0, 1.0)
            else if (nose > LAND_PUSHES_UP) (lift / (nose * most)).coerceIn(0.0, 1.0) else 0.0
        // On a small moon one that needs its thrusters to turn comes round gently, as quick swings use
        // up its monopropellant and it can't stay upright without.
        if (g < LIGHT_GRAVITY && burnTurn.within(vessel, LAND_LEAN_TIME, rcs = false) < LAND_MOST_LEAN) leadNose(landDirection)
        return landDirection
    }

    /**
     * The fastest [vessel] may come down, m/s, to have its drift off and be over its spot in time:
     * what's left of its height over the seconds that takes, pushing across at [across] m/s². [drifts]
     * counts its drift as well as its spot. +inf when neither needs it slower. It doesn't wait to get to its spot
     * without propellant to spare, falling at [down] m/s.
     */
    private fun sinkWhileAstray(vessel: Vessel, g: Double, height: Double, down: Double, across: Double, gain: Double, drifts: Boolean): Double {
        var seconds = 0.0
        var above = 0.0
        // Holding it up costs little on a small moon, and it's slow to get across there.
        var least = if (g < LIGHT_GRAVITY) LAND_WAITING else LAND_TOUCHDOWN
        if (vessel.landSpotMoved) {
            val off = landToSpot.length
            if (off > (if (gain < LAND_SPOT_GAIN * 0.5) LAND_SPOT_NEAR * 1.5 else LAND_SPOT_NEAR) && spareSpeed(vessel, g, height, down) > 0.0) {
                val pace = spotPace(off, across, gain)
                seconds = off / pace + pace / (2.0 * across)
                above = if (gain < LAND_SPOT_GAIN * 0.5) LAND_SPOT_HOLD else LAND_SPOT_HOLD * 0.6
                // Over a rise on the way, on a small moon.
                if (g < LIGHT_GRAVITY) least = -LAND_SPOT_CLIMB
            }
        }
        if (drifts) {
            val drift = landScratch.setTo(landSide).subInPlace(landDrift).length
            if (drift > LAND_SIDE_SOFT) {
                seconds = maxOf(seconds, drift / across + LAND_LEAN_TIME)
                least = minOf(least, LAND_WAITING)
            }
        }
        if (seconds <= 0.0) return Double.POSITIVE_INFINITY
        // Too low on the way, it climbs quicker than that, as the ground can rise faster.
        return maxOf(least, (height - above) / (if (height < above) minOf(seconds, LAND_CLIMB_TIME) else seconds))
    }

    /**
     * How far up [vessel]'s nose has to point while its sideways speed comes off, as a sine, to have
     * height left at the end of it. 0 while braking straight against its motion leaves enough: only a
     * craft low down or short of thrust has to spend some of its push on staying up.
     */
    private fun riseToClear(vessel: Vessel, attractor: CelestialBody, g: Double, most: Double, height: Double, down: Double, across: Double): Double {
        val falls = fallBraking(vessel, attractor, g, down, across) * LAND_CLEAR_MARGIN + LAND_FLARE
        val short = ((falls / height.coerceAtLeast(1.0) - 1.0) / LAND_CLEAR_BLEND).coerceIn(0.0, 1.0)
        if (short <= 0.0) return 0.0
        // Down only as fast as the height lasts until the sideways speed is gone.
        val seconds = across / (LAND_CLEAR_SHARE * most)
        val want = maxOf(height - LAND_FLARE, 0.0) / seconds
        landScratch.setTo(vessel.body.linearVelocity).addScaledInPlace(landUp, -(vessel.body.linearVelocity dot landUp))
        val pull = g - landScratch.lengthSq / vessel.body.position.length
        return (short * (pull + LAND_CLEAR_GAIN * (down - want)) / most).coerceIn(0.0, LAND_CLEAR_RISE)
    }

    /** The sideways speed, m/s, [autoLand] brakes hard to get under with gravity [g]. */
    private fun sideKilled(g: Double): Double = if (g < LIGHT_GRAVITY) LAND_SIDE_KILLED_LIGHT else LAND_SIDE_KILLED

    /** [direction] brought to within [LAND_LEAD] of the nose, in [scratchFacing], if it's further off. */
    private fun leadNose(direction: Vec3) {
        val along = direction dot scratchFacing
        if (along >= LAND_LEAD) return
        direction.addScaledInPlace(scratchFacing, -along)
        if (direction.lengthSq < 1e-9) return
        direction.normalizeInPlace().mulInPlace(kotlin.math.sqrt(1.0 - LAND_LEAD * LAND_LEAD)).addScaledInPlace(scratchFacing, LAND_LEAD)
    }

    /** [direction] leaned back toward [landUp] if it's further over than [most], a cosine. */
    private fun leanLimited(direction: Vec3, most: Double = LAND_LEAN_UP): Vec3 {
        val rise = direction dot landUp
        if (rise >= most) return direction
        landScratch.setTo(direction).addScaledInPlace(landUp, -rise)
        if (landScratch.lengthSq < 1e-12) return direction.setTo(landUp)
        landScratch.normalizeInPlace()
        return direction.setTo(landUp).mulInPlace(most).addScaledInPlace(landScratch, kotlin.math.sqrt(1.0 - most * most))
    }

    /**
     * The height [vessel] loses if [autoLand] starts braking now, in metres, falling at [down] m/s
     * and going [across] m/s over the ground: turning its engines onto its motion, then full thrust
     * against it until it stops. Worked out in [LAND_STEPS] steps, each taking an even share of the
     * speed left, since it gets lighter, its engines weaken as the air thickens and it goes on falling
     * while the sideways speed comes off. +inf if it won't stop at all.
     */
    private fun fallBraking(vessel: Vessel, attractor: CelestialBody, g: Double, down: Double, across: Double): Double {
        val body = vessel.body
        var vacuum = 0.0
        var thick = 0.0
        var flow = 0.0
        for (i in vessel.activeEngines()) {
            val engine = vessel.defs[i].module<com.rm.apogee.core.part.Engine>() ?: continue
            if (engine.solid || vessel.isBroken(i) || vessel.amountInGroupOf(i, engine.propellant) <= 0.0) continue
            vacuum += engine.thrustVacuum
            thick += engine.thrustSeaLevel
            if (engine.ispVacuum > 0.0) flow += engine.thrustVacuum / (engine.ispVacuum * LAND_STANDARD_GRAVITY)
        }
        val radius = body.position.length
        var altitude = attractor.altitudeOf(body.position)
        // Going round the world holds some of its weight up.
        landScratch.setTo(body.linearVelocity).addScaledInPlace(landUp, -(body.linearVelocity dot landUp))
        val round = if (across > 1.0) landScratch.length / across else 0.0
        var falling = down
        var going = across
        var lost = 0.0
        landScratch.setTo(landVelocity).negateInPlace()
        if ((vessel.forward(scratchFacing) dot landScratch) < LAND_ALIGNED * landScratch.length) {
            val turn = burnTurn.seconds(vessel, landScratch, rcs = true).coerceAtMost(LAND_TURN_MOST)
            lost = (falling + 0.5 * g * turn) * turn
            falling += g * turn
            altitude -= lost
        }
        var mass = body.mass
        val dry = mass * LAND_LEAST_MASS
        var slowing = 0.0
        for (left in LAND_STEPS downTo 1) {
            val speed = kotlin.math.hypot(falling, going)
            if (falling <= LAND_TOUCHDOWN && going <= sideKilled(g)) return lost
            val pressure = (attractor.atmosphere?.pressureRatioAt(altitude.coerceAtLeast(0.0)) ?: 0.0).coerceIn(0.0, 1.0)
            val push = LAND_THRUST_SHARE * (vacuum + (thick - vacuum) * pressure) / mass
            if (push <= 0.0) break
            // As autoLand points it, never below the horizon.
            val rise = maxOf(falling / speed, LAND_LEAST_RISE)
            val swing = round * going
            val from = radius - lost
            val pull = attractor.gravitationalParameter / (from * from) - swing * swing / from
            // What the speed comes off at, less the pull along the fall.
            slowing = push - pull * falling / speed
            val h = speed / (maxOf(slowing, push * LAND_LEAST_SLOWING) * left)
            val fell = falling
            falling += (pull - push * rise) * h
            going = (going - push * kotlin.math.sqrt(1.0 - rise * rise) * h).coerceAtLeast(0.0)
            val drop = maxOf(0.5 * (fell + falling), 0.0) * h
            lost += drop
            altitude -= drop
            mass = (mass - flow * h).coerceAtLeast(dry)
        }
        // What's left of the fall comes off at the last step's rate.
        if (falling <= LAND_TOUCHDOWN) return lost
        return if (slowing > 0.0) lost + falling * falling / (2.0 * slowing) else Double.POSITIVE_INFINITY
    }

    /** Whether [vessel] lands on the air, as a plane, a rotorcraft or an airship, and not on its engines. */
    private fun flownOnAir(vessel: Vessel, attractor: CelestialBody): Boolean {
        if (attractor.atmosphere == null) return false
        return when (com.rm.apogee.core.craft.CraftKind.of(vessel.design, catalog)) {
            com.rm.apogee.core.craft.CraftKind.ROTORCRAFT, com.rm.apogee.core.craft.CraftKind.AIRSHIP ->
                keeper.means(vessel, attractor, false)?.let { it != StationKeeping.Means.WATER } == true
            else -> false
        }
    }

    /**
     * Picks where [vessel] comes down: the nearest clear spot within [reach] metres, into its keep
     * point, body-fixed at its height now. Over another craft's deck it lands on the deck. With
     * nowhere clear, it lands where it is and says so.
     */
    private fun chooseSpot(vessel: Vessel, attractor: CelestialBody, reach: Double) {
        vessel.landSpotChosen = true
        val control = vessel.control
        attractor.rotationAt(time, scratchRotation)
        attractor.toBodyFixed(vessel.body.position, scratchRotation, landSpotFrom)
        if (craftBelow(vessel) != null) return
        val floats = vessel.defs.any { it.hasModule<com.rm.apogee.core.part.Buoyancy>() }
        clearGround.gather(attractor, landSpotFrom, reach, felledScatter, vesselsById.values, vessel, scratchRotation)
        val found = clearGround.find(attractor, landSpotFrom, vessel.contactRadius + LAND_SPOT_MARGIN, reach, floats, landSpotAt)
        if (found == null) {
            control.autopilotNote = "Nowhere clear near: landing here"
            return
        }
        // Where it is is fine, so it just takes off its drift.
        val height = landSpotFrom.length
        if (found.distanceTo(landSpotFrom.normalizeInPlace()) * attractor.radius <= LAND_SPOT_MOVED) return
        control.keepPoint.setTo(found).mulInPlace(height)
        vessel.landSpotMoved = true
        control.autopilotNote = "Landing somewhere clear"
    }

    /**
     * Starts looking for the ground rocket [vessel] comes down on: the nearest clear spot
     * flat enough for it to stand on, or failing that the flattest. It looks as far as it can drift
     * on its way down from [height], falling at [down] m/s, and hovering on a small share of its
     * propellant, up to [ROCKET_SPOT_REACH].
     */
    private fun chooseGround(vessel: Vessel, attractor: CelestialBody, g: Double, most: Double, height: Double, down: Double) {
        vessel.landSpotChosen = true
        attractor.rotationAt(time, scratchRotation)
        // From where its drift takes it while that comes off.
        landScratch.setTo(vessel.body.position).addScaledInPlace(landSide, (landSide.length / (LAND_SPOT_LEAD_SHARE * g)).coerceAtMost(LAND_SPOT_LEAD))
        attractor.toBodyFixed(landScratch, scratchRotation, landSpotFrom)
        if (craftBelow(vessel) != null) return
        val floats = vessel.defs.any { it.hasModule<com.rm.apogee.core.part.Buoyancy>() }
        val falls = kotlin.math.sqrt(2.0 * height.coerceAtLeast(0.0) / (LAND_BRAKE_SHARE * most - g).coerceAtLeast(0.5)) / LAND_CURVE
        val hover = (LAND_SPOT_SPEND * spareSpeed(vessel, g, height, down) / g).coerceAtLeast(0.0)
        val seconds = minOf(falls + hover, LAND_SPOT_LONGEST)
        // On a small moon, no further than it can speed up and stop again in that time, leaning as far
        // as it may low down.
        val agile = burnTurn.within(vessel, LAND_LEAN_TIME, rcs = true, throttle = (g / most).coerceAtMost(1.0), pressure = pressureAt(vessel, attractor))
        val across = LAND_SIDE_COUNTED * g * kotlin.math.tan(agile.coerceIn(LAND_LEAST_LEAN, LAND_MOST_LEAN))
        val reach = minOf(LAND_SPOT_DRIFT * seconds, if (g < LIGHT_GRAVITY) 0.5 * across * seconds * seconds else ROCKET_SPOT_REACH, ROCKET_SPOT_REACH)
        val stance = stance(vessel, attractor.surfaceGravity)
        val feet = landFootReach + if (burnTurn.within(vessel, LAND_LEAN_TIME, rcs = true) < LAND_MOST_LEAN) LAND_FOOT_MARGIN * 3.0 else LAND_FOOT_MARGIN
        val ground = ClearGround()
        ground.gather(attractor, landSpotFrom, reach, felledScatter, vesselsById.values, vessel, scratchRotation)
        ground.startLevel(landSpotFrom, vessel.contactRadius + LAND_SPOT_MARGIN, feet, stance, reach, floats)
        vessel.landGround = ground
        vessel.control.keepPoint.setTo(landSpotFrom)
    }

    /** What [vessel]'s pilot is told of its auto land's spot: a [ServerMessage.CraftSystems.landSpot]. */
    private fun landSpotOf(vessel: Vessel): Int = when {
        !vessel.control.autoLand || !vessel.landStarted -> 0
        !vessel.landSpotChosen || vessel.landGround != null -> ServerMessage.CraftSystems.SPOT_LOOKING
        vessel.landSpotMoved -> ServerMessage.CraftSystems.SPOT_HELD
        else -> ServerMessage.CraftSystems.SPOT_NONE
    }

    /**
     * Has replica [vessel] make for the spot the server says it picked, or wait while the server is
     * looking. Told nothing, by an older server, it picks its own.
     */
    private fun takeToldSpot(vessel: Vessel) {
        vessel.landToldTaken = true
        val told = vessel.landTold
        if (told == 0) return
        vessel.landGround = null
        vessel.landSpotChosen = told != ServerMessage.CraftSystems.SPOT_LOOKING
        vessel.landSpotMoved = told == ServerMessage.CraftSystems.SPOT_HELD
        if (vessel.landSpotChosen) vessel.control.keepPoint.setTo(vessel.landToldPoint)
    }

    /** Carries on [vessel]'s search from [chooseGround], a few spots a tick, and has it hold to the one it finds. */
    private fun seekGround(vessel: Vessel, attractor: CelestialBody) {
        val ground = vessel.landGround ?: return
        if (!ground.seekLevel(attractor, LAND_SPOT_SAMPLES)) return
        vessel.landGround = null
        val control = vessel.control
        if (!ground.foundLevel) {
            control.autopilotNote = "Nowhere clear near: landing here"
            return
        }
        // Held to even when it's right below, or it lands off it.
        val from = control.keepPoint.length
        control.keepPoint.setTo(ground.level).mulInPlace(from)
        vessel.landSpotMoved = true
        if (ground.level.distanceTo(ground.levelFrom) * attractor.radius > LAND_SPOT_MOVED) control.autopilotNote = "Landing somewhere clear"
    }

    /** [speedLeft] less what [vessel] needs to stop from [height] m up, falling at [down] m/s, and some in hand, m/s. */
    private fun spareSpeed(vessel: Vessel, g: Double, height: Double, down: Double): Double =
        speedLeft(vessel) - LAND_SPOT_KEPT * kotlin.math.sqrt(down * down + 2.0 * g * height.coerceAtLeast(0.0))

    /** The speed [vessel]'s first lit engine can still take off or put on with the propellant it can reach, m/s. */
    private fun speedLeft(vessel: Vessel): Double {
        for (i in vessel.activeEngines()) {
            val engine = vessel.defs[i].module<com.rm.apogee.core.part.Engine>() ?: continue
            if (engine.solid || vessel.isBroken(i)) continue
            return vessel.amountInGroupOf(i, engine.propellant) * engine.propellant.densityPerUnit * engine.ispVacuum * LAND_STANDARD_GRAVITY / vessel.body.mass
        }
        return 0.0
    }

    /**
     * The steepest ground, rise over run, [vessel] is set down on: a share of what would tip it over
     * its feet, standing on its tail under gravity [g], less as its legs give under it. Its feet are its
     * unbroken legs, or whatever is lowest. Leaves how far out they are in [landFootReach].
     */
    private fun stance(vessel: Vessel, g: Double): Double {
        val parts = vessel.design.parts
        val legs = vessel.defs.indices.any { vessel.defs[it].hasModule<LandingLeg>() && !vessel.isBroken(it) }
        var low = Double.POSITIVE_INFINITY
        for (i in parts.indices) if (standsOn(vessel, i, legs)) low = minOf(low, parts[i].position.y - vessel.defs[i].boundsHalfExtents.y)
        vessel.centerOfMass(landOffset)
        var arm = Double.POSITIVE_INFINITY
        landFootReach = 0.0
        for (k in 0 until STANCE_WAYS) {
            val a = k * 2.0 * Math.PI / STANCE_WAYS
            var out = 0.0
            for (i in parts.indices) {
                if (!standsOn(vessel, i, legs) || parts[i].position.y - vessel.defs[i].boundsHalfExtents.y > low + STANCE_LEVEL) continue
                val half = if (legs) 0.0 else minOf(vessel.defs[i].boundsHalfExtents.x, vessel.defs[i].boundsHalfExtents.z)
                out = maxOf(out, (parts[i].position.x - landOffset.x) * kotlin.math.cos(a) + (parts[i].position.z - landOffset.z) * kotlin.math.sin(a) + half)
            }
            arm = minOf(arm, out)
            landFootReach = maxOf(landFootReach, out)
        }
        val high = (landOffset.y - low).coerceAtLeast(0.1)
        // How hard its legs' springs hold it upright, end over end, against its own weight tipping it.
        var stiff = 0.0
        if (legs) for (i in parts.indices) if (standsOn(vessel, i, true)) {
            val x = parts[i].position.x - landOffset.x
            stiff += (vessel.defs[i].module<LandingLeg>()?.springRate ?: 0.0) * x * x
        }
        val give = if (legs) (1.0 - vessel.body.mass * g * high / stiff.coerceAtLeast(1.0)).coerceIn(0.0, 1.0) else 1.0
        return STANCE_SHARE * arm / high * give
    }

    private fun standsOn(vessel: Vessel, part: Int, legs: Boolean): Boolean =
        !vessel.isBroken(part) && (!legs || vessel.defs[part].hasModule<LandingLeg>())

    private var landFootReach = 0.0

    private fun pressureAt(vessel: Vessel, attractor: CelestialBody): Double =
        (attractor.atmosphere?.pressureRatioAt(attractor.altitudeOf(vessel.body.position)) ?: 0.0).coerceIn(0.0, 1.0)

    private val clearGround = ClearGround()

    /**
     * Picks where plane [vessel] lands: the Cape's runway if it's near and clear, or else the nearest
     * clear strip ahead long enough to stop on. With neither, it lands straight ahead and says so.
     */
    private fun chooseStrip(vessel: Vessel, attractor: CelestialBody) {
        val control = vessel.control
        // First, since it uses the same scratch as the velocity.
        val height = airClearance(vessel, attractor).coerceAtLeast(0.0)
        val rotation = attractor.rotationAt(time, scratchRotation)
        attractor.toBodyFixed(vessel.body.position, rotation, landSpotFrom)
        attractor.surfaceVelocityAt(vessel.body.position, landScratch).negateInPlace().addInPlace(vessel.body.linearVelocity)
        rotation.inverseRotate(landScratch, landScratch)
        val floats = vessel.defs.any { it.hasModule<com.rm.apogee.core.part.Buoyancy>() }
        val halfWidth = vessel.contactRadius + STRIP_MARGIN
        val stall = landing.stallSpeed(vessel, attractor)
        val length = STRIP_FLOAT + (Landing.APPROACH_MARGIN * stall).let { it * it } / (2.0 * STRIP_STOPPING)
        // The runway, near enough and nothing on it.
        if (attractor.id == SolarSystem.HOMEWORLD_ID && attractor.terrain is com.rm.apogee.core.terrain.TerrainField) {
            val pad = SolarSystem.capeDirection(0.0, 0.0)
            val eastward = Vec3(0.0, 1.0, 0.0).crossInPlace(pad).normalizeInPlace()
            val northward = pad.copy().crossInPlace(eastward).normalizeInPlace()
            val from = landSpotFrom.copy().normalizeInPlace().subInPlace(pad)
            val east = (from dot eastward) * attractor.radius
            val north = (from dot northward) * attractor.radius
            val middle = 0.5 * (com.rm.apogee.core.terrain.TerrainField.RUNWAY_WEST + com.rm.apogee.core.terrain.TerrainField.RUNWAY_EAST)
            if (kotlin.math.hypot(east - middle, north - com.rm.apogee.core.terrain.TerrainField.RUNWAY_NORTH) < RUNWAY_REACH) {
                // Into the wind if there's much along it, since a tailwind leaves it near stalling
                // and short of the runway. Otherwise from the side it's on, or the way it's going.
                val windAlong = vessel.air.wind dot eastward
                val sense = when {
                    kotlin.math.abs(windAlong) > RUNWAY_WIND -> if (windAlong > 0.0) -1.0 else 1.0
                    east > com.rm.apogee.core.terrain.TerrainField.RUNWAY_EAST -> -1.0
                    east < com.rm.apogee.core.terrain.TerrainField.RUNWAY_WEST -> 1.0
                    else -> if ((landScratch dot eastward) >= 0.0) 1.0 else -1.0
                }
                val threshold = if (sense > 0.0) com.rm.apogee.core.terrain.TerrainField.RUNWAY_WEST else com.rm.apogee.core.terrain.TerrainField.RUNWAY_EAST
                val start = SolarSystem.capeDirection(threshold, com.rm.apogee.core.terrain.TerrainField.RUNWAY_NORTH)
                val along = eastward.copy().mulInPlace(sense)
                val runwayLength = com.rm.apogee.core.terrain.TerrainField.RUNWAY_EAST - com.rm.apogee.core.terrain.TerrainField.RUNWAY_WEST
                clearGround.gather(attractor, SolarSystem.capeDirection(middle, com.rm.apogee.core.terrain.TerrainField.RUNWAY_NORTH), runwayLength / 2.0 + halfWidth, felledScatter, vesselsById.values, vessel, rotation)
                if (clearGround.stripClear(attractor, start, along, runwayLength, halfWidth, floats)) {
                    setStrip(vessel, attractor, SolarSystem.capeDirection(threshold + sense * Approach.AIM, com.rm.apogee.core.terrain.TerrainField.RUNWAY_NORTH), along, RUNWAY_FINAL)
                    control.autopilotNote = "Landing on the runway"
                    return
                }
            }
        }
        // A clear strip ahead: nearest first, turning as little as it can.
        val farthest = (height * STRIP_GLIDE).coerceIn(STRIP_NEAREST, STRIP_FARTHEST)
        val up = landSpotFrom.copy().normalizeInPlace()
        val track = landScratch.addScaledInPlace(up, -(landScratch dot up))
        if (track.length < 1.0) vessel.body.orientation.rotate(vessel.design.orientation.forward, track).let { rotation.inverseRotate(it, it); it.addScaledInPlace(up, -(it dot up)) }
        track.normalizeInPlace()
        val side = up.copy().crossInPlace(track)
        val heading = Vec3()
        val start = Vec3()
        var ahead = STRIP_NEAREST
        while (ahead <= farthest) {
            start.setTo(up).mulInPlace(attractor.radius).addScaledInPlace(track, ahead).normalizeInPlace()
            clearGround.gather(attractor, start, length + halfWidth, felledScatter, vesselsById.values, vessel, rotation)
            for (turn in STRIP_TURNS) {
                val a = Math.toRadians(turn)
                heading.setTo(track).mulInPlace(kotlin.math.cos(a)).addScaledInPlace(side, kotlin.math.sin(a))
                if (clearGround.stripClear(attractor, start, heading, length, halfWidth, floats)) {
                    val touchdown = start.copy().mulInPlace(attractor.radius).addScaledInPlace(heading, STRIP_TOUCHDOWN).normalizeInPlace()
                    setStrip(vessel, attractor, touchdown, heading, STRIP_FINAL)
                    control.autopilotNote = "Landing on clear ground"
                    return
                }
            }
            ahead += STRIP_STEP_AHEAD
        }
        control.autopilotNote = "Nowhere clear in reach: landing ahead"
    }

    /** Sets plane [vessel] to land at body-fixed [touchdown] (a direction) along level [along], joining its line [final] metres out. */
    private fun setStrip(vessel: Vessel, attractor: CelestialBody, touchdown: Vec3, along: Vec3, final: Double) {
        val ground = attractor.terrain?.let { t -> maxOf(t.elevation(touchdown), if (t.hasOcean) 0.0 else Double.NEGATIVE_INFINITY) } ?: 0.0
        vessel.landStripAt.setTo(touchdown).normalizeInPlace().mulInPlace(attractor.radius + ground)
        val up = touchdown.copy().normalizeInPlace()
        vessel.landStripAlong.setTo(along).addScaledInPlace(up, -(along dot up)).normalizeInPlace()
        vessel.landFinal = final
        vessel.landStripSet = true
    }
    private val landSpotFrom = Vec3()
    private val landSpotAt = Vec3()

    /** The drift [towardSpot] wants, and how far off level the spot is, in metres. */
    private val landDrift = Vec3()
    private val landToSpot = Vec3()

    /**
     * The level drift velocity toward [vessel]'s landing spot, into [out]: faster the further off,
     * up to what it can stop from pushing across at [across] m/s². Eased off near the ground, from
     * higher for one [slow] to turn. Zero if it hasn't picked one.
     */
    private fun towardSpot(vessel: Vessel, attractor: CelestialBody, out: Vec3, across: Double, gain: Double, slow: Boolean): Vec3 {
        out.setZero()
        landToSpot.setZero()
        if (!vessel.landSpotMoved) return out
        // None near the ground, where it has to come down straight or it tips over. Before [out] is
        // filled, as it can be the scratch this uses.
        val straight = if (slow) LAND_SPOT_STRAIGHT else LAND_SPOT_STRAIGHT * 0.5
        val share = ((clearance(vessel, attractor) - straight) / straight).coerceIn(0.0, 1.0)
        attractor.rotationAt(time, scratchRotation).rotate(vessel.control.keepPoint, out)
        out.subInPlace(vessel.body.position)
        landUp.setTo(vessel.body.position).normalizeInPlace()
        landToSpot.setTo(out.addScaledInPlace(landUp, -(out dot landUp)))
        val off = out.length
        if (off < 1e-6) return out.setZero()
        return out.mulInPlace(share * spotPace(off, across, gain) / off)
    }

    /** How fast to drift toward a spot [off] metres off, [gain] a metre, able to push across at [across] m/s². */
    private fun spotPace(off: Double, across: Double, gain: Double): Double =
        minOf(LAND_SPOT_DRIFT, gain * off, kotlin.math.sqrt(1.5 * across * off))

    /**
     * Another craft straight under [vessel], within a couple of hundred metres, whose deck it would
     * come down on, or null.
     */
    private fun craftBelow(vessel: Vessel): Vessel? {
        scratchDeckUp.setTo(vessel.body.position).normalizeInPlace()
        for (other in vesselsById.values) {
            if (other === vessel || other.referenceBodyId != vessel.referenceBodyId || walking.walkerOf(other) != null) continue
            scratchDeckPoint.setTo(other.body.position).subInPlace(vessel.body.position)
            val down = -(scratchDeckPoint dot scratchDeckUp)
            if (down < -other.contactRadius || down > CRAFT_BELOW_REACH) continue
            scratchDeckPoint.addScaledInPlace(scratchDeckUp, down)
            if (scratchDeckPoint.length > other.contactRadius) continue
            var d = 0.0
            while (d <= down + other.contactRadius) {
                scratchDeckPoint.setTo(vessel.body.position).addScaledInPlace(scratchDeckUp, -d)
                for (i in other.defs.indices) if (!other.isBroken(i) && deckProbe.inside(scratchDeckPoint, other, i)) return other
                d += DECK_PROBE_STEP * 2.0
            }
        }
        return null
    }

    /**
     * One tick of landing a plane, rotorcraft or airship in air. Null for anything else, which lands
     * on its engines.
     */
    private fun airLanding(vessel: Vessel, attractor: CelestialBody, dt: Double): Landing.Outcome? {
        if (attractor.atmosphere == null) return null
        val kind = com.rm.apogee.core.craft.CraftKind.of(vessel.design, catalog)
        return when (kind) {
            com.rm.apogee.core.craft.CraftKind.PLANE ->
                landing.plane(vessel, attractor, attractor.rotationAt(time, scratchKeeperRotation), airClearance(vessel, attractor), dt) { lowerLegs(vessel) }
            com.rm.apogee.core.craft.CraftKind.ROTORCRAFT, com.rm.apogee.core.craft.CraftKind.AIRSHIP -> {
                val means = keeper.means(vessel, attractor, false)?.takeIf { it != StationKeeping.Means.WATER } ?: return null
                landing.hover(vessel, attractor, attractor.rotationAt(time, scratchKeeperRotation), means, airClearance(vessel, attractor), dt) { lowerLegs(vessel) }
            }
            else -> null
        }
    }

    /** How far [vessel]'s lowest part is over the ground, or the sea where that's higher. */
    private fun airClearance(vessel: Vessel, attractor: CelestialBody): Double {
        val overGround = clearance(vessel, attractor)
        if (attractor.ocean == null) return overGround
        attractor.toBodyFixed(vessel.body.position, attractor.rotationAt(time), landScratch).normalizeInPlace()
        val underCentre = attractor.heightAboveTerrain(vessel.body.position, landScratch) - overGround
        return minOf(overGround, attractor.altitudeOf(vessel.body.position) - underCentre)
    }

    private val landing = Landing(keeper)

    /** Roughly how far the lowest part of [vessel] is above the ground under it, in metres. */
    private fun clearance(vessel: Vessel, attractor: CelestialBody): Double {
        attractor.toBodyFixed(vessel.body.position, attractor.rotationAt(time), landScratch).normalizeInPlace()
        val centre = attractor.heightAboveTerrain(vessel.body.position, landScratch)
        var below = 0.0
        for (i in vessel.defs.indices) {
            vessel.partOffsetWorld(i, landOffset)
            below = maxOf(below, -(landOffset dot landUp) + vessel.defs[i].boundsHalfExtents.length)
        }
        return centre - below
    }

    /** Puts the gear down, so it has something to stand on. */
    private fun lowerLegs(vessel: Vessel) {
        if (!vessel.control.gear) {
            vessel.control.gear = true
            vessel.gearRaiseArmed = false
            vessel.wake()
        }
    }

    /** The thrust the lit engines can give at the craft's air pressure, in N. Solid motors aren't counted. */
    private fun litThrustHere(vessel: Vessel, attractor: CelestialBody): Double {
        val pressure = attractor.atmosphere?.pressureRatioAt(attractor.altitudeOf(vessel.body.position)) ?: 0.0
        var total = 0.0
        for (i in vessel.activeEngines()) {
            val engine = vessel.defs[i].module<com.rm.apogee.core.part.Engine>() ?: continue
            if (engine.solid || vessel.isBroken(i) || vessel.amountInGroupOf(i, engine.propellant) <= 0.0) continue
            total += engine.thrustVacuum + (engine.thrustSeaLevel - engine.thrustVacuum) * pressure.coerceIn(0.0, 1.0)
        }
        return total
    }

    private val landVelocity = Vec3()
    private val landUp = Vec3()
    private val landSide = Vec3()
    private val landDirection = Vec3()
    private val landScratch = Vec3()
    private val landOffset = Vec3()

    /**
     * Opens [vessel]'s fairing at part [index]. The shell's two halves become craft of their own,
     * pushed out sideways one each way. The base stays on.
     */
    private fun openFairing(vessel: Vessel, index: Int) {
        val fairing = vessel.defs[index].module<com.rm.apogee.core.part.Fairing>() ?: return
        val shell = catalog[fairing.shellPart] ?: return
        val placed = vessel.design.parts[index]
        val axis = vessel.body.orientation.rotate(placed.rotation.rotate(Vec3.unitY()))
        val offset = vessel.partOffsetWorld(index, Vec3())
        val rise = vessel.defs[index].boundsHalfExtents.y + fairing.height / 2
        for (side in listOf(1.0, -1.0)) {
            val turn = if (side > 0) Quat.identity() else Quat.fromAxisAngle(Vec3.unitY(), Math.PI)
            val rotation = (vessel.body.orientation * placed.rotation * turn).normalizeInPlace()
            val out = rotation.rotate(Vec3.unitX())
            // The half's middle: half the shell's radius out and half its height up.
            val at = Vec3().setTo(offset).addScaledInPlace(axis, rise).addScaledInPlace(out, fairing.radius / 2)
            val half = Vessel(
                id = VesselId(nextVesselId++),
                design = CraftDesign(name = shell.title, parts = listOf(PlacedPart(shell.id, Vec3.zero())), catalogHash = catalog.contentHash),
                defs = listOf(shell),
                referenceBodyId = vessel.referenceBodyId,
            )
            half.recomputeMass(shiftBodyPosition = false)
            half.body.position.setTo(vessel.body.position).addInPlace(at)
            half.body.orientation.setTo(rotation)
            vessel.body.velocityAtOffset(at, half.body.linearVelocity)
            half.body.linearVelocity.addScaledInPlace(out, fairing.ejectionImpulse / shell.dryMass)
            half.body.angularVelocity.setTo(vessel.body.angularVelocity)
            vesselsById[half.id] = half
            justSeparated[pairKey(vessel.id.raw, half.id.raw)] = time + SEPARATION_GRACE
            pendingEvents.add(WorldEvent.VesselSpawned(half.id))
        }
        vessel.recomputeMass()
        pendingEvents.add(WorldEvent.VesselStructureChanged(vessel.id))
    }

    /** Whether [vessel]'s next stage lights an engine worth staging to, to keep a burn going. */
    private fun nextStageLights(vessel: Vessel): Boolean {
        val next = vessel.design.stages.getOrNull(vessel.currentStage) ?: return false
        return next.activatedParts.any { vessel.defs.getOrNull(it)?.module<com.rm.apogee.core.part.Engine>() != null }
    }

    /** The vacuum thrust of the lit engines that have propellant, in N. Solid motors aren't counted. */
    fun litThrust(vessel: Vessel): Double {
        var total = 0.0
        for (i in vessel.activeEngines()) {
            val engine = vessel.defs[i].module<com.rm.apogee.core.part.Engine>() ?: continue
            if (engine.solid || vessel.isBroken(i) || vessel.amountInGroupOf(i, engine.propellant) <= 0.0) continue
            total += engine.thrustVacuum
        }
        return total
    }

    private val power = Power(system)
    private val industry = Industry()
    private val scratchIndustry = Vec3()

    /** Bodies surveyed for ore and water, by id. They're on everyone's map. */
    val surveyed: MutableSet<String> = LinkedHashSet()

    /**
     * [dt] more of [vessel]'s survey of [attractor]. Counts with a working scanner and power in a
     * low, steep orbit clear of the ground. Done in half an orbit, lost if it leaves the orbit.
     */
    private fun survey(vessel: Vessel, attractor: CelestialBody, dt: Double) {
        if (attractor.id in surveyed || attractor.terrain == null) return
        var reach = 0.0
        for (i in vessel.defs.indices) {
            if (vessel.isBroken(i)) continue
            vessel.defs[i].module<com.rm.apogee.core.part.Scanner>()?.let { reach = maxOf(reach, it.surveyAltitude) }
        }
        val orbit = if (reach > 0.0) orbitOf(vessel) else null
        val floor = attractor.radius + maxOf(attractor.atmosphere?.height ?: 0.0, attractor.terrain.maxElevation)
        val qualifies = orbit != null && orbit.isBound && orbit.periapsis > floor &&
            orbit.apoapsis < attractor.radius * (1.0 + reach) &&
            kotlin.math.abs(orbit.angularMomentum.normalized().y) < SURVEY_TILT
        if (!qualifies || vessel.surveyBody != attractor.id) {
            vessel.surveyProgress = 0.0
            vessel.surveyBody = if (qualifies) attractor.id else ""
            if (!qualifies) return
        }
        // Out of power it just waits; the orbit's still good when the sun comes back.
        if (!vessel.powered) return
        vessel.surveyProgress += dt
        if (vessel.surveyProgress >= 0.5 * orbit!!.period) {
            surveyed.add(attractor.id)
            vessel.surveyProgress = 0.0
            pendingEvents.add(WorldEvent.Surveyed(vessel.id, attractor.id))
        }
    }

    /** How far [vessel] is through surveying the body it orbits, 0..1. 1 once it's surveyed. */
    fun surveyShare(vessel: Vessel): Double {
        val attractor = attractorFor(vessel)
        if (attractor.id in surveyed) return 1.0
        if (vessel.surveyBody != attractor.id) return 0.0
        return (vessel.surveyProgress / (0.5 * orbitOf(vessel).period)).coerceIn(0.0, 1.0)
    }

    /** How much of the sun reaches [vessel] where it is now. 0 in a shadow. */
    fun sunlight(vessel: Vessel): Double = power.sunlight(attractorFor(vessel), vessel.body.position, time)

    /** Fold-out panels out in air too thick for them get torn off. */
    private fun tearWings(vessel: Vessel, attractor: CelestialBody) {
        val atmosphere = attractor.atmosphere ?: return
        var q = -1.0
        for (i in vessel.defs.indices) {
            val panel = vessel.defs[i].module<com.rm.apogee.core.part.SolarPanel>() ?: continue
            if (!panel.deployable || vessel.isBroken(i) || vessel.legDeploy.getOrElse(i) { 0.0 } <= 0.05) continue
            if (q < 0.0) {
                val density = atmosphere.densityAt(attractor.altitudeOf(vessel.body.position))
                attractor.surfaceVelocityAt(vessel.body.position, scratchAuto).negateInPlace().addInPlace(vessel.body.linearVelocity)
                q = 0.5 * density * scratchAuto.lengthSq
            }
            if (q > panel.maxPressure && vessel.breakPart(i)) {
                pendingEvents.add(WorldEvent.PartFailed(vessel.id, i, "${vessel.defs[i].title} torn off by the air"))
            }
        }
    }

    private val scratchAuto = Vec3()
    private val scratchFacing = Vec3()

    /** Pairs of craft that have just separated, by [pairKey], and until when they ignore each other. */
    private val justSeparated = HashMap<Long, Double>()

    private fun pairKey(a: Long, b: Long): Long = if (a < b) (a shl 32) or b else (b shl 32) or a

    /** The weather over [body], or null for an airless one or a still world. */
    fun weatherFor(body: CelestialBody): Weather? {
        val config = weatherConfig ?: return null
        if (body.atmosphere == null) return null
        return weathers.getOrPut(body.id) { Weather(body, config) }
    }

    /** The quakes on [body]: its weather's, or on an airless solid world its own; null for a still world. */
    fun quakesFor(body: CelestialBody): com.rm.apogee.core.weather.Quakes? {
        weatherFor(body)?.let { return it.quakeModel }
        val config = weatherConfig ?: return null
        if (body.terrain == null) return null
        return moonquakes.getOrPut(body.id) { com.rm.apogee.core.weather.Quakes.of(body, config) }
    }

    private val moonquakes = HashMap<String, com.rm.apogee.core.weather.Quakes>()

    private val weatherRotation = Quat.identity()
    private val weatherPoint = Vec3()
    private var lightningCheckedTo = Double.NaN
    /** How far each craft's hail has been worked out, on its own clock (its bubble's, if it's in one), by id. */
    private val hailCheckedTo = HashMap<Long, Double>()
    private val strikesFound = ArrayList<Strike>()
    private val strikesSeen = HashSet<Long>()

    private val vesselsById = LinkedHashMap<VesselId, Vessel>()
    private var nextVesselId = 1L

    private val forces = Forces()
    private val stress = Stress()
    private val heat = Heat()
    private val stabilityAssist = StabilityAssist()
    internal val hydrostatics = Hydrostatics()

    init {
        forces.waterAt = { vessel, attractor, p, t -> hydrostatics.keptHeight(vessel, attractor, p, t) }
    }

    private val scatterContacts = com.rm.apogee.core.physics.ScatterContact()

    /**
     * The ground under the craft being stepped, from [contactSubsteps], and how far it can move
     * this tick. NaN if not worked out.
     */
    private var tickGroundBelow = Double.NaN
    private var tickGroundSlack = 0.0

    /**
     * Scatter knocked down (trees, shrubs, cacti), by id. Saved, sent to every client, never grows
     * back. The rest of scatter comes from the terrain.
     */
    val felledScatter: MutableSet<Long> = concurrentSetOf()

    /**
     * The craft each player last flew, by owner id. Saved, so a fresh flight clears away only that
     * one. Anything else they own is a base they left on purpose.
     */
    val lastFlown: MutableMap<String, Long> = com.rm.apogee.core.concurrentMapOf()

    /** The stripe each player picked for their crew's suits, by owner id. Saved with the world. */
    val stripes: MutableMap<String, Int> = com.rm.apogee.core.concurrentMapOf()

    /**
     * The named places under the sea each player has found, by owner, in a career or free play. A
     * career also pays for each and keeps the world firsts.
     */
    val wondersFound: MutableMap<String, MutableSet<String>> = com.rm.apogee.core.concurrentMapOf()

    /** Goes up whenever anyone finds one, so a server knows to send it. */
    @Volatile var wondersRevision = 0
        private set

    /** What [owner] has found of the named places under the sea, by id. */
    fun wondersFoundBy(owner: String): Set<String> = wondersFound[owner]?.toSet().orEmpty()

    /**
     * Checks every craft for named places it has reached: under the sea close by and nearly as
     * deep, on land close by and on or near the ground. The first time for its owner it's a find:
     * paid in a career, a banner in free play.
     */
    private fun lookForWonders() {
        for (vessel in vesselsById.values) {
            if (vessel.anchored || vessel.owner.isBlank() || vessel.owner == WORLD_OWNER) continue
            val attractor = attractorFor(vessel)
            val wonders = Wonders.byBody[attractor.id] ?: continue
            val terrain = attractor.terrain ?: continue
            val depth = if (attractor.ocean != null) depthOf(vessel) else 0.0
            attractor.rotationAt(clockOf(vessel), scratchRotation)
            val here = attractor.toBodyFixed(vessel.body.position, scratchRotation, scratchWonder).normalizeInPlace()
            // How high over the ground, for the ones on land.
            val over = if (depth > 0.0) Double.MAX_VALUE else attractor.altitudeOf(vessel.body.position) - terrain.elevation(here)
            for (wonder in wonders) {
                if (here.distanceTo(wonder.direction) * attractor.radius > wonder.reach) continue
                if (wonder.onLand) {
                    if (over > Wonders.NEAR_GROUND) continue
                } else {
                    if (depth <= WONDER_LOOK_DEPTH) continue
                    if (depth < -terrain.elevation(wonder.direction) * Wonders.DEPTH_SHARE) continue
                }
                if (!wondersFound.getOrPut(vessel.owner) { concurrentSetOf() }.add(wonder.id)) continue
                wondersRevision++
                val program = program
                if (program != null) program.found(this, vessel, wonder)
                else raise(WorldEvent.FeatEarned(vessel.owner, wonder.name, com.rm.apogee.core.career.Program.FOUND, 0, vessel.id))
            }
        }
    }

    private val scratchWonder = Vec3()
    private val contacts = GroundContact()

    private val pendingEvents = ArrayList<WorldEvent>()

    /** The time the tick in progress ends at: [time] + dt, while stepping. */
    private var tickEnd = 0.0

    /** Knocks down scatter [id] for good and tells everyone. Felling it twice does nothing. */
    fun fell(id: Long) {
        if (felledScatter.add(id)) pendingEvents.add(WorldEvent.ScatterFelled(id))
    }

    /** Craft to remove once the step finishes, since the map can't change while it's walked. */
    private val pendingDestruction = ArrayList<Pair<VesselId, String>>()

    /** Craft with a part damaged to nothing this tick, to break up at the end of it. */
    private val pendingBreakUps = LinkedHashSet<VesselId>()

    /** Why a craft in [pendingBreakUps] is breaking up, when it isn't from a blow. */
    private val breakUpCause = HashMap<VesselId, String>()

    /** Joints that let go this tick, by craft: the part below each one. */
    private val pendingDetach = HashMap<VesselId, MutableSet<Int>>()
    private val impactNormal = Vec3()

    /**
     * Small crash fragments, and when they go, so crash sites don't fill up forever. Anything with
     * controls, or heavy enough to be worth finding, never goes here.
     */
    private val fragmentExpiry = HashMap<VesselId, Double>()

    /** Tanks that went up this tick, to damage whatever is near them. */
    private class Blast(val bodyId: String, val centre: Vec3, val energy: Double, val source: VesselId)
    private val pendingBlasts = ArrayList<Blast>()

    private val craftContacts = CraftContact().also { contacts ->
        contacts.ignorePair = { a, b -> docking.capturing(a, b) || linked(a, b) }
        // Just parted, so still solid to each other, but only gently.
        contacts.gentlePair = { a, b -> justSeparated.containsKey(pairKey(a, b)) }
        // A stage let go under power can push the one above for seconds, so they stay gentle for
        // as long as they touch.
        contacts.gentleTouching = { a, b ->
            val key = pairKey(a, b)
            val until = justSeparated[key]
            if (until != null && until < time + GENTLE_HOLD) justSeparated[key] = time + GENTLE_HOLD
        }
    }

    /** Docking parts drawing each other in, and latching. */
    private val docking = com.rm.apogee.core.physics.Docking()

    /** A tow hitch coupled: two craft turning around one point. */
    class Link(val a: VesselId, val partA: Int, val b: VesselId, val partB: Int)

    /** Hitches coupled right now. */
    private val links = ArrayList<Link>()

    /** The links, for drawing and for tests. */
    val hitches: List<Link> get() = links

    /**
     * A winch line from winch [partA] on craft [a] to a hook at [hook] (in part [partB]'s own axes)
     * on craft [b], or with [b] null to the ground at body-fixed [ground] on [bodyId]. [length] is
     * how much line is out, in metres.
     */
    class Line(
        val a: VesselId,
        val partA: Int,
        val b: VesselId?,
        val partB: Int,
        val hook: Vec3,
        val ground: Vec3,
        val bodyId: String,
        var length: Double,
    ) {
        /** Winding in (1), letting out (-1), or holding (0). */
        var reel = 0
        /** Whether it's pulling right now. */
        var taut = false
    }

    /** Winch lines out right now. */
    private val lines = ArrayList<Line>()

    /** The lines, for drawing and for tests. */
    val winchLines: List<Line> get() = lines

    /** [vessel]'s line out, if it has one. */
    fun lineOf(vessel: Vessel): Line? = lines.firstOrNull { it.a == vessel.id }

    private fun linked(a: Long, b: Long) = links.any { (it.a.raw == a && it.b.raw == b) || (it.a.raw == b && it.b.raw == a) }

    /**
     * The craft [vessel]'s wheels, legs or feet might stand on this tick: those in reach round the
     * same body, less what it's docking with, coupled to or just parted from. People on foot aren't
     * decks.
     */
    private fun decksNear(vessel: Vessel): List<Vessel> {
        decksScratch.clear()
        if (vessel.defs.none { com.rm.apogee.core.physics.isFoot(it) }) return decksScratch
        val id = vessel.id.raw
        for (other in vesselsById.values) {
            if (other === vessel || other.referenceBodyId != vessel.referenceBodyId) continue
            val reach = vessel.contactRadius + other.contactRadius
            if (other.body.position.distanceTo(vessel.body.position) > reach) continue
            if (walking.walkerOf(other) != null) continue
            val otherId = other.id.raw
            if (docking.capturing(id, otherId) || linked(id, otherId) || justSeparated.containsKey(pairKey(id, otherId))) continue
            decksScratch.add(other)
        }
        return decksScratch
    }
    private val decksScratch = ArrayList<Vessel>()

    /**
     * The craft [vessel] is parked on, or null. Falls back to what's straight below its centre,
     * since nothing is standing on anything just after loading.
     */
    fun deckUnder(vessel: Vessel): Vessel? {
        vessel.standingOn?.let { return it }
        vessel.ridingOn?.let { id -> vesselsById[id]?.let { return it } }
        if (vessel.defs.none { com.rm.apogee.core.physics.isFoot(it) }) return null
        scratchDeckUp.setTo(vessel.body.position).normalizeInPlace()
        for (other in vesselsById.values) {
            if (other === vessel || other.referenceBodyId != vessel.referenceBodyId) continue
            if (other.body.position.distanceTo(vessel.body.position) > vessel.contactRadius + other.contactRadius) continue
            // Down from its centre a step at a time, as far as it reaches.
            var down = DECK_PROBE_STEP
            while (down <= vessel.contactRadius + DECK_PROBE_STEP) {
                scratchDeckPoint.setTo(vessel.body.position).addScaledInPlace(scratchDeckUp, -down)
                for (i in other.defs.indices) {
                    if (!other.isBroken(i) && deckProbe.inside(scratchDeckPoint, other, i)) return other
                }
                down += DECK_PROBE_STEP
            }
        }
        return null
    }

    private val deckProbe = com.rm.apogee.core.physics.PartVolume()
    private val scratchDeckUp = Vec3()
    private val scratchDeckPoint = Vec3()

    /** Whether craft [a] and [b] are drawing each other in to dock. */
    fun capturing(a: Long, b: Long) = docking.capturing(a, b)

    /** Vessels in step order, reused so the craft-against-craft pass can index them. */
    private val stepOrder = ArrayList<Vessel>()

    private val scratchSurfaceVelocity = Vec3()
    private val scratchRelativeVelocity = Vec3()
    private val scratchSpin = Vec3()
    private val scratch = Vec3()
    private val scratchUp = Vec3()
    private val scratchBodyFixedUp = Vec3()
    private val scratchRotation = Quat.identity()

    val vessels: Collection<Vessel> get() = vesselsById.values

    fun vessel(id: VesselId): Vessel? = vesselsById[id]

    /** Empties and returns the events raised since the last call. */
    fun drainEvents(): List<WorldEvent> {
        if (pendingEvents.isEmpty()) return emptyList()
        watchCareer(look = false)
        val copy = ArrayList<WorldEvent>(pendingEvents)
        pendingEvents.clear()
        careerSeen = 0
        return copy
    }

    // --- spawning -----------------------------------------------------------

    /**
     * Places a craft on the ground at [site], resting on its lowest part and moving with the
     * surface, not at inertial rest.
     */
    fun spawnOnSurface(
        design: CraftDesign,
        site: LaunchSite,
        pad: Int = 0,
        /** A player's launch: it stands on its landing legs if they reach the ground. See [standOnLegs]. */
        legsOut: Boolean = false,
    ): Vessel {
        val problems = design.validate(catalog)
        require(problems.isEmpty()) {
            "Cannot spawn '${design.name}': ${problems.joinToString("; ")}"
        }

        val attractor = system.body(site.bodyId)
        val vessel = Vessel(
            id = VesselId(nextVesselId++),
            design = design,
            defs = design.parts.map { catalog.require(it.partId) },
            referenceBodyId = site.bodyId,
        )

        // The site's normal is fixed to the body; its inertial direction turns with the planet.
        surfaceNormalAt(site, pad, scratchBodyFixedUp)
        attractor.rotationAt(time, scratchRotation)
        scratchRotation.rotate(scratchBodyFixedUp, scratchUp)
        val up = scratchUp
        standUpright(vessel, attractor, up)

        // On the ground, not at the datum, which could be inside a hill. At sea, on the water as it
        // is now, since the tide might be metres up or down.
        val sea = attractor.ocean?.let { attractor.radius + it.surfaceHeight(scratchBodyFixedUp, time) }
        val groundRadius = kotlin.math.max(attractor.solidRadiusInBodyFrame(scratchBodyFixedUp), sea ?: 0.0)
            .let { if (sea == null) attractor.surfaceRadiusInBodyFrame(scratchBodyFixedUp) else it }

        // On legs on land, and on a base's pad, even one afloat: a deck is something to stand on.
        if (legsOut && (sea == null || groundRadius > sea || site.onBase)) standOnLegs(vessel, up)
        else if (!legsOut && vessel.defs.any { it.hasModule<LandingLeg>() }) {
            // Set down with its legs folded: the gear's up.
            vessel.control.gear = false
            for (i in vessel.defs.indices) if (vessel.defs[i].fold != null) vessel.setLegDeploy(i, 0.0)
        }

        // Lift the craft until its lowest part just touches the ground.
        val clearance = lowestExtentAlong(vessel, up)
        vessel.body.position
            .setTo(up)
            .mulInPlace(groundRadius + clearance)
        // Rebuild now that the orientation and position are set.
        vessel.recomputeMass(shiftBodyPosition = false)
        vessel.body.position.setTo(up).mulInPlace(groundRadius + lowestExtentAlong(vessel, up))

        attractor.surfaceVelocityAt(vessel.body.position, vessel.body.linearVelocity)
        if (sea != null) floatAtDraft(vessel, attractor, up, sea)

        vesselsById[vessel.id] = vessel
        seatCrew(vessel)
        pendingEvents.add(WorldEvent.VesselSpawned(vessel.id))
        return vessel
    }

    /**
     * Sets a boat down at the draft its weight gives it, moving with the water, so it doesn't drop
     * onto a swell and swamp. If nothing floats or it's too shallow, it stands on the bottom.
     */
    private fun floatAtDraft(vessel: Vessel, attractor: CelestialBody, up: Vec3, seaRadius: Double) {
        val ocean = attractor.ocean ?: return
        var area = 0.0
        var bottom = Double.MAX_VALUE
        var deepest = 0.0
        val offset = Vec3()
        for (i in vessel.defs.indices) {
            if (vessel.defs[i].module<com.rm.apogee.core.part.Buoyancy>() == null) continue
            val box = vessel.defs[i].mesh as? com.rm.apogee.core.part.MeshSpec.Box ?: continue
            area += box.width * box.height
            vessel.partPointOffsetWorld(i, Vec3(0.0, 0.0, -0.5 * box.depth), offset)
            bottom = minOf(bottom, offset dot up)
            deepest = maxOf(deepest, box.depth)
        }
        if (area <= 0.0) return
        val draft = (vessel.body.mass / (ocean.density * area)).coerceAtMost(0.9 * deepest)
        val radius = seaRadius - draft - bottom
        // Only if that isn't below where it already stands clear of the bottom.
        if (radius > vessel.body.position.length) return
        if (radius - lowestExtentAlong(vessel, up) < attractor.solidRadiusInBodyFrame(scratchBodyFixedUp)) return
        vessel.body.position.setTo(up).mulInPlace(radius)
        attractor.surfaceVelocityAt(vessel.body.position, vessel.body.linearVelocity)
        ocean.sample(scratchBodyFixedUp, time, seaRide)
        attractor.rotationAt(time, scratchRotation)
        vessel.body.linearVelocity.addInPlace(scratchRotation.rotate(seaRide.velocity, offset))
    }

    /** Places a craft at a given state. Prediction uses it to start a replica from a snapshot. */
    fun spawnAt(
        design: CraftDesign,
        bodyId: String,
        position: Vec3,
        velocity: Vec3,
        rotation: Quat,
        angularVelocity: Vec3 = Vec3.zero(),
        /** Fill its seats with crew, except for someone climbing out, or a flag. */
        seat: Boolean = true,
    ): Vessel {
        val vessel = Vessel(
            id = VesselId(nextVesselId++),
            design = design,
            defs = design.parts.map { catalog.require(it.partId) },
            referenceBodyId = bodyId,
        )
        vessel.body.position.setTo(position)
        vessel.body.linearVelocity.setTo(velocity)
        vessel.body.orientation.setTo(rotation)
        vessel.body.angularVelocity.setTo(angularVelocity)
        vessel.recomputeMass(shiftBodyPosition = false)
        vesselsById[vessel.id] = vessel
        if (seat) seatCrew(vessel)
        pendingEvents.add(WorldEvent.VesselSpawned(vessel.id))
        return vessel
    }

    /** Places a craft straight into orbit. Used by tests and debug tools. */
    fun spawnInOrbit(design: CraftDesign, bodyId: String, orbit: Orbit): Vessel {
        val problems = design.validate(catalog)
        require(problems.isEmpty()) {
            "Cannot spawn '${design.name}': ${problems.joinToString("; ")}"
        }
        val vessel = Vessel(
            id = VesselId(nextVesselId++),
            design = design,
            defs = design.parts.map { catalog.require(it.partId) },
            referenceBodyId = bodyId,
        )
        vessel.body.position.setTo(orbit.position)
        vessel.body.linearVelocity.setTo(orbit.velocity)
        quatFromTo(Vec3.unitY(), orbit.position.normalized(), vessel.body.orientation)
        vesselsById[vessel.id] = vessel
        seatCrew(vessel)
        pendingEvents.add(WorldEvent.VesselSpawned(vessel.id))
        return vessel
    }

    /**
     * Turns a craft so the design's [CraftOrientation.up] points at the sky. A vertical craft keeps
     * the roll the shortest turn leaves it. Anything that goes along the ground also faces east, the
     * way the surface carries it.
     */
    private fun standUpright(vessel: Vessel, attractor: CelestialBody, up: Vec3) {
        val orientation = vessel.design.orientation
        val rotation = vessel.body.orientation
        quatFromTo(orientation.up, up, rotation)

        // Anything with wheels, or built lying down, faces east along the runway. A rocket or
        // lander has no front, so it keeps the turn.
        if (orientation == CraftOrientation.VERTICAL &&
            vessel.defs.none { it.module<com.rm.apogee.core.part.Wheel>() != null }
        ) return

        // East is the way the surface moves. At a pole any heading will do.
        val east = attractor.surfaceVelocityAt(up, Vec3())
        east.addScaledInPlace(up, -(east dot up))
        if (east.lengthSq < 1e-12) return
        east.normalizeInPlace()

        // Swing the level nose around the vertical until it faces east.
        val nose = rotation.rotate(orientation.forward, Vec3())
        val heading = if ((nose dot east) < -0.999999) {
            Quat.fromAxisAngle(up, Math.PI)
        } else {
            quatFromTo(nose, east)
        }
        rotation.setTo(heading * rotation)
    }

    /**
     * The surface normal at a launch site's [pad]. Pads are spread east-west so players don't spawn
     * inside each other.
     */
    private fun surfaceNormalAt(site: LaunchSite, pad: Int, out: Vec3): Vec3 {
        val attractor = system.body(site.bodyId)
        // Alternate sides so the first few pads stay near the middle.
        val slot = if (pad % 2 == 0) pad / 2 else -(pad + 1) / 2
        val longitude = site.longitude + slot * PAD_SPACING_METRES / attractor.radius

        val cosLat = kotlin.math.cos(site.latitude)
        return out.setTo(
            cosLat * kotlin.math.cos(longitude),
            kotlin.math.sin(site.latitude),
            cosLat * kotlin.math.sin(longitude),
        ).normalizeInPlace()
    }

    /**
     * A player's launch stands on its landing legs if any of their feet reach the bottom, with the
     * gear down; a lander high up a stack starts with its gear up.
     */
    private fun standOnLegs(vessel: Vessel, up: Vec3) {
        val legs = vessel.defs.indices.filter { vessel.defs[it].hasModule<LandingLeg>() }
        if (legs.isEmpty()) return
        val gear = vessel.defs.indices.filter { vessel.defs[it].fold != null }
        for (i in gear) vessel.setLegDeploy(i, 0.0)
        val folded = lowestExtentAlong(vessel, up)
        for (i in gear) vessel.setLegDeploy(i, 1.0)
        val out = lowestExtentAlong(vessel, up)
        val offset = Vec3()
        val stands = legs.any { i ->
            var reach = Double.MAX_VALUE
            for (p in vessel.defs[i].contactPoints.indices) reach = minOf(reach, vessel.contactOffsetWorld(i, p, offset) dot up)
            out > folded + LEGS_REACH && -reach > out - LEGS_REACH
        }
        // Legs that don't fold always reach, so they stand it whatever.
        val fixed = legs.any { (vessel.defs[it].fold?.stowedAngle ?: 0.0) == 0.0 }
        vessel.control.gear = stands || fixed
        if (!vessel.control.gear) for (i in gear) vessel.setLegDeploy(i, 0.0)
    }

    /**
     * How far the craft's centre of mass has to sit above the surface. Uses the same contact points
     * as the collision resolver, so a craft spawns neither hovering nor sunk.
     */
    private fun lowestExtentAlong(vessel: Vessel, up: Vec3): Double {
        var deepest = 0.0
        val offset = Vec3()
        for (i in vessel.defs.indices) {
            for (p in vessel.defs[i].contactPoints.indices) {
                vessel.contactOffsetWorld(i, p, offset)
                val along = offset dot up
                if (along < deepest) deepest = along
            }
        }
        return -deepest
    }

    /**
     * Stands [vessel] on the ground below it as posed now: lifted or lowered until its lowest
     * contact touches, moving with the surface, not turning. For setting a craft down after a shape
     * change, like deploying its legs.
     */
    fun setDown(vessel: Vessel) {
        val attractor = system.body(vessel.referenceBodyId)
        val up = Vec3().setTo(vessel.body.position).normalizeInPlace()
        attractor.rotationAt(time, scratchRotation)
        val bodyFixed = attractor.toBodyFixed(up, scratchRotation)
        val ground = attractor.surfaceRadiusInBodyFrame(bodyFixed)
        vessel.body.position.setTo(up).mulInPlace(ground + lowestExtentAlong(vessel, up))
        attractor.surfaceVelocityAt(vessel.body.position, vessel.body.linearVelocity)
        vessel.body.angularVelocity.setTo(Vec3.zero())
    }

    /**
     * Sets every craft resting on the ground (barely moving and low) back onto it after loading
     * onto different terrain. It keeps its orientation and is lifted or lowered until its lowest
     * contact touches. Generation-9/10 craft parked on vanished Terra land move to nearby dry ground.
     * Craft in flight, in orbit or afloat are left alone.
     *
     * @return how many craft were moved.
     */
    private fun reseatOnNewTerrain(fromGeneration: Int): Int {
        var moved = 0
        val up = Vec3()
        val bodyFixed = Vec3()
        val surface = Vec3()
        val rotation = Quat.identity()
        for (vessel in vesselsById.values) {
            val attractor = system.body(vessel.referenceBodyId)
            val terrain = attractor.terrain ?: continue
            attractor.surfaceVelocityAt(vessel.body.position, surface)
            val relative = Vec3().setTo(vessel.body.linearVelocity).subInPlace(surface).length
            if (relative > RESEAT_MAX_SPEED) continue
            val altitude = attractor.altitudeOf(vessel.body.position)
            if (altitude > terrain.maxElevation + RESEAT_MAX_HEIGHT) continue

            up.setTo(vessel.body.position).normalizeInPlace()
            attractor.rotationAt(time, rotation)
            attractor.toBodyFixed(up, rotation, bodyFixed)
            if (fromGeneration == 11 && terrain is TerrainField && terrain.profile == TerrainField.Profile.TERRA &&
                !terrain.isOcean(bodyFixed) && altitude in -20.0..30.0 && terrain.previousElevation(bodyFixed, 11) < -3.0) {
                val water = terrain.nearbyWater(bodyFixed, maxOf(5.0, -altitude + lowestExtentAlong(vessel, up) + 2.0))
                if (water != null) {
                    bodyFixed.setTo(water)
                    val newUp = rotation.rotate(bodyFixed)
                    vessel.body.orientation.setTo(quatFromTo(up, newUp) * vessel.body.orientation)
                    up.setTo(newUp)
                    vessel.body.position.setTo(up).mulInPlace(attractor.radius + altitude)
                    attractor.surfaceVelocityAt(vessel.body.position, vessel.body.linearVelocity)
                    vessel.body.angularVelocity.setTo(Vec3.zero())
                    moved++
                    continue
                }
            }
            if (terrain.isOcean(bodyFixed)) {
                if (fromGeneration !in 9..11 || terrain !is TerrainField || terrain.profile != TerrainField.Profile.TERRA) continue
                val oldGround = terrain.previousElevation(bodyFixed, fromGeneration)
                val clearance = altitude - lowestExtentAlong(vessel, up) - oldGround
                // Floating, submerged and airborne craft stay where their save put them.
                if (oldGround <= 0.0 || kotlin.math.abs(clearance) > 20.0) continue
                bodyFixed.setTo(terrain.nearbyLand(bodyFixed))
                val newUp = rotation.rotate(bodyFixed)
                val turn = quatFromTo(up, newUp)
                vessel.body.orientation.setTo(turn * vessel.body.orientation)
                up.setTo(newUp)
            }
            val ground = attractor.surfaceRadiusInBodyFrame(bodyFixed)

            vessel.body.position.setTo(up).mulInPlace(ground + lowestExtentAlong(vessel, up) + 0.05)
            attractor.surfaceVelocityAt(vessel.body.position, vessel.body.linearVelocity)
            vessel.body.angularVelocity.setTo(Vec3.zero())
            moved++
        }
        return moved
    }

    // --- commands -----------------------------------------------------------

    fun apply(command: Command) {
        when (command) {
            // Each wakes its target first: a command means someone is paying attention to it.
            is Command.SetThrottle ->
                heard(command.vessel)?.control?.throttle = command.throttle

            is Command.SetAttitude -> heard(command.vessel)?.control?.let {
                it.pitch = command.pitch
                it.yaw = command.yaw
                it.roll = command.roll
            }

            is Command.SetSas ->
                heard(command.vessel)?.control?.sasEnabled = command.enabled

            is Command.SetSasMode -> heard(command.vessel)?.let {
                it.control.sasMode = command.mode
                // A new mode starts a new hold from where the craft is.
                it.assistHolding = false
            }

            is Command.SetNavFrame -> waken(command.vessel)?.control?.navFrame = command.frame

            is Command.SetTarget -> waken(command.vessel)?.control?.let {
                it.target = if (command.target == command.vessel) -1L else command.target
                it.targetBody = if (command.body in system.bodies || Wonders.targeted(command.body) != null) command.body else ""
            }

            is Command.PlanBurns -> heard(command.vessel)?.let { vessel ->
                vessel.plannedBurns.clear()
                vessel.plannedBurns.addAll(command.burns.filter { it.time.isFinite() && it.deltaV.isFinite() }.sortedBy { it.time }.take(Burns.MOST))
                vessel.resetBurn()
                vessel.burnDuration = if (vessel.plannedBurns.isEmpty()) 0.0 else Burns.duration(vessel, vessel.plannedBurns.first().deltaV)
                pendingEvents.add(WorldEvent.VesselStructureChanged(vessel.id))
            }

            is Command.SetAutopilot -> heard(command.vessel)?.let { vessel ->
                val solid = solidNote(vessel)
                val allowed = mayAutopilot(vessel) && solid == null
                vessel.control.autoBurn = command.autoBurn && allowed
                vessel.control.autoLand = command.autoLand && allowed
                vessel.landBraking = false
                vessel.landStarted = false
                vessel.control.autopilotNote = if ((command.autoBurn || command.autoLand) && !allowed) solid ?: "Autopilot not available" else ""
                if (!command.autoBurn && !command.autoLand) vessel.control.throttle = 0.0
            }

            is Command.SetBrakes ->
                heard(command.vessel)?.control?.brakes = command.engaged
            is Command.SetReverse ->
                heard(command.vessel)?.control?.reverse = command.engaged
            is Command.SetFlaps ->
                heard(command.vessel)?.control?.flaps = command.down
            is Command.SetCruise -> heard(command.vessel)?.let { setCruise(it, command.on) }
            is Command.ToggleGroup -> heard(command.vessel)?.let { toggleGroup(it, command.group) }
            is Command.SetLights -> heard(command.vessel)?.control?.lights = command.mode
            is Command.Hook -> heard(command.vessel)?.let { hook(it) }
            is Command.Reel -> heard(command.vessel)?.let { vessel ->
                lineOf(vessel)?.reel = command.mode.coerceIn(-1, 1)
                vessel.wake()
            }
            is Command.ReleaseLine -> heard(command.vessel)?.let { releaseLine(it) }
            is Command.Deploy ->
                heard(command.vessel)?.control?.deployed = command.deployed
            is Command.SetGear -> heard(command.vessel)?.let {
                it.wake()
                it.control.gear = command.down
                // The player's say goes: no raising it again by itself until it next touches down.
                it.gearRaiseArmed = false
            }
            is Command.SetBallast -> heard(command.vessel)?.let {
                it.wake()
                it.control.ballast = command.mode.coerceIn(-1, 1)
                it.control.holdDepth = false
                it.control.keeping = false
            }

            is Command.HoldDepth -> heard(command.vessel)?.let {
                it.wake()
                it.control.holdDepth = command.on
                it.control.ballast = 0
                it.control.keeping = false
                // Aloft it holds a height instead, kept as a depth below the datum.
                if (command.on) it.control.holdDepthAt = if (gasCraft(it)) -attractorFor(it).altitudeOf(it.body.position) else depthOf(it)
                it.heightIntegral = 0.0
            }

            is Command.SetStationKeep -> heard(command.vessel)?.let { setStationKeep(it, command.on) }

            is Command.SetIndustry -> heard(command.vessel)?.let {
                settlePower(it)
                it.control.drilling = command.drilling
                it.control.refining = command.refining
                if (!command.drilling) it.drillState = DrillState.OFF
                // A founded base never steps its pose, so its drills are set fully down or up at once.
                if (it.anchored) for (i in it.defs.indices) {
                    if (it.defs[i].module<com.rm.apogee.core.part.Drill>() != null) it.setLegDeploy(i, if (unfolded(it, i)) 1.0 else 0.0)
                }
            }
            is Command.Eva -> eva(command.vessel, command.crew)
            is Command.Board -> boardCraft(command.vessel, command.target)
            is Command.TransferCrew -> transferCrew(command.vessel, command.crew, command.part)
            is Command.Jump -> heard(command.vessel)?.let { jump(it) }
            is Command.Grab -> heard(command.vessel)?.let { grab(it, command.on) }
            is Command.PlantFlag -> heard(command.vessel)?.let { plantFlag(it) }
            is Command.ClimbOut -> heard(command.vessel)?.let { climbOut(it) }
            is Command.RightCraft -> heard(command.vessel)?.let { startRighting(it) }
            is Command.Unload -> if (command.active) unloading.add(VesselId(command.vessel)) else unloading.remove(VesselId(command.vessel))

            is Command.SetTranslation -> heard(command.vessel)?.control?.let {
                it.translateX = command.x
                it.translateY = command.y
                it.translateZ = command.z
            }

            is Command.SetRcs ->
                heard(command.vessel)?.control?.rcsEnabled = command.enabled

            is Command.Stage -> heard(command.vessel)?.let { stage(it) }

            // The server's job, since it decides who owns and flies the result. Getting here means
            // nobody claimed it.
            is Command.SpawnCraft -> spawnFor(command, owner = "")

            is Command.Join -> waken(command.vessel)?.let { joinToNeighbour(it) }
            is Command.Anchor -> vesselsById[VesselId(command.vessel)]?.let { if (command.anchored) anchor(it) else unanchor(it) }
            is Command.Refuel -> if (command.active) refuelling.add(VesselId(command.vessel)) else refuelling.remove(VesselId(command.vessel))
            is Command.Undock -> heard(command.vessel)?.let { undock(it, command.part) }
            is Command.SetDockPilot -> Unit // the server's job: who can fly what

            // The server's job: it owns who's flying what. Getting here means nobody was listening.
            is Command.SwitchVessel -> waken(command.vessel)

            is Command.Chat -> Unit // handled above the world
            is Command.SetWarp -> Unit // the server's clock, not the world's
            is Command.WarpTo -> Unit
            is Command.AnswerWarp -> Unit
            is Command.Kick -> Unit
            is Command.RemoveVessel -> destroy(VesselId(command.vessel), REMOVED_REASON)
            // Whose insight it is, is the server's call. See [unlock].
            is Command.Unlock -> Unit
        }
    }

    /**
     * Fires the next stage and splits the craft at any decoupler in it. The tree below each
     * decoupler becomes a new vessel with its motion plus a separation push. Parts are welded, so
     * there are no joints to release.
     */
    fun stage(vessel: Vessel) {
        val activated = vessel.activateNextStage()
        if (activated.isEmpty()) return
        pendingEvents.add(WorldEvent.Staged(vessel.id, vessel.currentStage))
        // Fairings open: the shell comes off in halves and the ring stays.
        for (index in activated) if (vessel.defs.getOrNull(index)?.module<com.rm.apogee.core.part.Fairing>() != null) openFairing(vessel, index)

        // Every decoupler in the stage, like four radial boosters. Each split renumbers the craft
        // that keeps flying, so the rest are followed through it.
        var pending = activated.filter { index -> vessel.defs.getOrNull(index)?.module<Decoupler>() != null }
        while (pending.isNotEmpty()) {
            val kept = splitAt(vessel, pending.first()) ?: break
            pending = pending.drop(1).mapNotNull { old -> kept.indexOf(old).takeIf { it >= 0 } }
        }
    }

    /**
     * Welds [vessel] to the nearest craft it's touching, where they stand: the reverse of
     * [splitAt], and how bases get built. It merges part trees, so nothing else needs to know.
     *
     * @return the merged vessel, or null if there was nothing to join to.
     */
    fun joinToNeighbour(vessel: Vessel): Vessel? {
        val partner = nearestJoinable(vessel) ?: return null
        return join(vessel, partner)
    }

    /** The closest craft touching [vessel] and near enough to rest against. */
    private fun nearestJoinable(vessel: Vessel): Vessel? {
        var best: Vessel? = null
        var bestDistance = Double.MAX_VALUE
        for (other in vesselsById.values) {
            if (other.id == vessel.id) continue
            if (other.referenceBodyId != vessel.referenceBodyId) continue
            // The Cape's own buildings aren't anyone's to weld to.
            if (other.owner == WORLD_OWNER || vessel.owner == WORLD_OWNER) continue
            // Two halves that just parted, or one still pushing the other.
            if (justSeparated.containsKey(pairKey(vessel.id.raw, other.id.raw))) continue
            // A deck and what's standing on it, a plane on a carrier or a buggy on a barge.
            if (onDeckOf(vessel, other) || onDeckOf(other, vessel)) continue

            scratch.setTo(vessel.body.position).subInPlace(other.body.position)
            val distance = scratch.length
            if (distance > vessel.contactRadius + other.contactRadius) continue

            // Only things it's resting against, not something flying past.
            scratch.setTo(vessel.body.linearVelocity).subInPlace(other.body.linearVelocity)
            if (scratch.length > JOIN_MAX_CLOSING_SPEED) continue

            if (distance < bestDistance) {
                bestDistance = distance
                best = other
            }
        }
        return best
    }

    /** Whether [rider] is standing on [deck], or asleep on it. */
    private fun onDeckOf(rider: Vessel, deck: Vessel): Boolean =
        rider.standingOn === deck || rider.ridingOn == deck.id

    /**
     * Merges [absorbed] into [keeper], keeping momentum, and removes it. [absorbed]'s parts are
     * re-expressed in [keeper]'s design space so each stays where it is in the world.
     */
    fun join(keeper: Vessel, absorbed: Vessel, dock: DockJoin? = null): Vessel? {
        if (keeper.id == absorbed.id) return null
        if (keeper.referenceBodyId != absorbed.referenceBodyId) return null
        // A founded base always does the absorbing, so it stays where it's founded.
        if (absorbed.anchored && !keeper.anchored) {
            return join(absorbed, keeper, dock?.let { DockJoin(it.absorbedPart, it.keeperPart) })
        }

        val massKeeper = keeper.body.mass
        val massAbsorbed = absorbed.body.mass
        val total = massKeeper + massAbsorbed
        if (total <= 0.0) return null

        // Momentum, captured before either structure is touched.
        val centreKeeper = keeper.body.position.copy()
        val centreAbsorbed = absorbed.body.position.copy()
        val combinedCentre = Vec3(
            (centreKeeper.x * massKeeper + centreAbsorbed.x * massAbsorbed) / total,
            (centreKeeper.y * massKeeper + centreAbsorbed.y * massAbsorbed) / total,
            (centreKeeper.z * massKeeper + centreAbsorbed.z * massAbsorbed) / total,
        )
        val velocity = Vec3(
            (keeper.body.linearVelocity.x * massKeeper +
                absorbed.body.linearVelocity.x * massAbsorbed) / total,
            (keeper.body.linearVelocity.y * massKeeper +
                absorbed.body.linearVelocity.y * massAbsorbed) / total,
            (keeper.body.linearVelocity.z * massKeeper +
                absorbed.body.linearVelocity.z * massAbsorbed) / total,
        )
        val angularMomentum = angularMomentumAbout(keeper, combinedCentre, velocity)
            .addInPlace(angularMomentumAbout(absorbed, combinedCentre, velocity))

        val merged = mergeDesigns(keeper, absorbed, dock) ?: return null
        val mergedDefs = merged.parts.map { catalog.require(it.partId) }
        // Whatever is timed on the other, onto the keeper's clock.
        val joinShift = clockOf(keeper) - clockOf(absorbed)
        if (keeper.anchored && restsOnWorld(keeper)) {
            program?.dockedDown(this, absorbed, keeper)
            if (logging) logbooks.dockedDown(this, absorbed, keeper)
        }
        keeper.absorb(merged, mergedDefs, absorbed)

        keeper.body.position.setTo(combinedCentre)
        keeper.body.linearVelocity.setTo(velocity)
        val inverseInertiaWorld = com.rm.apogee.core.math.Mat3()
            .setRotated(keeper.body.inverseInertiaLocal, keeper.body.orientation)
        inverseInertiaWorld.transform(angularMomentum, keeper.body.angularVelocity)

        vesselsById.remove(absorbed.id)
        docking.forget(absorbed.id.raw)
        docking.forget(keeper.id.raw)
        links.removeAll { it.a == absorbed.id || it.b == absorbed.id }
        pendingEvents.add(WorldEvent.VesselDestroyed(absorbed.id, if (dock != null) "docked to ${keeper.name}" else "joined to ${keeper.name}"))
        pendingEvents.add(WorldEvent.VesselStructureChanged(keeper.id))
        reseat(keeper)
        program?.joined(this, keeper, absorbed)
        logbooks.retime(absorbed, joinShift)
        logbooks.joined(keeper, absorbed, joinShift)
        return keeper
    }

    // --- anchoring ------------------------------------------------------------

    /**
     * Founds [vessel] where it rests: pinned, never woken, unmoved by anything that hits it, though
     * its parts still break. Needs a working [com.rm.apogee.core.part.Foundation] and to be still.
     * Returns false, changing nothing, if it can't.
     */
    fun anchor(vessel: Vessel): Boolean {
        if (vessel.anchored) return true
        if (!canAnchor(vessel)) return false
        val attractor = attractorFor(vessel)
        attractor.rotationAt(tickEnd, anchorRotation)
        // On the ground it's levelled on its feet first. Afloat or aloft it's pinned as it floats.
        if (!floatingFoundable(vessel) && !level(vessel, attractor)) return false
        // Not a base on the sea floor, which is in the water too.
        val onSea = !vessel.touchingGround && !vessel.submerged && (if (vessel.dormant) vessel.afloat else vessel.buoyed)
        vessel.anchor(anchorRotation)
        // A base's lights come on by themselves after dark.
        vessel.control.lights = com.rm.apogee.core.part.LightMode.AUTO
        // Founded on the sea, it rides the swell.
        if (onSea) settleAfloat(vessel, attractor)
        vessel.powerSettledAt = tickEnd
        attractor.surfaceVelocityAt(vessel.body.position, vessel.body.linearVelocity)
        attractor.angularVelocity(vessel.body.angularVelocity)
        pendingEvents.add(WorldEvent.VesselStructureChanged(vessel.id))
        program?.founded(this, vessel)
        return true
    }

    /**
     * Whether [vessel] floats on its own and is still enough to be founded there: afloat on the sea,
     * or aloft on its gas cells or keeper core.
     */
    private fun floatingFoundable(vessel: Vessel): Boolean {
        // Not hanging underwater either, where nothing would hold its depth.
        if (vessel.touchingGround || vessel.submerged) return false
        val afloat = if (vessel.dormant) vessel.afloat else vessel.buoyed
        val aloft = !afloat && !vessel.dormant && (liftShare(vessel) >= FLOATS_ALONE || vessel.control.keeping)
        if (!afloat && !aloft) return false
        if (vessel.dormant) return true
        attractorFor(vessel).surfaceVelocityAt(vessel.body.position, scratch).subInPlace(vessel.body.linearVelocity)
        if (!afloat) return scratch.length < FLOAT_FOUND_SPEED
        // Afloat, only its drift counts, not its heave and sway.
        val up = vessel.body.position.normalized()
        scratch.addScaledInPlace(up, -(scratch dot up))
        return scratch.length < FLOAT_FOUND_DRIFT
    }

    /** Whether [vessel] could be founded where it is now. See [anchor]. */
    fun canAnchor(vessel: Vessel): Boolean {
        if (vessel.anchored) return false
        val footed = vessel.defs.indices.any { vessel.defs[it].module<com.rm.apogee.core.part.Foundation>() != null && !vessel.isBroken(it) }
        if (!footed) return false
        // A platform floating on its own, on the sea or in the sky.
        if (floatingFoundable(vessel)) return true
        if (vessel.dormant) { if (vessel.afloat) return false }
        else {
            // Underwater a base's feet only touch now and then, so still with its feet down is
            // enough.
            if (!vessel.touchingGround && !vessel.submerged) return false
            attractorFor(vessel).surfaceVelocityAt(vessel.body.position, scratch)
            if (scratch.subInPlace(vessel.body.linearVelocity).length >= ANCHOR_MAX_SPEED) return false
        }
        // Standing on its own feet, not still on the flatbed that brought it.
        return lowestFoot(vessel) <= FOOT_ON_GROUND
    }

    /** How far the lowest foot of [vessel]'s working foundations is above the ground, in metres. */
    private fun lowestFoot(vessel: Vessel): Double {
        val attractor = attractorFor(vessel)
        attractor.rotationAt(tickEnd, anchorRotation)
        var lowest = Double.MAX_VALUE
        val point = Vec3()
        val direction = Vec3()
        for (i in vessel.defs.indices) {
            val def = vessel.defs[i]
            if (def.module<com.rm.apogee.core.part.Foundation>() == null || vessel.isBroken(i)) continue
            val bottom = def.contactPoints.minOfOrNull { it.y } ?: continue
            for (p in def.contactPoints.indices) {
                if (def.contactPoints[p].y > bottom + 1e-6) continue
                vessel.contactPointWorld(i, p, point)
                attractor.toBodyFixed(point, anchorRotation, direction).normalizeInPlace()
                lowest = minOf(lowest, point.length - attractor.solidRadiusInBodyFrame(direction))
            }
        }
        return lowest
    }

    /**
     * Stands [vessel] level on its foundations before it's founded: turned upright about its centre
     * (up to their steepest slope) and set down on its lowest foot, the rest reaching down within
     * their travel. Returns false, leaving it as it was, if the ground is too steep or uneven.
     */
    private fun level(vessel: Vessel, attractor: CelestialBody): Boolean {
        val body = vessel.body
        var maxSlope = Double.MAX_VALUE
        var travel = Double.MAX_VALUE
        for (i in vessel.defs.indices) {
            val f = vessel.defs[i].module<com.rm.apogee.core.part.Foundation>() ?: continue
            if (vessel.isBroken(i)) continue
            maxSlope = minOf(maxSlope, f.maxSlope)
            travel = minOf(travel, f.travel)
        }
        if (maxSlope == Double.MAX_VALUE) return false

        val up = Vec3().setTo(body.position).normalizeInPlace()
        val craftUp = body.orientation.rotate(vessel.design.orientation.up, Vec3())
        val tilt = Math.toDegrees(kotlin.math.acos((craftUp dot up).coerceIn(-1.0, 1.0)))
        if (tilt > maxSlope) return false
        val oldOrientation = body.orientation.copy()
        val oldPosition = body.position.copy()
        body.orientation.setTo(com.rm.apogee.core.math.quatFromTo(craftUp, up) * body.orientation).normalizeInPlace()

        // Each foot: the lowest points of each foundation, and the ground under it.
        var lowest = Double.MAX_VALUE
        var highest = -Double.MAX_VALUE
        val point = Vec3()
        val direction = Vec3()
        for (i in vessel.defs.indices) {
            val def = vessel.defs[i]
            if (def.module<com.rm.apogee.core.part.Foundation>() == null || vessel.isBroken(i)) continue
            val bottom = def.contactPoints.minOfOrNull { it.y } ?: continue
            for (p in def.contactPoints.indices) {
                if (def.contactPoints[p].y > bottom + 1e-6) continue
                vessel.contactPointWorld(i, p, point)
                attractor.toBodyFixed(point, anchorRotation, direction).normalizeInPlace()
                val clearance = point.length - attractor.solidRadiusInBodyFrame(direction)
                lowest = minOf(lowest, clearance)
                highest = maxOf(highest, clearance)
            }
        }
        if (lowest == Double.MAX_VALUE || highest - lowest > travel) {
            body.orientation.setTo(oldOrientation)
            body.position.setTo(oldPosition)
            return false
        }
        // Down (or up) until the lowest foot meets the ground.
        body.position.addScaledInPlace(up, -lowest)
        return true
    }

    // --- refuelling ----------------------------------------------------------------

    /** Craft being filled from a base, by id. */
    private val refuelling = LinkedHashSet<VesselId>()

    /** Whether [vessel] is being filled from a base right now. */
    fun isRefuelling(vessel: VesselId): Boolean = vessel in refuelling

    /** Craft emptying their ore and water into a base, or the craft docked to them, by id. */
    private val unloading = LinkedHashSet<VesselId>()

    /** Whether [vessel] is unloading right now. */
    fun isUnloading(vessel: VesselId): Boolean = vessel in unloading

    /** Whether [craft] has ore or water to unload, and somewhere with room for it. */
    fun canUnload(craft: Vessel): Boolean {
        val service = serviceFor(craft) ?: return false
        return UNLOAD_TYPES.any { service.craft.amountIn(service.into, it) > 1e-6 && service.base.roomIn(service.from, it) > 1e-6 }
    }

    /**
     * Where a craft gets filled from: the [base], its parts that give, and the [craft] parts that
     * take.
     */
    class Service(val base: Vessel, val from: List<Int>, val craft: Vessel, val into: List<Int>)

    /**
     * What [craft] could be filled from now: the base whose pad it stands on, or, docked to a base
     * (so one craft with it), the rest of that base. Null if neither.
     */
    fun serviceFor(craft: Vessel): Service? {
        // Docked: what came is whatever hangs from each ring that docked on.
        val docked = LinkedHashSet<Int>()
        for (i in craft.design.parts.indices) {
            if (craft.design.parts[i].dockedFrom != null) docked.addAll(craft.design.subtreeOf(i))
        }
        if (craft.anchored) {
            if (docked.isEmpty()) return null
            return Service(craft, craft.defs.indices.filter { it !in docked }, craft, docked.toList())
        }
        // Docked in flight: the craft that stayed fills from, or empties into, what docked onto it.
        if (docked.isNotEmpty()) return Service(craft, docked.toList(), craft, craft.defs.indices.filter { it !in docked })
        val up = Vec3()
        val offset = Vec3()
        for (base in vesselsById.values) {
            if (!base.anchored || base.referenceBodyId != craft.referenceBodyId) continue
            scratch.setTo(base.body.position).subInPlace(craft.body.position)
            val reach = base.contactRadius + craft.contactRadius
            if (scratch.lengthSq > reach * reach) continue
            for (i in base.defs.indices) {
                val pad = base.defs[i]
                if (pad.module<com.rm.apogee.core.part.LaunchPad>() == null || base.isBroken(i)) continue
                val centre = base.partPositionWorld(i, Vec3())
                base.design.parts[i].rotation.rotate(Vec3.unitY(), up)
                base.body.orientation.rotate(up, up)
                val top = pad.boundsHalfExtents.y
                offset.setTo(craft.body.position).subInPlace(centre)
                val height = offset dot up
                offset.addScaledInPlace(up, -height)
                // Over the deck and standing on it, with its lowest point near the top.
                if (offset.length > pad.boundsHalfExtents.x) continue
                if (height - lowestExtentAlong(craft, up) - top > PAD_SERVICE_HEIGHT) continue
                return Service(base, base.defs.indices.toList(), craft, craft.defs.indices.toList())
            }
        }
        return null
    }

    /**
     * Whether [craft] could be filled from a base now: on or docked to one, with room for something
     * it has.
     */
    fun canRefuel(craft: Vessel): Boolean {
        val service = serviceFor(craft) ?: return false
        val endless = service.base.owner == WORLD_OWNER
        return REFUEL_TYPES.any { type ->
            room(service, type) > 1e-6 && (endless || service.base.amountIn(service.from, type) > 1e-6)
        }
    }

    /**
     * Room for [type] in what [service] fills. None for charge within a trickle of full, since the
     * craft draws it as fast as it's topped up and it would never finish.
     */
    private fun room(service: Service, type: com.rm.apogee.core.part.ResourceType): Double {
        val room = service.craft.roomIn(service.into, type)
        return if (type == com.rm.apogee.core.part.ResourceType.ELECTRIC_CHARGE && room < CHARGE_TOPPED) 0.0 else room
    }

    private fun stepUnloading(dt: Double) {
        if (unloading.isEmpty()) return
        val iterator = unloading.iterator()
        while (iterator.hasNext()) {
            val id = iterator.next()
            val craft = vesselsById[id]
            val service = craft?.let { serviceFor(it) }
            val stop = when {
                craft == null -> null
                service == null -> "nothing to unload into here"
                else -> pump(service, dt, unload = true)
            }
            if (craft == null || stop != null) {
                iterator.remove()
                if (craft != null) pendingEvents.add(WorldEvent.RefuelStopped(id, stop!!))
            }
        }
    }

    private fun stepRefuelling(dt: Double) {
        if (refuelling.isEmpty()) return
        val iterator = refuelling.iterator()
        while (iterator.hasNext()) {
            val id = iterator.next()
            val craft = vesselsById[id]
            val service = craft?.let { serviceFor(it) }
            val stop = when {
                craft == null -> null
                service == null -> "nothing to fill from here"
                else -> pump(service, dt)
            }
            if (craft == null || stop != null) {
                iterator.remove()
                if (craft != null) pendingEvents.add(WorldEvent.RefuelStopped(id, stop!!))
            }
        }
    }

    /**
     * One tick of pumping for [service]: into the craft, or its ore and water out when [unload]ing.
     * Returns why it stopped, or null while it's going.
     */
    private fun pump(service: Service, dt: Double, unload: Boolean = false): String? {
        val base = service.base
        var rate = 0.0
        var draw = 0.0
        for (i in service.from) {
            val pump = base.defs[i].module<com.rm.apogee.core.part.Pump>() ?: continue
            if (base.isBroken(i)) continue
            if (pump.rate > rate) { rate = pump.rate; draw = pump.draw }
        }
        // Two craft docked: their own plumbing, through the rings.
        if (rate <= 0.0 && service.base === service.craft && !service.base.anchored) rate = DOCKED_TRANSFER
        if (rate <= 0.0) return "this base has no pump"
        if (unload) return unloadStep(service, rate, draw, dt)
        // The world's own bases never run dry or dark.
        val endless = base.owner == WORLD_OWNER
        if (!endless && (!base.powered || !base.drawCharge(draw * dt))) return "the base has no power"
        var moved = 0.0
        for (type in REFUEL_TYPES) {
            val want = minOf(rate * dt, room(service, type), if (endless) Double.MAX_VALUE else base.amountIn(service.from, type))
            if (want <= 1e-9) continue
            val out = if (endless) want else base.takeFrom(service.from, type, want)
            moved += service.craft.putInto(service.into, type, out)
        }
        if (moved <= 1e-9) {
            // Full of what the base has, or the base is out of what the craft wants.
            val wanting = REFUEL_TYPES.any { room(service, it) > 1e-9 && base.amountIn(service.from, it) > 1e-9 }
            val holds = REFUEL_TYPES.any { base.amountIn(service.from, it) > 1e-9 }
            return if (!wanting && holds) "full" else "the base has nothing more to give"
        }
        base.recomputeMass()
        if (service.craft !== base) service.craft.recomputeMass()
        return null
    }

    /** One tick of [service]'s craft emptying its ore and water into the base. See [pump]. */
    private fun unloadStep(service: Service, rate: Double, draw: Double, dt: Double): String? {
        val base = service.base
        if (draw > 0.0 && (!base.powered || !base.drawCharge(draw * dt))) return "the base has no power"
        var moved = 0.0
        for (type in UNLOAD_TYPES) {
            val want = minOf(rate * dt, service.craft.amountIn(service.into, type), base.roomIn(service.from, type))
            if (want <= 1e-9) continue
            val out = service.craft.takeFrom(service.into, type, want)
            moved += base.putInto(service.from, type, out)
        }
        if (moved <= 1e-9) {
            val holding = UNLOAD_TYPES.any { service.craft.amountIn(service.into, it) > 1e-9 }
            return if (holding) "no room for it here" else "empty"
        }
        base.recomputeMass()
        if (service.craft !== base) service.craft.recomputeMass()
        return null
    }

    // --- the Cape's own buildings --------------------------------------------------

    /**
     * Puts up any of the Cape's buildings that are missing (launch complex, airfield, harbour), each
     * a founded base owned by the world. Ones already there are kept.
     */
    fun ensureStructures() {
        if (SolarSystem.HOMEWORLD_ID !in system.bodies) return
        capeBuilt = true
        for (complex in com.rm.apogee.core.craft.StockStructures.complexes) {
            if (structureOf(complex) != null) continue
            raiseStructure(complex)
        }
        // Renames Luna's base from its old name.
        vesselsById.values.firstOrNull { it.owner == WORLD_OWNER && it.name == WorldBases.OLD_LUNA_NAME }
            ?.let { it.name = WorldBases.all.first { b -> b.bodyId == "luna" }.name }
        // What lies about to be found: arches and wrecks.
        for (wonder in Wonders.all) if (wonder.landmark.isNotEmpty()) {
            val mark = landmark(wonder)
            if (mark == null) raiseLandmark(wonder)
            else if (wonder.bodyId == SolarSystem.HOMEWORLD_ID) {
                val body = attractorFor(mark)
                body.rotationAt(time, scratchRotation)
                val oldUp = mark.body.position.normalized()
                val newUp = scratchRotation.rotate(wonder.direction)
                if (oldUp.distanceTo(newUp) * body.radius > 1.0) {
                    mark.unanchor()
                    mark.body.orientation.setTo(quatFromTo(oldUp, newUp) * mark.body.orientation)
                    val ground = body.radius + (body.terrain?.elevation(wonder.direction) ?: 0.0)
                    mark.body.position.setTo(newUp).mulInPlace(ground + lowestExtentAlong(mark, newUp))
                    body.surfaceVelocityAt(mark.body.position, mark.body.linearVelocity)
                    pin(mark)
                }
            }
        }
        if (program == null) {
            for (base in WorldBases.all) if (worldBase(base.bodyId) == null) raiseWorldBase(base)
        } else {
            // A career builds its own, so the world's aren't there to find.
            for (standing in worldBases()) destroy(standing.id, "not in a career")
        }
    }

    // --- the world's bases, in free play ------------------------------------------------

    /**
     * The world's base on [bodyId], if one's standing: a pad base by its test site to launch from
     * and refuel at in free play. Never runs dry or dark. See [WorldBases].
     */
    fun worldBase(bodyId: String): Vessel? {
        val name = WorldBases.all.firstOrNull { it.bodyId == bodyId }?.name ?: return null
        return vesselsById.values.firstOrNull { it.owner == WORLD_OWNER && it.name == name && it.anchored }
    }

    /** What stands at [wonder] to be found, if it's there. */
    fun landmark(wonder: Wonders.Wonder): Vessel? =
        vesselsById.values.firstOrNull { it.owner == WORLD_OWNER && it.name == wonder.landmark && it.anchored }

    /**
     * Puts [wonder]'s landmark on the ground or the sea floor: an arch, or a wreck lying tipped
     * over, pinned and owned by the world.
     */
    private fun raiseLandmark(wonder: Wonders.Wonder): Vessel? {
        if (wonder.bodyId !in system.bodies) return null
        val body = system.body(wonder.bodyId)
        val terrain = body.terrain ?: return null
        val prop = Wonders.props[wonder.landmark] ?: return null
        val design = prop.design(catalog)
        val tip = prop.tip
        val up = wonder.direction.normalized()
        val ground = body.radius + terrain.elevation(up)
        val east = Vec3(0.0, 1.0, 0.0).crossInPlace(up).normalizeInPlace()
        val standing = com.rm.apogee.core.math.quatFromTo(design.orientation.up, up)
        val local = (Quat.fromAxisAngle(east, tip) * standing).normalizeInPlace()
        body.rotationAt(time, scratchRotation)
        val rotation = (scratchRotation * local).normalizeInPlace()
        val upNow = scratchRotation.rotate(up, Vec3())
        val wreck = spawnAt(design, body.id, Vec3().setTo(upNow).mulInPlace(ground), Vec3(), rotation)
        // Resting on the floor, not in it.
        wreck.body.position.setTo(upNow).mulInPlace(ground + lowestExtentAlong(wreck, upNow))
        body.surfaceVelocityAt(wreck.body.position, wreck.body.linearVelocity)
        assignOwner(wreck, WORLD_OWNER)
        wreck.ownerName = ""
        wreck.name = wonder.landmark
        pin(wreck)
        return wreck
    }

    /** Every one of the world's bases that's standing. */
    fun worldBases(): List<Vessel> = vesselsById.values.filter { it.owner == WORLD_OWNER && WorldBases.named(it.name) != null }

    /** Luna's. See [worldBase]. */
    fun lunaBase(): Vessel? = worldBase("luna")

    private fun raiseWorldBase(spec: WorldBases.Base): Vessel? {
        if (spec.bodyId !in system.bodies) return null
        val site = launchSites.firstOrNull { it.id == spec.siteId } ?: return null
        val base = spawnOnSurface(com.rm.apogee.core.craft.StockCraft.padBase(catalog), site, pad = WorldBases.PAD)
        assignOwner(base, WORLD_OWNER)
        base.ownerName = ""
        base.name = spec.name
        val attractor = attractorFor(base)
        attractor.rotationAt(tickEnd, anchorRotation)
        level(base, attractor)
        base.anchor(anchorRotation)
        return base
    }

    /** Whether this world has the Cape's buildings to look after. See [ensureStructures]. */
    private var capeBuilt = false

    /** Since when nothing awake has been near each complex, by name. See [repairStructures]. */
    private val quietSince = HashMap<String, Double>()

    /**
     * Rebuilds any broken Cape buildings once nothing awake has been within [REPAIR_REACH] for
     * [REPAIR_QUIET] seconds, or at once if [now] is set. The wreckage is cleared and the complex
     * put back as built, out of sight.
     */
    fun repairStructures(now: Boolean = false) {
        if (!capeBuilt) return
        val body = system.body(SolarSystem.HOMEWORLD_ID)
        body.rotationAt(time, scratchRotation)
        val here = Vec3()
        for (complex in com.rm.apogee.core.craft.StockStructures.complexes) {
            val site = SolarSystem.capeDirection(complex.east, complex.north, body.radius).mulInPlace(body.radius)
            // Anything awake close by leaves it as it is.
            val busy = vesselsById.values.any { v ->
                !v.dormant && v.owner != WORLD_OWNER && v.referenceBodyId == body.id &&
                    body.toBodyFixed(v.body.position, scratchRotation, here).distanceTo(site) < REPAIR_REACH
            }
            if (busy) { quietSince.remove(complex.name); continue }
            val since = quietSince.getOrPut(complex.name) { time }
            val standing = structureOf(complex)
            if (standing != null && intact(standing, complex)) continue
            if (!now && time - since < REPAIR_QUIET) continue
            // What fell off it: every loose craft near it made only of buildings.
            val wreckage = vesselsById.values.filter { v ->
                !v.anchored && v.referenceBodyId == body.id &&
                    v.defs.all { it.category == com.rm.apogee.core.part.PartCategory.STRUCTURE } &&
                    body.toBodyFixed(v.body.position, scratchRotation, here).distanceTo(site) < REPAIR_REACH
            }
            standing?.let { destroy(it.id, "rebuilt") }
            for (piece in wreckage) destroy(piece.id, "cleared away")
            raiseStructure(complex)
        }
        if (program == null) for (base in WorldBases.all) repairWorldBase(base, now)
    }

    /** Puts a world base back if it's broken, once nothing awake is near, or at once if [now] is set. */
    private fun repairWorldBase(spec: WorldBases.Base, now: Boolean) {
        val site = launchSites.firstOrNull { it.id == spec.siteId } ?: return
        if (site.bodyId !in system.bodies) return
        val body = system.body(site.bodyId)
        body.rotationAt(time, scratchRotation)
        val at = SolarSystem.surfaceDirection(site.latitude, site.longitude).mulInPlace(body.radius)
        val here = Vec3()
        val busy = vesselsById.values.any { v ->
            !v.dormant && v.owner != WORLD_OWNER && v.referenceBodyId == body.id &&
                body.toBodyFixed(v.body.position, scratchRotation, here).distanceTo(at) < REPAIR_REACH
        }
        if (busy) { quietSince.remove(spec.name); return }
        val since = quietSince.getOrPut(spec.name) { time }
        val standing = worldBase(spec.bodyId)
        val whole = standing != null && standing.defs.size == com.rm.apogee.core.craft.StockCraft.padBase(catalog).parts.size &&
            standing.broken.none { it } && standing.health.all { it >= 1.0 }
        if (whole) return
        if (!now && time - since < REPAIR_QUIET) return
        standing?.let { destroy(it.id, "rebuilt") }
        raiseWorldBase(spec)
    }

    /**
     * Whether [standing] is all of [complex], whole and laid out as designed now. An old layout
     * counts as broken, so old saves get the new one.
     */
    private fun intact(standing: Vessel, complex: com.rm.apogee.core.craft.StockStructures.Complex): Boolean {
        if (standing.broken.any { it } || standing.health.any { it < 1.0 }) return false
        val canon = canonicalStructures.getOrPut(complex.name) { com.rm.apogee.core.craft.StockStructures.design(complex, catalog) }.parts
        val parts = standing.design.parts
        return parts.size == canon.size && canon.indices.all { i ->
            parts[i].partId == canon[i].partId && parts[i].position.distanceTo(canon[i].position) < 0.01 &&
                kotlin.math.abs(parts[i].rotation dot canon[i].rotation) > 0.99999
        }
    }

    /** Each complex as designed, by name, for [intact] to compare against. */
    private val canonicalStructures = HashMap<String, com.rm.apogee.core.craft.CraftDesign>()

    /** The world's standing copy of [complex], if it has one. */
    fun structureOf(complex: com.rm.apogee.core.craft.StockStructures.Complex): Vessel? =
        vesselsById.values.firstOrNull { it.owner == WORLD_OWNER && it.name == complex.name && it.anchored }

    /** [complex] built where it belongs, founded and belonging to the world. */
    private fun raiseStructure(complex: com.rm.apogee.core.craft.StockStructures.Complex): Vessel {
        val design = com.rm.apogee.core.craft.StockStructures.design(complex, catalog)
        val body = system.body(SolarSystem.HOMEWORLD_ID)
        val up = SolarSystem.capeDirection(complex.east, complex.north, body.radius)
        val ground = body.radius + (body.terrain?.elevation(up) ?: 0.0)
        // Its axes on the ground there: +X east, +Y up, +Z south.
        val east = Vec3(0.0, 1.0, 0.0).crossInPlace(up).normalizeInPlace()
        val standing = com.rm.apogee.core.math.quatFromTo(Vec3.unitY(), up)
        val xNow = standing.rotate(Vec3.unitX(), Vec3())
        val heading = if ((xNow dot east) < -0.999999) Quat.fromAxisAngle(up, Math.PI) else com.rm.apogee.core.math.quatFromTo(xNow, east)
        val local = (heading * standing).normalizeInPlace()

        body.rotationAt(time, scratchRotation)
        val rotation = (scratchRotation * local).normalizeInPlace()
        val origin = scratchRotation.rotate(Vec3().setTo(up).mulInPlace(ground), Vec3())
        val probe = spawnAt(design, body.id, origin, Vec3(), rotation)
        // Centre of mass placed so the design's origin is on the ground.
        probe.body.position.setTo(origin).addInPlace(rotation.rotate(probe.centerOfMass(Vec3()), Vec3()))
        body.surfaceVelocityAt(probe.body.position, probe.body.linearVelocity)
        assignOwner(probe, WORLD_OWNER)
        probe.ownerName = ""
        probe.name = complex.name
        pin(probe)
        return probe
    }

    // --- launching from bases -----------------------------------------------------

    /** A player's own bases, plus the world's in free play. In a career, only their own. */
    fun mayLaunchFrom(base: Vessel, owner: String): Boolean = base.owner == owner || (base.owner == WORLD_OWNER && program == null)

    /** The pads [owner] can launch from on founded bases, as launch sites. */
    fun baseSites(owner: String): List<LaunchSite> {
        val sites = ArrayList<LaunchSite>()
        val direction = Vec3()
        for (base in vesselsById.values) {
            if (!base.anchored || !mayLaunchFrom(base, owner)) continue
            val pads = base.defs.indices.filter { base.defs[it].module<com.rm.apogee.core.part.LaunchPad>() != null && !base.isBroken(it) }
            val attractor = attractorFor(base)
            attractor.rotationAt(time, scratchRotation)
            pads.forEachIndexed { k, pad ->
                attractor.toBodyFixed(base.partPositionWorld(pad), scratchRotation, direction).normalizeInPlace()
                sites.add(
                    LaunchSite(
                        id = "${LaunchSite.BASE_SITE_PREFIX}${base.id.raw}:$pad",
                        displayName = if (pads.size > 1) "${base.name}, pad ${k + 1}" else base.name,
                        bodyId = base.referenceBodyId,
                        latitude = kotlin.math.asin(direction.y.coerceIn(-1.0, 1.0)),
                        longitude = kotlin.math.atan2(direction.z, direction.x),
                    )
                )
            }
        }
        return sites
    }

    /**
     * A craft set upright on [base]'s pad [pad], its tanks filled from the base's stores as far as
     * they go if the base has power to pump. Empty if the base is dark.
     */
    fun spawnOnBasePad(design: CraftDesign, base: Vessel, pad: Int, legsOut: Boolean = false): Vessel {
        val site = baseSites(base.owner).firstOrNull { it.id == "${LaunchSite.BASE_SITE_PREFIX}${base.id.raw}:$pad" }
            ?: error("no pad $pad on ${base.name}")
        val craft = spawnOnSurface(design, site, legsOut = legsOut)
        // On the deck, not on the ground under it.
        val up = Vec3().setTo(craft.body.position).normalizeInPlace()
        val top = Vec3().setTo(base.partPositionWorld(pad)).addScaledInPlace(up, base.defs[pad].boundsHalfExtents.y)
        craft.body.position.setTo(up).mulInPlace(top.length + lowestExtentAlong(craft, up) + 0.02)
        // Moving with the deck: the ground's speed, plus the swell's on a base afloat.
        if (base.afloat) base.body.velocityAtOffset(Vec3().setTo(craft.body.position).subInPlace(base.body.position), craft.body.linearVelocity)
        else attractorFor(craft).surfaceVelocityAt(craft.body.position, craft.body.linearVelocity)

        // What it carries comes from the base.
        settlePower(base)
        val all = craft.defs.indices.toList()
        // The world's bases fill it in full.
        if (base.owner == WORLD_OWNER) return craft
        val launch = base.defs[pad].module<com.rm.apogee.core.part.LaunchPad>()!!.launchCharge
        val pumping = base.powered && base.drawCharge(launch)
        for (type in listOf(com.rm.apogee.core.part.ResourceType.PROPELLANT, com.rm.apogee.core.part.ResourceType.MONOPROPELLANT)) {
            val wanted = craft.amountIn(all, type)
            craft.takeFrom(all, type, wanted)
            if (!pumping) continue
            val given = base.takeFrom(base.defs.indices.toList(), type, wanted)
            craft.putInto(all, type, given)
        }
        base.recomputeMass()
        craft.recomputeMass()
        return craft
    }

    // --- power --------------------------------------------------------------------

    /** What [vessel]'s fuel cells make over [h] seconds while it's parked, in charge a second. */
    private fun fuelCells(vessel: Vessel, anyCell: Int, cells: Double, cellMono: Double, h: Double): Double {
        val capacity = vessel.capacityOf(com.rm.apogee.core.part.ResourceType.ELECTRIC_CHARGE)
        if (capacity <= 0.0) return 0.0
        val share = vessel.amountOf(com.rm.apogee.core.part.ResourceType.ELECTRIC_CHARGE) / capacity
        if (!vessel.fuelCellsOn && share < Power.CELLS_ON) vessel.fuelCellsOn = true
        else if (vessel.fuelCellsOn && share > Power.CELLS_OFF) vessel.fuelCellsOn = false
        if (!vessel.fuelCellsOn) return 0.0
        val want = cellMono * h
        val got = vessel.drainFromGroupOf(anyCell, com.rm.apogee.core.part.ResourceType.MONOPROPELLANT, want)
        if (got <= 0.0) { vessel.fuelCellsOn = false; return 0.0 }
        return cells * (got / want)
    }

    /**
     * Brings a founded or parked craft's power ledger up to [until]: panels in by the sun's height,
     * upkeep and lamps out, in steps of [POWER_STEP] or at most [POWER_MAX_STEPS] steps.
     */
    fun settlePower(vessel: Vessel, until: Double = time) {
        val from = vessel.powerSettledAt
        vessel.powerSettledAt = until
        if (from.isNaN() || until <= from) return
        val attractor = attractorFor(vessel)
        var solar = 0.0
        var upkeep = 0.0
        var lamps = 0.0
        var always = 0.0
        var cells = 0.0
        var cellMono = 0.0
        var anyCell = -1
        for (i in vessel.defs.indices) {
            if (vessel.isBroken(i)) continue
            for (module in vessel.defs[i].modules) when (module) {
                // A folded wing makes nothing; a fixed panel on a craft meets the sun at an angle.
                is com.rm.apogee.core.part.SolarPanel -> solar += module.chargeRate * when {
                    module.deployable -> if (Power.deployed(vessel, i)) 1.0 else 0.0
                    module.normal != null && !vessel.anchored -> 0.5
                    else -> 1.0
                }
                is com.rm.apogee.core.part.Command -> upkeep += if (vessel.anchored) BASE_UPKEEP else module.idleDraw
                is com.rm.apogee.core.part.Antenna -> if (!module.deployable || Power.deployed(vessel, i)) upkeep += module.draw
                is com.rm.apogee.core.part.Scanner -> upkeep += module.draw
                is com.rm.apogee.core.part.Generator -> upkeep -= module.rate
                // Switched on all the time, or only after dark.
                is com.rm.apogee.core.part.Lamp -> if (module.self) Unit else if (vessel.lampOn(i, false)) always += module.draw else if (vessel.lampOn(i, true)) lamps += module.draw
                is com.rm.apogee.core.part.FuelCell -> { cells += module.rate; cellMono += module.rate * module.monoPerCharge; anyCell = i }
                else -> Unit
            }
        }
        upkeep += always
        val site = vessel.sleepDirection(powerSite)
        // What the air lets through at ground level (a tenth under Caligo's deck), and the sea for a
        // base on its floor.
        val gloom = (if (attractor.atmosphere == null) 1.0
            else Climate.of(attractor.id)?.sunThrough(vessel.body.position.length - attractor.radius) ?: 1.0) *
            Power.seaShade(attractor, vessel.body.position)
        // Deep enough that daylight's gone, lamps are on all day.
        val deep = attractor.ocean != null && attractor.altitudeOf(vessel.body.position) < -LAMP_DEPTH
        val step = maxOf(POWER_STEP, (until - from) / POWER_MAX_STEPS)
        var t = from
        var net = 0.0
        while (t < until) {
            val h = minOf(step, until - t)
            // Fainter further out, as for panels anywhere.
            val sun = sunHeight(attractor, site, t + 0.5 * h) * system.sunStrength(attractor.id, vessel.body.position, t + 0.5 * h)
            net = solar * gloom * maxOf(0.0, sun) - upkeep - if (sun < LAMP_DUSK || deep) lamps else 0.0
            // Fuel cells as on a craft: on when low, off when well back up, while there's
            // monopropellant.
            if (anyCell >= 0) net += fuelCells(vessel, anyCell, cells, cellMono, h)
            // Drills and converters, within the charge there is, posed as it stands now.
            if (vessel.control.drilling || vessel.control.refining) {
                val charged = vessel.amountOf(com.rm.apogee.core.part.ResourceType.ELECTRIC_CHARGE) > 0.0 || net > 0.0
                net -= industry.step(vessel, attractor, time, h, still = !vessel.afloat, charge = charged)
            }
            if (net >= 0.0) vessel.storeCharge(net * h)
            else if (!vessel.drawCharge(-net * h)) vessel.drawCharge(vessel.amountOf(com.rm.apogee.core.part.ResourceType.ELECTRIC_CHARGE))
            t += h
        }
        vessel.powerNet = net
        vessel.powered = if (vessel.anchored) vessel.amountOf(com.rm.apogee.core.part.ResourceType.ELECTRIC_CHARGE) > 0.0 || net > 0.0
        else Power.poweredNow(vessel, vessel.capacityOf(com.rm.apogee.core.part.ResourceType.ELECTRIC_CHARGE), net)
    }

    /** How high the sun stands over body-fixed unit [site] at [at]: the sine of its elevation, below 0 at night. */
    fun sunHeight(attractor: CelestialBody, site: Vec3, at: Double): Double {
        attractor.rotationAt(at, powerRotation)
        powerRotation.rotate(site, powerUp)
        return powerUp dot system.sunDirection(attractor.id, powerSun.setTo(powerUp).mulInPlace(attractor.radius), at, powerSun)
    }

    /** The direction toward the star from [vessel], inertial and unit length, right now. */
    fun sunDirection(vessel: Vessel, out: Vec3 = Vec3()): Vec3 = system.sunDirection(vessel.referenceBodyId, vessel.body.position, time, out)

    private val powerSite = Vec3()
    private val powerUp = Vec3()
    private val powerSun = Vec3()
    private val powerRotation = Quat.identity()

    /** Lets a founded [vessel] go, so it's a craft like any other again, awake. */
    fun unanchor(vessel: Vessel): Boolean {
        if (!vessel.anchored) return false
        vessel.unanchor()
        pendingEvents.add(WorldEvent.VesselStructureChanged(vessel.id))
        return true
    }

    /** Takes an anchored craft's pose again after its structure, and so its centre of mass, changed. */
    private fun reseat(vessel: Vessel) {
        if (!vessel.anchored) return
        attractorFor(vessel).rotationAt(tickEnd, anchorRotation)
        vessel.reanchor(anchorRotation)
    }

    private val anchorRotation = Quat.identity()

    /** The angular momentum of [vessel] around [centre], for a body moving at [velocity]. */
    private fun angularMomentumAbout(vessel: Vessel, centre: Vec3, velocity: Vec3): Vec3 {
        val inertiaWorld = com.rm.apogee.core.math.Mat3()
            .setRotated(vessel.body.inertiaLocal, vessel.body.orientation)
        val spin = inertiaWorld.transform(vessel.body.angularVelocity, Vec3())
        // Plus the orbital term, the craft's centre swinging round the combined one, or welding two
        // drifting craft loses their spin.
        val lever = Vec3().setTo(vessel.body.position).subInPlace(centre)
        val relative = Vec3().setTo(vessel.body.linearVelocity).subInPlace(velocity)
        return spin.addInPlace(lever.crossInPlace(relative).mulInPlace(vessel.body.mass))
    }

    /** [absorbed]'s parts in [keeper]'s design space, so each stays where it is in the world. */
    private fun mergeDesigns(keeper: Vessel, absorbed: Vessel, dock: DockJoin? = null): CraftDesign? {
        val offset = keeper.design.parts.size
        val parts = ArrayList<PlacedPart>(offset + absorbed.design.parts.size)
        parts.addAll(keeper.design.parts)

        // The keeper's part nearest the absorbed craft parents its root, keeping one tree. Docked,
        // the absorbed craft is re-rooted at its ring and hung from the keeper's, so undocking cuts
        // just that joint.
        val anchor = dock?.keeperPart ?: nearestPartTo(keeper, absorbed.body.position)
        val absorbedDesign = if (dock != null) absorbed.design.rerootedAt(dock.absorbedPart) else absorbed.design

        val worldPoint = Vec3()
        for ((index, placed) in absorbedDesign.parts.withIndex()) {
            absorbed.partPositionWorld(index, worldPoint)
            val local = keeper.worldToDesign(worldPoint, Vec3())
            val rotation = keeper.body.orientation.conjugate()
                .times(absorbed.body.orientation)
                .times(placed.rotation)
            parts.add(
                placed.copy(
                    position = local,
                    rotation = rotation,
                    parentIndex = if (placed.parentIndex < 0) anchor
                    else placed.parentIndex + offset,
                    // A weld: no node pair, just the transform.
                    parentNodeId = if (placed.parentIndex < 0) null else placed.parentNodeId,
                    ownNodeId = if (placed.parentIndex < 0) null else placed.ownNodeId,
                    symmetryGroup = -1,
                    dockedTo = if (placed.dockedTo >= 0) placed.dockedTo + offset else -1,
                )
            )
        }
        if (dock != null) {
            // Each ring knows its partner, and the one that came remembers its craft.
            parts[dock.keeperPart] = parts[dock.keeperPart].copy(dockedTo = offset + dock.absorbedPart, dockedFrom = null)
            parts[offset + dock.absorbedPart] = parts[offset + dock.absorbedPart].copy(
                dockedTo = dock.keeperPart,
                dockedFrom = com.rm.apogee.core.craft.DockedOrigin(
                    name = absorbed.name, owner = absorbed.owner, ownerName = absorbed.ownerName,
                    orientation = absorbed.design.orientation, currentStage = absorbed.currentStage,
                    throttle = absorbed.control.throttle,
                ),
            )
        }

        val stages = keeper.design.stages +
            absorbed.design.stages.map { stage ->
                com.rm.apogee.core.craft.Stage(stage.activatedParts.map { it + offset })
            }

        // The keeper's design extended, keeping its orientation.
        return keeper.design.copy(parts = parts, stages = stages)
    }

    /** Everyone with a claim on [vessel]: its owner, and the owner of each craft docked into it. */
    fun ownersOf(vessel: Vessel): Set<String> =
        (listOf(vessel.owner) + vessel.design.parts.mapNotNull { it.dockedFrom?.owner }).filter { it.isNotBlank() }.toSet()

    /** Lets [a] and [b] touch only gently for [seconds], for a replica that just saw them part. */
    fun graceBetween(a: VesselId, b: VesselId, seconds: Double) {
        justSeparated[pairKey(a.raw, b.raw)] = time + seconds
    }

    /** A docking join: which part of each craft is the ring they latched by. */
    class DockJoin(val keeperPart: Int, val absorbedPart: Int)

    /**
     * Docking, each tick after craft have moved and met: magnets pull, captures latch into one craft
     * or a hitch, and hitches hold their craft together.
     */
    private fun stepDocking(dt: Double, among: Collection<Vessel>) {
        docking.step(
            among, dt,
            ignore = { a, b -> justSeparated.containsKey(pairKey(a, b)) || linked(a, b) },
            occupied = { v, i -> links.any { (it.a == v.id && it.partA == i) || (it.b == v.id && it.partB == i) } },
        )
        for (capture in ArrayList(docking.latching)) {
            val a = capture.a; val b = capture.b
            if (a.vessel.id !in vesselsById || b.vessel.id !in vesselsById) continue
            if (a.port.rigid) dockPorts(a.vessel, a.index, b.vessel, b.index)
            else couple(a.vessel, a.index, b.vessel, b.index)
        }
        solveLinks(dt)
        solveLines(dt)
        deckGear.step(vesselsById, dt)
    }

    /** Arresting wires and catapults on decks. */
    private val deckGear = DeckGear()

    /**
     * Latches two rings. The lighter craft is squared up on the heavier one's ring and the two
     * become one craft.
     */
    fun dockPorts(a: Vessel, partA: Int, b: Vessel, partB: Int): Vessel? {
        // The heavier one keeps it, or a base does, whatever it weighs.
        val (keeper, keeperPart, absorbed, absorbedPart) =
            if (a.anchored || (!b.anchored && a.body.mass >= b.body.mass)) Quad(a, partA, b, partB) else Quad(b, partB, a, partA)
        val kp = keeper.defs[keeperPart].module<com.rm.apogee.core.part.DockingPort>() ?: return null
        val ap = absorbed.defs[absorbedPart].module<com.rm.apogee.core.part.DockingPort>() ?: return null
        // Square the absorbed craft up on the keeper's ring.
        val keeperRef = com.rm.apogee.core.physics.PortRef(keeper, keeperPart, kp).update()
        val absorbedRef = com.rm.apogee.core.physics.PortRef(absorbed, absorbedPart, ap).update()
        val turn = com.rm.apogee.core.math.quatFromTo(absorbedRef.axis, Vec3().setTo(keeperRef.axis).mulInPlace(-1.0))
        absorbed.body.orientation.setTo(turn * absorbed.body.orientation).normalizeInPlace()
        absorbedRef.update()
        absorbed.body.position.addInPlace(Vec3().setTo(keeperRef.face).subInPlace(absorbedRef.face))
        val at = keeperRef.face.copy()
        // An ownerless craft taken in by someone's becomes theirs.
        if (keeper.owner.isBlank() && absorbed.owner.isNotBlank()) {
            keeper.owner = absorbed.owner
            keeper.ownerName = absorbed.ownerName
        }
        val joined = join(keeper, absorbed, DockJoin(keeperPart, absorbedPart)) ?: return null
        pendingEvents.add(WorldEvent.Docked(keeper.id, absorbed.id, at, keeper.referenceBodyId))
        return joined
    }

    private data class Quad(val a: Vessel, val ia: Int, val b: Vessel, val ib: Int)

    /** Couples a hitch. The two craft stay separate, turning around the one point. */
    private fun couple(a: Vessel, partA: Int, b: Vessel, partB: Int) {
        docking.forget(a.id.raw); docking.forget(b.id.raw)
        links.add(Link(a.id, partA, b.id, partB))
        val ref = com.rm.apogee.core.physics.PortRef(a, partA, a.defs[partA].module<com.rm.apogee.core.part.DockingPort>()!!).update()
        pendingEvents.add(WorldEvent.Hitched(a.id, b.id, coupled = true, ref.face.copy(), a.referenceBodyId))
    }

    /**
     * Lets go of what docking part [part] of [vessel] holds. A ring or clamp undocks: the craft that
     * docked on gets its name, owner and staging back and they're pushed gently apart. A hitch
     * uncouples. False if it held nothing.
     */
    fun undock(vessel: Vessel, part: Int): Boolean {
        if (part !in vessel.defs.indices) return false
        links.firstOrNull { (it.a == vessel.id && it.partA == part) || (it.b == vessel.id && it.partB == part) }?.let { link ->
            links.remove(link)
            vesselsById[link.a]?.wake(); vesselsById[link.b]?.wake()
            justSeparated[pairKey(link.a.raw, link.b.raw)] = time + UNDOCK_GRACE
            pendingEvents.add(WorldEvent.Hitched(link.a, link.b, coupled = false, vessel.partPositionWorld(part), vessel.referenceBodyId))
            return true
        }
        val partner = vessel.design.parts[part].dockedTo
        if (partner !in vessel.design.parts.indices) return false
        // The ring that came hangs from the one it came to.
        val child = if (vessel.design.parts[part].parentIndex == partner) part else partner
        val parent = vessel.design.parts[child].parentIndex
        val origin = vessel.design.parts[child].dockedFrom
        val owners = ownersOf(vessel)
        val port = vessel.defs[child].module<com.rm.apogee.core.part.DockingPort>()
        val ref = port?.let { com.rm.apogee.core.physics.PortRef(vessel, child, it).update() }
        // Clear the rings' hold on each other, then cut between them.
        val parts = vessel.design.parts.toMutableList()
        parts[child] = parts[child].copy(dockedTo = -1, dockedFrom = null)
        if (parent in parts.indices) parts[parent] = parts[parent].copy(dockedTo = -1, dockedFrom = null)
        vessel.redesign(vessel.design.copy(parts = parts))
        val spawned = splitOff(vessel, child, ref?.axis, port?.undockImpulse ?: 0.0) ?: return false
        if (origin != null) {
            spawned.name = origin.name
            spawned.owner = origin.owner
            spawned.ownerName = origin.ownerName
            spawned.redesign(spawned.design.copy(name = origin.name, orientation = origin.orientation))
            spawned.control.throttle = origin.throttle
        } else if (owners.singleOrNull() == vessel.owner) {
            // Its ring doesn't say whose it was, but everything here is one player's.
            spawned.owner = vessel.owner
            spawned.ownerName = vessel.ownerName
        }
        program?.undocked(this, vessel, spawned)
        logbooks.cameOff(this, vessel, spawned, undocked = true)
        justSeparated[pairKey(vessel.id.raw, spawned.id.raw)] = time + UNDOCK_GRACE
        vessel.wake(); spawned.wake()
        pendingEvents.add(WorldEvent.Undocked(vessel.id, spawned.id, ref?.face?.copy() ?: vessel.body.position.copy(), vessel.referenceBodyId))
        return true
    }

    /**
     * Splits the tree under [root] off [vessel] as its own craft, pushed apart along [along] (world
     * space, the way the root faces, so backward for the piece) with [impulse] N·s each way.
     * Returns the new craft.
     */
    private fun splitOff(vessel: Vessel, root: Int, along: Vec3?, impulse: Double): Vessel? {
        val separating = vessel.design.subtreeOf(root).toSet()
        val remaining = vessel.design.parts.indices.filter { it !in separating }
        if (separating.isEmpty() || remaining.isEmpty()) return null
        val position = vessel.body.position.copy()
        val orientation = vessel.body.orientation.copy()
        val angularVelocity = vessel.body.angularVelocity.copy()
        val stage = vessel.currentStage
        val off = buildSubDesign(vessel.design, separating.sorted(), firedStages = 0)
        val kept = buildSubDesign(vessel.design, remaining, firedStages = stage)
        val originalDefs = vessel.defs
        val centre = pieceCentre(vessel, off.indices, Vec3()).copy()
        val pointVelocity = vessel.body.velocityAtOffset(centre, Vec3())
        val piece = Vessel(
            id = VesselId(nextVesselId++),
            design = off.design,
            defs = off.indices.map { originalDefs[it] },
            referenceBodyId = vessel.referenceBodyId,
        )
        piece.inheritParts(vessel, off.indices)
        piece.control.throttle = vessel.control.throttle
        piece.body.orientation.setTo(orientation)
        piece.body.linearVelocity.setTo(pointVelocity)
        piece.body.angularVelocity.setTo(angularVelocity)
        piece.body.position.setTo(position).addInPlace(centre)
        piece.recomputeMass(shiftBodyPosition = false)
        // Its staging resumes past every stage whose parts have all fired.
        piece.restoreStaging(
            piece.design.stages.indexOfFirst { st -> st.activatedParts.any { !piece.isActivated(it) } }
                .let { if (it < 0) piece.design.stages.size else it },
            piece.activatedIndices(), piece.brokenIndices(),
        )
        vessel.replaceStructure(kept.design, kept.indices.map { originalDefs[it] }, kept.indices)
        reseat(vessel)
        if (along != null && impulse > 0.0) {
            val push = Vec3().setTo(along).normalizeInPlace()
            // The ring faces from the piece toward the craft it was on.
            vessel.body.applyImpulse(Vec3().setTo(push).mulInPlace(impulse))
            piece.body.applyImpulse(Vec3().setTo(push).mulInPlace(-impulse))
        }
        vesselsById[piece.id] = piece
        pendingEvents.add(WorldEvent.VesselStructureChanged(vessel.id))
        pendingEvents.add(WorldEvent.VesselSpawned(piece.id))
        return piece
    }

    /**
     * Holds each hitch as a point joint: impulses take out the relative velocity on each axis plus
     * a share of any gap. Yanked too hard, it breaks.
     */
    private fun solveLinks(dt: Double) {
        if (links.isEmpty()) return
        val broken = ArrayList<Link>()
        for (link in links) {
            val a = vesselsById[link.a]; val b = vesselsById[link.b]
            if (a == null || b == null || link.partA !in a.defs.indices || link.partB !in b.defs.indices) { broken.add(link); continue }
            // Both awake or both asleep, so a tow never sleeps while its tug moves.
            if (!a.dormant || !b.dormant) { if (a.dormant) a.wake(); if (b.dormant) b.wake() }
            if (a.dormant && b.dormant) continue
            val pa = com.rm.apogee.core.physics.PortRef(a, link.partA, a.defs[link.partA].module<com.rm.apogee.core.part.DockingPort>()!!).update()
            val pb = com.rm.apogee.core.physics.PortRef(b, link.partB, b.defs[link.partB].module<com.rm.apogee.core.part.DockingPort>()!!).update()
            val gap = Vec3().setTo(pb.face).subInPlace(pa.face)
            var total = 0.0
            val axis = Vec3(); val va = Vec3(); val vb = Vec3(); val ra = Vec3(); val rb = Vec3()
            // Every pass aims at the same closing speed, or later passes undo the first's correction
            // and a gap never closes.
            for (iteration in 0 until LINK_ITERATIONS) for (k in 0 until 3) {
                axis.setTo(if (k == 0) 1.0 else 0.0, if (k == 1) 1.0 else 0.0, if (k == 2) 1.0 else 0.0)
                a.body.velocityAtOffset(pa.offset, va); b.body.velocityAtOffset(pb.offset, vb)
                val rel = (vb dot axis) - (va dot axis)
                ra.setTo(pa.offset).crossInPlace(axis); rb.setTo(pb.offset).crossInPlace(axis)
                val inverse = a.body.inverseMass + b.body.inverseMass +
                    a.body.inverseInertiaAbout(ra.normalizedOrZero()) * ra.lengthSq + b.body.inverseInertiaAbout(rb.normalizedOrZero()) * rb.lengthSq
                if (inverse <= 0.0) continue
                val bias = LINK_STIFFNESS * (gap dot axis) / dt
                val j = -(rel + bias) / inverse
                b.body.applyImpulseAtOffset(Vec3().setTo(axis).mulInPlace(j), pb.offset)
                a.body.applyImpulseAtOffset(Vec3().setTo(axis).mulInPlace(-j), pa.offset)
                total += kotlin.math.abs(j)
            }
            val lighter = minOf(a.body.mass, b.body.mass)
            if (total / dt > LINK_BREAK_G * 9.81 * lighter) broken.add(link)
        }
        for (link in broken) {
            links.remove(link)
            val a = vesselsById[link.a]
            if (a != null && link.partA in a.defs.indices) {
                pendingEvents.add(WorldEvent.Hitched(link.a, link.b, coupled = false, a.partPositionWorld(link.partA), a.referenceBodyId))
            }
        }
    }

    // --- winches ------------------------------------------------------------------------------

    /** [vessel]'s first whole winch, and its index. */
    private fun winchOf(vessel: Vessel): Pair<Int, com.rm.apogee.core.part.Winch>? {
        for (i in vessel.defs.indices) {
            if (vessel.isBroken(i)) continue
            val winch = vessel.defs[i].module<com.rm.apogee.core.part.Winch>() ?: continue
            return i to winch
        }
        return null
    }

    /** Where a winch's line comes out, as an offset from its craft's centre, world axes, into [out]. */
    private fun winchFace(vessel: Vessel, index: Int, winch: com.rm.apogee.core.part.Winch, out: Vec3): Vec3 =
        vessel.partPointOffsetWorld(index, Vec3(0.0, winch.faceOffset, 0.0), out)

    /** What a winch could hook: part [part] of [craft], or with [craft] null the body-fixed [ground]. */
    class HookTarget(val craft: Vessel?, val part: Int, val hook: Vec3, val ground: Vec3, val distance: Double)

    /**
     * What [vessel]'s winch could hook onto: the nearest part of another craft in reach ahead
     * (within [HOOK_CONE]), or else the ground ahead. Null with no winch, a line out, or nothing in
     * reach.
     */
    fun hookTarget(vessel: Vessel): HookTarget? {
        val (index, winch) = winchOf(vessel) ?: return null
        if (lineOf(vessel) != null) return null
        val attractor = attractorFor(vessel)
        val offset = winchFace(vessel, index, winch, Vec3())
        val face = Vec3().setTo(offset).addInPlace(vessel.body.position)
        val ahead = vessel.design.parts[index].rotation.rotate(Vec3.unitY())
        vessel.body.orientation.rotate(ahead, ahead)
        // The nearest tow point in reach, or else the nearest part.
        var best: HookTarget? = null
        var bestFast = false
        val point = Vec3(); val toward = Vec3()
        for (other in vesselsById.values) {
            if (other === vessel || other.referenceBodyId != vessel.referenceBodyId) continue
            if (other.body.position.distanceTo(face) > winch.reach + other.contactRadius) continue
            for (j in other.defs.indices) {
                if (other.isBroken(j)) continue
                other.partPointOffsetWorld(j, Vec3(), point).addInPlace(other.body.position)
                toward.setTo(point).subInPlace(face)
                val d = toward.length
                if (d > winch.reach || d < 1e-3) continue
                if (!winch.anyWay && (toward dot ahead) / d < HOOK_CONE) continue
                val fast = other.defs[j].hasModule<com.rm.apogee.core.part.TowPoint>()
                if (best == null || (fast && !bestFast) || (fast == bestFast && d < best.distance)) {
                    best = HookTarget(other, j, Vec3(), Vec3(), d)
                    bestFast = fast
                }
            }
        }
        if (best != null) return best
        // The ground a little way ahead, along the line flattened level.
        if (attractor.terrain == null) return null
        val up = Vec3().setTo(vessel.body.position).normalizeInPlace()
        val flat = Vec3().setTo(ahead).addScaledInPlace(up, -(ahead dot up))
        if (flat.length < 0.2) flat.setTo(ahead) else flat.normalizeInPlace()
        val rotation = attractor.rotationAt(time)
        point.setTo(face).addScaledInPlace(flat, minOf(winch.reach, GROUND_HOOK_DISTANCE))
        val direction = attractor.toBodyFixed(point, rotation).normalizeInPlace()
        val ground = Vec3().setTo(direction).mulInPlace(attractor.surfaceRadiusInBodyFrame(direction))
        val distance = rotation.rotate(ground).distanceTo(face)
        return if (distance <= winch.reach) HookTarget(null, -1, Vec3(), ground, distance) else null
    }

    /** Hooks [vessel]'s winch onto what [hookTarget] finds. False if there's nothing. */
    fun hook(vessel: Vessel): Boolean {
        val (index, _) = winchOf(vessel) ?: return false
        val target = hookTarget(vessel) ?: return false
        lines.add(Line(vessel.id, index, target.craft?.id, target.part, target.hook, target.ground, vessel.referenceBodyId, target.distance + LINE_SLACK))
        vessel.wake()
        target.craft?.wake()
        pendingEvents.add(WorldEvent.Winched(vessel.id, target.craft?.id, hooked = true))
        return true
    }

    /** Lets go of [vessel]'s line. False if it had none. */
    fun releaseLine(vessel: Vessel): Boolean {
        val line = lineOf(vessel) ?: return false
        lines.remove(line)
        pendingEvents.add(WorldEvent.Winched(vessel.id, line.b, hooked = false))
        return true
    }

    /**
     * Each winch line as a rope: pulls along the line only when taut, never pushes. Winding in needs
     * charge. Past the winch's pull the drum slips and lets line out; a sharp yank well past it, with
     * the two flying apart, snaps it.
     */
    private fun solveLines(dt: Double) {
        for (vessel in vesselsById.values) vessel.winchDraw = 0.0
        if (lines.isEmpty()) return
        val gone = ArrayList<Pair<Line, Boolean>>()
        val offA = Vec3(); val offB = Vec3(); val pa = Vec3(); val pb = Vec3()
        val va = Vec3(); val vb = Vec3(); val n = Vec3(); val r = Vec3(); val impulse = Vec3()
        for (line in lines) {
            val a = vesselsById[line.a]
            val winch = a?.takeIf { line.partA in it.defs.indices && !it.isBroken(line.partA) }
                ?.defs?.get(line.partA)?.module<com.rm.apogee.core.part.Winch>()
            if (a == null || winch == null) { gone.add(line to false); continue }
            val b = line.b?.let { vesselsById[it] }
            if (line.b != null && (b == null || line.partB !in b.defs.indices)) { gone.add(line to false); continue }
            if (b == null && a.referenceBodyId != line.bodyId) { gone.add(line to false); continue }
            val attractor = attractorFor(a)
            winchFace(a, line.partA, winch, offA)
            pa.setTo(offA).addInPlace(a.body.position)
            if (b != null) {
                b.partPointOffsetWorld(line.partB, line.hook, offB)
                pb.setTo(offB).addInPlace(b.body.position)
            } else {
                attractor.rotationAt(time).rotate(line.ground, pb)
            }
            // Winding in (needs charge) or letting out.
            if (line.reel > 0 && a.powered) {
                line.length = maxOf(LINE_SHORTEST, line.length - winch.reelSpeed * dt)
                a.winchDraw += winch.draw
            } else if (line.reel < 0) {
                line.length = minOf(winch.reach, line.length + winch.reelSpeed * dt)
            }
            n.setTo(pb).subInPlace(pa)
            val distance = n.length
            if (distance <= line.length || distance < 1e-6) { line.taut = false; continue }
            n.mulInPlace(1.0 / distance)
            line.taut = true
            if (a.dormant) a.wake()
            if (b != null && b.dormant) b.wake()
            a.body.velocityAtOffset(offA, va)
            if (b != null) b.body.velocityAtOffset(offB, vb) else attractor.surfaceVelocityAt(pb, vb)
            // Positive when coming apart along the line.
            val apart = (vb dot n) - (va dot n)
            r.setTo(offA).crossInPlace(n)
            var inverse = a.body.inverseMass + a.body.inverseInertiaAbout(r.normalizedOrZero()) * r.lengthSq
            if (b != null) {
                r.setTo(offB).crossInPlace(n)
                inverse += b.body.inverseMass + b.body.inverseInertiaAbout(r.normalizedOrZero()) * r.lengthSq
            }
            if (inverse <= 0.0) continue
            val bias = LINE_STIFFNESS * (distance - line.length) / dt
            var j = (apart + bias) / inverse
            if (j <= 0.0) continue
            val most = winch.pull * dt
            if (j > most) {
                // A yank, with the two flying apart, snaps it. Otherwise the drum slips.
                if (j > LINE_SNAP * most && apart > LINE_SNAP_SPEED) { gone.add(line to true); continue }
                j = most
                line.length = maxOf(line.length, distance - LINE_SLIP)
            }
            impulse.setTo(n).mulInPlace(j)
            a.body.applyImpulseAtOffset(impulse, offA)
            if (b != null) b.body.applyImpulseAtOffset(impulse.negateInPlace(), offB)
        }
        for ((line, snapped) in gone) {
            lines.remove(line)
            pendingEvents.add(WorldEvent.Winched(line.a, line.b, hooked = false, snapped = snapped))
        }
    }

    private fun Vec3.normalizedOrZero(): Vec3 {
        val l = length
        return if (l < 1e-12) Vec3() else Vec3().setTo(this).mulInPlace(1.0 / l)
    }

    private fun nearestPartTo(vessel: Vessel, worldPoint: Vec3): Int {
        var best = 0
        var bestDistance = Double.MAX_VALUE
        val position = Vec3()
        for (index in vessel.design.parts.indices) {
            vessel.partPositionWorld(index, position)
            val distance = position.subInPlace(worldPoint).lengthSq
            if (distance < bestDistance) {
                bestDistance = distance
                best = index
            }
        }
        return best
    }

    /**
     * Separates the tree below [decouplerIndex] into its own vessel. The decoupler goes with the
     * half thrown away, unless it's a clamp that [Decoupler.stays], which sets its load down beside
     * the craft. Returns the kept parts' old indices, or null if there's nothing to split.
     */
    private fun splitAt(vessel: Vessel, decouplerIndex: Int): List<Int>? {
        val clamp = vessel.defs[decouplerIndex].module<Decoupler>()?.stays == true
        val separating = vessel.design.subtreeOf(decouplerIndex).toSet().let { if (clamp) it - decouplerIndex else it }
        val remaining = vessel.design.parts.indices.filter { it !in separating }
        if (separating.isEmpty() || remaining.isEmpty()) return null

        val ejection = vessel.defs[decouplerIndex].module<Decoupler>()?.ejectionImpulse ?: 0.0

        // Capture the motion before either design is rebuilt.
        val position = vessel.body.position.copy()
        val orientation = vessel.body.orientation.copy()
        val angularVelocity = vessel.body.angularVelocity.copy()

        // The part hanging under an engine keeps the shell round it as its stage drops away.
        val shrouds = com.rm.apogee.core.craft.Shrouds.of(vessel.design, catalog)
        val discarded = buildSubDesign(vessel.design, separating.sorted(), keepShrouds = shrouds)
        val kept = buildSubDesign(vessel.design, remaining, firedStages = vessel.currentStage)

        // Look up both halves' defs first: replaceStructure swaps vessel.defs for the kept subset,
        // so the original indices are wrong after it.
        val originalDefs = vessel.defs
        val keptDefs = kept.indices.map { originalDefs[it] }
        val discardedDefs = discarded.indices.map { originalDefs[it] }

        // The half that falls away becomes a new vessel at its own centre of mass, moving as that
        // point was, with its parts as they were (tanks, fired, damage, heat). Worked out from the
        // whole craft, so before the kept half is rebuilt.
        val centre = pieceCentre(vessel, discarded.indices, Vec3()).copy()
        val pointVelocity = vessel.body.velocityAtOffset(centre, Vec3())
        val debris = Vessel(
            id = VesselId(nextVesselId++),
            design = discarded.design,
            defs = discardedDefs,
            referenceBodyId = vessel.referenceBodyId,
        )
        debris.inheritParts(vessel, discarded.indices)
        // Let go while burning, it keeps burning at its throttle until it's dry.
        debris.control.throttle = vessel.control.throttle
        debris.body.orientation.setTo(orientation)
        debris.body.linearVelocity.setTo(pointVelocity)
        debris.body.angularVelocity.setTo(angularVelocity)
        debris.body.position.setTo(position).addInPlace(centre)
        debris.recomputeMass(shiftBodyPosition = false)
        // A load set down, not a spent stage, so it keeps its owner and is named for what it is.
        if (clamp) {
            debris.owner = vessel.owner
            debris.ownerName = vessel.ownerName
            debris.name = discardedDefs.firstOrNull { it.hasModule<com.rm.apogee.core.part.Command>() }?.title
                ?: discardedDefs.maxByOrNull { it.dryMass }?.title ?: debris.name
        }

        // The half that keeps flying, at the same place in its sequence.
        vessel.replaceStructure(kept.design, keptDefs, kept.indices)
        reseat(vessel)
        if (clamp) {
            // Lifted off and set down next to the truck, not pushed away.
            setDownBeside(vessel, debris)
            vesselsById[debris.id] = debris
            program?.undocked(this, vessel, debris)
            logbooks.cameOff(this, vessel, debris, undocked = true)
            justSeparated[pairKey(vessel.id.raw, debris.id.raw)] = time + SEPARATION_GRACE
            pendingEvents.add(WorldEvent.VesselStructureChanged(vessel.id))
            pendingEvents.add(WorldEvent.VesselSpawned(debris.id))
            return kept.indices
        }

        // Push the halves apart along the long axis, or sideways for a radial decoupler.
        scratch.setTo(Vec3.unitY())
        orientation.rotate(scratch, scratch)
        val separation = scratch.copy()
        if (originalDefs[decouplerIndex].module<Decoupler>()?.radial == true) {
            val out = Vec3().setTo(centre).addScaledInPlace(separation, -(centre dot separation))
            if (out.lengthSq > 1e-9) separation.setTo(out).normalizeInPlace().negateInPlace()
        }

        if (ejection > 0.0) {
            scratch.setTo(separation).mulInPlace(ejection)
            vessel.body.applyImpulse(scratch)
            scratch.setTo(separation).mulInPlace(-ejection)
            debris.body.applyImpulse(scratch)
        }
        // Nudge them apart in space too, so they don't start inside each other.
        scratch.setTo(separation).mulInPlace(-SEPARATION_CLEARANCE)
        debris.body.position.addInPlace(scratch)

        vesselsById[debris.id] = debris
        program?.cameOff(this, vessel, debris)
        logbooks.cameOff(this, vessel, debris, undocked = false)
        // The halves overlap as they part and can meet again if the craft turns or the spent half
        // drags more. Neither is a collision.
        justSeparated[pairKey(vessel.id.raw, debris.id.raw)] = time + SEPARATION_GRACE
        pendingEvents.add(WorldEvent.VesselStructureChanged(vessel.id))
        pendingEvents.add(WorldEvent.VesselSpawned(debris.id))
        return kept.indices
    }

    /**
     * Puts [load] on the ground to [truck]'s right, [SET_DOWN_CLEARANCE] clear of it, upright as its
     * design stands, on its lowest part and moving with the ground.
     */
    private fun setDownBeside(truck: Vessel, load: Vessel) {
        val attractor = attractorFor(truck)
        val up = Vec3().setTo(truck.body.position).normalizeInPlace()
        val right = truck.body.orientation.rotate(Vec3(1.0, 0.0, 0.0), Vec3())
        right.addScaledInPlace(up, -(right dot up)).normalizeInPlace()
        // Upright, keeping its heading.
        val loadUp = load.body.orientation.rotate(load.design.orientation.up, Vec3())
        load.body.orientation.setTo(com.rm.apogee.core.math.quatFromTo(loadUp, up) * load.body.orientation).normalizeInPlace()
        // Out to the side by both their half-widths and a bit more.
        val out = truck.contactRadius.coerceAtMost(halfWidth(truck, right)) + halfWidth(load, right) + SET_DOWN_CLEARANCE
        val centre = Vec3().setTo(truck.body.position).addScaledInPlace(right, out)
        attractor.rotationAt(time, scratchRotation)
        val direction = attractor.toBodyFixed(centre, scratchRotation, Vec3()).normalizeInPlace()
        val ground = attractor.solidRadiusInBodyFrame(direction)
        val along = Vec3().setTo(centre).normalizeInPlace()
        load.body.position.setTo(along).mulInPlace(ground + lowestExtentAlong(load, along) + 0.02)
        attractor.surfaceVelocityAt(load.body.position, load.body.linearVelocity)
        attractor.angularVelocity(load.body.angularVelocity)
    }

    /** How far [vessel]'s contact points reach from its centre along [direction], in metres. */
    private fun halfWidth(vessel: Vessel, direction: Vec3): Double {
        var most = 0.0
        val offset = Vec3()
        for (i in vessel.defs.indices) for (p in vessel.defs[i].contactPoints.indices) {
            vessel.contactOffsetWorld(i, p, offset)
            most = maxOf(most, offset dot direction)
        }
        return most
    }

    private class SubDesign(val design: CraftDesign, val indices: List<Int>)

    /**
     * Rebuilds a design from some of its parts, remapping the parent indices. Empty stages are
     * dropped, except the first [firedStages], kept as placeholders so later stages keep their
     * numbers.
     */
    private fun buildSubDesign(
        source: CraftDesign, keep: List<Int>, firedStages: Int = 0,
        keepShrouds: Array<com.rm.apogee.core.craft.Shroud?>? = null,
    ): SubDesign {
        val remap = HashMap<Int, Int>(keep.size)
        keep.forEachIndexed { newIndex, oldIndex -> remap[oldIndex] = newIndex }

        val parts = keep.map { oldIndex ->
            val part = source.parts[oldIndex]
            val newParent = remap[part.parentIndex] ?: -1
            PlacedPart(
                partId = part.partId,
                position = part.position.copy(),
                rotation = part.rotation.copy(),
                parentIndex = newParent,
                parentNodeId = part.parentNodeId,
                ownNodeId = part.ownNodeId,
                symmetryGroup = part.symmetryGroup,
                dockedTo = if (part.dockedTo >= 0) remap[part.dockedTo] ?: -1 else -1,
                dockedFrom = part.dockedFrom.takeIf { part.dockedTo >= 0 && remap.containsKey(part.dockedTo) },
                shroud = keepShrouds?.getOrNull(oldIndex) ?: part.shroud,
            )
        }

        val stages = source.stages.map { stage ->
            com.rm.apogee.core.craft.Stage(
                stage.activatedParts.mapNotNull { remap[it] }
            )
        }.filterIndexed { index, stage -> index < firedStages || stage.activatedParts.isNotEmpty() }

        // A copy, so the orientation comes too.
        return SubDesign(source.copy(parts = parts, stages = stages), keep)
    }

    // --- the step -----------------------------------------------------------

    /**
     * Moves forward one fixed timestep. Vessels go in the order they were added, which is stable
     * since ids only go up and the map keeps insertion order.
     */
    fun step(dt: Double) {
        tickEnd = time + dt
        // The first tick after a world's made or restored, then once a second.
        if (scope == null && (calmCheckedAt < 0L || tick - calmCheckedAt >= CALM_BASES_EVERY)) {
            calmCheckedAt = tick
            calmBases()
        }
        for (vessel in vesselsById.values) {
            if (!inScope(vessel)) continue
            val attractor = attractorFor(vessel)
            val body = vessel.body
            // Marks it as at the end of this tick, for craft still at the start that measure
            // against it.
            vessel.movedTick = tick

            // Dormant craft ride the planet's rotation and aren't simulated, so parked craft and
            // bases cost almost nothing.
            if (vessel.dormant) {
                // Asleep on a deck: posed from the deck once everything has moved. Someone standing
                // there is still out in the weather, on a platform afloat or not.
                if (vessel.ridingOn != null) {
                    if (walking.walkerOf(vessel) != null) restingCold(vessel, attractor, dt)
                    continue
                }
                if (vessel.afloat) followSea(vessel, attractor, waves = true, dt = dt) else {
                    followGround(vessel, attractor)
                    // Parked on low land as a tsunami floods it, or on ground a quake shakes: woken to
                    // float or be shaken. Warp is held down for it as either comes (see [floodWarpLimit]).
                    if (flooded(vessel, attractor) || shaken(vessel, attractor)) vessel.wake()
                }
                // Someone standing still outside still gets cold in a blizzard, or warms out of one.
                if (!vessel.afloat && walking.walkerOf(vessel) != null) restingCold(vessel, attractor, dt)
                // Parked in crushing air (Caligo's floor) or too deep in the sea, it's still crushed.
                val air = attractor.atmosphere
                val deep = attractor.ocean != null && attractor.altitudeOf(vessel.body.position) < -WATER_PARKED_SAFE
                if (!isDebris(vessel) && (deep || air != null && air.pressureAt(attractor.altitudeOf(vessel.body.position)) > CRUSH_FLOOR)) {
                    hostile(vessel, attractor, dt)
                    if (vessel.id in pendingBreakUps) vessel.wake()
                }
                continue
            }

            if (!attended(vessel) && !isDebris(vessel) && !unattendedNeedsPhysics(vessel)) {
                advanceUnattended(vessel, dt)
                continue
            }

            body.clearAccumulators()
            vessel.clearForces()

            // Just woken: bring its power ledger up to now before anything draws on it.
            if (!vessel.powerSettledAt.isNaN() && time - vessel.powerSettledAt > 1.0) settlePower(vessel, time)
            // No power, no autopilot.
            if (!vessel.powered && (vessel.control.autoBurn || vessel.control.autoLand)) {
                vessel.control.autoBurn = false
                vessel.control.autoLand = false
                vessel.control.throttle = 0.0
                vessel.control.autopilotNote = "No power"
            }

            // Before any force: elevons move in the drag pass and gimbals in thrust, both acting on
            // what SAS asks for this tick.
            if (vessel.control.autoBurn) autoBurn(vessel, attractor)
            if (!vessel.control.autoLand) vessel.landStarted = false
            val landing = if (vessel.control.autoLand) autoLand(vessel, attractor, dt) else null
            val landingItself = vessel.control.autoLand
            if (vessel.control.cruise && !landingItself) flyCruise(vessel, attractor, dt)
            vessel.control.stickTilts = false
            if (vessel.control.keeping && !landingItself) flyKeeper(vessel, attractor, dt)
            val cruising = (vessel.control.cruise || vessel.control.keeping || landingItself) && landing == null
            // Current for this tick's parts and air, not the last drag pass's.
            // Struck by lightning: no assist for a few seconds, as with no charge.
            val live = vessel.powered && !vessel.stunned(time)
            if (live && vessel.control.sasEnabled) forces.assistFigures(vessel, attractor, time)
            if (live) stabilityAssist.update(vessel, dt, landing ?: if (cruising) null else holdDirection(vessel, attractor), onEngines = landing != null)
            else stabilityAssist.idle(vessel)
            raiseGearAfterTakeoff(vessel, attractor)
            updatePose(vessel, dt)
            // Someone on foot: kept upright, the stick walks them.
            val walker = walking.walkerOf(vessel)
            val hold = if (walker != null && vessel.ladderVessel >= 0) heldLadder(vessel, dt) else null
            val water = if (walker != null && hold == null) waterFor(vessel, attractor) else null
            if (walker != null) walking.stand(vessel, walker, attractor, hold, water)
            else { vessel.onFeet = false; vessel.walking = false; vessel.swimming = false }

            forces.applyGravity(vessel, attractor)
            forces.applyThrust(vessel, attractor, dt, time)
            // The air at its centre of mass, once per tick. Gusts along its length come in the drag
            // pass.
            val weather = weatherFor(attractor)
            attractor.rotationAt(time, weatherRotation)
            val steady = steadyWind
            if (steady != null && attractor.atmosphere != null) {
                vessel.air.clear()
                vessel.airSampledAt = Double.NaN
                attractor.toBodyFixed(body.position, weatherRotation, weatherPoint).normalizeInPlace()
                // East and north at the craft, from the planet's spin about +Y.
                scratchEast.setTo(0.0, 1.0, 0.0).crossInPlace(weatherPoint).normalizeInPlace()
                scratchNorth.setTo(weatherPoint).crossInPlace(scratchEast)
                vessel.air.wind.setTo(scratchEast).mulInPlace(steady.x).addScaledInPlace(scratchNorth, steady.y)
            } else if (weather != null) {
                attractor.toBodyFixed(body.position, weatherRotation, weatherPoint)
                // Reused for a few hundredths of a second or a few metres: the air doesn't change
                // faster, and sampling it is too dear for phones at high warp.
                val age = time - vessel.airSampledAt
                if (vessel.airSampledAt.isNaN() || age < 0.0 || age >= AIR_KEEP ||
                    vessel.airSampledWhere.distanceTo(weatherPoint) > AIR_MOVE) {
                    weather.sample(weatherPoint, time, vessel.air)
                    vessel.airSampledAt = time
                    vessel.airSampledWhere.setTo(weatherPoint)
                }
            } else {
                vessel.air.clear()
                vessel.airSampledAt = Double.NaN
            }
            forces.applyDrag(vessel, attractor, weather, weatherRotation, time, dt)
            // Rotors and gas cells, after the drag pass has sampled this tick's air.
            rotors.apply(vessel, attractor, weatherRotation, time, dt)
            aerostatics.apply(vessel, attractor)
            for (i in 0 until forces.tornCount) {
                val index = forces.tornParachutes[i]
                pendingEvents.add(
                    WorldEvent.PartFailed(
                        vessel.id, index, "${vessel.defs[index].title} tore away",
                    )
                )
            }
            for (i in 0 until forces.overstressedCount) {
                detach(vessel, forces.overstressed[i], "snapped off under load")
            }
            vessel.waterTorque.setTo(vessel.body.torque)
            hydrostatics.apply(vessel, attractor, time, dt)
            // What the water turned it by, less what was handed to Stress, while it settles after
            // reaching the water. Settled, the water's steady torque is what balances a sail's or
            // a load's, so it counts again.
            val settling = 1.0 - ((vessel.waterTime - Hydrostatics.POUNDING_SETTLE) / Hydrostatics.POUNDING_SETTLE).coerceIn(0.0, 1.0)
            vessel.waterTorque.negateInPlace().addInPlace(vessel.body.torque).subInPlace(hydrostatics.recordedTorque).mulInPlace(settling)
            if (hydrostatics.splashCount > 0) {
                for (i in 0 until hydrostatics.splashCount) {
                    impactNormal.setTo(vessel.body.position).normalizeInPlace()
                    impact(vessel, hydrostatics.splashParts[i], hydrostatics.splashSpeeds[i], impactNormal, water = true)
                }
                pendingBreakUps.add(vessel.id)
            }
            if (vessel.stunned(time)) vessel.wheelWork = 0.0 else forces.applyReactionWheels(vessel, attractor)
            forces.applyRcs(vessel, dt)
            stress.update(vessel, dt)
            for (i in 0 until stress.snappedCount) detach(vessel, stress.snapped[i], "tore off under load")
            heat.update(vessel, attractor, dt, system.sunStrength(attractor.id, body.position, time))
            vessel.hottest = heat.hottest
            vessel.hottestPart = heat.hottestPart
            if (heat.burntCount > 0) {
                pendingBreakUps.add(vessel.id)
                breakUpCause[vessel.id] = "burnt up"
            }
            hostile(vessel, attractor, dt)
            ballast(vessel, attractor, dt)

            // Integration and contact are substepped together when moving fast near the ground.
            // Forces aren't redone per substep; they change much more slowly than the geometry.
            burnBefore.setTo(body.linearVelocity)
            val substeps = contactSubsteps(vessel, attractor, dt)
            val h = dt / substeps
            val decks = decksNear(vessel)
            contacts.quakes = quakesFor(attractor)
            for (substep in 0 until substeps) {
                body.integrate(h)
                // Test against the ground as it is at the end of this substep. It turns at 175 m/s
                // at the equator, so a substep behind is metres off on a steep slope.
                contacts.resolve(vessel, attractor, h, time + (substep + 1) * h, substep > 0, tickGroundBelow, tickGroundSlack)
                // Decks stepped before this craft are at the end of the tick, those after at the
                // start. This craft is (substep + 1) * h in.
                contacts.resolveOnCraft(vessel, attractor, decks, h, tick, dt, (substep + 1) * h)
            }
            vessel.standingOn = contacts.deckUnder
            // Wake the deck to take the weight.
            contacts.deckUnder?.wake()
            // Boulders and trunks go in the same report as the ground.
            scatterContacts.resolve(vessel, attractor, time + dt, contacts.report, felledScatter, tickGroundBelow, tickGroundSlack,
                if (contacts.shaking) contacts.shakeVelocity else null) { fell(it) }
            val report = contacts.report
            vessel.touchingGround = report.hadContact
            if (report.hadContact) vessel.trip?.let { if (it.airborne && report.worstImpactSpeed > it.hit) it.hit = report.worstImpactSpeed }
            if (!vessel.rightingStart.isNaN()) stepRighting(vessel, attractor)
            crossRings(vessel, attractor)
            // Molten ground: whatever touches it is gone.
            if (report.lavaPart >= 0 && vessel.damage(report.lavaPart, 1.0)) {
                pendingBreakUps.add(vessel.id)
                breakUpCause[vessel.id] = "lost in the lava"
            }
            if (walker != null) {
                walking.move(vessel, walker, attractor, hold, dt, water)
                walking.swing(vessel, walker, attractor, hold, dt)
                cold(vessel, attractor, water, dt)
            }
            vessel.groundContacts = report.contactCount
            vessel.countGrounded(report.hadContact, dt)

            // Mass changes as propellant burns, and the centre of mass moves with it.
            if (vessel.burning) vessel.recomputeMassIfChanged()
            if (report.hadContact && report.worstImpactSpeed > TOUCHDOWN_REPORT_SPEED) {
                pendingEvents.add(WorldEvent.Touchdown(vessel.id, report.worstImpactSpeed))
            }
            if (report.impactCount > 0) {
                for (i in 0 until report.impactCount) {
                    impactNormal.setTo(report.impactNormals[i * 3], report.impactNormals[i * 3 + 1], report.impactNormals[i * 3 + 2])
                    impact(vessel, report.impactParts[i], report.impactSpeeds[i], impactNormal)
                }
                pendingBreakUps.add(vessel.id)
            }

            if (vessel.plannedBurns.isNotEmpty()) trackBurn(vessel, attractor, dt)
            if (!isDebris(vessel)) {
                attractor.surfaceVelocityAt(body.position, scratchIndustry).subInPlace(body.linearVelocity)
                val still = vessel.touchingGround && scratchIndustry.length < Industry.STILL
                industry.step(vessel, attractor, tickEnd, dt, still, vessel.powered)
                power.step(vessel, attractor, tickEnd, dt)
                vessel.powerSettledAt = tickEnd
                tearWings(vessel, attractor)
                if (!vessel.touchingGround) survey(vessel, attractor, dt)
            }
            considerSleeping(vessel, report)
            crossInfluence(vessel, tickEnd)
        }

        // Craft asleep on decks follow them. If the deck's gone they wake.
        for (vessel in vesselsById.values) {
            if (!inScope(vessel)) continue
            val deckId = vessel.ridingOn ?: continue
            val deck = vesselsById[deckId]
            if (deck == null || deck.referenceBodyId != vessel.referenceBodyId) vessel.wake() else vessel.followRide(deck)
        }

        // Craft against craft, once everything has moved, since a pair needs both in their new
        // places. It isn't interleaved with terrain contact, which at 60 Hz nobody can see.
        stepOrder.clear()
        for (vessel in vesselsById.values) if (inScope(vessel)) stepOrder.add(vessel)
        if (justSeparated.isNotEmpty()) justSeparated.values.removeAll { it < time }
        val impacts = craftContacts.resolve(stepOrder, dt)
        // Anything touched wakes, hurt or not, or a sleeping base would act like a wall.
        for (i in 0 until craftContacts.touchedCount) {
            vesselsById[VesselId(craftContacts.touched[i])]?.wake()
        }
        for (i in 0 until impacts.count) {
            val struck = vesselsById[VesselId(impacts.vessels[i])] ?: continue
            impactNormal.setTo(impacts.normals[i * 3], impacts.normals[i * 3 + 1], impacts.normals[i * 3 + 2])
            impact(struck, impacts.parts[i], impacts.speeds[i], impactNormal)
            pendingBreakUps.add(struck.id)
        }
        stepDocking(dt, stepOrder)
        if (scope == null) {
            stepRefuelling(dt)
            stepUnloading(dt)
        }
        resolveExplosions()
        if (pendingBreakUps.isNotEmpty() || pendingDetach.isNotEmpty()) {
            val ids = LinkedHashSet(pendingBreakUps).apply { addAll(pendingDetach.keys) }
            for (id in ids) vesselsById[id]?.let {
                breakUp(it, cause = breakUpCause[id] ?: "struck", detached = pendingDetach[id] ?: emptySet())
            }
            pendingBreakUps.clear()
            pendingDetach.clear()
            breakUpCause.clear()
        }

        // A bubble's own pass: the world's clockwork is the world's pass's to do.
        if (scope != null) {
            if (pendingDestruction.isNotEmpty()) {
                for ((id, reason) in pendingDestruction) destroy(id, reason)
                pendingDestruction.clear()
            }
            time += dt
            fireStagesDue()
            return
        }

        if (fragmentExpiry.isNotEmpty() && tick % FRAGMENT_CHECK_TICKS == 0L) {
            val iterator = fragmentExpiry.entries.iterator()
            while (iterator.hasNext()) {
                val (id, at) = iterator.next()
                if (id !in vesselsById) iterator.remove()
                else if (at < time) {
                    iterator.remove()
                    pendingDestruction.add(id to "cleared away")
                }
            }
        }

        if (pendingDestruction.isNotEmpty()) {
            for ((id, reason) in pendingDestruction) destroy(id, reason)
            pendingDestruction.clear()
        }

        if (tick % LIGHTNING_CHECK_TICKS == 0L && !isReplica) strikeLightning(tickEnd)
        if (tick % LIGHTNING_CHECK_TICKS == 0L && !isReplica) hail(tickEnd)
        if (tick % REPAIR_CHECK_TICKS == 0L) repairStructures()
        if (tick % CREW_CHECK_TICKS == 0L) reconcileCrew()
        if (tick % SIGNAL_CHECK_TICKS == 0L) {
            // Reweigh whatever the drills and converters moved.
            for (vessel in vesselsById.values) if (vessel.industryMoved) { vessel.industryMoved = false; vessel.recomputeMass() }
            for (vessel in vesselsById.values) {
                if (!vessel.dormant && !isDebris(vessel) && vessel.id.raw !in bubbles && Comms.needsSignal(vessel)) refreshSignal(vessel, tickEnd)
            }
        }
        if (tick % POWER_CHECK_TICKS == 0L) {
            // Founded and parked craft keep a ledger instead of stepping.
            for (vessel in vesselsById.values) if ((vessel.anchored || (vessel.dormant && !isDebris(vessel))) && vessel.id.raw !in bubbles) settlePower(vessel, tickEnd)
        }

        watchCareer(look = tick % com.rm.apogee.core.career.Program.LOOK_TICKS == 0L)
        tick++
        time += dt
        fireStagesDue()
    }

    /**
     * Lightning since the last look, up to [until]. Each strike below [LIGHTNING_CEILING] goes to
     * one craft within reach: the tallest over the ground, nearer ones first, and a tall craft
     * reaches further for it. Craft in a bubble get theirs on its clock, among themselves.
     */
    private fun strikeLightning(until: Double) {
        val from = if (lightningCheckedTo.isNaN()) until - LIGHTNING_CHECK_TICKS / 60.0 else lightningCheckedTo
        lightningCheckedTo = until
        strikeLightning(null, from, until)
        if (bubbles.isEmpty()) return
        // Each bubble in order of its first craft, so the events come out the same each run.
        val seen = LinkedHashSet<Bubble>()
        for (vessel in vesselsById.values) bubbles[vessel.id.raw]?.let { seen.add(it) }
        for (bubble in seen) {
            val since = if (bubble.lightningCheckedTo.isNaN()) bubble.time - LIGHTNING_CHECK_TICKS / 60.0 else bubble.lightningCheckedTo
            bubble.lightningCheckedTo = bubble.time
            strikeLightning(bubble, since, bubble.time)
        }
    }

    /** Lightning from [from] to [until] on the craft in [bubble], or outside any for null. */
    private fun strikeLightning(bubble: Bubble?, from: Double, until: Double) {
        if (until <= from) return
        strikeTargets.clear()
        for (vessel in vesselsById.values) {
            if (bubbles[vessel.id.raw] !== bubble) continue
            val attractor = attractorFor(vessel)
            val weather = weatherFor(attractor) ?: continue
            attractor.rotationAt(until, weatherRotation)
            attractor.toBodyFixed(vessel.body.position, weatherRotation, weatherPoint)
            val height = weatherPoint.length - attractor.radius
            if (height > LIGHTNING_CEILING) continue
            weatherPoint.normalizeInPlace()
            strikesFound.clear()
            weather.strikes(weatherPoint, from, until, strikesFound)
            if (strikesFound.isEmpty()) continue
            var top = Double.NaN
            for (strike in strikesFound) {
                val horizontal = strike.direction.distanceTo(weatherPoint) * attractor.radius
                val near = LIGHTNING_REACH + vessel.contactRadius
                if (horizontal > near + LIGHTNING_TALLEST) continue
                if (top.isNaN()) top = topOverGround(vessel, attractor, weatherPoint).coerceIn(0.0, LIGHTNING_TALLEST)
                if (horizontal > near + top) continue
                val score = top - LIGHTNING_NEARNESS * horizontal
                val best = strikeTargets[strike.id]
                if (best == null || score > best.score || (score == best.score && vessel.id.raw < best.vessel.id.raw)) {
                    strikeTargets[strike.id] = StrikeTarget(strike, vessel, score)
                }
            }
        }
        if (strikeTargets.isEmpty()) return
        for (target in strikeTargets.values.sortedWith(compareBy<StrikeTarget>({ it.strike.time }, { it.strike.id }))) {
            hitByLightning(target.vessel, target.strike)
        }
    }

    private class StrikeTarget(val strike: Strike, val vessel: Vessel, val score: Double)

    private val strikeTargets = HashMap<Long, StrikeTarget>()

    /** [vessel]'s highest part, against the local vertical, or -1; its height over the craft's middle in [highestHeight]. */
    private fun highestPart(vessel: Vessel): Int {
        lightningUp.setTo(vessel.body.position).normalizeInPlace()
        var highest = -1
        var best = Double.NEGATIVE_INFINITY
        for (i in vessel.defs.indices) {
            if (vessel.isBroken(i) || vessel.health[i] <= 0.0) continue
            vessel.partOffsetWorld(i, lightningOffset)
            val h = (lightningOffset dot lightningUp) + vessel.defs[i].boundsHalfExtents.let { maxOf(it.x, it.y, it.z) }
            if (h > best) { best = h; highest = i }
        }
        highestHeight = best
        return highest
    }

    private var highestHeight = 0.0
    private val lightningUp = Vec3()
    private val lightningOffset = Vec3()

    /** How far [vessel]'s top is over the ground or sea under it, in metres. [direction] is its place, unit, body-fixed. */
    private fun topOverGround(vessel: Vessel, attractor: CelestialBody, direction: Vec3): Double {
        var centre = attractor.heightAboveTerrain(vessel.body.position, direction)
        if (attractor.ocean != null) centre = minOf(centre, attractor.altitudeOf(vessel.body.position))
        if (highestPart(vessel) < 0) return centre
        return centre + highestHeight
    }

    /**
     * Lightning through [vessel]: most of its charge gone and its probe cores, stability assist
     * and wheels out for a few seconds; the part it hit hurt, and broken only by a big strike.
     * Crew are fine inside. Someone on foot loses most of the suit's charge and nothing else.
     * Buildings, masts and towers take it to ground.
     */
    private fun hitByLightning(vessel: Vessel, strike: Strike) {
        vessel.wake()
        val highest = highestPart(vessel)
        val energy = strike.energy.coerceIn(0.0, 1.0)
        val category = if (highest >= 0) vessel.defs[highest].category else null
        if (highest < 0 || category == com.rm.apogee.core.part.PartCategory.STRUCTURE || category == com.rm.apogee.core.part.PartCategory.BASE) {
            pendingEvents.add(WorldEvent.LightningHit(vessel.id, strike.id, -1))
            return
        }
        val charge = vessel.amountOf(com.rm.apogee.core.part.ResourceType.ELECTRIC_CHARGE)
        if (charge > 0.0) vessel.drawCharge(charge * (LIGHTNING_DRAIN + LIGHTNING_DRAIN_MORE * energy))
        if (walking.walkerOf(vessel) != null) {
            pendingEvents.add(WorldEvent.LightningHit(vessel.id, strike.id, -1))
            return
        }
        vessel.stunnedUntil = maxOf(vessel.stunnedUntil, strike.time + LIGHTNING_STUN + LIGHTNING_STUN_MORE * energy)
        // A probe goes limp: the stick it was given is lost with its core.
        if (!vessel.hasCrew()) {
            vessel.control.pitch = 0.0; vessel.control.yaw = 0.0; vessel.control.roll = 0.0
        }
        val knocked = lightningBreaks(weatherConfig?.seed ?: 0, strike) && vessel.breakPart(highest)
        val destroyed = vessel.damage(highest, LIGHTNING_DAMAGE + LIGHTNING_DAMAGE_MORE * energy)
        pendingEvents.add(WorldEvent.LightningHit(vessel.id, strike.id, if (knocked || destroyed) highest else -1))
        if (knocked) {
            pendingEvents.add(
                WorldEvent.PartFailed(vessel.id, highest, "${vessel.defs[highest].title} was struck by lightning"),
            )
        }
        if (destroyed) {
            pendingBreakUps.add(vessel.id)
            breakUpCause[vessel.id] = "struck by lightning"
        }
    }

    /**
     * Hail since the last look, up to [worldUntil], at every [HAIL_STEP] of universe time in it, so a
     * craft parked through a warp takes what it would have stepping. Light parts open to the sky
     * dent (see [hailFragility]); heavy ones and those under others or inside a fairing don't.
     * Each craft over its own span, so one in a bubble takes its hail on the bubble's clock. Tornado
     * debris over the same span ([debris]).
     */
    private fun hail(worldUntil: Double) {
        if (hailCheckedTo.size > vesselsById.size) hailCheckedTo.keys.retainAll { VesselId(it) in vesselsById }
        for (vessel in vesselsById.values) {
            if (isDebris(vessel)) continue
            val until = bubbles[vessel.id.raw]?.time ?: worldUntil
            val seen = hailCheckedTo[vessel.id.raw]
            val from = if (seen == null) until - LIGHTNING_CHECK_TICKS / 60.0 else maxOf(seen, until - HAIL_LONGEST)
            hailCheckedTo[vessel.id.raw] = until
            val first = kotlin.math.floor(from / HAIL_STEP).toLong() + 1
            val last = kotlin.math.floor(until / HAIL_STEP).toLong()
            val count = (last - first + 1).toInt().coerceAtLeast(0)
            if (hailSeen.size < count) hailSeen = DoubleArray(count)
            val attractor = attractorFor(vessel)
            val weather = weatherFor(attractor) ?: continue
            if (!weather.hailPossible && !weather.debrisPossible) continue
            val altitude = attractor.altitudeOf(vessel.body.position)
            if (altitude > HAIL_CEILING || (attractor.ocean != null && altitude < -1.0)) continue
            attractor.rotationAt(until, hailRotation)
            attractor.toBodyFixed(vessel.body.position, hailRotation, hailPoint).normalizeInPlace()
            if (weather.debrisPossible) debris(vessel, attractor, weather, altitude, from, until)
            if (!weather.hailPossible || count == 0) continue
            if (vessel.defs.indices.none { hailFragility(vessel.defs[it]) > 0.0 && vessel.health[it] > 0.0 }) continue
            var any = false
            for (k in 0 until count) {
                val h = weather.hailAt(hailPoint, altitude, (first + k) * HAIL_STEP)
                hailSeen[k] = h
                if (h >= HAIL_LEAST) any = true
            }
            if (!any) continue
            val exposed = hailExposed(vessel)
            var lost = false
            for (k in 0 until count) {
                val h = hailSeen[k]
                if (h < HAIL_LEAST) continue
                for (i in exposed) {
                    if (vessel.damage(i, HAIL_RATE * hailFragility(vessel.defs[i]) * h * h * HAIL_STEP)) lost = true
                }
            }
            if (lost) {
                pendingBreakUps.add(vessel.id)
                breakUpCause[vessel.id] = "broken by hail"
            }
        }
    }

    /**
     * Debris from a land tornado knocking [vessel] (at [hailPoint], [altitude] over datum) after
     * [from] up to [until], at every [DEBRIS_STEP] of universe time in it: each step a hashed chance
     * of a knock on a hashed part open to it (as hail's), light parts hurt most, structures and
     * bases not at all. Nothing is stepped unless a tornado could be near in the span.
     */
    private fun debris(vessel: Vessel, attractor: CelestialBody, weather: com.rm.apogee.core.weather.Weather, altitude: Double, from: Double, until: Double) {
        val first = kotlin.math.floor(from / DEBRIS_STEP).toLong() + 1
        val last = kotlin.math.floor(until / DEBRIS_STEP).toLong()
        if (last < first) return
        val terrain = attractor.terrain ?: return
        val agl = altitude - maxOf(terrain.elevation(hailPoint), if (attractor.ocean != null) 0.0 else -1e9)
        if (agl > com.rm.apogee.core.weather.Tornadoes.DEBRIS_TOP) return
        if (vessel.defs.indices.none { debrisFragility(vessel.defs[it]) > 0.0 && vessel.health[it] > 0.0 }) return
        if (!weather.debrisMaybe(hailPoint, first * DEBRIS_STEP, last * DEBRIS_STEP)) return
        var exposed: List<Int>? = null
        val seed = weatherConfig?.seed ?: 0
        val idLow = vessel.id.raw.toInt(); val idHigh = (vessel.id.raw ushr 32).toInt()
        var lost = false
        for (step in first..last) {
            val d = weather.debrisAt(hailPoint, agl, step * DEBRIS_STEP)
            if (d < DEBRIS_LEAST) continue
            if (com.rm.apogee.core.terrain.Noise.hash(seed + 0x0DEB, idLow, idHigh, step.toInt()) >= (DEBRIS_KNOCKS * d * DEBRIS_STEP).coerceAtMost(1.0)) continue
            val open = exposed ?: hailExposed(vessel, ::debrisFragility).also { exposed = it }
            val n = open.size
            if (n == 0) return
            val i = open[(com.rm.apogee.core.terrain.Noise.hash(seed + 0x0DEC, idLow, idHigh, step.toInt()) * n).toInt().coerceIn(0, n - 1)]
            if (vessel.health[i] <= 0.0) continue
            val hurt = debrisFragility(vessel.defs[i])
            if (hurt <= 0.0) continue
            val size = 0.5 + com.rm.apogee.core.terrain.Noise.hash(seed + 0x0DED, idLow, idHigh, step.toInt())
            if (vessel.damage(i, DEBRIS_DAMAGE * size * d * hurt)) lost = true
        }
        if (lost) {
            pendingBreakUps.add(vessel.id)
            breakUpCause[vessel.id] = "broken by flying debris"
        }
    }

    /** How hard flying debris hurts a part: as hail does light ones, a little for the rest, structures and bases not at all. */
    internal fun debrisFragility(def: com.rm.apogee.core.part.PartDef): Double {
        if (def.category == com.rm.apogee.core.part.PartCategory.STRUCTURE || def.category == com.rm.apogee.core.part.PartCategory.BASE) return 0.0
        return maxOf(hailFragility(def), DEBRIS_STURDY)
    }

    private var hailSeen = DoubleArray(64)
    private val hailRotation = Quat.identity()
    private val hailPoint = Vec3()
    private val hailOffset = Vec3()
    private val hailOther = Vec3()
    private val hailFragilities = HashMap<String, Double>()

    /**
     * How easily hail dents a part, 0..1 of [HAIL_RATE]. Panels, aerials, chutes, lamps and wings,
     * rotors and sails, by how light they are for their broadest face: a thin panel full, a stubby
     * fin or a dish packed small a quarter. Everything else, and buildings and bases, not at all.
     */
    internal fun hailFragility(def: com.rm.apogee.core.part.PartDef): Double = hailFragilities.getOrPut(def.id) {
        if (def.category == com.rm.apogee.core.part.PartCategory.STRUCTURE || def.category == com.rm.apogee.core.part.PartCategory.BASE) return@getOrPut 0.0
        val kind = when {
            def.module<com.rm.apogee.core.part.SolarPanel>() != null -> 1.0
            def.module<com.rm.apogee.core.part.Antenna>() != null && def.module<com.rm.apogee.core.part.Command>() == null -> 0.8
            def.module<com.rm.apogee.core.part.Parachute>() != null -> 0.6
            def.module<com.rm.apogee.core.part.Lamp>() != null -> 0.6
            def.module<com.rm.apogee.core.part.AeroSurface>() != null || def.module<com.rm.apogee.core.part.Rotor>() != null ||
                def.module<com.rm.apogee.core.part.Sail>() != null -> 0.3
            else -> return@getOrPut 0.0
        }
        val h = def.boundsHalfExtents
        val face = 4.0 * maxOf(h.x * h.y, h.y * h.z, h.x * h.z).coerceAtLeast(1e-3)
        kind * (HAIL_LIGHT / (def.dryMass / face)).coerceIn(0.25, 1.0)
    }

    /**
     * [vessel]'s parts hail can dent: light, whole, out of any fairing and with nothing over them.
     * With [fragility] another's, as flying debris.
     */
    internal fun hailExposed(vessel: Vessel, fragility: (com.rm.apogee.core.part.PartDef) -> Double = ::hailFragility): List<Int> {
        val inside = vessel.enclosed()
        lightningUp.setTo(vessel.body.position).normalizeInPlace()
        val out = ArrayList<Int>()
        for (i in vessel.defs.indices) {
            if (fragility(vessel.defs[i]) <= 0.0 || vessel.health[i] <= 0.0 || inside.getOrElse(i) { false }) continue
            vessel.partOffsetWorld(i, hailOffset)
            var covered = false
            for (j in vessel.defs.indices) {
                if (j == i || vessel.health[j] <= 0.0) continue
                vessel.partOffsetWorld(j, hailOther).subInPlace(hailOffset)
                val above = hailOther dot lightningUp
                if (above <= HAIL_COVER_ABOVE) continue
                hailOther.addScaledInPlace(lightningUp, -above)
                val reach = vessel.defs[j].boundsHalfExtents.let { maxOf(it.x, it.y, it.z) }
                if (hailOther.length < reach) { covered = true; break }
            }
            if (!covered) out.add(i)
        }
        return out
    }

    /**
     * Puts a craft to sleep once friction has held it still for a while. It uses
     * [ContactReport.anchored], since no speed threshold separates resting jitter from a slide. The
     * delay stops flickering.
     */
    private fun considerSleeping(vessel: Vessel, report: ContactReport) {
        // Not while anything asleep would freeze part way: legs swinging, being drawn in to dock,
        // ballast working or holding depth, a winch line winding or pulling, auto land flying it,
        // or crew rolling it upright.
        if (legsMoving(vessel) || docking.capturing(vessel.id.raw) || vessel.control.ballast != 0 || vessel.control.holdDepth || vessel.control.autoLand ||
            !vessel.rightingStart.isNaN() ||
            lines.any { (it.a == vessel.id || it.b == vessel.id) && (it.reel != 0 || it.taut) }
        ) {
            vessel.noteStillness(false, SLEEP_SETTLE_TICKS)
            return
        }
        // On another craft's deck, it sleeps as a rider once still relative to the deck.
        val deck = vessel.standingOn
        if (deck != null) {
            deck.body.velocityAtOffset(scratchRideFrom.setTo(vessel.body.position).subInPlace(deck.body.position), scratchRideVelocity)
            scratchRideVelocity.subInPlace(vessel.body.linearVelocity)
            scratchRideSpin.setTo(vessel.body.angularVelocity).subInPlace(deck.body.angularVelocity)
            val riding = !vessel.burning && !vessel.walking &&
                scratchRideVelocity.length < RIDE_STILL && scratchRideSpin.length < RIDE_SPIN
            if (vessel.noteStillness(riding, SLEEP_SETTLE_TICKS)) vessel.ride(deck)
            return
        }
        val still = report.anchored && !flooded(vessel, attractorFor(vessel)) || floatingStill(vessel) || aloftStill(vessel)
        val settled = vessel.noteStillness(still, SLEEP_SETTLE_TICKS)
        if (restingLightly(vessel, report.hadContact) || settled) {
            // The pose is at the end of the tick, so pin it to the ground as it is then.
            val attractor = attractorFor(vessel)
            attractor.rotationAt(tickEnd, scratchRotation)
            vessel.sleep(scratchRotation)
            // Resting with the throttle shut, stop anything still winding down, or a rotor turns
            // forever.
            if (report.anchored && vessel.control.throttle == 0.0) vessel.spool.fill(0.0)
            // Afloat, note how it lies in the sea it'll ride.
            val ocean = attractor.ocean
            if (!report.anchored && ocean != null && !vessel.touchingGround && vessel.buoyed) settleAfloat(vessel, attractor)
        }
    }

    /**
     * Whether [vessel] is at rest on a small moon. Its gravity there is so weak that friction can't
     * stop the contacts' own jitter in a tick, and it leaves the ground for a few at a time, so it
     * goes by how little it has moved in [LIGHT_REST_TICKS]. Anything falling, sliding, tipping or
     * bouncing freely goes much further than [LIGHT_REST_REACH] in that time.
     */
    private fun restingLightly(vessel: Vessel, touching: Boolean): Boolean {
        val attractor = attractorFor(vessel)
        if (attractor.surfaceGravity > LIGHT_GRAVITY) return false
        val control = vessel.control
        val on = !vessel.burning && !vessel.walking && !shaken(vessel, attractor) &&
            control.pitch == 0.0 && control.yaw == 0.0 && control.roll == 0.0
        attractor.rotationAt(tickEnd, scratchRotation)
        attractor.toBodyFixed(vessel.body.position, scratchRotation, scratchLinger)
        scratchLingerTurn.setTo(scratchRotation).conjugateInPlace().mulInPlace(vessel.body.orientation)
        return vessel.lingers(on, touching, scratchLinger, scratchLingerTurn, LIGHT_REST_REACH, LIGHT_REST_TICKS, LIGHT_REST_GAP)
    }

    private val scratchLinger = Vec3()
    private val scratchLingerTurn = Quat()

    /**
     * Notes how [vessel] lies in the sea now (its centre [Vessel.draft] metres from the surface,
     * tilted with the water) so asleep or founded it rides the sea from here.
     */
    private fun settleAfloat(vessel: Vessel, attractor: CelestialBody) {
        val ocean = attractor.ocean ?: return
        attractor.rotationAt(tickEnd, scratchRotation)
        attractor.toBodyFixed(vessel.body.position, scratchRotation, scratchSeaPoint)
        ocean.sample(scratchSeaPoint, tickEnd, seaRide, spacing = riderSpacing(vessel))
        vessel.afloat = true
        vessel.draft = scratchSeaPoint.length - attractor.radius - seaRide.height
        vessel.sleepNormal.setTo(seaRide.normal)
        // At its balance, not as it lies now, which can be mid-roll. See FloatingBalance.
        scratchRotation.rotate(seaRide.normal, scratchSeaUp)
        if (balance.solve(vessel, scratchSeaUp, ocean.density, vessel.draft)) {
            vessel.body.orientation.setTo(balance.orientation)
            vessel.retakeTurn(scratchRotation)
            vessel.draft = balance.height
        }
    }

    private val balance = FloatingBalance()

    private val seaRide = com.rm.apogee.core.sea.SeaSample()
    private val scratchRide = com.rm.apogee.core.math.Quat()
    private val scratchRideTurn = com.rm.apogee.core.math.Quat()
    private val scratchRideFrom = Vec3()
    private val scratchRideVelocity = Vec3()
    private val scratchRideSpin = Vec3()
    private val scratchSeaPoint = Vec3()
    private val scratchSeaUp = Vec3()
    private val scratchTilt = Quat()

    /**
     * Whether a tsunami's water stands on [vessel]'s spot now. Quick where none can be: only
     * sampled on low land while one may be passing.
     */
    private fun flooded(vessel: Vessel, attractor: CelestialBody): Boolean {
        val sea = attractor.ocean?.sea ?: return false
        if (attractor.altitudeOf(vessel.body.position) > FLOOD_HIGHEST) return false
        attractor.rotationAt(tickEnd, scratchFloodRotation)
        attractor.toBodyFixed(vessel.body.position, scratchFloodRotation, scratchFloodPoint)
        if (!sea.tsunamiPassing(scratchFloodPoint, tickEnd)) return false
        sea.sample(scratchFloodPoint, tickEnd, floodSample, spacing = 1.0)
        // Only land the flood runs over; the sea floor is under water anyway.
        return floodSample.tsunami > 0.0 && floodSample.tide - floodSample.depth > 0.0 && floodSample.depth > FLOOD_DEPTH
    }

    private val floodSample = com.rm.apogee.core.sea.SeaSample()

    /** Whether a quake shakes the ground under [vessel] now hard enough to wake it. Quick where none is live. */
    private fun shaken(vessel: Vessel, attractor: CelestialBody): Boolean {
        if (vessel.anchored) return false
        val quakes = quakesFor(attractor) ?: return false
        if (!quakes.live(tickEnd)) return false
        attractor.rotationAt(tickEnd, scratchFloodRotation)
        attractor.toBodyFixed(vessel.body.position, scratchFloodRotation, scratchFloodPoint).normalizeInPlace()
        quakes.shake(scratchFloodPoint, tickEnd, scratchShake, null)
        return quakes.level() > quakeWake(vessel, attractor)
    }

    /** The shaking that wakes [vessel], m/s^2: what counts for a feat with someone flying it, else what could shift it. */
    private fun quakeWake(vessel: Vessel, attractor: CelestialBody): Double =
        (if (flown(vessel)) com.rm.apogee.core.career.Program.QUAKE_LEAST / 100.0 else QUAKE_SHIFTS) *
            attractor.gravitationalParameter / vessel.body.position.lengthSq

    private val scratchShake = Vec3()
    private val scratchFloodRotation = Quat()
    private val scratchFloodPoint = Vec3()

    /** Waves shorter than a craft don't move it as a whole, so a rider only feels longer ones. */
    private fun riderSpacing(vessel: Vessel): Double = kotlin.math.max(1.0, vessel.contactRadius)

    /**
     * A craft asleep afloat rides the sea where it's moored, with the tide and the waves. [waves] is
     * off for on-rails warp, when only the tide is followed.
     */
    private fun followSea(vessel: Vessel, attractor: CelestialBody, waves: Boolean, dt: Double = 0.0) {
        val ocean = attractor.ocean ?: return followGround(vessel, attractor)
        // A founded base afloat is moored, so for what's on its deck its velocities come from how it
        // moved and turned this tick, not the water's.
        val carrying = vessel.anchored && dt > 0.0
        if (carrying) { scratchRide.setTo(vessel.body.orientation); scratchRideFrom.setTo(vessel.body.position) }
        attractor.rotationAt(tickEnd, scratchRotation)
        vessel.sleepDirection(scratchSeaUp)
        ocean.sample(scratchSeaUp, tickEnd, seaRide, spacing = if (waves) riderSpacing(vessel) else 1.0e9)
        val height = if (waves) seaRide.height else seaRide.tide
        com.rm.apogee.core.math.quatFromTo(vessel.sleepNormal, if (waves) seaRide.normal else scratchSeaUp, scratchTilt)
        scratchRotation.rotate(scratchSeaUp, scratchSeaPoint).mulInPlace(attractor.radius + height + vessel.draft)
        attractor.surfaceVelocityAt(scratchSeaPoint, scratchSurfaceVelocity)
        if (waves) scratchSurfaceVelocity.addInPlace(scratchRotation.rotate(seaRide.velocity, scratchSeaPoint))
        attractor.angularVelocity(scratchSpin)
        vessel.followSea(scratchRotation, attractor.radius + height + vessel.draft, scratchTilt, scratchSurfaceVelocity, scratchSpin)
        if (carrying) {
            vessel.body.linearVelocity.setTo(vessel.body.position).subInPlace(scratchRideFrom).mulInPlace(1.0 / dt)
            // Unless it was just founded or loaded somewhere new: then the ground's.
            attractor.surfaceVelocityAt(vessel.body.position, scratchRideFrom)
            if (vessel.body.linearVelocity.distanceTo(scratchRideFrom) > RIDE_MOST) vessel.body.linearVelocity.setTo(scratchRideFrom)
            // conj(before) then after: the turn this tick, as an angle about an axis.
            scratchRideTurn.setTo(vessel.body.orientation).mulInPlace(scratchRide.conjugateInPlace())
            if (scratchRideTurn.w < 0.0) scratchRideTurn.setTo(-scratchRideTurn.x, -scratchRideTurn.y, -scratchRideTurn.z, -scratchRideTurn.w)
            val sine = kotlin.math.sqrt(scratchRideTurn.x * scratchRideTurn.x + scratchRideTurn.y * scratchRideTurn.y + scratchRideTurn.z * scratchRideTurn.z)
            if (sine > 1e-12) {
                val angle = 2.0 * kotlin.math.atan2(sine, scratchRideTurn.w)
                vessel.body.angularVelocity.setTo(scratchRideTurn.x, scratchRideTurn.y, scratchRideTurn.z).mulInPlace(angle / (sine * dt))
            }
        }
        // Too rough for it: wake it and let the physics decide.
        if (waves && !hurried && !vessel.anchored &&
            (seaRide.significantHeight > tooRough(vessel) || breakersWake && Hydrostatics.keepsAwake(seaRide))) vessel.wake()
    }

    /**
     * Warp is faster than physics can follow, so boats in rough seas may sleep too. Otherwise any
     * storm would hold the whole world to physics warp.
     */
    var hurried: Boolean = false

    /** Off for tests: breaking seas don't keep craft afloat awake. */
    internal var breakersWake = true

    /** The significant wave height, in metres, past which [vessel] can't ride the sea asleep. */
    private fun tooRough(vessel: Vessel): Double = kotlin.math.max(ROUGH_SEA, ROUGH_PER_METRE * vessel.contactRadius)

    /**
     * The sea's current where [vessel] floats, in the world's frame, into [out]. Zero out of the
     * water or with no currents.
     */
    fun currentAt(vessel: Vessel, attractor: CelestialBody = attractorFor(vessel), out: Vec3 = Vec3()): Vec3 {
        val sea = attractor.ocean?.sea ?: return out.setZero()
        val rotation = attractor.rotationAt(time, scratchCurrentRotation)
        attractor.toBodyFixed(vessel.body.position, rotation, scratchCurrentPoint)
        val below = (-attractor.altitudeOf(vessel.body.position)).coerceAtLeast(0.0)
        sea.current(scratchCurrentPoint, below, out)
        return rotation.rotate(out, out)
    }

    private val scratchCurrent = Vec3()
    private val scratchCurrentPoint = Vec3()
    private val scratchCurrentRotation = com.rm.apogee.core.math.Quat()

    /**
     * Aloft and going nowhere: held by its keeper core hands off, or balanced on its gas cells with
     * nothing running. Then it may sleep, riding the planet round at its height.
     */
    private fun aloftStill(vessel: Vessel): Boolean {
        if (vessel.touchingGround || vessel.buoyed) return false
        val control = vessel.control
        if (control.hasAttitudeInput) return false
        val keeping = control.keeping
        // Held by its keeper, only once it's back on its spot.
        if (keeping) {
            val attractor = attractorFor(vessel)
            attractor.rotationAt(time, scratchCurrentRotation).rotate(control.keepPoint, scratchCurrent).subInPlace(vessel.body.position)
            if (scratchCurrent.length > KEEP_SETTLED) return false
        }
        val share = liftShare(vessel)
        val balanced = share in (1.0 - BALANCED)..(1.0 + BALANCED) && !vessel.burning
        if (!keeping && !balanced) return false
        val attractor = attractorFor(vessel)
        attractor.surfaceVelocityAt(vessel.body.position, scratchSurfaceVelocity)
        scratchRelativeVelocity.setTo(vessel.body.linearVelocity).subInPlace(scratchSurfaceVelocity)
        // Kept on its spot, still over the ground; left to float, still in the air.
        if (!keeping) scratchRelativeVelocity.subInPlace(attractor.rotationAt(time, scratchCurrentRotation).rotate(vessel.air.wind, scratchCurrent))
        if (scratchRelativeVelocity.length > ANCHOR_DRIFT) return false
        attractor.angularVelocity(scratchSpin)
        return vessel.body.angularVelocity.distanceTo(scratchSpin) < ALOFT_TURN
    }

    /**
     * Afloat, clear of the bottom, engine off, and going nowhere relative to the water, so a boat at
     * sea can sleep. In wind or swell a boat left alone never stops, so hands off it drops anchor
     * and may sleep drifting up to [ANCHOR_DRIFT].
     */
    private fun floatingStill(vessel: Vessel): Boolean {
        if (vessel.touchingGround || hydrostatics.submergedVolume <= 0.0) return false
        // Someone in the water never sleeps: the cold is getting to them.
        if (walking.walkerOf(vessel) != null) return false
        val control = vessel.control
        if (vessel.burning) return false
        val handsOff = control.pitch == 0.0 && control.yaw == 0.0 && control.roll == 0.0
        val attractor = attractorFor(vessel)
        // In a swell, hands off and drifting slowly is enough, since asleep it rides the waves. Not
        // for a craft wholly underwater, which doesn't heave and could fall asleep mid-rise.
        val seaway = hydrostatics.seaHeight > SEAWAY_HS && !vessel.submerged
        if (seaway && !handsOff) return false
        if (!hurried && (hydrostatics.seaHeight > tooRough(vessel) || breakersWake && hydrostatics.breakers)) return false
        val limit = if (seaway || (handsOff && vessel.air.wind.length > 0.5)) ANCHOR_DRIFT else FLOATING_REST_SPEED
        attractor.surfaceVelocityAt(vessel.body.position, scratchSurfaceVelocity)
        scratchRelativeVelocity.setTo(vessel.body.linearVelocity).subInPlace(scratchSurfaceVelocity)
        // Relative to the water, so a boat carried by a current counts as still.
        scratchRelativeVelocity.subInPlace(currentAt(vessel, attractor, scratchCurrent))
        if (seaway) {
            // Only its drift across the water counts, not its heaving.
            scratchSeaUp.setTo(vessel.body.position).normalizeInPlace()
            scratchRelativeVelocity.addScaledInPlace(scratchSeaUp, -(scratchRelativeVelocity dot scratchSeaUp))
            return scratchRelativeVelocity.length <= limit
        }
        if (scratchRelativeVelocity.length > limit) return false
        attractor.angularVelocity(scratchSpin)
        scratchSpin.subInPlace(vessel.body.angularVelocity)
        return scratchSpin.length * vessel.contactRadius <= limit
    }

    /**
     * Poses the craft's moving parts for this tick: surfaces, wheels, gimbals, flaps and legs.
     * Forces, contacts and snapshots all read these.
     */
    private fun updatePose(vessel: Vessel, dt: Double) {
        vessel.fitPose()
        val yaw = vessel.control.yaw
        val forward = vessel.design.orientation.forward
        vessel.centerOfMass(scratch)
        // Less lock the faster it goes, or a rover rolls when steered hard at speed.
        var lock = Double.NaN
        for (i in vessel.defs.indices) {
            val def = vessel.defs[i]
            if (def.module<AeroSurface>()?.controllable == true ||
                def.module<com.rm.apogee.core.part.HydroSurface>()?.controllable == true
            ) {
                vessel.surfaceDeflection[i] = forces.controlDeflection(vessel, i)
            }
            if ((def.module<AeroSurface>()?.flapLift ?: 0.0) > 0.0) {
                val target = if (vessel.running(i, vessel.control.flaps) && !vessel.isBroken(i)) 1.0 else 0.0
                val now = vessel.flapPosition[i]
                val step = dt / FLAP_TIME
                vessel.flapPosition[i] = if (now < target) minOf(target, now + step) else maxOf(target, now - step)
            }
            val engine = def.module<com.rm.apogee.core.part.Engine>()
            if (engine != null && engine.gimbalRange > 0.0) {
                // The same way Forces.gimballedDirection swings the thrust.
                val burning = vessel.isWorking(i) && (engine.solid || vessel.control.throttle > 0.0)
                vessel.gimbalPitch[i] = if (burning) -vessel.control.commandPitch.coerceIn(-1.0, 1.0) else 0.0
                vessel.gimbalYaw[i] = if (burning) -vessel.control.commandYaw.coerceIn(-1.0, 1.0) else 0.0
            }
            val wheel = def.module<com.rm.apogee.core.part.Wheel>()
            if (wheel != null) {
                vessel.wheelSteer[i] = if (!wheel.steerable || yaw == 0.0) 0.0 else {
                    // Front wheels into the corner, rear wheels away, judged from the centre of mass
                    // along forward. See GroundContact.driveWheel.
                    val ahead = (vessel.design.parts[i].position.x - scratch.x) * forward.x +
                        (vessel.design.parts[i].position.y - scratch.y) * forward.y +
                        (vessel.design.parts[i].position.z - scratch.z) * forward.z
                    val end = if (ahead >= 0.0) 1.0 else -1.0
                    if (lock.isNaN()) {
                        val ground = attractorFor(vessel).surfaceVelocityAt(vessel.body.position, scratchSteer)
                            .subInPlace(vessel.body.linearVelocity).length
                        lock = (FULL_LOCK_SPEED / ground.coerceAtLeast(1e-3)).coerceAtMost(1.0)
                    }
                    Math.toRadians(wheel.steeringRange * yaw * lock) * end
                }
            }
            val fold = def.fold
            val unfolds = fold == null && foldsOut(def)
            if (fold != null || unfolds) {
                val target = if (if (unfolds) unfolded(vessel, i) else vessel.gearDown(i)) 1.0 else 0.0
                val step = dt / (fold?.time ?: UNFOLD_TIME).coerceAtLeast(1e-3)
                val now = vessel.legDeploy[i]
                vessel.legDeploy[i] = if (now < target) minOf(target, now + step) else maxOf(target, now - step)
            }
        }
    }

    private fun foldsOut(def: com.rm.apogee.core.part.PartDef) = VesselPose.foldsOut(def)

    /**
     * Whether fold-out part [i] should be out: a drill while drilling, a wing or dish when deployed
     * or staged.
     */
    private fun unfolded(vessel: Vessel, i: Int): Boolean {
        if (vessel.isBroken(i)) return false
        if (vessel.defs[i].module<com.rm.apogee.core.part.Drill>() != null) return vessel.running(i, vessel.control.drilling)
        return vessel.running(i, vessel.control.deployed || (i < vessel.activated.size && vessel.activated[i]))
    }

    /** Whether [vessel]'s gear, legs, wings or dishes are still on their way out or in. */
    fun legsMoving(vessel: Vessel): Boolean {
        for (i in vessel.defs.indices) {
            val def = vessel.defs[i]
            val target = when {
                def.fold != null -> if (vessel.gearDown(i)) 1.0 else 0.0
                foldsOut(def) -> if (unfolded(vessel, i)) 1.0 else 0.0
                else -> continue
            }
            if (vessel.legDeploy.getOrElse(i) { target } != target) return true
        }
        return false
    }

    /** Wakes [id] if it's asleep, so a command always reaches a live craft. */
    private fun waken(id: Long): Vessel? = vesselsById[VesselId(id)]?.also { it.wake() }

    /**
     * [id], woken, if commands reach it: always with crew aboard, for a probe only with power and a
     * link home. Null if it's out of touch.
     */
    private fun heard(id: Long): Vessel? {
        val vessel = vesselsById[VesselId(id)] ?: return null
        if (Comms.needsSignal(vessel)) {
            val now = clockOf(vessel)
            if (vessel.signalAt.isNaN() || now - vessel.signalAt > SIGNAL_STALE) refreshSignal(vessel, now)
            if (!controllable(vessel)) return null
        }
        return vessel.also { it.wake() }
    }

    /** Whether [vessel] can be flown now: crew aboard, or a probe core with power and a link home. */
    fun controllable(vessel: Vessel): Boolean =
        !Comms.needsSignal(vessel) ||
            (Comms.hasProbeCore(vessel) && vessel.powered && !vessel.stunned(clockOf(vessel)) && vessel.signal != Signal.NONE)

    /** Why [vessel] can't be flown ("NO CREW", "NO POWER", "STRUCK", "NO SIGNAL"), or blank when it can. */
    fun whyNotControllable(vessel: Vessel): String = when {
        controllable(vessel) -> ""
        !Comms.hasProbeCore(vessel) -> "NO CREW"
        !vessel.powered -> "NO POWER"
        vessel.stunned(clockOf(vessel)) -> "STRUCK"
        else -> "NO SIGNAL"
    }

    private val comms = Comms(system)

    /** [vessel]'s power and link home, for its pilot's HUD. */
    fun systemsOf(vessel: Vessel): ServerMessage.CraftSystems {
        val charge = com.rm.apogee.core.part.ResourceType.ELECTRIC_CHARGE
        return ServerMessage.CraftSystems(
            vessel = vessel.id.raw,
            charge = vessel.amountOf(charge).toFloat(),
            capacity = vessel.capacityOf(charge).toFloat(),
            net = vessel.powerNet.toFloat(),
            powered = vessel.powered,
            signal = vessel.signal,
            relays = vessel.signalPath,
            controllable = controllable(vessel),
            blocked = whyNotControllable(vessel),
            stunned = (vessel.stunnedUntil - clockOf(vessel)).coerceAtLeast(0.0).toFloat(),
            needsSignal = Comms.needsSignal(vessel),
            deployed = vessel.control.deployed,
            gear = vessel.control.gear,
            gearFolds = vessel.gearFolds,
            boardable = if (walking.walkerOf(vessel) != null) seatInReach(vessel)?.first?.name.orEmpty() else "",
            climbOnto = if (walking.walkerOf(vessel) != null) climbSpot(vessel)?.first?.name.orEmpty() else "",
            swimming = inSea(vessel),
            chill = vessel.chill.toFloat(),
            evaBlocked = evaBlocked(vessel),
            canGrab = walking.walkerOf(vessel) != null && !onLadder(vessel) && ladderInReach(vessel) != null,
            onLadder = onLadder(vessel),
            drilling = vessel.control.drilling,
            refining = vessel.control.refining,
            drillState = vessel.drillState,
            survey = if (hasScanner(vessel)) surveyShare(vessel).toFloat() else -1f,
            ore = reading(vessel, com.rm.apogee.core.part.ResourceType.ORE),
            water = reading(vessel, com.rm.apogee.core.part.ResourceType.WATER),
            // Someone in the water dives and rises with these buttons. A founded base has none.
            ballast = if (inSea(vessel)) 0f else if (vessel.anchored) -1f else ballastShare(vessel).toFloat(),
            ballastMode = vessel.control.ballast,
            // Aloft on gas it holds a height, kept as a depth below the datum.
            holdingDepth = if (!vessel.control.holdDepth) -1f
                else if (gasCraft(vessel)) (-vessel.control.holdDepthAt).toFloat() else vessel.control.holdDepthAt.toFloat(),
            crush = vessel.crushShare.toFloat(),
            cruiseHeight = if (vessel.control.cruise) vessel.control.cruiseHeight.toFloat() else -1f,
            cruiseHeading = vessel.control.cruiseHeading.toFloat(),
            mayCruise = mayCruise(vessel),
            groups = if (vessel.groupStates.any { it != 0 }) vessel.groupStates.toList() else emptyList(),
            lights = vessel.control.lights,
            lamps = vessel.defs.any { d -> d.module<com.rm.apogee.core.part.Lamp>()?.let { !it.self } == true },
            hasWinch = winchOf(vessel) != null,
            canHook = hookTarget(vessel)?.let { it.craft?.name ?: "ground" }.orEmpty(),
            hooked = lineOf(vessel) != null,
            reel = lineOf(vessel)?.reel ?: 0,
            taut = lineOf(vessel)?.taut == true,
            hasKeeper = hasKeeper(vessel),
            keeping = vessel.control.keeping,
            keepPoint = vessel.control.keepPoint.copy(),
            landSpot = landSpotOf(vessel),
            ballonet = vessel.ballonet.toFloat(),
            lift = liftShare(vessel).toFloat(),
            canRight = canRight(vessel),
            standingOn = vessel.standingOn?.id?.raw ?: -1L,
            riders = vesselsById.values.filter { onDeckOf(it, vessel) }.map { it.id.raw },
        ).let { sonar(vessel, it) }.let { finder(vessel, it) }
    }

    /**
     * Whether [vessel]'s crew can roll it back upright: past [RIGHT_FROM] off upright, afloat or on
     * the ground, nearly still, crewed, and no heavier than [RIGHT_MOST_MASS]. Small boats float
     * just as well upside down, so this is the way back.
     */
    fun canRight(vessel: Vessel): Boolean {
        if (!vessel.rightingStart.isNaN() || vessel.anchored || isDebris(vessel) || walking.walkerOf(vessel) != null) return false
        if (!vessel.hasCrew() || vessel.body.mass > RIGHT_MOST_MASS) return false
        if (!vessel.dormant && !vessel.buoyed && !vessel.touchingGround) return false
        val up = vessel.body.position.normalized()
        val deck = vessel.body.orientation.rotate(vessel.design.orientation.up, Vec3())
        if ((deck dot up) > kotlin.math.cos(RIGHT_FROM)) return false
        val attractor = attractorFor(vessel)
        attractor.surfaceVelocityAt(vessel.body.position, scratchCrew).subInPlace(vessel.body.linearVelocity)
        return scratchCrew.length < RIGHT_STILL
    }

    /**
     * Sets [vessel]'s crew rolling it upright about its length, then taking out any pitch left,
     * keeping its heading.
     */
    private fun startRighting(vessel: Vessel) {
        if (!canRight(vessel)) return
        val up = vessel.body.position.normalized()
        val ahead = vessel.body.orientation.rotate(vessel.design.orientation.forward, Vec3())
        val deck = vessel.body.orientation.rotate(vessel.design.orientation.up, Vec3())
        val turn = Quat()
        // The roll: deck and up, both seen end on along the craft.
        val deckAcross = deck.copy().addScaledInPlace(ahead, -(deck dot ahead))
        val upAcross = up.copy().addScaledInPlace(ahead, -(up dot ahead))
        if (deckAcross.length > 1e-6 && upAcross.length > 1e-6) {
            val roll = kotlin.math.atan2(deckAcross.cross(upAcross) dot ahead, deckAcross dot upAcross)
            Quat.fromAxisAngle(ahead.normalizeInPlace(), roll, turn)
        }
        vessel.rightingTo.setTo(turn).mulInPlace(vessel.body.orientation)
        // Then the pitch, now small.
        vessel.rightingTo.rotate(vessel.design.orientation.up, deck)
        vessel.rightingTo.setTo(quatFromTo(deck, up) * vessel.rightingTo).normalizeInPlace()
        vessel.rightingFrom.setTo(vessel.body.orientation)
        vessel.rightingStart = time
    }

    /**
     * One tick of the crew rolling [vessel] upright, after it has moved. The turn is posed and spin
     * dropped. On the ground it's kept on its lowest point.
     */
    private fun stepRighting(vessel: Vessel, attractor: CelestialBody) {
        val share = ((time - vessel.rightingStart) / RIGHT_TIME).coerceIn(0.0, 1.0)
        // Slow to start and finish.
        val eased = share * share * (3.0 - 2.0 * share)
        Quat.slerp(vessel.rightingFrom, vessel.rightingTo, eased, vessel.body.orientation)
        vessel.body.orientation.normalizeInPlace()
        vessel.body.angularVelocity.setTo(Vec3.zero())
        if (vessel.touchingGround && !vessel.buoyed) setDown(vessel)
        if (share >= 1.0) vessel.rightingStart = Double.NaN
    }

    /**
     * [systems] plus what [vessel]'s sonar hears, powered and under the sea: the floor below, and
     * the nearest unfound named place in range, with its distance and bearing from the nose in
     * degrees (right positive).
     */
    private fun sonar(vessel: Vessel, systems: ServerMessage.CraftSystems): ServerMessage.CraftSystems {
        if (!vessel.powered) return systems
        var range = 0.0
        for (i in vessel.defs.indices) {
            if (vessel.isBroken(i)) continue
            vessel.defs[i].module<com.rm.apogee.core.part.Sonar>()?.let { range = maxOf(range, it.range) }
        }
        if (range <= 0.0 || depthOf(vessel) <= 0.0) return systems
        val attractor = attractorFor(vessel)
        val terrain = attractor.terrain ?: return systems
        attractor.rotationAt(time, scratchRotation)
        val here = attractor.toBodyFixed(vessel.body.position, scratchRotation, Vec3()).normalizeInPlace()
        val floor = attractor.altitudeOf(vessel.body.position) - terrain.elevation(here)
        val found = wondersFound[vessel.owner]
        var best: Wonders.Wonder? = null
        var bestRange = range
        for (wonder in Wonders.sea) {
            if (wonder.bodyId != attractor.id || found?.contains(wonder.id) == true) continue
            val far = here.distanceTo(wonder.direction) * attractor.radius
            if (far < bestRange) { best = wonder; bestRange = far }
        }
        val nearest = best ?: return systems.copy(seabed = floor.toFloat())
        // Its heading against the nose's, both level, in the body-fixed frame.
        val nose = attractor.toBodyFixed(vessel.forward(), scratchRotation, Vec3())
        val relative = Navigation.heading(here, nearest.direction.copy().subInPlace(here)) - Navigation.heading(here, nose)
        return systems.copy(
            seabed = floor.toFloat(),
            findBearing = (((relative % 360.0) + 540.0) % 360.0 - 180.0).toFloat(),
            findRange = bestRange.toFloat(),
        )
    }

    /**
     * [systems] plus the nearest unfound named place on land, for a powered craft near the ground of
     * a world surveyed from orbit or with a scanner of its own: its distance and bearing from the
     * nose in degrees (right positive). Under the sea it's the sonar's job.
     */
    private fun finder(vessel: Vessel, systems: ServerMessage.CraftSystems): ServerMessage.CraftSystems {
        if (!vessel.powered || systems.findRange >= 0f) return systems
        val attractor = attractorFor(vessel)
        val places = Wonders.byBody[attractor.id] ?: return systems
        if (attractor.id !in surveyed && !hasScanner(vessel)) return systems
        val terrain = attractor.terrain ?: return systems
        attractor.rotationAt(time, scratchRotation)
        val here = attractor.toBodyFixed(vessel.body.position, scratchRotation, Vec3()).normalizeInPlace()
        if (attractor.altitudeOf(vessel.body.position) - terrain.elevation(here) > READING_HEIGHT) return systems
        if (attractor.ocean != null && depthOf(vessel) > 0.0) return systems
        val found = wondersFound[vessel.owner]
        var best: Wonders.Wonder? = null
        var bestRange = LAND_FIND_RANGE
        for (wonder in places) {
            if (!wonder.onLand || found?.contains(wonder.id) == true) continue
            val far = here.distanceTo(wonder.direction) * attractor.radius
            if (far < bestRange) { best = wonder; bestRange = far }
        }
        val nearest = best ?: return systems
        val nose = attractor.toBodyFixed(vessel.forward(), scratchRotation, Vec3())
        val relative = Navigation.heading(here, nearest.direction.copy().subInPlace(here)) - Navigation.heading(here, nose)
        return systems.copy(
            findBearing = (((relative % 360.0) + 540.0) % 360.0 - 180.0).toFloat(),
            findRange = bestRange.toFloat(),
        )
    }

    private fun hasScanner(vessel: Vessel) =
        vessel.defs.indices.any { !vessel.isBroken(it) && vessel.defs[it].hasModule<com.rm.apogee.core.part.Scanner>() }

    /**
     * What the ground under [vessel] holds of [type] by its scanner, low and powered. -1 for no
     * reading.
     */
    private fun reading(vessel: Vessel, type: com.rm.apogee.core.part.ResourceType): Float {
        if (!vessel.powered || !hasScanner(vessel)) return -1f
        val attractor = attractorFor(vessel)
        val terrain = attractor.terrain ?: return -1f
        if (attractor.altitudeOf(vessel.body.position) > READING_HEIGHT) return -1f
        attractor.rotationAt(time, anchorRotation)
        val below = attractor.toBodyFixed(vessel.body.position, anchorRotation, Vec3())
        return com.rm.apogee.core.terrain.Deposits.richness(terrain, below, type).toFloat()
    }

    /** Where the ground stations are at [at], in the system's frame. */
    fun groundStationPositions(at: Double = time): List<Vec3> = comms.stationPositions(at)

    private fun refreshSignal(vessel: Vessel, at: Double) {
        comms.update(vessel, vesselsById.values, at, ::isDebris)
        vessel.signalAt = at
    }

    /**
     * How finely to split this tick's integration and contact test. At 35 m/s a tick covers over
     * half a metre, enough to step straight past a leg, wheel or ridge. Only near the ground, or
     * orbital speeds would split every tick.
     */
    private fun contactSubsteps(vessel: Vessel, attractor: CelestialBody, dt: Double): Int {
        val body = vessel.body
        tickGroundBelow = Double.NaN
        val ceiling = (attractor.terrain?.maxElevation ?: 0.0) + SUBSTEP_CEILING_METRES
        if (attractor.altitudeOf(body.position) > ceiling) return 1

        // Then against the ground actually underneath, since the ceiling is the tallest mountain.
        attractor.rotationAt(time, scratchRotation)
        attractor.toBodyFixed(body.position, scratchRotation, scratchBodyFixedUp)
        val groundBelow = attractor.solidRadiusInBodyFrame(scratchBodyFixedUp)
        attractor.surfaceVelocityAt(body.position, scratchSurfaceVelocity)
        scratchRelativeVelocity.setTo(body.linearVelocity).subInPlace(scratchSurfaceVelocity)
        // The ends of a rotating craft sweep faster than its centre.
        val sweep = scratchRelativeVelocity.length +
            body.angularVelocity.length * vessel.contactRadius
        val distance = sweep * dt
        // Kept so ground and scatter contact can skip themselves this tick without redoing fifteen
        // octaves of noise. Short of a cliff, the ground can't come up by more than the craft moves.
        tickGroundBelow = groundBelow
        tickGroundSlack = distance
        if (body.position.length - vessel.contactRadius >
            groundBelow + vessel.contactRadius + SUBSTEP_PROXIMITY_MARGIN
        ) {
            return 1
        }

        if (distance <= MAX_SUBSTEP_DISTANCE) return 1
        return kotlin.math.ceil(distance / MAX_SUBSTEP_DISTANCE).toInt()
            .coerceAtMost(MAX_CONTACT_SUBSTEPS)
    }

    /**
     * A part hit at [speed] (m/s, into the surface) along [push] (world axes, the way the blow
     * drives it). Crashes and craft-on-craft hits use the same rule.
     *
     * The blow goes through the craft in order. Below a part's crash tolerance nothing happens;
     * above it damage is ((v - tol) / 2tol)^1.5, so three times tolerance finishes it. A part that
     * survives stops the blow and jolts its neighbours. A crushed part soaks up dry mass times
     * tolerance squared (propellant doesn't crumple) and the rest carries on, slower, into the next
     * part along the blow, so nose cones and bells are crumple zones. Legs fold instead.
     */
    fun impact(vessel: Vessel, partIndex: Int, speed: Double, push: Vec3, water: Boolean = false) {
        var part = partIndex
        var v = speed
        val local = vessel.body.orientation.inverseRotate(push)
        val visited = HashSet<Int>()
        // What's still moving behind the blow; crushed parts stop.
        var moving = vessel.body.mass
        while (part >= 0 && visited.add(part)) {
            val def = vessel.defs[part]
            // A person takes much more going into water than onto ground: about eleven metres'
            // fall is survivable.
            val person = def.module<com.rm.apogee.core.part.Walker>() != null
            val tolerance = if (water && person) WATER_ENTRY else def.crashTolerance
            if (v <= tolerance) return
            // For a person, past what the suit takes is fatal.
            val blow = if (def.module<com.rm.apogee.core.part.Walker>() != null) Double.MAX_VALUE
                else Math.pow((v - tolerance) / (2.0 * tolerance), 1.5)
            if (def.module<LandingLeg>() != null && vessel.breakPart(part)) {
                pendingEvents.add(WorldEvent.PartFailed(vessel.id, part, "${def.title} collapsed"))
            }
            val health = vessel.health[part]
            vessel.partOffsetWorld(part, scratch)
            pendingEvents.add(
                WorldEvent.Impact(
                    vessel.id, part, def.id, v, kotlin.math.min(blow, health),
                    Vec3().setTo(vessel.body.position).addInPlace(scratch), vessel.referenceBodyId, water,
                ),
            )
            if (blow < health) {
                // It held: the blow stops here and jolts the parts around it.
                vessel.damage(part, blow, local)
                shock(vessel, part, blow * SHOCK_SHARE, 1)
                return
            }
            // Crushed: it takes what it can and passes the rest on.
            vessel.damage(part, health, local)
            val absorbed = CRUSH_ENERGY * def.dryMass * tolerance * tolerance * health
            moving = (moving - vessel.partMass(part)).coerceAtLeast(1.0)
            val remaining = v * v - 2.0 * absorbed / moving
            if (remaining <= 0.0) return
            v = kotlin.math.sqrt(remaining)
            part = nextAlong(vessel, part, local, visited)
        }
    }

    /** The neighbour of [part] furthest along [push] (design axes), where the blow goes next. */
    private fun nextAlong(vessel: Vessel, part: Int, push: Vec3, visited: Set<Int>): Int {
        val parts = vessel.design.parts
        val here = parts[part].position
        var best = -1
        var bestAlong = 0.05
        fun consider(n: Int) {
            if (n < 0 || n in visited || vessel.health[n] <= 0.0) return
            val p = parts[n].position
            val along = (p.x - here.x) * push.x + (p.y - here.y) * push.y + (p.z - here.z) * push.z
            if (along > bestAlong) { bestAlong = along; best = n }
        }
        consider(parts[part].parentIndex)
        for (i in parts.indices) if (parts[i].parentIndex == part) consider(i)
        return best
    }

    private fun shock(vessel: Vessel, from: Int, amount: Double, depth: Int) {
        if (depth <= 0 || amount < 0.01) return
        val parts = vessel.design.parts
        val parent = parts[from].parentIndex
        if (parent >= 0) {
            vessel.damage(parent, amount)
            shock(vessel, parent, amount * SHOCK_SHARE, depth - 1)
        }
        for (i in parts.indices) {
            if (parts[i].parentIndex != from) continue
            vessel.damage(i, amount)
            shock(vessel, i, amount * SHOCK_SHARE, depth - 1)
        }
    }

    /**
     * Breaks [vessel] up if any part is damaged to nothing. Those parts go and the rest splits into
     * connected pieces: the one with controls stays this vessel, the rest become debris. See
     * [failParts].
     */
    fun breakUp(vessel: Vessel, cause: String = "struck", detached: Set<Int> = emptySet()) {
        val destroyed = vessel.defs.indices.filter { vessel.health[it] <= 0.0 }.toSet()
        if (destroyed.isEmpty() && detached.isEmpty()) return
        failParts(vessel, destroyed, detached - destroyed, cause)
    }

    /**
     * Part [index] of [vessel] tears away at the end of the tick with whatever hangs from it. A root
     * tears away from everything below it instead.
     */
    private fun detach(vessel: Vessel, index: Int, cause: String) {
        val parts = vessel.design.parts
        val cuts = if (parts[index].parentIndex >= 0) listOf(index)
            else parts.indices.filter { parts[it].parentIndex == index }
        if (cuts.isEmpty()) return
        val set = pendingDetach.getOrPut(vessel.id) { HashSet() }
        if (!set.addAll(cuts)) return
        vessel.partOffsetWorld(index, scratch)
        val at = Vec3().setTo(vessel.body.position).addInPlace(scratch)
        pendingEvents.add(WorldEvent.PartDetached(vessel.id, index, vessel.defs[index].id, "${vessel.defs[index].title} $cause", at, vessel.referenceBodyId))
        vessel.wake()
    }

    /**
     * Removes [destroyed] parts from [vessel] and cuts the joints above [detached] parts, then
     * splits what's left into its connected pieces.
     */
    fun failParts(vessel: Vessel, destroyed: Set<Int>, detached: Set<Int>, cause: String) {
        val design = vessel.design
        val count = design.parts.size
        // Blasts and events first, while the indices are valid.
        for (index in destroyed) {
            vessel.partOffsetWorld(index, scratch)
            val at = Vec3().setTo(vessel.body.position).addInPlace(scratch)
            pendingEvents.add(WorldEvent.PartDestroyed(vessel.id, index, vessel.defs[index].id, cause, at, vessel.referenceBodyId))
            val fuel = com.rm.apogee.core.part.ResourceType.entries.filter { it.explosive }.sumOf {
                vessel.amountInPart(index, it) * it.densityPerUnit
            }
            if (fuel > MIN_EXPLOSIVE_KG) pendingBlasts.add(Blast(vessel.referenceBodyId, at, fuel, vessel.id))
        }

        // Connected pieces: parent links, minus destroyed parts and cut joints.
        val piece = IntArray(count) { -1 }
        var pieces = 0
        fun joined(child: Int): Boolean {
            val parent = design.parts[child].parentIndex
            return parent >= 0 && parent !in destroyed && child !in detached
        }
        for (start in 0 until count) {
            if (start in destroyed || piece[start] >= 0) continue
            // Up to the top of its piece, then down through everything joined.
            var top = start
            while (joined(top)) top = design.parts[top].parentIndex
            val id = pieces++
            val stack = ArrayDeque<Int>()
            stack.add(top)
            while (stack.isNotEmpty()) {
                val p = stack.removeLast()
                if (piece[p] >= 0) continue
                piece[p] = id
                for (c in 0 until count) {
                    if (design.parts[c].parentIndex == p && c !in destroyed && c !in detached) stack.add(c)
                }
            }
        }
        if (pieces == 0) {
            pendingDestruction.add(vessel.id to "${vessel.name} was destroyed")
            return
        }
        val members = Array(pieces) { k -> (0 until count).filter { piece[it] == k } }

        // Which piece the craft carries on as: the one with the controls, otherwise the heaviest.
        fun mass(indices: List<Int>) = indices.sumOf { vessel.partMass(it) }
        fun controls(indices: List<Int>) = indices.any { vessel.defs[it].module<com.rm.apogee.core.part.Command>() != null }
        // A craft that had controls and has none left is lost; what's left is wreckage.
        val lostWithControls = controls(vessel.design.parts.indices.toList()) && members.none { controls(it) }
        val keep = if (lostWithControls) -1 else members.indices.maxWith(
            compareBy<Int>({ k -> if (controls(members[k])) 1 else 0 })
                .thenBy { k -> mass(members[k]) },
        )

        val position = vessel.body.position.copy()
        val orientation = vessel.body.orientation.copy()
        val angularVelocity = vessel.body.angularVelocity.copy()
        val originalDefs = vessel.defs
        val originalDesign = vessel.design
        val offset = Vec3()
        val pointVelocity = Vec3()

        // The debris first, from the original, before the craft is rebuilt.
        val spawned = ArrayList<VesselId>()
        for (k in members.indices) {
            if (k == keep) continue
            val sub = buildSubDesign(originalDesign, members[k])
            val debris = Vessel(
                id = VesselId(nextVesselId++),
                design = sub.design,
                defs = sub.indices.map { originalDefs[it] },
                referenceBodyId = vessel.referenceBodyId,
            )
            debris.inheritParts(vessel, sub.indices)
            // A piece broken off with a lit engine keeps it lit, like a stage.
            debris.control.throttle = vessel.control.throttle
            if (members[k].none { originalDefs[it].module<com.rm.apogee.core.part.Command>() != null }) {
                debris.name = "${vessel.name} debris"
            }
            // At its own centre, moving as that point was.
            val centre = pieceCentre(vessel, members[k], offset)
            vessel.body.velocityAtOffset(centre, pointVelocity)
            debris.body.orientation.setTo(orientation)
            debris.body.position.setTo(position).addInPlace(centre)
            debris.recomputeMass(shiftBodyPosition = false)
            debris.body.linearVelocity.setTo(pointVelocity)
            debris.body.angularVelocity.setTo(angularVelocity)
            vesselsById[debris.id] = debris
            program?.cameOff(this, vessel, debris)
            logbooks.cameOff(this, vessel, debris, undocked = false)
            pendingEvents.add(WorldEvent.VesselSpawned(debris.id))
            spawned.add(debris.id)
            if (debris.body.mass < WRECKAGE_KG && debris.defs.none { it.module<com.rm.apogee.core.part.Command>() != null }) {
                fragmentExpiry[debris.id] = time + FRAGMENT_LIFETIME
            }
        }
        if (lostWithControls) {
            for (a in spawned.indices) for (b in a + 1 until spawned.size) {
                justSeparated[pairKey(spawned[a].raw, spawned[b].raw)] = time + SEPARATION_GRACE
            }
            pendingDestruction.add(vessel.id to "${vessel.name} was destroyed")
            return
        }
        // The pieces start out touching where they were joined; that's not a collision.
        spawned.add(vessel.id)
        for (a in spawned.indices) for (b in a + 1 until spawned.size) {
            justSeparated[pairKey(spawned[a].raw, spawned[b].raw)] = time + SEPARATION_GRACE
        }

        val kept = buildSubDesign(originalDesign, members[keep], firedStages = vessel.currentStage)
        val keptCentre = pieceCentre(vessel, members[keep], offset).copy()
        vessel.body.velocityAtOffset(keptCentre, pointVelocity)
        vessel.replaceStructure(kept.design, kept.indices.map { originalDefs[it] }, kept.indices)
        reseat(vessel)
        vessel.body.linearVelocity.setTo(pointVelocity)
        pendingEvents.add(WorldEvent.VesselStructureChanged(vessel.id))
    }

    /** The mass-weighted centre of parts [indices], as an offset from the body position, world axes. */
    private fun pieceCentre(vessel: Vessel, indices: List<Int>, out: Vec3): Vec3 {
        out.setZero()
        var total = 0.0
        val part = Vec3()
        for (i in indices) {
            val m = vessel.partMass(i)
            vessel.partOffsetWorld(i, part)
            out.addScaledInPlace(part, m)
            total += m
        }
        return if (total > 0.0) out.mulInPlace(1.0 / total) else out
    }

    /** Tanks that went up this tick: everything in reach is damaged by closeness and pushed away. */
    private fun resolveExplosions() {
        if (pendingBlasts.isEmpty()) return
        val blasts = pendingBlasts.toList()
        pendingBlasts.clear()
        for (blast in blasts) {
            // Energy from the propellant, capped.
            val energy = blast.energy.coerceAtMost(MAX_BLAST_KG)
            val radius = BLAST_RADIUS_PER_KG * kotlin.math.sqrt(energy)
            pendingEvents.add(WorldEvent.Explosion(blast.bodyId, blast.centre.copy(), energy))
            val offset = Vec3()
            for (other in vesselsById.values.toList()) {
                if (other.referenceBodyId != blast.bodyId) continue
                if (other.body.position.distanceTo(blast.centre) > radius + other.contactRadius) continue
                other.wake()
                var hit = false
                for (i in other.defs.indices) {
                    other.partOffsetWorld(i, offset)
                    offset.addInPlace(other.body.position).subInPlace(blast.centre)
                    val d = offset.length
                    if (d > radius) continue
                    // Falls off steeply with distance.
                    val strength = 1.0 - d / radius
                    val ratio = BLAST_TOUGHNESS / other.defs[i].crashTolerance
                    val toughness = (ratio * ratio).coerceIn(0.25, 1.5)
                    val push = if (d > 1e-6) offset.copy().mulInPlace(1.0 / d) else Vec3(0.0, 1.0, 0.0)
                    other.damage(i, BLAST_DAMAGE * strength * strength * strength * toughness, other.body.orientation.inverseRotate(push))
                    hit = true
                }
                if (hit) {
                    // A shove away, by energy and closeness.
                    val away = other.body.position.copy().subInPlace(blast.centre)
                    val d = away.length.coerceAtLeast(1.0)
                    val impulse = (BLAST_IMPULSE_PER_KG * energy * (1.0 - (d / (radius + other.contactRadius)).coerceIn(0.0, 1.0)))
                        .coerceAtMost(BLAST_MAX_KICK * other.body.mass)
                    other.body.applyImpulse(away.mulInPlace(impulse / d))
                    pendingBreakUps.add(other.id)
                }
            }
        }
    }

    fun attractorFor(vessel: Vessel): CelestialBody = system.body(vessel.referenceBodyId)

    /**
     * Carries a sleeping craft round with the ground to the end of the tick, when positions are
     * reported.
     */
    private fun followGround(vessel: Vessel, attractor: CelestialBody) {
        val body = vessel.body
        attractor.rotationAt(tickEnd, scratchRotation)
        attractor.surfaceVelocityAt(body.position, scratchSurfaceVelocity)
        attractor.angularVelocity(scratchSpin)
        vessel.followRotation(scratchRotation, scratchSurfaceVelocity, scratchSpin)
        // The ground's velocity where it is now: a client spots a sleeping craft by it matching the
        // surface exactly.
        attractor.surfaceVelocityAt(body.position, body.linearVelocity)
    }

    // --- spheres of influence ---------------------------------------------------

    /**
     * Hands [vessel] over to whichever body governs it at [at] (patched conics: one body pulls at a
     * time). Rebased to the new body's centre with the same place and motion. True if it changed.
     */
    private fun crossInfluence(vessel: Vessel, at: Double): Boolean {
        if (vessel.dormant || vessel.anchored) return false
        val attractor = attractorFor(vessel)
        val next = system.governing(attractor, vessel.body.position, at)
        if (next === attractor) return false
        system.rebase(vessel.body.position, vessel.body.linearVelocity, attractor.id, next.id, at)
        vessel.referenceBodyId = next.id
        vessel.air.clear()
        vessel.airSampledAt = Double.NaN
        vessel.ringSide = Double.NaN
        pendingEvents.add(WorldEvent.BodyChanged(vessel.id, attractor.id, next.id))
        program?.crossed(this, vessel, attractor.id, next.id, at)
        if (logging) logbooks.crossed(this, vessel, next.id, at)
        return true
    }

    /**
     * Carries an awake [vessel] [h] seconds along its orbit on rails, across into another body's
     * pull if it gets there. Looks in steps short enough near a moon that its reach can't be passed
     * through between looks (see [encounterStep]); the crossing is found to a millisecond by
     * bisection. [start] is when it sets off, [crossings] how many it has made this slice.
     */
    private fun coast(vessel: Vessel, h: Double, start: Double = time, crossings: Int = 0) {
        val body = vessel.body
        val attractor = attractorFor(vessel)
        val orbit = Orbit(body.position, body.linearVelocity, attractor.gravitationalParameter)
        var t = 0.0
        var state = orbit.propagate(0.0)
        while (t < h) {
            val before = t
            t = minOf(h, t + encounterStep(attractor, state, start + t))
            state = orbit.propagate(t)
            if (system.governing(attractor, state.position, start + t) === attractor) continue
            var lo = before
            var hi = t
            while (hi - lo > 1e-3) {
                val mid = 0.5 * (lo + hi)
                if (system.governing(attractor, orbit.propagate(mid).position, start + mid) === attractor) lo = mid else hi = mid
            }
            val at = orbit.propagate(hi)
            body.position.setTo(at.position)
            body.linearVelocity.setTo(at.velocity)
            val next = system.governing(attractor, body.position, start + hi)
            system.rebase(body.position, body.linearVelocity, attractor.id, next.id, start + hi)
            vessel.referenceBodyId = next.id
            vessel.ringSide = Double.NaN
            pendingEvents.add(WorldEvent.BodyChanged(vessel.id, attractor.id, next.id))
            program?.crossed(this, vessel, attractor.id, next.id, start + hi)
            if (logging) logbooks.crossed(this, vessel, next.id, start + hi)
            // On from the crossing about the new body, which may hold moons of its own. A few at
            // most, so a craft grazing an edge can't go back and forth for ever.
            if (crossings < 2) coast(vessel, h - hi, start + hi, crossings + 1)
            else Orbit(body.position, body.linearVelocity, next.gravitationalParameter).propagate(h - hi).let {
                body.position.setTo(it.position)
                body.linearVelocity.setTo(it.velocity)
            }
            return
        }
        val end = orbit.propagate(h)
        body.position.setTo(end.position)
        body.linearVelocity.setTo(end.velocity)
    }

    /**
     * How long a craft at [state] about [attractor] can coast at [at] before looking again, so no
     * moon's reach slips between looks: a quarter of the reach or half the gap to it, over the
     * speed they close at, and no more than a fiftieth of distance over speed so that closing speed
     * holds over the step. The whole slice when there are no moons.
     */
    private fun encounterStep(attractor: CelestialBody, state: StateVector, at: Double): Double {
        val children = system.childrenOf(attractor.id)
        if (children.isEmpty()) return Double.POSITIVE_INFINITY
        var step = 0.02 * state.position.length / state.velocity.length.coerceAtLeast(1.0)
        for (child in children) {
            val orbit = child.orbit ?: continue
            val moon = orbit.stateAt(at)
            val gap = scratchEncounter.setTo(state.position).subInPlace(moon.position).length - child.sphereOfInfluence
            val closing = scratchEncounter.setTo(state.velocity).subInPlace(moon.velocity).length + 1.0
            step = minOf(step, maxOf(0.25 * child.sphereOfInfluence, 0.5 * gap) / closing)
        }
        return step.coerceAtLeast(0.05)
    }

    private val scratchEncounter = Vec3()

    // --- time warp --------------------------------------------------------------

    // Null for standalone simulations and client prediction, which have no session roster.
    private var humanPilots: Set<Long>? = null

    /** Connected players actually at a craft's controls, supplied by the authoritative server. */
    fun setHumanPilots(vessels: Set<Long>) {
        humanPilots = vessels
        for (vessel in vesselsById.values) {
            if (vessel.id.raw in vessels || vessel.anchored) continue
            // A lever left set by a former pilot is not a flight computer.
            if (!attended(vessel)) vessel.control.throttle = 0.0
            vessel.control.pitch = 0.0
            vessel.control.yaw = 0.0
            vessel.control.roll = 0.0
            vessel.control.translateX = 0.0
            vessel.control.translateY = 0.0
            vessel.control.translateZ = 0.0
        }
    }

    /** Whether someone is at [vessel]'s controls now. */
    internal fun flown(vessel: Vessel): Boolean = humanPilots?.contains(vessel.id.raw) ?: true

    /** Physics sleep describes rest; attendance describes who is still flying a craft. */
    private fun attended(vessel: Vessel): Boolean {
        val pilots = humanPilots ?: return true
        if (vessel.id.raw in pilots) return true
        val control = vessel.control
        return vessel.powered && (control.autoBurn || control.autoLand || control.cruise || control.keeping || control.holdDepth)
    }

    /** Solid motors cannot shut down, and water needs buoyancy, drag and pressure, not a conic. */
    private fun unattendedNeedsPhysics(vessel: Vessel): Boolean {
        if (vessel.solidLit) return true
        val attractor = attractorFor(vessel)
        if (attractor.ocean == null) return false
        if (vessel.buoyed || vessel.afloat) return true
        if (attractor.altitudeOf(vessel.body.position) - vessel.contactRadius > Hydrostatics.CLEAR_ABOVE) return false
        return depthOf(vessel) >= -vessel.contactRadius
    }

    /**
     * Runs just the unattended craft that need forces through this rails slice. This uses the
     * ordinary physics step, including fuel, buoyancy, pressure, collisions and breakups. It does
     * not advance the rest of the world again or turn these craft into warp limiters.
     */
    private fun advanceUnattendedPhysics(members: MutableSet<Long>, seconds: Double) {
        val hostTime = time
        val hostEnd = tickEnd
        val hostTick = tick
        val hostScope = scope
        scope = members
        try {
            var elapsed = 0.0
            while (elapsed < seconds - 1e-9 && members.isNotEmpty()) {
                if (vesselsById.values.none { it.id.raw in members && !it.dormant && unattendedNeedsPhysics(it) }) {
                    // Burnt out or settled: the remaining time can use the usual rails path.
                    advanceOnRails(seconds - elapsed)
                    break
                }
                val h = minOf(1.0 / 60.0, seconds - elapsed)
                val firstNew = nextVesselId
                step(h)
                tick++
                elapsed += h
                // Pieces that separate in this step must finish the same slice with their parent.
                for (vessel in vesselsById.values) if (vessel.id.raw >= firstNew) members.add(vessel.id.raw)
                members.removeAll { VesselId(it) !in vesselsById }
            }
        } finally {
            scope = hostScope
            time = hostTime
            tickEnd = hostEnd
            tick = hostTick
        }
    }

    /**
     * Unattended craft keep moving without holding everyone else's clock back. Clear orbits use
     * conics; descents use the same gravity-and-drag model as the landing prediction. Parked
     * craft sleep immediately instead of waiting for suspension or damaged parts to settle.
     */
    private fun advanceUnattended(vessel: Vessel, seconds: Double) {
        var elapsed = 0.0
        while (elapsed < seconds - 1e-9) {
            val at = time + elapsed
            val attractor = attractorFor(vessel)
            val body = vessel.body
            val up = body.position.normalized()
            val offset = lowestExtentAlong(vessel, up)
            val rotation = attractor.rotationAt(at)
            val fixed = attractor.toBodyFixed(body.position, rotation).normalizeInPlace()
            val ground = attractor.surfaceRadiusInBodyFrame(fixed)
            val gap = body.position.length - ground - offset
            val speed = attractor.surfaceVelocityAt(body.position, Vec3()).subInPlace(body.linearVelocity).length
            if (gap <= 0.5 && speed < RESEAT_MAX_SPEED) {
                parkUnattended(vessel, attractor, at, ground, offset)
                return
            }

            val floor = attractor.radius + maxOf(attractor.atmosphereHeight, attractor.terrain?.maxElevation ?: 0.0) + RAILS_CLEARANCE
            val orbit = Orbit(body.position, body.linearVelocity, attractor.gravitationalParameter)
            val h: Double
            if (orbit.periapsis > floor) {
                h = seconds - elapsed
                coast(vessel, h, at)
            } else {
                // Even a fast warp must see the first contact or atmosphere entry.
                h = minOf(RAILS_STEP, seconds - elapsed)
                if (body.position.length > floor) {
                    coast(vessel, h, at)
                } else {
                    val impact = com.rm.apogee.core.orbit.Descent.advance(attractor, body.position, body.linearVelocity,
                        at, body.mass, forces.dragArea(vessel), h, offset)
                    if (impact != null) {
                        val tolerance = vessel.defs.indices.filter { !vessel.isBroken(it) }
                            .minOfOrNull { vessel.defs[it].crashTolerance } ?: 0.0
                        if (impact.speed > tolerance) {
                            pendingDestruction.add(vessel.id to "crashed while unattended")
                        } else {
                            val surface = attractor.surfaceRadiusInBodyFrame(impact.direction)
                            parkUnattended(vessel, attractor, impact.time, surface, offset)
                        }
                        return
                    }
                    crossInfluence(vessel, at + h)
                }
            }
            elapsed += h
            power.step(vessel, attractorFor(vessel), time + elapsed, h, rails = true)
            vessel.powerSettledAt = time + elapsed
            survey(vessel, attractorFor(vessel), h)
            crossRings(vessel, attractorFor(vessel))
            val spin = body.angularVelocity.length
            if (spin > 1e-9) {
                scratchWarp.setTo(body.angularVelocity).mulInPlace(1.0 / spin)
                body.orientation.setTo(Quat.fromAxisAngle(scratchWarp, spin * h) * body.orientation).normalizeInPlace()
            }
        }
    }

    private fun parkUnattended(vessel: Vessel, attractor: CelestialBody, at: Double, surface: Double, offset: Double) {
        val rotation = attractor.rotationAt(at)
        val fixed = attractor.toBodyFixed(vessel.body.position, rotation).normalizeInPlace()
        val sea = attractor.ocean != null && attractor.solidRadiusInBodyFrame(fixed) < attractor.radius
        if (sea && !floatsOnSea(vessel, attractor)) {
            pendingDestruction.add(vessel.id to "sank while unattended")
            return
        }
        vessel.body.position.normalizeInPlace().mulInPlace(surface + offset)
        vessel.touchingGround = !sea
        vessel.buoyed = sea
        vessel.sleep(rotation)
        if (sea) {
            settleAfloat(vessel, attractor)
            followSea(vessel, attractor, waves = false)
        } else followGround(vessel, attractor)
    }

    /**
     * The fastest the world can run now: the lowest an awake craft with a human pilot or active
     * flight computer allows (see [warpLimit]). Unattended and sleeping craft don't limit it.
     */
    fun maxWarp(): Double {
        var limit = WARP_RATES.last()
        for (vessel in vesselsById.values) {
            // Debris doesn't hold time back, nor a craft warping in a bubble of its own. See [advanceOnRails].
            if (vessel.dormant || isDebris(vessel) || !inScope(vessel) || !attended(vessel)) continue
            limit = minOf(limit, warpLimit(vessel))
        }
        return minOf(limit, floodWarpLimit(), quakeWarpLimit(), blizzardWarpLimit())
    }

    /**
     * How fast time may go with someone asleep outside where a blizzard can chill them: physics
     * while they're in one that chills, so the chill runs as it would awake, and rails slices of
     * [RAILS_STEP] at most while they're warming or a blizzard is due near them, so [advanceOnRails]
     * warms them and sees it come within a slice.
     */
    private fun blizzardWarpLimit(): Double {
        var limit = WARP_RATES.last()
        for (vessel in vesselsById.values) {
            if (!vessel.dormant || vessel.afloat || !inScope(vessel) || !attended(vessel) || walking.walkerOf(vessel) == null) continue
            val attractor = attractorFor(vessel)
            if (blizzardChill(vessel, attractor) > 0.0) return PHYSICS_WARP
            if (vessel.chill > 0.0 || blizzardDue(vessel, attractor)) limit = minOf(limit, RAILS_SLICE_WARP)
        }
        return limit
    }

    /** Whether a storm blizzard or a wind over lying snow that lifts it may come to where [vessel] is, in cold country, within [BLIZZARD_LOOK] seconds. */
    private fun blizzardDue(vessel: Vessel, attractor: CelestialBody): Boolean {
        val weather = weatherFor(attractor) ?: return false
        if (steadyWind != null || !weather.snowPossible) return false
        attractor.toBodyFixed(vessel.body.position, attractor.rotationAt(time, chillRotation), chillPoint).normalizeInPlace()
        return weather.blizzardCold(chillPoint) > 0.0 && weather.blizzardDue(chillPoint, time, BLIZZARD_LOOK)
    }

    /**
     * How fast time may go with craft on the ground where a quake will shake them: as for a flood
     * ([floodWarpLimit]), so [step] wakes them as the shaking reaches them. Founded bases stay put.
     */
    private fun quakeWarpLimit(): Double {
        var limit = WARP_RATES.last()
        for (vessel in vesselsById.values) {
            if (vessel.anchored || vessel.ridingOn != null || !inScope(vessel) || !attended(vessel)) continue
            val grounded = if (vessel.dormant) !vessel.afloat else vessel.touchingGround
            if (!grounded || isDebris(vessel)) continue
            val attractor = attractorFor(vessel)
            val quakes = quakesFor(attractor) ?: continue
            if (!quakes.due(time, FLOOD_LOOK)) continue
            attractor.rotationAt(time, scratchFloodRotation)
            attractor.toBodyFixed(vessel.body.position, scratchFloodRotation, scratchFloodPoint).normalizeInPlace()
            val until = quakes.shakeIn(scratchFloodPoint, time, FLOOD_LOOK, quakeWake(vessel, attractor))
            if (until.isInfinite()) continue
            if (until < FLOOD_WARN) return PHYSICS_WARP
            var allowed = PHYSICS_WARP
            for (rate in RAILS_RATES) if (railsSlice(rate) <= 0.5 * until) allowed = rate
            limit = minOf(limit, allowed)
        }
        return limit
    }

    /**
     * How fast time may go with craft asleep on low land that a tsunami is about to flood: rails
     * slices no longer than half the time to the flood, and physics warp from [FLOOD_WARN] seconds
     * before it, so [step] sees the water reach them and wakes them.
     */
    private fun floodWarpLimit(): Double {
        var limit = WARP_RATES.last()
        for (vessel in vesselsById.values) {
            if (!vessel.dormant || vessel.afloat || vessel.anchored || vessel.ridingOn != null || !inScope(vessel) || !attended(vessel)) continue
            val attractor = attractorFor(vessel)
            val sea = attractor.ocean?.sea ?: continue
            if (attractor.altitudeOf(vessel.body.position) > FLOOD_HIGHEST) continue
            attractor.rotationAt(time, scratchFloodRotation)
            attractor.toBodyFixed(vessel.body.position, scratchFloodRotation, scratchFloodPoint)
            val until = sea.tsunamiFloodIn(scratchFloodPoint, time, FLOOD_DEPTH)
            if (until.isInfinite()) continue
            if (until < FLOOD_WARN) return PHYSICS_WARP
            var allowed = PHYSICS_WARP
            for (rate in RAILS_RATES) if (railsSlice(rate) <= 0.5 * until) allowed = rate
            limit = minOf(limit, allowed)
        }
        return limit
    }

    /** The longest slice [advanceOnRails] takes at warp [rate], in seconds. */
    private fun railsSlice(rate: Double): Double = RAILS_STEP * maxOf(1.0, rate / RAILS_SLICE_WARP)

    /** Whether [vessel] is standing on the ground and not moving over it: in no danger from warp. */
    fun resting(vessel: Vessel): Boolean {
        if (!vessel.touchingGround) return false
        val attractor = attractorFor(vessel)
        return attractor.surfaceVelocityAt(vessel.body.position, scratchRest).subInPlace(vessel.body.linearVelocity).length < REST_SPEED
    }

    private val scratchRest = Vec3()

    /** The attended craft moving, and not resting (see [resting]), that holds warp to physics. */
    fun movingWarpLimiter(): Vessel? {
        var limit = WARP_RATES.last()
        var holder: Vessel? = null
        for (vessel in vesselsById.values) {
            if (vessel.dormant || isDebris(vessel) || !inScope(vessel) || !attended(vessel) || resting(vessel)) continue
            val own = warpLimit(vessel)
            if (own < limit) { limit = own; holder = vessel }
        }
        return holder?.takeIf { limit <= PHYSICS_WARP }
    }

    /** The attended, awake craft holding warp lowest, or null if none holds it below the fastest rate. */
    fun warpLimiter(): Vessel? {
        var limit = WARP_RATES.last()
        var holder: Vessel? = null
        for (vessel in vesselsById.values) {
            if (vessel.dormant || isDebris(vessel) || !inScope(vessel) || !attended(vessel)) continue
            val own = warpLimit(vessel)
            if (own < limit) { limit = own; holder = vessel }
        }
        return holder
    }

    /** Nothing to fly it with: a spent stage, a fairing's shell, or a piece broken off. */
    fun isDebris(vessel: Vessel): Boolean =
        !vessel.anchored && vessel.defs.indices.none { vessel.defs[it].module<com.rm.apogee.core.part.Command>() != null && !vessel.isBroken(it) }

    /**
     * How fast one craft lets time go. Up to [PHYSICS_WARP] the world steps more often. Beyond that
     * craft go on rails, so only out of the air, clear of the ground and not burning, with faster
     * rates needing more height.
     */
    fun warpLimit(vessel: Vessel): Double {
        if (vessel.burning && vessel.activeEngines().isNotEmpty()) return PHYSICS_WARP
        // Auto landing: rails would skip where it has to brake.
        if (vessel.control.autoLand) return PHYSICS_WARP
        // An autopilot burn is coming up: physics for as long as it takes to turn onto it, then real
        // time. The microsecond is so a rails slice that ends right there counts.
        if (vessel.control.autoBurn) vessel.plannedBurns.firstOrNull()?.let {
            val until = Burns.startOf(it, vessel.burnDuration) - time - 1e-6
            if (until <= Burns.WINDOW) return 1.0
            if (until <= burnHold(vessel)) return PHYSICS_WARP
        }
        val attractor = attractorFor(vessel)
        val position = vessel.body.position
        attractor.toBodyFixed(position, attractor.rotationAt(time), scratchWarp)
        val floor: Double
        if (attractor.atmosphere != null) {
            floor = attractor.atmosphereHeight
            if (attractor.altitudeOf(position) <= floor) return PHYSICS_WARP
        } else {
            floor = RAILS_CLEARANCE
            if (attractor.heightAboveTerrain(position, scratchWarp) <= RAILS_CLEARANCE) return PHYSICS_WARP
        }
        val above = (attractor.altitudeOf(position) - floor) / attractor.radius
        var allowed = PHYSICS_WARP
        for (k in RAILS_RATES.indices) {
            if (above >= RAILS_HEIGHTS[k]) allowed = RAILS_RATES[k]
        }
        return allowed
    }

    /** Seconds before its auto burn [vessel] stays off rails: to turn onto it, and while it's still turning. */
    private fun burnHold(vessel: Vessel): Double =
        if (vessel.body.angularVelocity.length > BurnTurn.TURNING) BurnTurn.MOST else vessel.burnLead

    /**
     * Seconds the rails can go before a craft with an auto burn coming up may have to leave them, or
     * +inf with none. Brings each one's [Vessel.burnLead] up to date once it's near.
     */
    private fun burnGap(): Double {
        var gap = Double.POSITIVE_INFINITY
        for (vessel in vesselsById.values) {
            if (!vessel.control.autoBurn || vessel.dormant || !inScope(vessel) || !attended(vessel)) continue
            val burn = vessel.plannedBurns.firstOrNull() ?: continue
            val until = Burns.startOf(burn, vessel.burnDuration) - time
            if (until > BurnTurn.MOST + 1e-3) { gap = minOf(gap, until - BurnTurn.MOST); continue }
            burnRemaining(vessel, attractorFor(vessel), scratchBurn)
            vessel.burnLead = burnTurn.lead(vessel, scratchBurn, rcs = true)
            gap = minOf(gap, until - burnHold(vessel))
        }
        return gap.coerceAtLeast(1e-3)
    }

    private val burnTurn = BurnTurn()

    /** How long before [burn] warp should stop for [vessel] to turn onto it, in seconds. See [BurnTurn]. */
    fun burnLead(vessel: Vessel, burn: PlannedBurn): Double {
        val toward = Vec3()
        if (vessel.plannedBurns.firstOrNull() == burn) burnRemaining(vessel, out = toward)
        else Burns.vectorOf(burn, orbitAbout(vessel, attractorFor(vessel)), toward)
        return BurnTurn().lead(vessel, toward, rcs = vessel.control.rcsEnabled || vessel.control.autoBurn)
    }

    /**
     * Moves the world on by [seconds] on rails: awake craft along their orbits, still turning,
     * sleeping ones with the ground. Goes in slices of at most [RAILS_STEP], checking after each,
     * and stops once any craft won't allow it. Returns how far it got.
     */
    fun advanceOnRails(seconds: Double): Double {
        var done = 0.0
        // Never past where a warp was asked to stop.
        val seconds = if (warpUntil.isNaN()) seconds else minOf(seconds, (warpUntil - time).coerceAtLeast(0.0))
        while (seconds - done > 1e-9) {
            val burnGap = burnGap()
            val allowed = maxWarp()
            if (allowed <= PHYSICS_WARP) break
            // Longer slices only where the fastest warps are allowed; on a conic they're as exact.
            val h = minOf(railsSlice(allowed), seconds - done, burnGap)
            tickEnd = time + h
            val physics = LinkedHashSet<Long>()
            for (vessel in vesselsById.values) {
                if (!inScope(vessel)) continue
                val attractor = attractorFor(vessel)
                if (vessel.dormant) {
                    if (vessel.afloat) followSea(vessel, attractor, waves = false) else followGround(vessel, attractor)
                    // Someone asleep outside, warming or with a blizzard due: their air looked at each
                    // slice, so they warm and a blizzard coming chills them and brings warp down
                    // (see [blizzardWarpLimit]).
                    if (!vessel.afloat && walking.walkerOf(vessel) != null && (vessel.chill > 0.0 || blizzardDue(vessel, attractor)))
                        restingCold(vessel, attractor, h)
                    continue
                }
                if (!attended(vessel) && unattendedNeedsPhysics(vessel)) {
                    physics.add(vessel.id.raw)
                    continue
                }
                // Debris in the air or near the ground can't go on rails and doesn't hold warp back,
                // so it's lost on the way down.
                if (isDebris(vessel) && warpLimit(vessel) <= PHYSICS_WARP) {
                    pendingDestruction.add(vessel.id to "lost on the way down")
                    continue
                }
                if (!attended(vessel)) {
                    advanceUnattended(vessel, h)
                    continue
                }
                val body = vessel.body
                coast(vessel, h)
                crossRings(vessel, attractorFor(vessel))
                if (!isDebris(vessel)) {
                    power.step(vessel, attractorFor(vessel), time + h, h, rails = true)
                    vessel.powerSettledAt = time + h
                    survey(vessel, attractorFor(vessel), h)
                }
                // Still turning as it was.
                val spin = body.angularVelocity.length
                if (spin > 1e-9) {
                    scratchWarp.setTo(body.angularVelocity).mulInPlace(1.0 / spin)
                    body.orientation.setTo(Quat.fromAxisAngle(scratchWarp, spin * h) * body.orientation).normalizeInPlace()
                }
            }
            if (physics.isNotEmpty()) advanceUnattendedPhysics(physics, h)
            time += h
            done += h
            if (pendingDestruction.isNotEmpty()) {
                for ((id, reason) in pendingDestruction) destroy(id, reason)
                pendingDestruction.clear()
            }
        }
        if (done > 0.0 && scope == null) {
            watchCareer(look = true)
            tick++
        }
        return done
    }

    private val scratchWarp = Vec3()

    // --- warp bubbles -----------------------------------------------------------------------

    /**
     * Craft warping ahead of everyone else, each in a bubble of its own time: by vessel id, the
     * bubble it's in. Craft in one bubble share it. [step], [advanceOnRails] and [maxWarp] leave
     * them out; [advanceBubble] moves them, at their own time.
     */
    val bubbles = HashMap<Long, Bubble>()

    /** What [step] and the rails are moving: the world outside bubbles (null), or one bubble's craft. */
    private var scope: Set<Long>? = null

    private fun inScope(vessel: Vessel): Boolean = scope?.contains(vessel.id.raw) ?: (vessel.id.raw !in bubbles)

    /** How far ahead of the world [vessel] is, in seconds: 0 outside a bubble. */
    fun leadOf(vessel: Vessel): Double = bubbles[vessel.id.raw]?.let { it.time - time } ?: 0.0

    /**
     * [vessel]'s own universe time: its bubble's, else the world's. Inside [advanceBubble] [time]
     * is already the bubble's, which is further on than [Bubble.time] there.
     */
    fun clockOf(vessel: Vessel): Double =
        if (scope?.contains(vessel.id.raw) == true) time else bubbles[vessel.id.raw]?.time ?: time

    /** The world's own time while [advanceBubble] has [time] on a bubble's. */
    private var timeOutside = 0.0

    /** The day to write down for something [vessel] did at [at] on its clock: the world's own, in a bubble. */
    fun dateFor(vessel: Vessel, at: Double): Double = if (vessel.id.raw !in bubbles) at else if (scope == null) time else timeOutside

    /** Puts [members] in a bubble of their own, starting at the world's time, owned by player [owner]. */
    fun openBubble(members: Collection<Vessel>, owner: String): Bubble {
        val bubble = members.firstNotNullOfOrNull { bubbles[it.id.raw] }
            ?: Bubble(owner, time).also { it.lightningCheckedTo = lightningCheckedTo }
        for (vessel in members) {
            // A craft joining from another clock moves its timed things on by the difference.
            val shift = bubble.time - clockOf(vessel)
            if (shift != 0.0 && bubbles[vessel.id.raw] !== bubble) {
                hailCheckedTo[vessel.id.raw]?.let { hailCheckedTo[vessel.id.raw] = it + shift }
                vessel.retime(shift)
                logbooks.retime(vessel, shift)
            }
            bubbles[vessel.id.raw] = bubble
        }
        return bubble
    }

    /** [vessel] and everything hitched to it, all the way along: what goes into a bubble together. */
    fun hitchedGroup(vessel: Vessel): List<Vessel> {
        val seen = LinkedHashSet<Long>().apply { add(vessel.id.raw) }
        var grew = true
        while (grew) {
            grew = false
            for (link in links) {
                val a = link.a.raw; val b = link.b.raw
                if (a in seen && seen.add(b)) grew = true
                if (b in seen && seen.add(a)) grew = true
            }
        }
        return seen.mapNotNull { vesselsById[VesselId(it)] }
    }

    /** The craft in [bubble]. */
    fun membersOf(bubble: Bubble): List<Vessel> = vesselsById.values.filter { bubbles[it.id.raw] === bubble }

    /**
     * Moves [bubble] on by a host tick of [dt]: at [Bubble.rate] times, on rails where all its
     * craft can go (see [warpLimit]), else in physics steps, and not at all while it waits (rate
     * 0). Bubble time stops at [Bubble.until]. Pieces that come off join it.
     */
    fun advanceBubble(bubble: Bubble, dt: Double) {
        val members = membersOf(bubble)
        if (members.isEmpty()) return
        val hostTime = time
        timeOutside = time
        val hostEnd = tickEnd
        val hostTick = tick
        val firstNew = nextVesselId
        time = bubble.time
        val inside = members.mapTo(HashSet()) { it.id.raw }
        scope = inside
        val heldUntil = warpUntil
        warpUntil = bubble.until
        try {
            // No faster than its own craft allow, as for the world (see [maxWarp], here over them).
            val rate = minOf(bubble.rate, maxWarp())
            bubble.running = rate
            if (rate > PHYSICS_WARP) {
                advanceOnRails(dt * rate)
            } else if (rate > 0.0) {
                repeat(rate.coerceAtMost(PHYSICS_WARP).toInt().coerceAtLeast(1)) {
                    if (bubble.until.isNaN() || time < bubble.until - 1e-6) {
                        val newInStep = nextVesselId
                        step(dt)
                        // Pieces that come off go on through the rest of its steps with it.
                        for (id in newInStep until nextVesselId) if (VesselId(id) in vesselsById) inside.add(id)
                    }
                }
            }
        } finally {
            bubble.time = time
            warpUntil = heldUntil
            scope = null
            time = hostTime
            tickEnd = hostEnd
            tick = hostTick
        }
        for (id in firstNew until nextVesselId) if (VesselId(id) in vesselsById) bubbles[id] = bubble
        bubbles.keys.retainAll { VesselId(it) in vesselsById }
    }

    /**
     * Puts [bubble]'s craft back on the world's clock. Their place and motion are kept relative to
     * the world each is near, which is wherever the world has it now; on the ground they're put
     * back where they stood. Everything timed on them moves back by the lead.
     */
    fun closeBubble(bubble: Bubble) {
        val lead = bubble.time - time
        for (vessel in membersOf(bubble)) {
            bubbles.remove(vessel.id.raw)
            if (lead == 0.0) continue
            // Its hail carries on from where it was in the bubble, a lead back.
            hailCheckedTo[vessel.id.raw]?.let { hailCheckedTo[vessel.id.raw] = it - lead }
            val attractor = attractorFor(vessel)
            if (vessel.dormant || vessel.anchored || vessel.touchingGround) {
                // Standing on the ground: where it stood, as the world has turned.
                val fixed = attractor.toBodyFixed(vessel.body.position, attractor.rotationAt(bubble.time), Vec3())
                attractor.rotationAt(time).rotate(fixed, vessel.body.position)
                val fixedVelocity = attractor.rotationAt(bubble.time).inverseRotate(vessel.body.linearVelocity, Vec3())
                attractor.rotationAt(time).rotate(fixedVelocity, vessel.body.linearVelocity)
                vessel.body.orientation.setTo((attractor.rotationAt(time) * attractor.rotationAt(bubble.time).conjugate() * vessel.body.orientation).normalizeInPlace())
            }
            vessel.retime(-lead)
            logbooks.retime(vessel, -lead)
        }
    }

    /**
     * Whether [bubble] can rejoin the world's clock without losing where it's going: every craft
     * on the ground, or in an orbit that stays round its world or moon and clear of that world's
     * moons. Out between worlds, or heading for a moon, what it's heading for would be somewhere
     * else.
     */
    fun canClose(bubble: Bubble): Boolean = membersOf(bubble).all { vessel ->
        if (vessel.dormant || vessel.anchored || vessel.touchingGround) return@all true
        if (vessel.referenceBodyId == system.rootId) return@all false
        // Round its world for good, and never out as far as a moon's reach: rejoined, the moon
        // would be somewhere else, and so would the meeting.
        val body = attractorFor(vessel)
        val orbit = com.rm.apogee.core.orbit.Orbit(vessel.body.position, vessel.body.linearVelocity, body.gravitationalParameter)
        if (!orbit.isBound || orbit.apoapsis >= body.sphereOfInfluence) return@all false
        system.childrenOf(body.id).none { moon ->
            val path = moon.orbit ?: return@none false
            orbit.apoapsis >= path.periapsis - moon.sphereOfInfluence
        }
    }

    /** A bubble: whose, its own time, how fast it goes (0 waits for the world), and when to stop. */
    class Bubble(val owner: String, var time: Double) {
        var rate: Double = 1.0
        var until: Double = Double.NaN
        /** The rate it last really ran at, held down by its craft. */
        var running: Double = 1.0
        /** How far its lightning has been worked out, on its clock. NaN if not yet. */
        internal var lightningCheckedTo: Double = Double.NaN
    }

    /** The universe time a warp was asked to stop at (see [Command.WarpTo]), or NaN for none. */
    var warpUntil: Double = Double.NaN

    /**
     * Jumps the clock to [until], for a launch at a chosen time of day. Parked craft stay put, those
     * in clear orbit go round it, and anything else is carried round with the planet as if paused.
     * No lightning over the gap.
     */
    fun skipTo(until: Double) {
        val seconds = until - time
        if (seconds <= 0.0) return
        val turn = Quat()
        for (vessel in vesselsById.values) {
            val attractor = attractorFor(vessel)
            if (vessel.dormant) continue
            val body = vessel.body
            if (warpLimit(vessel) > PHYSICS_WARP) {
                val next = Orbit(body.position, body.linearVelocity, attractor.gravitationalParameter).propagate(seconds)
                body.position.setTo(next.position)
                body.linearVelocity.setTo(next.velocity)
            } else {
                // The planet's turn over the gap, applied to the craft.
                attractor.rotationAt(until, turn)
                turn.setTo(turn * attractor.rotationAt(time).conjugate())
                vessel.trip?.retime(seconds)
                vessel.landing?.retime(seconds)
                logbooks.retime(vessel, seconds)
                turn.rotate(body.position, body.position)
                turn.rotate(body.linearVelocity, body.linearVelocity)
                turn.rotate(body.angularVelocity, body.angularVelocity)
                body.orientation.setTo(turn * body.orientation).normalizeInPlace()
            }
        }
        time = until
        tickEnd = until
        for (vessel in vesselsById.values) {
            if (vessel.dormant) {
                if (vessel.afloat) followSea(vessel, attractorFor(vessel), waves = true) else followGround(vessel, attractorFor(vessel))
            }
        }
        lightningCheckedTo = Double.NaN
        hailCheckedTo.keys.removeAll { it !in bubbles }
        watchCareer(look = true)
        tick++
    }

    /** The vessel's current two-body trajectory around its attractor. */
    fun orbitOf(vessel: Vessel): Orbit {
        val attractor = attractorFor(vessel)
        return Orbit(
            position = vessel.body.position.copy(),
            velocity = vessel.body.linearVelocity.copy(),
            mu = attractor.gravitationalParameter,
            epoch = time,
        )
    }

    private fun savedLines(): List<SavedLine> = lines.map {
        SavedLine(it.a.raw, it.partA, it.b?.raw ?: -1L, it.partB, it.hook.copy(), it.ground.copy(), it.bodyId, it.length, it.reel, it.taut)
    }

    /**
     * The world's motion now, for sending. With [quietEvery] above 0, a craft asleep on the ground
     * goes in one snapshot in that many ticks; clients turn it with its world meanwhile.
     */
    fun snapshot(
        quietEvery: Long = 0L,
        /**
         * Craft that go in every snapshot, quiet or not: the ones being flown. A client times its
         * whole frame by its own craft's last word.
         */
        always: Set<Long> = emptySet(),
    ): Snapshot = Snapshot(
        tick = tick,
        time = time,
        hitches = links.map { SavedLink(it.a.raw, it.partA, it.b.raw, it.partB) },
        lines = savedLines(),
        vessels = vesselsById.values.mapNotNull { vessel ->
            val quiet = quietEvery > 0L && vessel.dormant && !vessel.afloat && vessel.ridingOn == null && vessel.id.raw !in always
            if (!quiet) {
                quietSentAt.remove(vessel.id.raw)
            } else {
                val sent = quietSentAt[vessel.id.raw]
                if (sent != null && tick - sent < quietEvery) return@mapNotNull null
                quietSentAt[vessel.id.raw] = tick
            }
            VesselKinematics(
                vessel = vessel.id.raw,
                referenceBodyId = vessel.referenceBodyId,
                position = vessel.body.position.copy(),
                rotation = vessel.body.orientation.copy(),
                velocity = vessel.body.linearVelocity.copy(),
                angularVelocity = vessel.body.angularVelocity.copy(),
                throttle = vessel.control.throttle,
                pose = VesselPose.encode(vessel),
                condition = VesselCondition.encode(vessel),
                asleep = vessel.dormant,
                centreOfMass = vessel.centerOfMass(),
                lit = litLamps(vessel),
                lead = leadOf(vessel),
                leadRate = bubbles[vessel.id.raw]?.running ?: 1.0,
            )
        },
    ).also { if (quietSentAt.size > vesselsById.size * 2 + 16) quietSentAt.keys.retainAll { VesselId(it) in vesselsById } }

    /** When each quiet craft was last in a snapshot, by tick. See [snapshot]. */
    private val quietSentAt = HashMap<Long, Long>()

    /** Puts every craft in the next snapshot, quiet or not: for someone who's just arrived. */
    fun sendEverythingNext() {
        quietSentAt.clear()
    }

    fun structureUpdateFor(vessel: Vessel) = StructureUpdate(
        vessel = vessel.id.raw,
        design = vessel.design,
        name = vessel.name,
        currentStage = vessel.currentStage,
        activatedParts = vessel.activated.withIndex().filter { it.value }.map { it.index },
        owner = vessel.owner,
        ownerName = vessel.ownerName,
        brokenParts = vessel.broken.withIndex().filter { it.value }.map { it.index },
        anchored = vessel.anchored,
        burns = vessel.plannedBurns.toList(),
        crew = if (vessel.crewAboard > 0) vessel.crew.map { it.toList() } else emptyList(),
        stripe = suitWearer(vessel)?.let { com.rm.apogee.core.crew.Crew.stripeFor(vessel.owner, stripes[vessel.owner]) } ?: -1,
        visor = suitWearer(vessel)?.let { com.rm.apogee.core.crew.Crew.visorOf(it) } ?: -1,
        ownerStripe = if (vessel.owner.isBlank() || vessel.owner == WORLD_OWNER) -1
            else com.rm.apogee.core.crew.Crew.stripeFor(vessel.owner, stripes[vessel.owner]),
    )

    /** Who's in [vessel], if it's someone out in a suit. */
    private fun suitWearer(vessel: Vessel): com.rm.apogee.core.crew.CrewMember? {
        if (vessel.design.parts.singleOrNull()?.partId != SUIT_PART) return null
        return vessel.crew.firstOrNull()?.firstOrNull()?.let { crew[it] }
    }

    private var calmCheckedAt = -1L

    /**
     * Tells each sea where its founded bases are, so the water round them stays calm. A replica has
     * the bases near the flown craft, so it agrees with the server where it matters.
     */
    private fun calmBases() {
        val direction = Vec3()
        val byBody = HashMap<String, MutableList<Pair<Vec3, Double>>>()
        for (vessel in vesselsById.values) {
            if (!vessel.anchored) continue
            val attractor = attractorFor(vessel)
            if (attractor.ocean?.sea == null) continue
            attractor.toBodyFixed(vessel.body.position, attractor.rotationAt(time, scratchRotation), direction).normalizeInPlace()
            byBody.getOrPut(attractor.id) { ArrayList() }.add(direction.copy() to com.rm.apogee.core.sea.Sea.CALM_BASE)
        }
        for (body in system.bodies.values) {
            val sea = body.ocean?.sea ?: continue
            val wanted = byBody[body.id] ?: emptyList()
            if (sea.calmBases.size != wanted.size || sea.calmBases.zip(wanted).any { (a, b) -> a.first.distanceTo(b.first) > 1e-9 }) {
                sea.calmBases = wanted
            }
        }
    }

    /** Pins [vessel] where it is now because the server says it's founded. For replicas. */
    fun pin(vessel: Vessel) {
        if (vessel.anchored) return
        val attractor = attractorFor(vessel)
        attractor.rotationAt(time, anchorRotation)
        vessel.anchor(anchorRotation)
        // A base afloat rides the same sea as on the server's.
        if (floatsOnSea(vessel, attractor)) settleAfloat(vessel, attractor)
    }

    /** Whether [vessel] sits in the sea, with hulls or pontoons, near enough the surface to float. */
    private fun floatsOnSea(vessel: Vessel, attractor: CelestialBody): Boolean {
        if (attractor.ocean == null || vessel.defs.none { it.hasModule<com.rm.apogee.core.part.Buoyancy>() }) return false
        return kotlin.math.abs(depthOf(vessel)) < vessel.contactRadius
    }

    // --- persistence ---------------------------------------------------------

    /**
     * Captures the whole world for saving. It copies everything, so a save off the tick's thread
     * can't see a craft halfway through a step.
     */
    fun save(): WorldSave {
        // Bring bases' and parked craft's power up to now first.
        for (vessel in vesselsById.values) if (vessel.anchored || (vessel.dormant && !isDebris(vessel))) settlePower(vessel)
        return saveNow()
    }

    private fun saveNow(): WorldSave = WorldSave(
        links = links.map { SavedLink(it.a.raw, it.partA, it.b.raw, it.partB) },
        lines = savedLines(),
        catalogHash = catalog.contentHash,
        felledScatter = felledScatter.sorted(),
        surveyed = surveyed.sorted(),
        crew = crew.values.toList(),
        crewSeated = true,
        terrainGeneration = TerrainField.GENERATION,
        lastFlown = lastFlown.toMap(),
        stripes = stripes.toMap(),
        bubbles = bubbles.entries.groupBy({ it.value }, { it.key }).map { (bubble, ids) ->
            SavedBubble(bubble.owner, bubble.time, ids, bubble.lightningCheckedTo.takeUnless { it.isNaN() })
        },
        tick = tick,
        lightningCheckedTo = lightningCheckedTo.takeUnless { it.isNaN() },
        wondersFound = wondersFound.mapValues { it.value.sorted() },
        weather = weatherConfig,
        mode = if (program != null) WorldSave.MODE_CAREER else WorldSave.MODE_SANDBOX,
        careers = program?.all?.toList() ?: emptyList(),
        firsts = program?.firsts?.toList() ?: emptyList(),
        logbooks = logbooks.all.toList(),
        crewTrips = logbooks.savedTrips(),
        universeTime = time,
        nextVesselId = nextVesselId,
        vessels = vesselsById.values.map { vessel ->
            val sleep = vessel.sleepPose()
            VesselSave(
                id = vessel.id.raw,
                name = vessel.name,
                owner = vessel.owner,
                ownerName = vessel.ownerName,
                design = vessel.design,
                referenceBodyId = vessel.referenceBodyId,
                position = vessel.body.position.copy(),
                rotation = vessel.body.orientation.copy(),
                velocity = vessel.body.linearVelocity.copy(),
                angularVelocity = vessel.body.angularVelocity.copy(),
                currentStage = vessel.currentStage,
                activatedParts = vessel.activated
                    .withIndex().filter { it.value }.map { it.index },
                brokenParts = vessel.broken
                    .withIndex().filter { it.value }.map { it.index },
                throttle = vessel.control.throttle,
                sasEnabled = vessel.control.sasEnabled,
                sasMode = vessel.control.sasMode,
                navFrame = vessel.control.navFrame,
                target = vessel.control.target,
                targetBody = vessel.control.targetBody,
                burns = vessel.plannedBurns.toList(),
                brakes = vessel.control.brakes,
                lights = vessel.control.lights,
                deployed = vessel.control.deployed,
                gear = vessel.control.gear,
                fuelCellsOn = vessel.fuelCellsOn,
                drilling = vessel.control.drilling,
                refining = vessel.control.refining,
                groups = if (vessel.groupStates.any { it != 0 }) vessel.groupStates.toList() else emptyList(),
                ballast = vessel.control.ballast,
                holdDepth = vessel.control.holdDepth,
                holdDepthAt = vessel.control.holdDepthAt,
                keeping = vessel.control.keeping,
                keepPoint = vessel.control.keepPoint.copy(),
                keepTrim = vessel.control.keepTrim,
                ballonet = vessel.ballonet,
                stunnedUntil = vessel.stunnedUntil,
                surveyBody = vessel.surveyBody,
                surveyProgress = vessel.surveyProgress,
                crew = if (vessel.crewAboard > 0) vessel.crew.map { it.toList() } else emptyList(),
                resources = vessel.resourceSnapshot().map { it.toList() },
                legDeploy = vessel.legDeploy.toList(),
                spool = if (vessel.spool.any { it > 0.0 }) vessel.spool.toList() else emptyList(),
                health = vessel.health.toList(),
                flooded = if (vessel.flooded.any { it > 0.0 }) vessel.flooded.toList() else emptyList(),
                crumple = vessel.crumple.toList(),
                temperature = vessel.temperature.toList(),
                anchored = vessel.anchored,
                afloat = vessel.anchored && vessel.afloat,
                log = vessel.log?.duplicate(),
                trip = vessel.trip?.duplicate(),
                hailCheckedTo = hailCheckedTo[vessel.id.raw],
                sleepPosition = sleep?.first,
                sleepRotation = sleep?.second,
                sleepTouching = sleep != null && vessel.touchingGround,
                sleepBuoyed = sleep != null && vessel.buoyed,
                sleepGroundedSeconds = if (sleep != null) vessel.groundedSeconds else 0.0,
            )
        },
    )

    /**
     * Replaces this world's contents with a saved one.
     *
     * @return the problems found. A craft using parts this build doesn't have is skipped and
     *     reported, not quietly dropped.
     */
    fun restore(save: WorldSave): List<String> {
        val problems = ArrayList<String>()
        // Recheck calm water round bases next tick.
        calmCheckedAt = -1L
        // Founded bases, pinned again once everything's in place and reseated.
        val founded = ArrayList<Vessel>()
        val foundedAfloat = HashSet<VesselId>()
        val terrainChanged = save.terrainGeneration != TerrainField.GENERATION
        felledScatter.clear()
        // Scatter ids belong to one terrain generation, so new terrain grows back whole.
        if (!terrainChanged) felledScatter.addAll(save.felledScatter)
        surveyed.clear()
        surveyed.addAll(save.surveyed.filter { it in system.bodies })
        crew.clear()
        for (member in save.crew) crew[member.id] = member
        crewRevision++
        nextCrewId = (save.crew.maxOfOrNull { it.id } ?: 0L) + 1L
        lastFlown.clear()
        lastFlown.putAll(save.lastFlown)
        stripes.clear()
        stripes.putAll(save.stripes)
        wondersFound.clear()
        for ((owner, ids) in save.wondersFound) wondersFound[owner] = com.rm.apogee.core.concurrentSetOf<String>().also { it.addAll(ids) }
        logbooks.restore(save)
        save.weather?.let { weatherConfig = it }
        program = if (save.mode == WorldSave.MODE_CAREER) {
            com.rm.apogee.core.career.Program().also { it.restore(save.careers, save.firsts) }
        } else {
            null
        }
        links.clear()
        for (l in save.links) links.add(Link(VesselId(l.vesselA), l.partA, VesselId(l.vesselB), l.partB))
        lines.clear()
        for (l in save.lines) {
            lines.add(Line(VesselId(l.vesselA), l.partA, if (l.vesselB < 0) null else VesselId(l.vesselB), l.partB, l.hook.copy(), l.ground.copy(), l.bodyId, l.length).also {
                it.reel = l.reel; it.taut = l.taut
            })
        }

        if (!SaveMigration.canRead(save.formatVersion)) {
            return listOf(
                "Save is format ${save.formatVersion}, this build reads " +
                    "${WorldSave.FORMAT_VERSION}"
            )
        }
        // A changed catalogue is normal; each craft is checked below.
        val catalogueChanged = save.catalogHash != catalog.contentHash

        vesselsById.clear()
        pendingEvents.clear()
        time = save.universeTime
        tickEnd = time
        tick = save.tick
        nextVesselId = save.nextVesselId
        lightningCheckedTo = save.lightningCheckedTo ?: Double.NaN
        hailCheckedTo.clear()

        for (saved in save.vessels) {
            val migration = SaveMigration.migrate(saved.design, catalog)
            val design = migration.design
            if (design == null) {
                problems.add(
                    "Lost '${saved.name}' (#${saved.id}): " +
                        migration.notes.joinToString("; ")
                )
                continue
            }
            if (migration.notes.isNotEmpty()) {
                problems.add(
                    "Carried '${saved.name}' (#${saved.id}) forward: " +
                        migration.notes.joinToString("; ")
                )
            }

            val invalid = design.validate(catalog)
            if (invalid.isNotEmpty()) {
                problems.add("Skipped '${saved.name}' (#${saved.id}): ${invalid.first()}")
                continue
            }

            val vessel = Vessel(
                id = VesselId(saved.id),
                design = design,
                defs = design.parts.map { catalog.require(it.partId) },
                referenceBodyId = saved.referenceBodyId,
            )
            vessel.name = saved.name
            if (save.formatVersion >= 2) {
                vessel.owner = saved.owner
                vessel.ownerName = saved.ownerName
            } else {
                // Format 1 stored a display name where the id now goes. Guessing the owner could
                // hand a base to anyone with that name, so it keeps the label and becomes unowned.
                vessel.owner = ""
                vessel.ownerName = saved.owner
                if (saved.owner.isNotBlank()) {
                    problems.add(
                        "'${saved.name}' (#${saved.id}) was owned by name " +
                            "'${saved.owner}'; it is now unclaimed"
                    )
                }
            }
            vessel.body.position.setTo(saved.position)
            vessel.body.orientation.setTo(saved.rotation)
            vessel.body.linearVelocity.setTo(saved.velocity)
            vessel.body.angularVelocity.setTo(saved.angularVelocity)
            vessel.restoreStaging(saved.currentStage, saved.activatedParts, saved.brokenParts)
            vessel.control.throttle = saved.throttle
            vessel.control.sasEnabled = saved.sasEnabled
            vessel.control.sasMode = saved.sasMode
            vessel.control.navFrame = saved.navFrame
            vessel.control.target = saved.target
            vessel.control.targetBody = saved.targetBody.takeIf { it in system.bodies || Wonders.targeted(it) != null } ?: ""
            vessel.plannedBurns.addAll(saved.burns)
            vessel.burnDuration = if (saved.burns.isEmpty()) 0.0 else Burns.duration(vessel, saved.burns.first().deltaV)
            vessel.control.brakes = saved.brakes
            vessel.control.lights = saved.lights
            vessel.control.deployed = saved.deployed
            vessel.control.gear = saved.gear
            vessel.fuelCellsOn = saved.fuelCellsOn
            vessel.control.drilling = saved.drilling
            saved.groups.forEachIndexed { k, state -> if (k < vessel.groupStates.size) vessel.groupStates[k] = state }
            vessel.control.refining = saved.refining
            vessel.control.ballast = saved.ballast
            vessel.control.holdDepth = saved.holdDepth
            vessel.control.holdDepthAt = saved.holdDepthAt
            vessel.control.keeping = saved.keeping
            vessel.control.keepPoint.setTo(saved.keepPoint)
            vessel.control.keepTrim = saved.keepTrim
            vessel.ballonet = saved.ballonet
            vessel.stunnedUntil = saved.stunnedUntil
            vessel.log = saved.log?.duplicate()
            vessel.trip = saved.trip?.duplicate()
            saved.hailCheckedTo?.let { hailCheckedTo[saved.id] = it }
            vessel.surveyBody = saved.surveyBody
            vessel.surveyProgress = saved.surveyProgress
            saved.crew.forEachIndexed { i, seat -> if (i < vessel.crew.size) vessel.crew[i] = seat.toLongArray() }
            vessel.fitPose()
            saved.legDeploy.forEachIndexed { i, progress -> vessel.setLegDeploy(i, progress) }
            saved.spool.forEachIndexed { i, speed -> if (i < vessel.spool.size) vessel.spool[i] = speed.coerceIn(0.0, 1.0) }
            if (saved.resources.isNotEmpty()) {
                vessel.restoreResources(saved.resources.map { it.toDoubleArray() })
            }
            vessel.restoreCondition(saved.health, saved.crumple, saved.temperature)
            saved.flooded.forEachIndexed { i, kg -> if (i < vessel.flooded.size) vessel.flooded[i] = kg }
            vessel.recomputeMass(shiftBodyPosition = false)
            // Back asleep where it slept, unless the ground, the parts or the craft have changed under it.
            if (!saved.anchored && !terrainChanged && !catalogueChanged && migration.notes.isEmpty() && saved.sleepPosition != null && saved.sleepRotation != null) {
                vessel.sleepAt(saved.sleepPosition, saved.sleepRotation, saved.sleepTouching, saved.sleepBuoyed, saved.sleepGroundedSeconds)
            }
            if (saved.anchored) founded.add(vessel)
            if (saved.anchored && saved.afloat) foundedAfloat.add(vessel.id)

            vesselsById[vessel.id] = vessel
            // Tell everyone connected.
            pendingEvents.add(WorldEvent.VesselSpawned(vessel.id))

            // An older save can have ids at or past the counter.
            if (saved.id >= nextVesselId) nextVesselId = saved.id + 1
        }

        // From before there were crew: fill everyone's seats.
        if (!save.crewSeated) for (vessel in vesselsById.values) seatCrew(vessel)

        if (terrainChanged) {
            val moved = reseatOnNewTerrain(save.terrainGeneration)
            problems.add(
                "The terrain changed (generation ${save.terrainGeneration} to " +
                    "${TerrainField.GENERATION}): set $moved landed craft back on the ground" +
                    if (save.felledScatter.isNotEmpty()) "; felled trees have regrown" else ""
            )
        }
        for (vessel in founded) {
            attractorFor(vessel).rotationAt(time, anchorRotation)
            vessel.anchor(anchorRotation)
            // A base founded afloat rides the sea again.
            if (vessel.id in foundedAfloat) settleAfloat(vessel, attractorFor(vessel))
        }

        // Said once, and only if something suffered.
        if (catalogueChanged && problems.isNotEmpty()) {
            problems.add(
                0,
                "This universe was written with a different part catalogue " +
                    "(${save.catalogHash} vs ${catalog.contentHash})",
            )
        }
        // Back waiting, until their owner flies on: the world catches them up meanwhile.
        bubbles.clear()
        for (saved in save.bubbles) {
            val bubble = Bubble(saved.owner, saved.time).also { it.rate = 0.0; it.lightningCheckedTo = saved.lightningCheckedTo ?: Double.NaN }
            for (id in saved.vessels) if (VesselId(id) in vesselsById) bubbles[id] = bubble
        }
        return problems
    }

    /** Spawns the craft a [Command.SpawnCraft] asks for on a free pad, and returns it to be flown. */
    fun spawnFor(command: Command.SpawnCraft, owner: String): Vessel {
        val design = command.design.preparedForLaunch(catalog)
        if (command.siteId.startsWith(LaunchSite.BASE_SITE_PREFIX)) {
            val (base, pad) = command.siteId.removePrefix(LaunchSite.BASE_SITE_PREFIX).split(":").let {
                vesselsById[VesselId(it.getOrNull(0)?.toLongOrNull() ?: -1)] to (it.getOrNull(1)?.toIntOrNull() ?: -1)
            }
            if (base != null && base.anchored && mayLaunchFrom(base, owner) && base.defs.getOrNull(pad)?.module<com.rm.apogee.core.part.LaunchPad>() != null) {
                return spawnOnBasePad(design, base, pad, legsOut = true).also { assignOwner(it, owner) }
            }
        }
        val site = launchSites.firstOrNull { it.id == command.siteId } ?: launchSites.first()
        val vessel = spawnAtSite(design, site, legsOut = true)
        assignOwner(vessel, owner)
        return vessel
    }

    /**
     * Puts a craft on the nearest clear pad at [site]: the site itself if free, else the next out,
     * alternating sides. A pad is taken while any craft is closer than both radii plus a margin.
     */
    fun spawnAtSite(design: CraftDesign, site: LaunchSite, legsOut: Boolean = false): Vessel =
        spawnOnSurface(design, site, pad = nextFreePad(site, radiusOf(design)), legsOut = legsOut)

    /** How far [design]'s furthest contact point reaches from its centre of mass. */
    private fun radiusOf(design: CraftDesign): Double {
        val probe = Vessel(
            id = VesselId(-1),
            design = design,
            defs = design.parts.map { catalog.require(it.partId) },
            referenceBodyId = SolarSystem.HOMEWORLD_ID,
        )
        probe.recomputeMass(shiftBodyPosition = false)
        return probe.contactRadius
    }

    /** The first pad at [site] with nothing standing on it, or the roomiest if all are taken. */
    private fun nextFreePad(site: LaunchSite, radius: Double): Int {
        val spot = Vec3()
        var best = 0
        var bestClearance = Double.NEGATIVE_INFINITY
        for (pad in 0 until MAX_PADS) {
            surfaceNormalAt(site, pad, scratchBodyFixedUp)
            attractorFor(site).rotationAt(time, scratchRotation)
            scratchRotation.rotate(scratchBodyFixedUp, spot)
            spot.mulInPlace(attractorFor(site).surfaceRadiusInBodyFrame(scratchBodyFixedUp) + radius)

            // The tightest gap to anything already here, beyond the margin.
            var clearance = Double.POSITIVE_INFINITY
            for (other in vesselsById.values) {
                if (other.referenceBodyId != site.bodyId) continue
                val gap = scratch.setTo(other.body.position).subInPlace(spot).length -
                    other.contactRadius - radius - PAD_MARGIN_METRES
                // A founded base can be hundreds of metres across, so check its parts one by one.
                val near = if (other.anchored && gap < 0.0) partsGap(other, spot, radius) else gap
                if (near < clearance) clearance = near
            }
            if (clearance >= 0.0) return pad
            if (clearance > bestClearance) {
                bestClearance = clearance
                best = pad
            }
        }
        // Every pad is taken, so pick the one with the most room.
        return best
    }

    private fun attractorFor(site: LaunchSite): CelestialBody = system.body(site.bodyId)

    /** The tightest gap from a craft of [radius] at [spot] to any solid part of [vessel], beyond the margin. */
    private fun partsGap(vessel: Vessel, spot: Vec3, radius: Double): Double {
        var least = Double.POSITIVE_INFINITY
        val at = Vec3()
        for (i in vessel.defs.indices) {
            val def = vessel.defs[i]
            if (!def.solid) continue
            val gap = vessel.partPositionWorld(i, at).subInPlace(spot).length - def.boundsHalfExtents.length - radius - PAD_MARGIN_METRES
            if (gap < least) least = gap
        }
        return least
    }

    /** Finds a craft belonging to [owner], so a returning player gets it back. */
    fun vesselOwnedBy(owner: String): Vessel? =
        if (owner.isBlank()) null
        // Exact match: it's an opaque id.
        else vesselsById.values.firstOrNull { it.owner == owner }

    /**
     * Replaces craft [id] with a fresh copy on its design's launch site, fuelled and unstaged, same
     * name and owner. Returns the new craft, or null if there was none.
     */
    fun resetToSite(id: VesselId): Vessel? {
        val old = vesselsById[id] ?: return null
        val design = old.design
        val name = old.name
        val owner = old.owner
        val ownerName = old.ownerName
        destroy(id, RESET_REASON)
        val fresh = spawnAtSite(design, launchSiteFor(design, catalog), legsOut = true)
        fresh.name = name
        assignOwner(fresh, owner)
        fresh.ownerName = ownerName
        lastFlown.entries.filter { it.value == id.raw }.forEach { lastFlown[it.key] = fresh.id.raw }
        return fresh
    }

    fun destroy(id: VesselId, reason: String) {
        val vessel = vesselsById.remove(id) ?: return
        // Reset, or removed somewhere they could walk away from: crew go home. Otherwise they're lost.
        val home = reason == RESET_REASON || (reason == REMOVED_REASON && recoverable(vessel))
        if (home && reason == REMOVED_REASON && logging) logbooks.recovered(this, vessel)
        for (seat in vessel.crew) for (member in seat) if (home) releaseCrew(member) else loseCrew(member, vessel, reason)
        pendingEvents.add(WorldEvent.VesselDestroyed(id, reason))
    }

    // --- crew -------------------------------------------------------------------------

    /** Everyone who has ever flown, by id: at home, aboard, or remembered. */
    val crew = LinkedHashMap<Long, com.rm.apogee.core.crew.CrewMember>()
    private var nextCrewId = 1L

    /** Goes up whenever anyone's crew changes, so rosters are only sent then. */
    var crewRevision = 0L
        private set

    private fun setCrew(member: com.rm.apogee.core.crew.CrewMember) {
        crew[member.id] = member
        crewRevision++
    }

    /** Gives crew member [id] visor [visor] (-1 for one of their own). */
    fun setVisor(id: Long, visor: Int) {
        val member = crew[id] ?: return
        setCrew(member.copy(visor = visor.coerceIn(-1, com.rm.apogee.core.crew.Crew.VISORS - 1)))
    }

    /** [owner]'s crew, in the order they joined. */
    fun crewOf(owner: String): List<com.rm.apogee.core.crew.CrewMember> = crew.values.filter { it.owner == owner }

    /** A new recruit for [owner]. They're free, until a career says otherwise. */
    fun recruit(owner: String): com.rm.apogee.core.crew.CrewMember {
        val id = nextCrewId++
        val member = com.rm.apogee.core.crew.CrewMember(id, com.rm.apogee.core.crew.Crew.nameFor(id), owner)
        setCrew(member)
        return member
    }

    /**
     * Fills [vessel]'s empty seats from its owner's crew at home, recruiting as needed. Not the
     * world's.
     */
    fun seatCrew(vessel: Vessel) {
        if (vessel.owner == WORLD_OWNER) return
        for (i in vessel.defs.indices) {
            val seats = com.rm.apogee.core.crew.Crew.seatsIn(vessel.defs[i])
            val have = vessel.crew[i]
            if (have.size >= seats) continue
            val boarded = (0 until seats - have.size).map { board(vessel.owner, vessel) }.filter { it >= 0L }
            vessel.crew[i] = have + boarded.toLongArray()
        }
    }

    /**
     * Puts someone of [owner]'s at home into [vessel], recruiting if need be (in a career, if
     * there's room). -1 if not.
     */
    private fun board(owner: String, vessel: Vessel): Long {
        val member = crew.values.firstOrNull { it.owner == owner && it.status == com.rm.apogee.core.crew.CrewStatus.AVAILABLE }
            ?: run {
                val cap = program?.crewCap(owner) ?: Int.MAX_VALUE
                if (crew.values.count { it.owner == owner && it.status != com.rm.apogee.core.crew.CrewStatus.LOST } >= cap) return -1L
                recruit(owner)
            }
        setCrew(member.copy(status = com.rm.apogee.core.crew.CrewStatus.ABOARD, vessel = vessel.id.raw))
        return member.id
    }

    /** Gives [vessel] to [owner], seated with their crew. */
    fun assignOwner(vessel: Vessel, owner: String) {
        if (vessel.log == null) program?.claimed(this, vessel)
        if (vessel.owner == owner && vessel.crewAboard > 0) return
        for (i in vessel.crew.indices) {
            for (member in vessel.crew[i]) releaseCrew(member)
            vessel.crew[i] = Vessel.NO_CREW
        }
        vessel.owner = owner
        seatCrew(vessel)
    }

    private val walking = Walking()
    private val scratchSteer = Vec3()

    /**
     * What the place does to [vessel]: crushing air (Caligo's, or deep in a gas giant), the sea, and
     * the star's heat close in. Hurt parts give way as from any blow.
     */
    private fun hostile(vessel: Vessel, attractor: CelestialBody, dt: Double) {
        val position = vessel.body.position
        // The star.
        if (attractor.id == SolarSystem.STAR_ID) {
            val nearness = attractor.radius * SOL_REACH / position.length
            if (nearness > 1.0) {
                var lost = false
                for (i in vessel.defs.indices) if (vessel.damage(i, SOL_BURN * nearness * nearness * dt)) lost = true
                if (lost) { pendingBreakUps.add(vessel.id); breakUpCause[vessel.id] = "burnt up by the sun" }
            }
            return
        }
        underSea(vessel, attractor, dt)
        val air = attractor.atmosphere ?: return
        val pressure = air.pressureAt(attractor.altitudeOf(position))
        if (pressure <= CRUSH_FLOOR) return
        val inside = vessel.enclosed()
        var lost = false
        for (i in vessel.defs.indices) {
            // Inside a closed shell, only the shell feels it.
            if (inside.getOrElse(i) { false }) continue
            val over = pressure / vessel.defs[i].maxPressure - 1.0
            if (over > 0.0 && vessel.damage(i, CRUSH_RATE * over * dt)) lost = true
        }
        if (lost) {
            pendingBreakUps.add(vessel.id)
            breakUpCause[vessel.id] = if (air.deep) "crushed in the deep" else "crushed by the air"
        }
    }

    /**
     * The sea's weight on [vessel]'s hollow parts, plus the air on top. Past its rating a part gives
     * way. [Vessel.crushShare] is the worst, for the HUD. Parts inside a closed shell are spared.
     */
    private fun underSea(vessel: Vessel, attractor: CelestialBody, dt: Double) {
        vessel.crushShare = 0.0
        // Not the world's own wrecks.
        if (vessel.owner == WORLD_OWNER) return
        val ocean = attractor.ocean ?: return
        if (attractor.altitudeOf(vessel.body.position) > SEA_CHECK_HEIGHT) return
        attractor.rotationAt(time, scratchRotation)
        attractor.toBodyFixed(vessel.body.position, scratchRotation, scratchSea)
        // Reuse the water pass's waves when fresh; resampling the sea here is dear.
        val surface = hydrostatics.keptHeight(vessel, attractor, scratchSea, time).takeIf { !it.isNaN() }
            ?: ocean.surfaceHeight(scratchSea, time)
        val onTop = attractor.atmosphere?.pressureAt(surface) ?: 0.0
        val g = attractor.gravitationalParameter / (attractor.radius * attractor.radius)
        var inside: BooleanArray? = null
        var lost = false
        var worst = 0.0
        for (i in vessel.defs.indices) {
            val def = vessel.defs[i]
            if (!def.isHollow || vessel.isBroken(i)) continue
            val depth = surface - attractor.altitudeOf(vessel.partPositionWorld(i, scratchPart))
            if (depth <= 0.0) continue
            if ((inside ?: vessel.enclosed().also { inside = it }).getOrElse(i) { false }) continue
            val share = (onTop + ocean.density * g * depth) / def.maxPressure
            worst = maxOf(worst, share)
            if (share > 1.0 && vessel.damage(i, WATER_CRUSH_RATE * (share - 1.0) * dt)) lost = true
        }
        vessel.crushShare = worst
        if (lost) {
            pendingBreakUps.add(vessel.id)
            breakUpCause[vessel.id] = "crushed by the sea"
        }
    }

    private val scratchSea = Vec3()
    private val scratchPart = Vec3()

    /**
     * How far [vessel]'s centre is below the sea's surface, in metres. 0 or less out of it or with
     * no sea.
     */
    fun depthOf(vessel: Vessel): Double {
        val attractor = attractorFor(vessel)
        val ocean = attractor.ocean ?: return 0.0
        val now = clockOf(vessel)
        attractor.rotationAt(now, scratchRotation)
        attractor.toBodyFixed(vessel.body.position, scratchRotation, scratchSea)
        return ocean.surfaceHeight(scratchSea, now) - attractor.altitudeOf(vessel.body.position)
    }

    /**
     * [vessel]'s ballast tanks flooding or blowing. Holding a depth, it aims for a gentle climb or
     * sink toward it and leaves it alone within a small band, so it doesn't hunt.
     */
    private fun ballast(vessel: Vessel, attractor: CelestialBody, dt: Double) {
        val control = vessel.control
        if (control.ballast == 0 && !control.holdDepth) return
        // A swimmer dives and rises by swimming and holds the depth they reach.
        if (walking.walkerOf(vessel) != null) {
            if (control.ballast != 0) control.holdDepthAt = maxOf(0.0, depthOf(vessel))
            return
        }
        // In the air, the same buttons work the ballonets.
        if (gasCraft(vessel)) { ballonets(vessel, attractor, dt); return }
        val ocean = attractor.ocean
        var mode = control.ballast
        if (control.holdDepth) {
            val depth = depthOf(vessel)
            attractor.surfaceVelocityAt(vessel.body.position, scratchSea)
            val climb = scratchSea.subInPlace(vessel.body.linearVelocity).mulInPlace(-1.0) dot vessel.body.position.normalized()
            val wanted = ((depth - control.holdDepthAt) * HOLD_DEPTH_GAIN).coerceIn(-HOLD_DEPTH_SPEED, HOLD_DEPTH_SPEED)
            mode = when {
                climb < wanted - HOLD_DEPTH_BAND -> -1
                climb > wanted + HOLD_DEPTH_BAND -> 1
                else -> 0
            }
            if (mode == 0) return
        }
        var changed = false
        for (i in vessel.defs.indices) {
            val tank = vessel.defs[i].module<com.rm.apogee.core.part.Ballast>() ?: continue
            if (vessel.isBroken(i) || ocean == null) continue
            val full = tank.volume * ocean.density
            val step = tank.rate * ocean.density * dt
            val had = vessel.flooded[i]
            if (mode > 0) {
                // Floods while any of it is under the sea.
                attractor.rotationAt(time, scratchRotation)
                attractor.toBodyFixed(vessel.partPositionWorld(i, scratchPart), scratchRotation, scratchSea)
                val reach = vessel.defs[i].boundsHalfExtents.let { maxOf(it.x, it.y, it.z) }
                if (ocean.surfaceHeight(scratchSea, time) < attractor.altitudeOf(scratchPart) - reach) continue
                vessel.flooded[i] = minOf(full, had + step)
            } else if (had > 0.0 && vessel.drawCharge(tank.draw * dt)) {
                vessel.flooded[i] = maxOf(0.0, had - step)
            }
            if (vessel.flooded[i] != had) changed = true
        }
        if (changed && ++ballastSinceMass >= BALLAST_MASS_EVERY) { vessel.recomputeMass(); ballastSinceMass = 0 }
    }

    private var ballastSinceMass = 0

    /** What [vessel]'s gas cells lift as a share of its weight, or -1 with none. */
    fun liftShare(vessel: Vessel): Double {
        if (vessel.defs.none { it.module<com.rm.apogee.core.part.LiftGas>() != null }) return -1.0
        val weight = vessel.body.mass * attractorFor(vessel).gravityAt(vessel.body.position, scratchLift).length
        return if (weight > 0.0) vessel.gasLift / weight else 0.0
    }

    private val scratchLift = Vec3()

    /** Whether [vessel] floats on gas cells and isn't in the water, so its ballast is air. */
    private fun gasCraft(vessel: Vessel): Boolean =
        !vessel.buoyed && vessel.defs.indices.any { vessel.defs[it].module<com.rm.apogee.core.part.LiftGas>() != null && !vessel.isBroken(it) }

    /**
     * Fills [vessel]'s ballonets to sink, empties them to rise, or holds a height with them like a
     * sub's tanks hold depth. Pumping in takes charge; letting out doesn't.
     */
    private fun ballonets(vessel: Vessel, attractor: CelestialBody, dt: Double) {
        val control = vessel.control
        var mode = control.ballast
        if (control.holdDepth) {
            // The fill that gives the climb it should have, as the keeper core does.
            val below = -attractor.altitudeOf(vessel.body.position) - control.holdDepthAt
            attractor.surfaceVelocityAt(vessel.body.position, scratchSea)
            val climb = scratchSea.subInPlace(vessel.body.linearVelocity).mulInPlace(-1.0) dot vessel.body.position.normalized()
            val g = attractor.gravityAt(vessel.body.position, scratchLift).length
            val trim = Aerostatics.trimFor(vessel, below, climb, g, dt)
            mode = when {
                trim > vessel.ballonet + Aerostatics.TRIM_NEAR -> 1
                trim < vessel.ballonet - Aerostatics.TRIM_NEAR -> -1
                else -> 0
            }
            if (mode == 0) return
        }
        var rate = 0.0
        var draw = 0.0
        for (i in vessel.defs.indices) {
            val gas = vessel.defs[i].module<com.rm.apogee.core.part.LiftGas>() ?: continue
            if (vessel.isBroken(i)) continue
            rate = maxOf(rate, gas.trimRate)
            draw += gas.draw
        }
        if (mode > 0) { if (vessel.drawCharge(draw * dt)) vessel.ballonet += rate * dt }
        else if (mode < 0) vessel.ballonet -= rate * dt
    }

    /** How full [vessel]'s ballast tanks are, 0..1, or -1 if it has none. */
    fun ballastShare(vessel: Vessel): Double {
        val ocean = attractorFor(vessel).ocean
        var room = 0.0
        var held = 0.0
        for (i in vessel.defs.indices) {
            val tank = vessel.defs[i].module<com.rm.apogee.core.part.Ballast>() ?: continue
            room += tank.volume * (ocean?.density ?: 1_025.0)
            held += vessel.flooded[i]
        }
        if (room > 0.0) return (held / room).coerceIn(0.0, 1.0)
        // Aloft on gas cells, how full the ballonets are.
        return if (gasCraft(vessel)) vessel.ballonet else -1.0
    }

    /**
     * A craft that crossed [attractor]'s rings since last checked, faster than [RING_SPEED] against
     * the gravel's circular orbits, is torn apart. One moving with them can ride among them.
     */
    private fun crossRings(vessel: Vessel, attractor: CelestialBody) {
        val rings = attractor.rings
        val position = vessel.body.position
        val side = if (rings == null) Double.NaN else position dot attractor.spinAxis
        val before = vessel.ringSide
        vessel.ringSide = side
        if (rings == null || before.isNaN() || before * side > 0.0) return
        scratchRing.setTo(position).addScaledInPlace(attractor.spinAxis, -side)
        val r = scratchRing.length
        if (r < rings.inner || r > rings.outer) return
        // The gravel here: circular orbit at this radius, the way the planet spins.
        val speed = kotlin.math.sqrt(attractor.gravitationalParameter / r)
        scratchRing.normalizeInPlace()
        attractor.spinAxis.cross(scratchRing).normalizeInPlace().mulInPlace(speed).let { gravel ->
            if (gravel.subInPlace(vessel.body.linearVelocity).length > RING_SPEED) {
                pendingDestruction.add(vessel.id to "torn apart in the rings")
            }
        }
    }

    private val scratchRing = Vec3()

    /** The ladder [vessel] is holding, as held now. Lets go if it's gone, broken or out of reach. */
    private fun heldLadder(vessel: Vessel, dt: Double): Walking.LadderHold? {
        val craft = vesselsById[VesselId(vessel.ladderVessel)]
        // The ladder's craft may already be at the end of this tick while the climber is at the
        // start; at ground speeds that's metres apart.
        val lead = if (craft != null && craft.movedTick == tick) dt else 0.0
        val hold = craft?.takeIf { it.referenceBodyId == vessel.referenceBodyId }?.let { walking.ladderOf(it, vessel.ladderPart, lead) }
        scratchLadderAt.setTo(vessel.body.position).addScaledInPlace(vessel.body.linearVelocity, lead)
        if (hold == null || walking.distanceTo(hold, scratchLadderAt) > LADDER_SLIP) {
            vessel.ladderVessel = -1L
            vessel.ladderPart = -1
            return null
        }
        return hold
    }

    private val scratchLadderAt = Vec3()

    /** Whether [vessel] is someone on a ladder. */
    fun onLadder(vessel: Vessel): Boolean = vessel.ladderVessel >= 0

    /** The design for someone out of their craft: [name] in a suit. */
    private fun suitDesign(name: String) = CraftDesign(
        name = name, parts = listOf(com.rm.apogee.core.craft.PlacedPart(SUIT_PART, Vec3.zero())),
        stages = emptyList(), manualStaging = true, catalogHash = catalog.contentHash,
    )

    /** Why the last EVA asked for didn't happen, when it's worth saying, or empty. */
    var evaRefusal: String = ""
        private set

    /** Crew who came in cold from the sea: how cold and when, so they're still cold going back out. */
    private val chilled = HashMap<Long, Pair<Double, Double>>()

    /** How far under the sea's surface [point] is, in metres, or 0 or less out of it. */
    private fun depthAt(attractor: CelestialBody, point: Vec3): Double {
        val ocean = attractor.ocean ?: return 0.0
        attractor.rotationAt(time, scratchRotation)
        attractor.toBodyFixed(point, scratchRotation, scratchSea)
        return ocean.surfaceHeight(scratchSea, time) - attractor.altitudeOf(point)
    }

    /** Whether [vessel] is someone in the sea, swimming or down on the bottom of it. */
    fun inSea(vessel: Vessel): Boolean =
        walking.walkerOf(vessel) != null && (vessel.swimming || (vessel.onFeet && vessel.standingOn == null && depthOf(vessel) > SUIT_HALF_HEIGHT))

    /** Why nobody can go outside from [vessel] now, or empty. Only the sea's depth is checked here. */
    private fun evaBlocked(vessel: Vessel): String {
        if (walking.walkerOf(vessel) != null) return ""
        val part = vessel.crew.indexOfFirst { it.isNotEmpty() }
        if (part < 0) return ""
        val attractor = attractorFor(vessel)
        return if (depthAt(attractor, vessel.partPositionWorld(part, scratchCrew)) > suitDeepest(attractor)) TOO_DEEP else ""
    }

    /** The deepest, in metres, a suit can go in [attractor]'s sea before it starts to give. */
    fun suitDeepest(attractor: CelestialBody): Double {
        val ocean = attractor.ocean ?: return Double.MAX_VALUE
        val suit = catalog[SUIT_PART] ?: return Double.MAX_VALUE
        val g = attractor.gravitationalParameter / (attractor.radius * attractor.radius)
        val air = attractor.atmosphere?.pressureAt(0.0) ?: 0.0
        return (suit.maxPressure - air) / (ocean.density * g)
    }

    /**
     * Crew member [crewId] climbs out of craft [vesselId] into a suit, a craft of one, beside it:
     * on the ground if landed, else beside their part, moving with it. Null, and nobody moves, if
     * they aren't aboard, it's too fast, or outside would kill them.
     */
    fun eva(vesselId: Long, crewId: Long): Vessel? {
        val craft = vesselsById[VesselId(vesselId)] ?: return null
        val part = craft.crew.indexOfFirst { crewId in it }
        val member = crew[crewId]
        if (part < 0 || member == null) return null
        val attractor = attractorFor(craft)
        // Not into air that would crush or cook them.
        attractor.atmosphere?.let { air ->
            val altitude = attractor.altitudeOf(craft.body.position)
            if (air.pressureAt(altitude) > EVA_PRESSURE || air.temperatureAt(altitude) > EVA_HOT) return null
        }
        val up = craft.body.position.normalized()
        attractor.surfaceVelocityAt(craft.body.position, scratchCrew).subInPlace(craft.body.linearVelocity)
        val landed = craft.touchingGround || craft.dormant || craft.anchored
        if (landed && scratchCrew.length > EVA_LANDED_SPEED) return null
        // A boat asleep afloat isn't on the ground: they go over the side by their seat.
        val onGround = landed && !(craft.dormant && craft.afloat && !craft.touchingGround)
        // Out from the craft's axis, level.
        val partAt = craft.partPositionWorld(part, Vec3())
        val out = partAt.copy().subInPlace(craft.body.position)
        out.addScaledInPlace(up, -(out dot up))
        if (out.length < 0.1) out.setTo(up.cross(if (kotlin.math.abs(up.y) < 0.9) Vec3.unitY() else Vec3.unitX()))
        out.normalizeInPlace()
        // Underwater, out through the hatch at its depth, but not deeper than a suit can take.
        val under = depthAt(attractor, partAt) > SUIT_HALF_HEIGHT
        if (under && depthAt(attractor, partAt) > suitDeepest(attractor)) {
            evaRefusal = "$TOO_DEEP to go outside: a suit's good to ${suitDeepest(attractor).toInt()} m"
            return null
        }
        val position = if (onGround && !under) {
            val foot = craft.body.position.copy().addScaledInPlace(out, craft.contactRadius + SUIT_CLEARANCE)
            attractor.rotationAt(time, scratchRotation)
            val fixed = attractor.toBodyFixed(foot, scratchRotation, Vec3()).normalizeInPlace()
            foot.normalizeInPlace().mulInPlace(attractor.surfaceRadiusInBodyFrame(fixed) + SUIT_HALF_HEIGHT + 0.05)
        } else {
            val reach = craft.defs[part].boundsHalfExtents.let { maxOf(it.x, it.y, it.z) } + SUIT_CLEARANCE
            partAt.copy().addScaledInPlace(out, reach)
        }
        val velocity = craft.body.velocityAtOffset(position.copy().subInPlace(craft.body.position))
        // Upright, facing away from the craft.
        val rotation = quatFromTo(Vec3.unitY(), up)
        val facing = rotation.rotate(Walking.FACING, Vec3())
        val turn = quatFromTo(facing.addScaledInPlace(up, -(facing dot up)).normalizeInPlace(), out)
        val suit = spawnAt(suitDesign(member.name), craft.referenceBodyId, position, velocity, (turn * rotation).normalizeInPlace(), seat = false)
        suit.owner = member.owner
        program?.steppedOut(suit, craft)
        suit.ownerName = craft.ownerName
        suit.control.rcsEnabled = true
        // Treading water at that depth, and as cold as when they climbed in, less what they've
        // warmed since.
        if (under) suit.control.holdDepthAt = depthAt(attractor, position)
        chilled.remove(crewId)?.let { (chill, at) -> suit.chill = maxOf(0.0, chill - (time - at) / WARM_ABOARD) }
        evaRefusal = ""
        craft.crew[part] = craft.crew[part].filter { it != crewId }.toLongArray()
        suit.crew[0] = longArrayOf(crewId)
        setCrew(member.copy(vessel = suit.id.raw))
        logbooks.retime(suit, clockOf(suit) - clockOf(craft))
        pendingEvents.add(WorldEvent.VesselStructureChanged(craft.id))
        pendingEvents.add(WorldEvent.VesselStructureChanged(suit.id))
        return suit
    }

    /**
     * Someone in suit [suitId] climbs into a free seat of craft [targetId] (with -1, the nearest in
     * reach), anyone's, and the suit is gone. Null if there's no free seat in reach.
     */
    fun boardCraft(suitId: Long, targetId: Long = -1L): Vessel? {
        val suit = vesselsById[VesselId(suitId)] ?: return null
        if (walking.walkerOf(suit) == null) return null
        val crewId = suit.crew.getOrNull(0)?.firstOrNull() ?: return null
        val member = crew[crewId] ?: return null
        val seat = seatInReach(suit, targetId) ?: return null
        val (target, part) = seat
        if (suit.chill > 0.0) chilled[crewId] = suit.chill to time
        target.crew[part] = target.crew[part] + crewId
        suit.crew[0] = Vessel.NO_CREW
        setCrew(member.copy(vessel = target.id.raw))
        program?.boarded(this, suit, target)
        if (logging) logbooks.boarded(this, crewId, suit, target)
        destroy(suit.id, BOARDED_REASON)
        target.wake()
        pendingEvents.add(WorldEvent.VesselStructureChanged(target.id))
        return target
    }

    /**
     * The nearest free seat in reach of [suit], as craft and part, only in [targetId] unless it's
     * -1.
     */
    fun seatInReach(suit: Vessel, targetId: Long = -1L): Pair<Vessel, Int>? {
        // At the surface they climb out onto something first. Underwater they swim straight in at a
        // hatch.
        if (suit.swimming && depthOf(suit) < HATCH_DEPTH) return null
        var best: Pair<Vessel, Int>? = null
        var bestGap = BOARD_REACH
        for (craft in vesselsById.values) {
            if (craft === suit || craft.referenceBodyId != suit.referenceBodyId) continue
            if (targetId >= 0 && craft.id.raw != targetId) continue
            if (walking.walkerOf(craft) != null) continue
            // Too far for any part to be near.
            if (craft.body.position.distanceTo(suit.body.position) > craft.contactRadius + BOARD_REACH + SUIT_HALF_HEIGHT) continue
            for (i in craft.defs.indices) {
                if (craft.isBroken(i)) continue
                if (com.rm.apogee.core.crew.Crew.seatsIn(craft.defs[i]) <= craft.crew[i].size) continue
                val size = craft.defs[i].boundsHalfExtents.let { maxOf(it.x, it.y, it.z) }
                val gap = craft.partPositionWorld(i, scratchCrew).distanceTo(suit.body.position) - size - SUIT_HALF_HEIGHT
                if (gap < bestGap) { bestGap = gap; best = craft to i }
            }
        }
        return best
    }

    /** Moves crew member [crewId] within craft [vesselId] to a free seat in [part]. */
    fun transferCrew(vesselId: Long, crewId: Long, part: Int): Boolean {
        val craft = vesselsById[VesselId(vesselId)] ?: return false
        val from = craft.crew.indexOfFirst { crewId in it }
        if (from < 0 || part !in craft.defs.indices || part == from || craft.isBroken(part)) return false
        if (com.rm.apogee.core.crew.Crew.seatsIn(craft.defs[part]) <= craft.crew[part].size) return false
        craft.crew[from] = craft.crew[from].filter { it != crewId }.toLongArray()
        craft.crew[part] = craft.crew[part] + crewId
        crewRevision++
        pendingEvents.add(WorldEvent.VesselStructureChanged(craft.id))
        return true
    }

    /** Where someone on foot is in the sea, or null on land, on a deck, or with their middle clear. */
    private fun waterFor(vessel: Vessel, attractor: CelestialBody): Walking.Water? {
        val ocean = attractor.ocean ?: return null
        if (vessel.standingOn != null) return null
        attractor.rotationAt(time, scratchRotation)
        attractor.toBodyFixed(vessel.body.position, scratchRotation, scratchSea).normalizeInPlace()
        val floor = attractor.solidRadiusInBodyFrame(scratchSea)
        val surface = attractor.radius + ocean.surfaceHeight(scratchSea, time)
        // Ground above the sea is land, whatever the waves do.
        if (floor >= surface) return null
        val r = vessel.body.position.length
        val depth = surface - r
        if (depth < -SUIT_HALF_HEIGHT * 0.5) return null
        val g = attractor.gravityAt(vessel.body.position, scratchCrew).length
        val air = attractor.atmosphere?.pressureAt(0.0) ?: 0.0
        val water = swimWater
        water.depth = depth
        water.aboveFloor = r - SUIT_HALF_HEIGHT - floor
        water.deepest = (vessel.defs[0].maxPressure * DIVE_SHARE - air) / (ocean.density * g)
        water.density = ocean.density
        // The waves' motion there, in world axes.
        ocean.sample(scratchSea, time, swimSample, below = maxOf(0.0, depth))
        scratchRotation.rotate(swimSample.velocity, water.flow)
        return water
    }

    private val swimWater = Walking.Water()
    private val swimSample = com.rm.apogee.core.sea.SeaSample()

    /**
     * Someone in the sea or out in a blizzard getting colder, or out of both warming up. How long
     * they last in the sea depends on the water: hours when warm, a quarter hour at freezing,
     * minutes on other worlds. In a blizzard, from a few minutes in the worst to much longer in a
     * mild one.
     */
    private fun cold(vessel: Vessel, attractor: CelestialBody, water: Walking.Water?, dt: Double) {
        val sea = if (water != null && water.depth > -SUIT_HALF_HEIGHT * 0.5)
            1.0 / SeaCold.lasts(attractor, vessel.body.position, water.depth, time) else 0.0
        val snow = blizzardChill(vessel, attractor)
        if (sea + snow > 0.0) {
            vessel.chill += dt * (sea + snow)
            if (vessel.chill >= 1.0 && pendingDestruction.none { it.first == vessel.id })
                pendingDestruction.add(vessel.id to if (sea >= snow) COLD_REASON else BLIZZARD_COLD_REASON)
        } else if (vessel.chill > 0.0) {
            vessel.chill = maxOf(0.0, vessel.chill - dt / WARM_OUT)
        }
    }

    /** [cold] for someone standing asleep on the ground, their air looked at about once a second. */
    private fun restingCold(vessel: Vessel, attractor: CelestialBody, dt: Double) {
        val weather = weatherFor(attractor)
        if (weather == null || steadyWind != null) { vessel.air.clear(); vessel.airSampledAt = Double.NaN } else {
            val age = time - vessel.airSampledAt
            if (vessel.airSampledAt.isNaN() || age < 0.0 || age >= RESTING_AIR_KEEP) {
                attractor.toBodyFixed(vessel.body.position, attractor.rotationAt(time, chillRotation), weatherPoint)
                weather.sample(weatherPoint, time, vessel.air)
                vessel.airSampledAt = time
                vessel.airSampledWhere.setTo(weatherPoint)
            }
        }
        if (vessel.chill > 0.0 || vessel.air.snow > BLIZZARD_CHILL_FROM) cold(vessel, attractor, null, dt)
    }

    /**
     * How fast someone out in [vessel]'s air gets cold in a blizzard, as a share of all they can
     * take per second: by how thick the snow is and how hard it blows, where the country is cold.
     * Zero outside one. From the air already sampled this tick, so server and replicas agree.
     */
    internal fun blizzardChill(vessel: Vessel, attractor: CelestialBody): Double {
        val air = vessel.air
        if (air.snow <= BLIZZARD_CHILL_FROM) return 0.0
        val weather = weatherFor(attractor) ?: return 0.0
        attractor.toBodyFixed(vessel.body.position, attractor.rotationAt(time, chillRotation), chillPoint).normalizeInPlace()
        return blizzardChillRate(air.snow, air.wind.length, weather.blizzardCold(chillPoint))
    }

    private val chillRotation = com.rm.apogee.core.math.Quat()
    private val chillPoint = Vec3()

    /**
     * Where someone in the water or near a ladder's top could climb out: a craft and the spot to
     * stand, a part's top within [CLIMB_REACH] and low enough to get onto.
     */
    fun climbSpot(suit: Vessel): Pair<Vessel, Vec3>? {
        if (walking.walkerOf(suit) == null) return null
        val ladder = suit.ladderVessel >= 0
        if (!suit.swimming && !ladder) return null
        val attractor = attractorFor(suit)
        val r = suit.body.position.length
        val (low, high) = if (ladder) (r - SUIT_HALF_HEIGHT - 0.3) to (r + SUIT_HALF_HEIGHT)
            else (r + depthOf(suit) - 0.3).let { it to it + 0.3 + CLIMB_HEIGHT }
        var best: Pair<Vessel, Vec3>? = null
        var bestAlong = Double.MAX_VALUE
        for (craft in vesselsById.values) {
            if (craft === suit || craft.referenceBodyId != suit.referenceBodyId || walking.walkerOf(craft) != null) continue
            if (craft.body.position.distanceTo(suit.body.position) > craft.contactRadius + CLIMB_REACH + SUIT_HALF_HEIGHT) continue
            scratchClimbDir.setTo(craft.body.position).subInPlace(suit.body.position)
            scratchClimbUp.setTo(suit.body.position).normalizeInPlace()
            scratchClimbDir.addScaledInPlace(scratchClimbUp, -(scratchClimbDir dot scratchClimbUp))
            if (scratchClimbDir.length < 1e-3) continue
            scratchClimbDir.normalizeInPlace()
            // The furthest in they can reach, not the first edge, or they slide back in.
            var along = 0.0
            var found: Vec3? = null
            var first = Double.NaN
            while (along <= CLIMB_REACH) {
                scratchClimbAt.setTo(suit.body.position).addScaledInPlace(scratchClimbDir, along).normalizeInPlace()
                val top = topOf(craft, scratchClimbAt, low, high)
                if (!top.isNaN()) {
                    if (first.isNaN()) first = along
                    found = scratchClimbAt.copy().mulInPlace(top + SUIT_HALF_HEIGHT + 0.1)
                } else if (!first.isNaN()) break
                along += CLIMB_STEP
            }
            if (found != null && first < bestAlong) {
                bestAlong = first
                best = craft to found
            }
        }
        return best
    }

    /**
     * The top of [craft] along [direction] from the planet's centre, as a radius between [low] and
     * [high], or NaN for nothing in that band or a wall going up past it.
     */
    private fun topOf(craft: Vessel, direction: Vec3, low: Double, high: Double): Double {
        var h = high
        var first = true
        while (h >= low) {
            scratchClimbPoint.setTo(direction).mulInPlace(h)
            var solid = false
            var upward = false
            for (i in craft.defs.indices) {
                if (!craft.isBroken(i) && deckProbe.inside(scratchClimbPoint, craft, i)) {
                    solid = true
                    // Somewhere to stand faces up. A ship's side rolled in a swell leans out, but
                    // it's still a wall.
                    upward = (deckProbe.normal dot direction) > CLIMB_FACING
                    break
                }
            }
            if (solid) return if (first || !upward) Double.NaN else h
            first = false
            h -= CLIMB_STEP * 0.4
        }
        return Double.NaN
    }

    private val scratchClimbDir = Vec3()
    private val scratchClimbUp = Vec3()
    private val scratchClimbAt = Vec3()
    private val scratchClimbPoint = Vec3()

    /** Someone in the water, or at the top of a ladder, climbs out onto a deck. See [climbSpot]. */
    private fun climbOut(suit: Vessel): Boolean {
        val (craft, spot) = climbSpot(suit) ?: return false
        suit.ladderVessel = -1L
        suit.ladderPart = -1
        suit.body.position.setTo(spot)
        craft.body.velocityAtOffset(scratchCrew.setTo(spot).subInPlace(craft.body.position), suit.body.linearVelocity)
        suit.body.angularVelocity.setTo(craft.body.angularVelocity)
        suit.control.ballast = 0
        suit.control.holdDepth = false
        suit.control.holdDepthAt = 0.0
        suit.swimming = false
        craft.wake()
        // Onto something as small as a jet ski, they sit straight in its seat, or a wave rolls them
        // off.
        if (seatInReach(suit, craft.id.raw) != null) boardCraft(suit.id.raw, craft.id.raw)
        return true
    }

    /** Someone on their feet jumps. */
    private fun jump(vessel: Vessel) {
        val walker = walking.walkerOf(vessel) ?: return
        if (vessel.ladderVessel >= 0) { vessel.ladderVessel = -1L; vessel.ladderPart = -1 }
        if (!vessel.touchingGround) return
        vessel.body.linearVelocity.addScaledInPlace(vessel.body.position.normalized(), walker.jump)
        vessel.walking = true
    }

    /** Someone takes hold of the nearest ladder in reach, or lets go if [on] is false. */
    private fun grab(vessel: Vessel, on: Boolean) {
        if (walking.walkerOf(vessel) == null) return
        vessel.ladderVessel = -1L
        vessel.ladderPart = -1
        if (!on) return
        val ladder = ladderInReach(vessel) ?: return
        vessel.ladderVessel = ladder.first.id.raw
        vessel.ladderPart = ladder.second
        vessel.ladderAlong = Double.NaN
    }

    /** The nearest ladder within reach of someone in [suit], as a craft and part. */
    fun ladderInReach(suit: Vessel): Pair<Vessel, Int>? {
        var best: Pair<Vessel, Int>? = null
        var bestGap = Walking.GRAB_REACH
        for (craft in vesselsById.values) {
            if (craft === suit || craft.referenceBodyId != suit.referenceBodyId) continue
            if (craft.body.position.distanceTo(suit.body.position) > craft.contactRadius + 5.0) continue
            for (i in craft.defs.indices) {
                val hold = walking.ladderOf(craft, i) ?: continue
                val gap = walking.distanceTo(hold, suit.body.position)
                if (gap < bestGap) { bestGap = gap; best = craft to i }
            }
        }
        return best
    }

    /**
     * Someone standing still on the ground plants their flag ahead of them, a craft of their own
     * for good.
     */
    private fun plantFlag(suit: Vessel): Vessel? {
        // On the ground itself, not a deck.
        if (walking.walkerOf(suit) == null || !suit.touchingGround || suit.standingOn != null) return null
        val attractor = attractorFor(suit)
        attractor.surfaceVelocityAt(suit.body.position, scratchCrew).subInPlace(suit.body.linearVelocity)
        if (scratchCrew.length > FLAG_STILL) return null
        val up = suit.body.position.normalized()
        val ahead = suit.body.orientation.rotate(Walking.FACING, Vec3())
        ahead.addScaledInPlace(up, -(ahead dot up))
        if (ahead.length < 1e-6) return null
        ahead.normalizeInPlace()
        val spot = suit.body.position.copy().addScaledInPlace(ahead, FLAG_AHEAD)
        attractor.rotationAt(time, scratchRotation)
        val fixed = attractor.toBodyFixed(spot, scratchRotation, Vec3()).normalizeInPlace()
        spot.normalizeInPlace().mulInPlace(attractor.surfaceRadiusInBodyFrame(fixed) + FLAG_HALF_HEIGHT + 0.05)
        val who = suit.crew.getOrNull(0)?.firstOrNull()?.let { crew[it]?.name } ?: suit.name
        val flag = spawnAt(
            CraftDesign(
                name = "$who's flag", parts = listOf(com.rm.apogee.core.craft.PlacedPart(FLAG_PART, Vec3.zero())),
                stages = emptyList(), manualStaging = true, catalogHash = catalog.contentHash,
            ),
            suit.referenceBodyId, spot, attractor.surfaceVelocityAt(spot, Vec3()), quatFromTo(Vec3.unitY(), up), seat = false,
        )
        flag.owner = suit.owner
        flag.ownerName = suit.ownerName
        // Planted, so it stays up.
        attractor.rotationAt(time, anchorRotation)
        flag.anchor(anchorRotation)
        return flag
    }

    /** [id] is home again, ready to fly. */
    private fun releaseCrew(id: Long) {
        val member = crew[id] ?: return
        logbooks.forget(id)
        setCrew(member.copy(status = com.rm.apogee.core.crew.CrewStatus.AVAILABLE, vessel = -1L))
    }

    /** [id] was lost, aboard [vessel], [how], and goes onto the memorial. */
    private fun loseCrew(id: Long, vessel: Vessel?, how: String) {
        val member = crew[id] ?: return
        if (member.status == com.rm.apogee.core.crew.CrewStatus.LOST) return
        logbooks.forget(id)
        val where = vessel?.let { system.bodies[it.referenceBodyId]?.displayName } ?: ""
        setCrew(
            member.copy(
                status = com.rm.apogee.core.crew.CrewStatus.LOST, vessel = -1L, lostAt = time, lostWhere = where, lostHow = how,
                lastVessel = vessel?.id?.raw ?: member.vessel,
            ),
        )
        pendingEvents.add(WorldEvent.CrewLost(id, member.name, member.owner, how))
    }

    /**
     * Makes [vessel] and its crew [owner]'s. For the one player of a solo world claiming a craft an
     * older save had under someone else.
     */
    fun claim(vessel: Vessel, owner: String) {
        vessel.owner = owner
        for (seat in vessel.crew) for (id in seat) crew[id]?.let { if (it.owner != owner) setCrew(it.copy(owner = owner)) }
    }

    /** Whether [vessel] is somewhere its crew could walk away from: at rest on the homeworld, or in its sea. */
    fun recoverable(vessel: Vessel): Boolean {
        if (vessel.referenceBodyId != SolarSystem.HOMEWORLD_ID) return false
        val attractor = attractorFor(vessel)
        if (!restsOnWorld(vessel)) return false
        if (vessel.anchored || vessel.dormant) return true
        if (!vessel.touchingGround && !vessel.afloat) return false
        attractor.surfaceVelocityAt(vessel.body.position, scratchCrew).subInPlace(vessel.body.linearVelocity)
        return scratchCrew.length < RECOVER_SPEED
    }

    /**
     * Whether [vessel] is on its world's ground, on its sea, or on the deck of a craft that is.
     * Asleep or founded in the air it isn't, and nor is anything parked on it. [decks] is how many
     * to look down through.
     */
    fun restsOnWorld(vessel: Vessel, decks: Int = 4): Boolean {
        if (vessel.afloat || vessel.buoyed) return true
        val attractor = attractorFor(vessel)
        val up = vessel.body.position.normalized()
        val ground = attractor.solidRadiusInBodyFrame(attractor.toBodyFixed(vessel.body.position, attractor.rotationAt(clockOf(vessel))).normalizeInPlace())
        if (vessel.body.position.length - lowestExtentAlong(vessel, up) - ground < STANDS_WITHIN) return true
        if (!vessel.touchingGround) return false
        // A craft loaded asleep doesn't know its deck, so any base in the sky it's up against is it.
        val deck = vessel.standingOn?.takeIf { vesselsById[it.id] === it }
            ?: vessel.ridingOn?.let { vesselsById[it] }
            ?: vesselsById.values.firstOrNull {
                it !== vessel && it.anchored && it.referenceBodyId == vessel.referenceBodyId &&
                    it.body.position.distanceTo(vessel.body.position) < it.contactRadius + vessel.contactRadius
            }
        return deck == null || (decks > 0 && restsOnWorld(deck, decks - 1))
    }

    private val scratchCrew = Vec3()

    /**
     * Squares the roster with where everyone sits. Crew in a failed part, or whose part went with no
     * craft, are lost. Crew whose part came away as its own craft are aboard that one now.
     */
    private fun reconcileCrew() {
        val seatedIn = HashMap<Long, Vessel>()
        for (vessel in vesselsById.values) {
            for (i in vessel.crew.indices) {
                val seat = vessel.crew[i]
                if (seat.isEmpty()) continue
                if (vessel.isBroken(i)) {
                    for (member in seat) loseCrew(member, vessel, "killed when the ${vessel.defs[i].title} failed")
                    vessel.crew[i] = Vessel.NO_CREW
                    continue
                }
                for (member in seat) seatedIn[member] = vessel
            }
        }
        for (member in crew.values.toList()) {
            if (member.status != com.rm.apogee.core.crew.CrewStatus.ABOARD) continue
            val vessel = seatedIn[member.id]
            if (vessel == null) loseCrew(member.id, null, "lost when their craft broke up")
            else if (vessel.id.raw != member.vessel) setCrew(member.copy(vessel = vessel.id.raw))
        }
    }

    companion object {
        /**
         * Why the autopilot can't fly [vessel] on its engines, or null if it can: a solid motor can't be
         * throttled or stopped.
         */
        fun solidNote(vessel: Vessel): String? = when {
            vessel.solidLit -> "Solid motor burning"
            vessel.solidNext -> "Next stage lights a solid motor"
            else -> null
        }

        /** After undocking, the seconds before the two can capture again. */
        const val UNDOCK_GRACE = 6.0

        /**
         * A hitch: the solver passes per tick, the share of the gap closed per tick, and the yank
         * that breaks it, in g on the lighter craft.
         */
        private const val LINK_ITERATIONS = 4
        private const val LINK_STIFFNESS = 0.25
        private const val LINK_BREAK_G = 8.0

        /** What time warp offers, as multiples of real time. */
        val WARP_RATES = doubleArrayOf(1.0, 2.0, 4.0, 10.0, 50.0, 100.0, 1_000.0, 10_000.0, 100_000.0, 1_000_000.0)

        /** Up to this the world steps faster. Past it, craft go on rails. */
        const val PHYSICS_WARP = 4.0

        /** Slower than this over the ground, in m/s, a craft touching it is resting. */
        const val REST_SPEED = 0.5

        /**
         * How long a craft's air sample is kept, in seconds, and how far it can move meanwhile, in
         * metres.
         */
        const val AIR_KEEP = 0.05
        const val AIR_MOVE = 20.0

        /** The auto-burn lights within 2 degrees (as cosines) and keeps burning within 10. */
        private val ALIGNED_START = kotlin.math.cos(Math.toRadians(2.0))
        private val ALIGNED_BURNING = kotlin.math.cos(Math.toRadians(10.0))

        /** Seconds at full thrust over which the auto-burn eases off at the end. */
        private const val AUTO_TAPER = 0.5
        private const val AUTO_LEAST_THROTTLE = 0.02

        /** Auto land: this still on the ground, in m/s, it's down. */
        private const val LANDED_SPEED = 0.5
        /** Too little engine to land: thrust under this many times the weight. */
        private const val LAND_LEAST_TWR = 1.1
        /** Legs go out this near the ground, in metres. */
        private const val LEGS_OUT = 300.0
        /** Braking is planned on this share of the engine; the rest is kept in hand. */
        private const val LAND_BRAKE_SHARE = 0.75
        /** Braking starts with this much more height than stopping takes, plus this many metres. */
        private const val LAND_MARGIN = 1.15
        private const val LAND_FLARE = 60.0
        /**
         * The descent I want: this share of the stopping curve, and near the ground a metre a
         * second more per [1 / LAND_PACE] metres up, down to [LAND_TOUCHDOWN] m/s.
         */
        private const val LAND_CURVE = 0.8
        private const val LAND_PACE = 0.25
        private const val LAND_TOUCHDOWN = 1.0
        /** How hard errors in descent rate and sideways drift are pushed against, per second. */
        private const val LAND_GAIN = 1.5
        private const val LAND_SIDE_GAIN = 0.6
        /** At most this share of the engine goes to taking off drift. */
        private const val LAND_SIDE_SHARE = 0.5
        /** It brakes hard against its motion until sideways speed is under this, in m/s. */
        private const val LAND_SIDE_KILLED = 25.0

        /** The same on a small moon, where leaning over takes it off so slowly. */
        private const val LAND_SIDE_KILLED_LIGHT = 2.0
        /**
         * Braking hard, the nose stays at least this far above the horizon (sine of about 6
         * degrees).
         */
        private const val LAND_LEAST_RISE = 0.1
        /** While braking, it leans no further than this off upright, in radians. */
        private val LAND_MOST_LEAN = Math.toRadians(30.0)
        private val LAND_LEAN_UP = kotlin.math.cos(LAND_MOST_LEAN)

        /** Near the ground, no further than it can turn in this many seconds either, but always at least this far. */
        private const val LAND_LEAN_TIME = 3.0
        private val LAND_LEAST_LEAN = Math.toRadians(6.0)

        /** That grows with height, by as much again each this many metres, up to this many times. */
        private const val LAND_LEAN_HEIGHT = 100.0
        private const val LAND_LEAN_LONGER = 2.0

        /**
         * A slow craft drifting faster than [LAND_SIDE_SOFT] m/s comes down only as fast as leaves time
         * to take that off, counting on [LAND_SIDE_COUNTED] of its lean, and no slower than [LAND_WAITING] m/s.
         */
        private const val LAND_SIDE_SOFT = 0.5
        private const val LAND_SIDE_COUNTED = 0.6
        private const val LAND_WAITING = 0.2

        /** How far ahead of its nose a craft coming round gently is steered (as a cosine): 5 degrees. */
        private val LAND_LEAD = kotlin.math.cos(Math.toRadians(5.0))

        /** The drift, m/s, it puts up with on a small moon. */
        private const val LAND_CRAWL = 0.1

        /** The most it leans high over a small moon, where that pushes it across so little. */
        private val LAND_LIGHT_LEAN = Math.toRadians(55.0)

        /** The most it leans there close to the ground, with nowhere left to get to. */
        private val LAND_LOW_LEAN = Math.toRadians(10.0)

        /** The least it pushes up near the ground, as a share of gravity. */
        private const val LAND_KEPT_LIT = 0.4
        const val LAND_LIT_BELOW = 400.0

        /** The least of [LAND_SIDE_GAIN] a slow craft keeps. */
        private const val LAND_SLOW_GAIN = 0.15

        /** The least of [LAND_SIDE_GAIN] such a craft keeps on a small moon, where leaning pushes it so little. */
        private const val LAND_LEAST_GAIN = 0.4

        /** Falling freely, one that slow opens its throttle this far once it's more than this off its way. */
        private val LAND_SWINGING = kotlin.math.cos(Math.toRadians(8.0))
        private const val LAND_HOLDING_THROTTLE = 0.15

        /** Falling faster than this, m/s, it keeps its engines into the fall, and brakes on any push within [LAND_UPRIGHT] of up. */
        private const val LAND_FALLING = 50.0
        private val LAND_UPRIGHT = kotlin.math.cos(Math.toRadians(40.0))

        /** Off where it should point, it still pushes if its nose is within this of up. */
        private val LAND_PUSHES_UP = kotlin.math.cos(Math.toRadians(60.0))

        /** For [fallBraking]: the share of full thrust counted on, the steps it takes, the least share of the thrust it's taken to slow at in one, and the longest turn. */
        private const val LAND_THRUST_SHARE = 0.95
        private const val LAND_STEPS = 32
        private const val LAND_LEAST_SLOWING = 0.05
        private const val LAND_TURN_MOST = 60.0

        /**
         * For [riseToClear]: the height kept in hand and how far short it blends in over, the share
         * of the engine counted on for the sideways speed, how hard too fast a fall is pushed
         * against, per second, and the most it noses up.
         */
        private const val LAND_CLEAR_MARGIN = 1.1
        private const val LAND_CLEAR_BLEND = 0.1
        private const val LAND_CLEAR_SHARE = 0.8
        private const val LAND_CLEAR_GAIN = 0.2
        private const val LAND_CLEAR_RISE = 0.9

        /** The lightest it's taken to get, as a share of its mass now. */
        private const val LAND_LEAST_MASS = 0.2
        private const val LAND_STANDARD_GRAVITY = 9.80665
        /** The engine is only lit within 25 degrees of where it should point (as a cosine). */
        private val LAND_ALIGNED = kotlin.math.cos(Math.toRadians(25.0))

        /** The rails warp rates, matched with [RAILS_HEIGHTS]. */
        private val RAILS_RATES = doubleArrayOf(10.0, 50.0, 100.0, 1_000.0, 10_000.0, 100_000.0, 1_000_000.0)
        /**
         * The height each rails rate needs, in body radii above the air (or [RAILS_CLEARANCE]). The
         * fastest is only for far out between worlds.
         */
        private val RAILS_HEIGHTS = doubleArrayOf(0.0, 0.1, 0.2, 0.4, 0.8, 5.0, 20.0)

        /** Up to this warp, rails slices are [RAILS_STEP] long; past it they grow in proportion. */
        private const val RAILS_SLICE_WARP = 10_000.0

        /** Over an airless body, how far above the ground rails warp can start, in metres. */
        private const val RAILS_CLEARANCE = 5_000.0

        /** The longest slice of time moved on rails before looking again, in seconds. */
        private const val RAILS_STEP = 5.0

        /** Metres between neighbouring launch pads at a site. */
        private const val PAD_SPACING_METRES = 40.0

        /** The gap, in metres, kept between a new craft and anything near its pad. */
        private const val PAD_MARGIN_METRES = 5.0

        /** How many pads to look through before giving up and reusing one. */
        private const val MAX_PADS = 64

        /** Faster than this relative to the ground, in m/s, a craft is flying, not parked. */
        private const val RESEAT_MAX_SPEED = 2.0

        /** Metres above the highest ground, beyond which nothing is resting on it. */
        private const val RESEAT_MAX_HEIGHT = 500.0

        /**
         * Above this closing speed, in m/s, a weld is a collision. Public so the client can hide
         * the button.
         */
        const val JOIN_MAX_CLOSING_SPEED = 2.0

        /** The site Luna's test base stands by. */
        const val LUNA_TEST_SITE = "luna-mare"

        /** How far, in metres, a leg's feet have to reach below the rest to be stood on at launch. */
        private const val LEGS_REACH = 0.05

        /** Climbing past this over the ground, in metres, gear that took off down folds up. */
        const val GEAR_UP = 100.0

        /** Owner of the world's own buildings and bases. */
        const val WORLD_OWNER = "world"

        /** Ground speed, in m/s, up to which a wheel steers to full lock; less in proportion above. */
        const val FULL_LOCK_SPEED = 5.0

        /** What a craft unloads into a base: what it has dug up. */
        private val UNLOAD_TYPES = listOf(
            com.rm.apogee.core.part.ResourceType.ORE,
            com.rm.apogee.core.part.ResourceType.WATER,
        )

        /** The parts that make up someone out of their craft, and a planted flag. */
        const val SUIT_PART = "crew-suit"
        const val FLAG_PART = "flag-pole"
        /** Half a suit's height, in metres. */
        const val SUIT_HALF_HEIGHT = 0.9

        /** How deep, in metres, someone's middle must be to board through a hatch underwater. */
        const val HATCH_DEPTH = 1.2

        /** How far toward a craft and how high, in metres, someone can reach to climb out onto it. */
        const val CLIMB_REACH = 1.5
        const val CLIMB_HEIGHT = 0.8

        /** How nearly straight up, as a cosine, a surface has to face to be climbed out onto. */
        const val CLIMB_FACING = 0.8

        /** The spacing of the spots tried for somewhere to climb out, in metres. */
        const val CLIMB_STEP = 0.25

        /** The fastest, in m/s, someone can go into the water and live. */
        const val WATER_ENTRY = 15.0

        /** How near their suit's limit, as a share, someone will swim down. */
        const val DIVE_SHARE = 0.9

        /** Out of the water, seconds to warm right up from as cold as can be. */
        const val WARM_OUT = 1_800.0

        /** Aboard, the same. */
        const val WARM_ABOARD = 600.0

        /** What the crew panel says when it's too deep under the sea to go outside. */
        const val TOO_DEEP = "Too deep"

        /** Why someone was lost to the sea's cold. */
        const val COLD_REASON = "died of cold in the sea"
        /** Why someone was lost to a blizzard's cold. */
        const val BLIZZARD_COLD_REASON = "died of cold in a blizzard"
        /** Seconds someone lasts out in the worst blizzard: thickest snow, 30 m/s, cold country. */
        const val BLIZZARD_LASTS = 240.0
        /** Seconds between looks at the air round someone standing asleep outside. */
        const val RESTING_AIR_KEEP = 1.0
        /** Seconds ahead a blizzard is looked for with someone asleep outside: two of the longest rails slices. */
        const val BLIZZARD_LOOK = 1_000.0
        /** Less snow than this round someone doesn't chill them. */
        const val BLIZZARD_CHILL_FROM = 0.05

        /**
         * How fast someone out in [snow] (0..1) and [wind] m/s gets cold where the country is
         * [cold] (0..1), as a share of all they can take per second. A mild blizzard is ten
         * times slower than the worst.
         */
        fun blizzardChillRate(snow: Double, wind: Double, cold: Double): Double {
            if (snow <= BLIZZARD_CHILL_FROM || cold <= 0.0) return 0.0
            val thick = ((snow - BLIZZARD_CHILL_FROM) / (0.7 - BLIZZARD_CHILL_FROM)).coerceIn(0.0, 1.0)
            val blow = ((wind - 5.0) / 25.0).coerceIn(0.0, 1.0)
            val severity = thick * (0.25 + 0.75 * blow) * cold.coerceIn(0.0, 1.0)
            return severity / BLIZZARD_LASTS
        }
        /**
         * How far clear of a craft someone steps out, and how near a seat they must be to board, in
         * metres.
         */
        const val SUIT_CLEARANCE = 0.7
        const val BOARD_REACH = 0.8
        /** The thickest air (Pa) and the hottest (K) anyone may step out into. */
        const val EVA_PRESSURE = 5e5
        const val EVA_HOT = 400.0

        /** The fastest a landed craft can be moving, in m/s, for anyone to step off it. */
        const val EVA_LANDED_SPEED = 5.0
        /** How far from its rungs someone can drift and still be holding a ladder, in metres. */
        const val LADDER_SLIP = 1.5
        /** The fastest a founded base afloat heaves, in m/s. Faster is it being moved somewhere. */
        const val RIDE_MOST = 15.0
        /**
         * How still a craft must sit on a deck to sleep on it, in m/s, with [RIDE_SPIN] for turning.
         * Looser than on the ground, since a deck in a swell never quite stops.
         */
        const val RIDE_STILL = 0.3

        /** The spacing, in metres, of the points tried under a craft for a deck. */
        const val DECK_PROBE_STEP = 0.25

        /**
         * How far, in metres, auto land looks for a clear spot: rotorcraft and airships, and
         * rockets.
         */
        const val HOVER_SPOT_REACH = 300.0
        const val ROCKET_SPOT_REACH = 300.0

        /**
         * A rocket picks its spot once its drift is under [LAND_SPOT_SLOW] m/s or it's under
         * [LAND_SPOT_LAST] m up, from where it'll be once that's off: up to [LAND_SPOT_LEAD] s on, pushing
         * across at half [LAND_SPOT_LEAD_SHARE] of gravity. It spends up to
         * [LAND_SPOT_SPEND] of its spare speed getting there, keeping [LAND_SPOT_KEPT] times what stopping takes.
         */
        const val LAND_SPOT_SLOW = 10.0
        const val LAND_SPOT_LAST = 200.0
        const val LAND_SPOT_LEAD = 8.0
        const val LAND_SPOT_LEAD_SHARE = 1.8
        const val LAND_SPOT_KEPT = 1.5
        const val LAND_SPOT_SPEND = 0.03

        /** The longest it plans to take, in seconds, as holding itself steady uses up monopropellant. */
        const val LAND_SPOT_LONGEST = 40.0

        /** How many points of ground a rocket samples a tick while it's looking. */
        const val LAND_SPOT_SAMPLES = 130

        /**
         * Until it's this near over its spot, in metres, or half as far again if it's slow to turn, it comes down only as fast as gets it there
         * [LAND_SPOT_HOLD] m up, less if it turns quickly.
         */
        const val LAND_SPOT_NEAR = 2.5
        const val LAND_SPOT_HOLD = 60.0

        /** How fast it may climb on the way there, in m/s, on a small moon. */
        const val LAND_SPOT_CLIMB = 2.0

        /** How quickly it makes up height it's short of, in seconds. */
        const val LAND_CLIMB_TIME = 15.0

        /** For [stance]: the share of the slope that would tip it, the ways round it's tried, and how level its feet are, in metres. */
        private const val STANCE_SHARE = 0.5
        private const val STANCE_WAYS = 8
        private const val STANCE_LEVEL = 0.3

        /** Room for it to come down off its spot, past its feet, in metres. Three times that for one slow to turn. */
        private const val LAND_FOOT_MARGIN = 1.0

        /** Room kept round a craft's own reach on the spot it picks, in metres. */
        const val LAND_SPOT_MARGIN = 2.0

        /** Further than this from where it was, in metres, it says it's landing somewhere clear. */
        const val LAND_SPOT_MOVED = 5.0

        /**
         * Below this, in metres, one slow to turn comes straight down, easing off its drift from twice
         * as high. The rest do from half as high.
         */
        const val LAND_SPOT_STRAIGHT = 25.0

        /** Drift toward the landing spot, m/s per metre off it, and the most in m/s. */
        const val LAND_SPOT_GAIN = 0.25

        /** And no more than this share of how hard it takes off drift, or it swings past. */
        private const val LAND_SPOT_SHARE = 0.4
        const val LAND_SPOT_DRIFT = 12.0

        /** A plane lands on the runway from no further off than this, in metres from its middle. */
        const val RUNWAY_REACH = 15_000.0

        /** With more wind than this along the runway, in m/s, a plane lands into it from either side. */
        const val RUNWAY_WIND = 3.0

        /** How far out, in metres, a plane joins a runway's line, or a clear strip's. */
        const val RUNWAY_FINAL = 3_000.0
        const val STRIP_FINAL = 2_500.0

        /**
         * A clear strip: room either side of the plane's reach and how far it floats before touching,
         * in metres, and how hard it stops, in m/s².
         */
        const val STRIP_MARGIN = 3.0
        const val STRIP_FLOAT = 200.0
        const val STRIP_STOPPING = 2.0

        /** Where the wheels are aimed at on a clear strip, in metres in from its start. */
        const val STRIP_TOUCHDOWN = 60.0

        /**
         * Where a plane looks for a strip, in metres: from [STRIP_NEAREST] ahead out to its glide
         * ([STRIP_GLIDE] ahead per metre of height) but no further than [STRIP_FARTHEST], in steps of
         * [STRIP_STEP_AHEAD].
         */
        const val STRIP_NEAREST = 1_000.0
        const val STRIP_GLIDE = 8.0
        const val STRIP_FARTHEST = 6_000.0
        const val STRIP_STEP_AHEAD = 250.0

        /** The turns off its track a plane tries for a strip, least first, in degrees. */
        val STRIP_TURNS = doubleArrayOf(0.0, 20.0, -20.0, 40.0, -40.0, 60.0, -60.0, 90.0, -90.0)

        /** How far under a craft, in metres, another craft's deck counts as what it's coming down on. */
        const val CRAFT_BELOW_REACH = 300.0
        /** Turning against a deck, in rad/s, still enough to sleep on it. See [RIDE_STILL]. */
        const val RIDE_SPIN = 0.1
        /** How still, in m/s, you must be to plant a flag. */
        const val FLAG_STILL = 0.5
        /**
         * Righting a capsized craft: how far off upright it must lie (rad), the most it can weigh
         * (kg), how still it must be (m/s, loose since a wild sea heaves a boat a couple of m/s), and
         * how long the roll takes (s).
         */
        const val RIGHT_FROM = 75.0 * kotlin.math.PI / 180.0
        const val RIGHT_MOST_MASS = 2_500.0
        const val RIGHT_STILL = 4.0
        const val RIGHT_TIME = 4.0
        /** How far ahead a flag is planted, and half its height, in metres. */
        const val FLAG_AHEAD = 1.0
        const val FLAG_HALF_HEIGHT = 1.1
        /** Why a suit went: its wearer climbed aboard something. */
        const val BOARDED_REASON = "boarded"

        /** Air pressure, in Pa, under which nothing gets crushed. */
        const val CRUSH_FLOOR = 1e6
        /** Health lost per second for each whole limit over its pressure rating. */
        const val CRUSH_RATE = 0.002

        /** The same underwater, far quicker: minutes a tenth over, seconds at twice. */
        const val WATER_CRUSH_RATE = 0.05

        /** Above this, in metres over the datum, a craft is clear of any sea. */
        const val SEA_CHECK_HEIGHT = 50.0

        /**
         * Holding a depth: the climb wanted per metre off it, the most, and the band left alone, in
         * m/s.
         */
        const val HOLD_DEPTH_GAIN = 0.15
        const val HOLD_DEPTH_SPEED = 0.8
        const val HOLD_DEPTH_BAND = 0.05


        /** Gas lift, as a share of weight, that floats a craft on its own, for founding it aloft. */
        const val FLOATS_ALONE = 0.97

        /** Gas lift this close to its weight, as a share, counts as floating in balance. */
        const val BALANCED = 0.03

        /** In m/s: how slow over the ground to found aloft, and how slow a drift to found afloat. */
        const val FLOAT_FOUND_SPEED = 1.0
        const val FLOAT_FOUND_DRIFT = 3.0

        /** How near its held spot, in metres, a keeper-held craft must be to sleep. */
        const val KEEP_SETTLED = 4.0

        /** Turning slower than this against the planet, in rad/s, it's still enough to sleep aloft. */
        const val ALOFT_TURN = 0.02

        /** Ticks between weighing a craft again while its ballast is changing. */
        const val BALLAST_MASS_EVERY = 6

        /**
         * Parked shallower than this, in metres, nothing hollow is near its limit, so it isn't
         * checked.
         */
        const val WATER_PARKED_SAFE = 150.0

        /**
         * Craft parked lower than this, in metres above the datum, are checked for a tsunami's
         * flood, and water this deep over their spot wakes them. Warp drops to physics warp
         * [FLOOD_WARN] seconds before a flood is due over them.
         */
        private const val FLOOD_HIGHEST = com.rm.apogee.core.weather.Tsunamis.COAST_CAP + 30.0
        private const val FLOOD_DEPTH = 0.2
        private const val FLOOD_WARN = 20.0
        /** Warp is held down for quakes due within this many seconds, as for floods. */
        private const val FLOOD_LOOK = com.rm.apogee.core.weather.Tsunamis.FLOOD_LOOK

        /** Shaking this hard, as a share of the world's gravity, can shift a tall craft standing on the ground. */
        private const val QUAKE_SHIFTS = 0.1

        /** Ticks between telling the seas where the founded bases are. */
        const val CALM_BASES_EVERY = 60L
        /** The star burns craft within this many of its radii, harder the closer. */
        const val SOL_REACH = 2.0
        const val SOL_BURN = 0.05
        /** Faster than this through a ring's gravel, in m/s, a craft gets torn apart. */
        const val RING_SPEED = 50.0

        /** Ticks between squaring the crew roster with the seats. */
        const val CREW_CHECK_TICKS = 15L
        /** Why a craft was removed by its owner or reset. Its crew go home. */
        const val REMOVED_REASON = "removed"
        const val RESET_REASON = "reset to its launch site"
        /** How slow, in m/s, a landed or floating craft must be for its crew to walk away. */
        const val RECOVER_SPEED = 1.0

        /** Its lowest point nearer the ground under it than this, in metres, a craft at rest stands on it. */
        private const val STANDS_WITHIN = 10.0

        /** How high above its body a scanner can read the ground below, in metres. */
        const val READING_HEIGHT = 10_000.0

        /** Units per second that two craft docked in flight move between them, with no pump. */
        const val DOCKED_TRANSFER = 20.0

        /** How far an orbit must be tipped from the equator to survey from: cosine of 60 degrees. */
        const val SURVEY_TILT = 0.5

        /** What a base's pump moves into a craft. */
        private val REFUEL_TYPES = listOf(
            com.rm.apogee.core.part.ResourceType.PROPELLANT,
            com.rm.apogee.core.part.ResourceType.MONOPROPELLANT,
            com.rm.apogee.core.part.ResourceType.ELECTRIC_CHARGE,
        )

        /** How far above a pad's top, in metres, a craft's lowest point can be and still stand on it. */
        const val PAD_SERVICE_HEIGHT = 0.8

        /** How often the Cape's buildings get looked at for repair, in ticks. */
        const val REPAIR_CHECK_TICKS = 60L

        /**
         * A complex is rebuilt once nothing awake has been within this many metres for
         * [REPAIR_QUIET] s.
         */
        const val REPAIR_REACH = 2_000.0
        const val REPAIR_QUIET = 60.0

        /** How often founded bases' power gets brought up to date, in ticks. */
        const val POWER_CHECK_TICKS = 60L

        /**
         * A base's power ledger steps this many seconds, or coarser, at most [POWER_MAX_STEPS]
         * steps.
         */
        const val POWER_STEP = 60.0
        const val POWER_MAX_STEPS = 20_000

        /** What a base's command part takes to keep it running, in charge per second. */
        const val BASE_UPKEEP = 0.05

        /** Lamps come on when the sun is lower than this, as the sine of its elevation: dusk. */
        const val LAMP_DUSK = 0.05

        /** Lamps are also on deeper than this under the sea, in metres. */
        const val LAMP_DEPTH = 60.0

        /** Shallower than this, in metres, a craft isn't checked for the sea's named places. */
        const val WONDER_LOOK_DEPTH = 5.0

        /** How far the finder points to a place on land, in metres. */
        const val LAND_FIND_RANGE = 5_000.0

        /** Charge units short of full that count as topped up at a pad. */
        const val CHARGE_TOPPED = 1.0

        /** Ticks between working out every flown probe's link home. */
        const val SIGNAL_CHECK_TICKS = 60L
        /** Seconds a probe's link is trusted before a command asks again. */
        const val SIGNAL_STALE = 1.0

        /** How far off straight ahead, as a cosine, a craft can be and still be hooked: 60 degrees. */
        const val HOOK_CONE = 0.5

        /** How far ahead the ground is hooked, in metres, when there's no craft to hook. */
        const val GROUND_HOOK_DISTANCE = 15.0

        /**
         * A winch line: slack on hooking and shortest length (m), share of a stretch taken up per
         * tick, how many times its pull snaps it and how fast apart that needs (m/s), and how much
         * it lets out when the drum slips (m).
         */
        const val LINE_SLACK = 0.3
        const val LINE_SHORTEST = 1.0
        const val LINE_STIFFNESS = 0.2
        const val LINE_SNAP = 2.0
        const val LINE_SNAP_SPEED = 3.0
        const val LINE_SLIP = 0.02

        /** Seconds for flaps to run all the way out, or back in. */
        const val FLAP_TIME = 2.0

        /** Seconds for a sun wing or dish to fold out, or away. */
        const val UNFOLD_TIME = 4.0

        /** How far clear of the truck a release clamp sets its load down, in metres. */
        const val SET_DOWN_CLEARANCE = 0.3

        /** How near the ground, in metres, a foundation's lowest foot must be to found the craft. */
        const val FOOT_ON_GROUND = 0.3

        /** The fastest a craft can be going over the ground and still be founded, in m/s. */
        const val ANCHOR_MAX_SPEED = 0.3

        /** Metres the two halves of a separation are pushed apart straight away. */
        private const val SEPARATION_CLEARANCE = 0.5

        /** Impacts gentler than this aren't worth an event. */
        private const val TOUCHDOWN_REPORT_SPEED = 0.5

        /** Seconds that two halves of a staged craft only touch gently while they part. */
        private const val SEPARATION_GRACE = 1.5

        /** How long a gentle pair stays gentle after it last touched, in seconds. */
        private const val GENTLE_HOLD = 0.3

        /** The fastest drift, in m/s, at which a boat left alone in a wind drops anchor. */
        private const val ANCHOR_DRIFT = 1.5

        /** The share of a blow that a part that holds passes on to its neighbours as a jolt. */
        private const val SHOCK_SHARE = 0.2

        /**
         * Energy a part soaks up being crushed, in J per kg of dry mass per (m/s of tolerance)
         * squared. Enough for the Starter I to survive 40 m/s tail first but not 60.
         */
        private const val CRUSH_ENERGY = 150.0

        /** Crash debris lighter than this, in kg, with no controls, gets cleared away. */
        private const val WRECKAGE_KG = 200.0
        /** How long a fragment lies there first, in seconds. */
        private const val FRAGMENT_LIFETIME = 120.0
        private const val FRAGMENT_CHECK_TICKS = 60L

        /** Propellant below this, in kg, burns instead of exploding. */
        private const val MIN_EXPLOSIVE_KG = 20.0
        private const val MAX_BLAST_KG = 20_000.0
        /** Blast radius, in metres, per square root of kg of propellant. 1 t is about 24 m. */
        private const val BLAST_RADIUS_PER_KG = 0.75
        /**
         * Damage at a blast's heart to a part with [BLAST_TOUGHNESS] tolerance. It scales by the
         * square of tolerance, so a pod rides out the blast that takes the tank beside it.
         */
        private const val BLAST_DAMAGE = 1.2
        private const val BLAST_TOUGHNESS = 8.0
        /** N*s of push per kg of propellant, at the centre. */
        private const val BLAST_IMPULSE_PER_KG = 6.0
        /** The most a blast can change a craft's speed, in m/s. */
        private const val BLAST_MAX_KICK = 25.0

        /** Lightning gets looked for once a second. */
        private const val LIGHTNING_CHECK_TICKS = 60L

        /** How close to a craft a strike has to land to hit it, in metres. */
        private const val LIGHTNING_REACH = 60.0

        /** Above this, in metres, a craft is in or over the cloud, not under the bolt. */
        private const val LIGHTNING_CEILING = 3_000.0

        /**
         * How far a craft's top over the ground widens its reach for a strike, metre for metre, up
         * to this, and what a metre nearer counts against a metre taller in picking which is hit.
         */
        private const val LIGHTNING_TALLEST = 200.0
        private const val LIGHTNING_NEARNESS = 0.5

        /** The share of its charge a strike takes: this plus the more for its energy. */
        const val LIGHTNING_DRAIN = 0.6
        const val LIGHTNING_DRAIN_MORE = 0.35

        /** Seconds its electrics are out: this plus the more for its energy. */
        const val LIGHTNING_STUN = 2.0
        const val LIGHTNING_STUN_MORE = 6.0

        /** Health the part struck loses: this plus the more for its energy. */
        const val LIGHTNING_DAMAGE = 0.1
        const val LIGHTNING_DAMAGE_MORE = 0.2

        /** Only strikes past this energy can break a part, at most this often at full energy. */
        const val LIGHTNING_BIG = 0.8
        private const val LIGHTNING_BREAK = 0.3

        /** Whether [strike] breaks the part it hits: a big one, by a roll from the world's [seed]. */
        internal fun lightningBreaks(seed: Int, strike: Strike): Boolean {
            val big = (strike.energy.coerceIn(0.0, 1.0) - LIGHTNING_BIG) / (1.0 - LIGHTNING_BIG)
            if (big <= 0.0) return false
            val roll = com.rm.apogee.core.terrain.Noise.hash(seed, (strike.id ushr 32).toInt(), strike.id.toInt(), 7)
            return roll < LIGHTNING_BREAK * big
        }

        /** Hail is added up every this many seconds of universe time, and none under [HAIL_LEAST]. */
        private const val HAIL_STEP = 10.0
        private const val HAIL_LEAST = 0.05

        /** The furthest back a look at the hail goes, in seconds, after a long warp. */
        private const val HAIL_LONGEST = 6.0 * 3_600.0

        /**
         * Tornado debris is looked at every this many seconds, none under [DEBRIS_LEAST]; a knock's
         * chance a second at full debris, its health off at full debris (0.5-1.5 x that), and what
         * sturdy parts take of it.
         */
        internal const val DEBRIS_STEP = 2.0
        private const val DEBRIS_LEAST = 0.05
        internal const val DEBRIS_KNOCKS = 0.15
        internal const val DEBRIS_DAMAGE = 0.05
        internal const val DEBRIS_STURDY = 0.25

        /** Above this, in metres, nothing hails. */
        private const val HAIL_CEILING = 20_000.0

        /**
         * Health a second the most easily dented part loses in full hail, which goes as the
         * square of the hail. A panel in full hail lasts about four minutes; out of a storm's
         * middle, or under a lesser storm, it takes a nick.
         */
        const val HAIL_RATE = 1.0 / 480.0

        /** Kilograms per square metre of its broadest face a part can be and still dent fully. */
        private const val HAIL_LIGHT = 60.0

        /** How far above a part another has to sit, in metres, to cover it. */
        private const val HAIL_COVER_ABOVE = 0.1

        /**
         * The furthest a contact point can sweep in one substep, in metres: less than a leg sticks
         * out below its engine.
         */
        private const val MAX_SUBSTEP_DISTANCE = 0.15

        /** Above eight, a tick costs more than the accuracy is worth. */
        private const val MAX_CONTACT_SUBSTEPS = 8

        /** Metres above the highest possible ground to stop subdividing. */
        private const val SUBSTEP_CEILING_METRES = 200.0

        /**
         * Metres above the ground directly beneath to stop subdividing. Wider than the contact
         * margin, since the test runs a tick before the fine steps matter.
         */
        private const val SUBSTEP_PROXIMITY_MARGIN = 120.0

        /**
         * Ticks a craft must stay still before it sleeps: two seconds, so a rocking lander settles
         * once and a craft creeping down a slope isn't frozen halfway.
         */
        private const val SLEEP_SETTLE_TICKS = 120

        /** Below this surface gravity, m/s², a craft also sleeps by [restingLightly]. */
        private const val LIGHT_GRAVITY = 1.0

        /** How far it may shift, m, over how many ticks, and how many in a row it may be off the ground. */
        private const val LIGHT_REST_REACH = 0.04
        private const val LIGHT_REST_TICKS = 300
        private const val LIGHT_REST_GAP = 30

        /**
         * Speed in m/s, of the hull or its turning ends, below which a floating craft is moored:
         * above the heave damping's leftover millimetres a second, below any visible drift.
         */
        private const val FLOATING_REST_SPEED = 0.02

        /** Significant wave height, in metres, above which floating craft heave with the sea. */
        private const val SEAWAY_HS = 0.3

        /**
         * How rough a sea a craft can sleep through past [ROUGH_SEA], in metres of significant height
         * per metre of contact radius.
         */
        private const val ROUGH_PER_METRE = 0.4

        /**
         * Significant wave height, in metres, any boat can sleep through: an ordinary day off a
         * coast.
         */
        private const val ROUGH_SEA = 3.0


        val launchSites = listOf(
            // The pads: a row of them east and west of the launch tower, on the coast. See
            // SolarSystem.PAD_LATITUDE.
            LaunchSite(
                id = "cape",
                displayName = "Cape Launch Complex",
                bodyId = SolarSystem.HOMEWORLD_ID,
                latitude = SolarSystem.PAD_LATITUDE,
                longitude = SolarSystem.PAD_LONGITUDE,
            ),
            // The airfield: the runway's west end, facing east toward the bay.
            capeSite("airfield", "Cape Airfield", 340.0, -400.0),
            // The harbour's berth, off its jetty in the bay beside the Cape.
            capeSite("harbour", "Cape Harbour", 2_700.0, 330.0),
            // For testing, over the deep: just west of the Great Arch, and upstream of the Chimneys
            // so the planet's turn carries a sub onto them as it sinks.
            offshoreSite("arch-sea", "Great Arch (test)", -2_635.0, 7_100.0),
            offshoreSite("chimneys-sea", "The Chimneys (test)", com.rm.apogee.core.terrain.Seabed.CHIMNEYS_EAST - 130.0, com.rm.apogee.core.terrain.Seabed.CHIMNEYS_NORTH),
            // Where Terra's seas run biggest: four metres on an ordinary day, past ten in a storm.
            LaunchSite(
                id = "roaring-sea",
                displayName = "The Roaring Sea",
                bodyId = SolarSystem.HOMEWORLD_ID,
                latitude = Math.toRadians(-17.2),
                longitude = Math.toRadians(-138.3),
            ),
        ) + com.rm.apogee.core.terrain.Worlds.SITES.map { LaunchSite(it.id, it.name, it.bodyId, it.latitude, it.longitude) }

        /**
         * Where a design launches from: the harbour for hulls, the airfield for planes, else the
         * pad.
         */
        fun launchSiteFor(design: CraftDesign, catalog: PartCatalog): LaunchSite {
            // A hull or ballast tanks: a boat or sub.
            val floats = design.parts.any {
                catalog[it.partId]?.let { p -> p.hasModule<com.rm.apogee.core.part.Buoyancy>() || p.hasModule<com.rm.apogee.core.part.Ballast>() } == true
            }
            // Built lying down with wings: a plane.
            val flies = design.orientation == com.rm.apogee.core.craft.CraftOrientation.HORIZONTAL && design.parts.any {
                catalog[it.partId]?.hasModule<com.rm.apogee.core.part.AeroSurface>() == true
            }
            return launchSites.first { it.id == if (floats) "harbour" else if (flies) "airfield" else "cape" }
        }

        /** A site at the Cape, [east] and [north] metres from the pad. */
        private fun offshoreSite(id: String, name: String, east: Double, north: Double): LaunchSite {
            val d = com.rm.apogee.core.terrain.Seabed.capeDirection(east, north)
            return LaunchSite(id, name, SolarSystem.HOMEWORLD_ID, SolarSystem.latitudeOf(d), SolarSystem.longitudeOf(d))
        }

        private fun capeSite(id: String, name: String, east: Double, north: Double): LaunchSite {
            val d = SolarSystem.capeDirection(east, north)
            return LaunchSite(id, name, SolarSystem.HOMEWORLD_ID, SolarSystem.latitudeOf(d), SolarSystem.longitudeOf(d))
        }

        fun default(catalog: PartCatalog) = World(SolarSystem.defaultSystem(), catalog)
    }
}
