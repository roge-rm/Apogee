package com.rm.apogee.core.career

import com.rm.apogee.core.concurrentMapOf
import com.rm.apogee.core.craft.CraftOrientation
import com.rm.apogee.core.craft.Vessel
import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.orbit.CelestialBody
import com.rm.apogee.core.orbit.SolarSystem
import com.rm.apogee.core.part.AeroSurface
import com.rm.apogee.core.part.LiftGas
import com.rm.apogee.core.part.Rotor
import com.rm.apogee.core.part.Wheel
import com.rm.apogee.core.world.World
import com.rm.apogee.core.world.WorldEvent
import com.rm.apogee.core.world.WorldSave
import com.rm.apogee.core.world.Wonders
import kotlin.math.sqrt

/**
 * Every player's [Logbook] in a world, written from what craft do.
 *
 * Craft are looked at a few times a second. A best is held on its craft until it has stopped
 * climbing for [SETTLED] seconds or the craft is down safely, so one lost on the way counts for
 * nothing it was still climbing through.
 */
class Logbooks {
    private val books = concurrentMapOf<String, Logbook>()

    val all: Collection<Logbook> get() = books.values

    /** Where each crew member is on a trip, by crew id. */
    private val trips = HashMap<Long, CrewTrip>()

    /** [owner]'s logbook, blank if nothing's in it. */
    fun of(owner: String): Logbook = books[owner] ?: Logbook(owner)

    /** [owner]'s logbook, or null if nothing's in it. The same object until something changes. */
    fun find(owner: String): Logbook? = books[owner]

    /** Crew member [crewId]'s trip so far, or null if they haven't been seen. */
    fun tripOf(crewId: Long): CrewTrip? = trips[crewId]

    private fun keeps(owner: String) = owner.isNotBlank() && owner != World.WORLD_OWNER

    fun restore(save: WorldSave) {
        books.clear()
        for (book in save.logbooks ?: filledFrom(save)) if (keeps(book.owner)) books[book.owner] = book
        trips.clear()
        for ((id, trip) in save.crewTrips ?: tripsFrom(save)) trips[id] = trip.duplicate()
    }

    /** Every trip under way, copied for a save. */
    fun savedTrips(): Map<Long, CrewTrip> = trips.mapValuesTo(LinkedHashMap()) { it.value.duplicate() }

    // --- watching --------------------------------------------------------------------

    /**
     * Looks at every craft. Only from the world's own steps, never a warp bubble's, so one in a
     * bubble is on its bubble's clock and the rest on the world's.
     */
    fun look(world: World) {
        for (vessel in world.vessels) {
            if (vessel.anchored) continue
            val had = vessel.trip
            // Asleep with its landing counted, nothing's happening, so what it holds goes in.
            if (had != null && vessel.dormant && !had.airborne) {
                if (!had.parked) {
                    had.parked = true
                    settle(world, vessel, had, world.clockOf(vessel), all = true)
                }
                continue
            }
            val suit = isSuit(vessel)
            if (!suit && world.isDebris(vessel)) continue
            val trip = had ?: begun(vessel)
            if (trip.parked) {
                trip.parked = false
                // Off again after a stop, so its bests can be told again. A trip isn't over yet.
                if (trip.started == NOT_YET) { trip.own = 0; trip.climbing = 0 }
            }
            look(world, vessel, trip, suit)
        }
    }

    /** A trip log for a craft without one, from its career log if it has that. */
    private fun begun(vessel: Vessel): TripLog = TripLog(
        airborne = vessel.log?.airborne ?: false,
    ).also { vessel.trip = it }

    private val scratch = Vec3()

    private fun look(world: World, vessel: Vessel, trip: TripLog, suit: Boolean) {
        val now = world.clockOf(vessel)
        val attractor = world.attractorFor(vessel)
        val position = vessel.body.position
        val altitude = attractor.altitudeOf(position)
        val home = attractor.id == SolarSystem.HOMEWORLD_ID
        // Over the ground low down, and over the world itself, not turning with it, high up. Between
        // the two the turning fades out, so the speed never jumps.
        val low = maxOf(if (attractor.atmosphere != null) attractor.atmosphereHeight else 0.0, (attractor.terrain?.maxElevation ?: 0.0) + NEAR_GROUND)
        attractor.surfaceVelocityAt(position, scratch).mulInPlace((2.0 - altitude / low).coerceIn(0.0, 1.0))
        val seen = scratch.subInPlace(vessel.body.linearVelocity).length
        // The slower of two looks, so one bad tick isn't a record.
        val speed = minOf(seen, trip.lastSpeed)
        trip.lastSpeed = seen
        // Never more than a second, so nothing adds up distance on rails.
        val dt = if (trip.lookedAt == NOT_YET) 0.0 else (now - trip.lookedAt).coerceIn(0.0, 1.0)
        trip.lookedAt = now
        val down = vessel.touchingGround || vessel.groundedSeconds > 0.0

        if (suit) {
            val walking = down && vessel.standingOn == null && !vessel.swimming && !world.onLadder(vessel)
            if (walking && speed > STANDING && speed < RUNNING) {
                trip.walked += speed * dt
                offer(trip, Best.WALK, trip.walked, now)
            }
            // On foot counts as down, on anything that isn't up in the air itself.
            val under = vessel.standingOn
            val standing = down && speed < RUNNING && !vessel.swimming && under?.trip?.airborne != true
            people(vessel, attractor, home, grounded = down || vessel.swimming, airborne = false, now)
            if (standing || (home && vessel.swimming && speed < RUNNING)) landed(world, vessel, attractor, home, now)
            settle(world, vessel, trip, now, all = false)
            return
        }

        val wet = vessel.afloat || (vessel.buoyed && !vessel.touchingGround)
        // Asleep isn't always down: a balloon or a platform can sleep in the air.
        val grounded = down || wet
        if (vessel.touchingGround || wet) trip.groundAltitude = altitude
        if (!grounded && !trip.airborne) {
            if (trip.groundAltitude == TripLog.NO_GROUND) { trip.airborne = true; trip.top = altitude }
            else if (altitude - trip.groundAltitude > Program.LIFTOFF) tookOff(vessel, trip, altitude, home, now)
        }
        people(vessel, attractor, home, grounded, trip.airborne, now)

        if (trip.airborne) {
            trip.top = maxOf(trip.top, altitude)
            if (attractor.id != world.system.rootId) offer(trip, Best.FASTEST, speed, now)
            if (!grounded && vessel.design.orientation == CraftOrientation.HORIZONTAL &&
                attractor.atmosphere != null && altitude < attractor.atmosphereHeight && flies(vessel)
            ) {
                trip.flown += speed * dt
                offer(trip, Best.AIRCRAFT_HIGHEST, altitude, now)
                // Not falling back from space.
                if (altitude < Program.HIGH) offer(trip, Best.AIRCRAFT_FASTEST, speed, now)
            }
        } else if (speed > Program.MOVING) {
            if (wet) offer(trip, Best.WATER, speed, now)
            else if (down && vessel.standingOn == null && wheeled(vessel) && upright(vessel)) offer(trip, Best.WHEELS, speed, now)
        }
        if (!home || trip.airborne) farthest(world, vessel, trip, attractor, home, altitude, now)
        if (!home && !grounded && clearOrbit(vessel, attractor)) reached(world, vessel.owner, attractor.id, Reached.ORBITED, world.dateFor(vessel, now))
        if (attractor.ocean != null && altitude < 0.0) dive(world, vessel, trip, now)
        else if (trip.deepest > 0.0) surfaced(trip, now)

        if (wet && trip.airborne) { if (trip.wetAt == NOT_YET) trip.wetAt = now } else trip.wetAt = NOT_YET
        val splashed = trip.wetAt != NOT_YET && now - trip.wetAt > Program.SPLASHDOWN
        if (trip.airborne && grounded && (seen < Program.REST || splashed)) cameDown(world, vessel, trip, attractor, home, down, altitude, now)
        else settle(world, vessel, trip, now, all = false)
    }

    /** Off the ground: a new flight, unless it's still on its way home from somewhere. */
    private fun tookOff(vessel: Vessel, trip: TripLog, altitude: Double, home: Boolean, now: Double) {
        trip.airborne = true
        trip.top = altitude
        trip.flown = 0.0
        trip.hit = 0.0
        // A run along the ground or water that ends in the air isn't driving or sailing.
        trip.pending[Best.WHEELS.ordinal] = Double.NaN
        trip.pending[Best.WATER.ordinal] = Double.NaN
        if (trip.started != NOT_YET) return
        trip.started = now
        trip.fromHome = home
        trip.own = 0
        trip.climbing = 0
        val book = of(vessel.owner)
        put(book.copy(flights = book.flights + 1))
    }

    /** Down and at rest with its controls working. */
    private fun cameDown(world: World, vessel: Vessel, trip: TripLog, attractor: CelestialBody, home: Boolean, ground: Boolean, altitude: Double, now: Double) {
        trip.airborne = false
        if (trip.flown > 0.0) offer(trip, Best.AIRCRAFT_FARTHEST, trip.flown, now)
        if (ground && trip.hit > 0.0 && trip.top - altitude >= FALL) offer(trip, Best.GENTLEST, trip.hit, now)
        if (!home) {
            if (ground) {
                reached(world, vessel.owner, attractor.id, Reached.LANDED, world.dateFor(vessel, now))
                offer(trip, Best.HEAVIEST, vessel.body.mass, now)
            }
        }
        if (ground || home) landed(world, vessel, attractor, home, now)
        // Back on Terra, or down anywhere if it never came from there.
        val over = trip.started != NOT_YET && (home || !trip.fromHome)
        if (over) {
            offer(trip, Best.LONGEST_FLIGHT, now - trip.started, now)
        }
        settle(world, vessel, trip, now, all = true)
        if (over) trip.started = NOT_YET
    }

    // --- the crew's trips ----------------------------------------------------------------

    /** Keeps up with everyone aboard [vessel]: where they last were on the ground, and leaving it. */
    private fun people(vessel: Vessel, attractor: CelestialBody, home: Boolean, grounded: Boolean, airborne: Boolean, now: Double) {
        for (seat in vessel.crew) for (id in seat) {
            val trip = trips.getOrPut(id) { CrewTrip() }
            if (grounded) {
                if (!trip.up) trip.ground = attractor.id
                // A bounce before getting anywhere, so they leave from here.
                else if (home && trip.leftGround != NOT_YET && trip.leftTerra == NOT_YET && trip.worlds.isEmpty()) trip.leftGround = now
            } else if (airborne && !trip.up) {
                trip.up = true
                if (home && trip.ground == attractor.id) {
                    trip.leftGround = now
                    trip.leftTerra = NOT_YET
                    trip.worlds.clear()
                }
            }
        }
    }

    /**
     * [vessel] is down safely, so everyone who came down in it has landed here. On Terra their trips
     * end, and go to each one's own player, once a landing however many of theirs are aboard.
     */
    private fun landed(world: World, vessel: Vessel, attractor: CelestialBody, home: Boolean, now: Double) {
        val date = world.dateFor(vessel, now)
        for (i in vessel.crew.indices) {
            // Whoever was in a failed part is about to be counted lost.
            if (vessel.crew[i].isEmpty() || vessel.isBroken(i)) continue
            for (id in vessel.crew[i]) {
                val trip = trips[id]?.takeIf { it.up } ?: continue
                val owner = world.crew[id]?.owner ?: continue
                trip.up = false
                trip.ground = attractor.id
                if (!home) {
                    if (attractor.id !in trip.worlds) trip.worlds.add(attractor.id)
                    reached(world, owner, attractor.id, Reached.LANDED, date)
                    continue
                }
                for (body in trip.worlds) reached(world, owner, body, Reached.RETURNED, date)
                if (trip.leftGround != NOT_YET && trip.worlds.isNotEmpty()) {
                    val done = TripEntry(now - trip.leftGround, trip.worlds.toList(), vessel.name, date)
                    tripDone(owner, done)
                    world.program?.toured(world, vessel, owner, world.crew[id]?.name ?: "", done, if (isSuit(vessel)) null else vessel.design)
                }
                trip.leftGround = NOT_YET
                trip.leftTerra = NOT_YET
                trip.worlds.clear()
            }
        }
    }

    /** Keeps [done] if it's [owner]'s longest or fastest. */
    private fun tripDone(owner: String, done: TripEntry) {
        val book = of(owner)
        val longest = book.longestTrip?.takeIf { it.seconds >= done.seconds } ?: done
        val fastest = book.fastestTrip?.takeIf { it.seconds <= done.seconds } ?: done
        if (longest !== book.longestTrip || fastest !== book.fastestTrip) put(book.copy(longestTrip = longest, fastestTrip = fastest))
    }

    /** [vessel] is taken away where its crew can walk home, maybe before it was looked at there. */
    fun recovered(world: World, vessel: Vessel) = landed(world, vessel, world.attractorFor(vessel), home = true, world.clockOf(vessel))

    /** Crew member [id] was lost, or is home without having come back. */
    fun forget(id: Long) { trips.remove(id) }

    /** Moves the times of everyone aboard [vessel] by [shift], when they change clocks. */
    fun retime(vessel: Vessel, shift: Double) {
        if (shift != 0.0) for (seat in vessel.crew) for (id in seat) trips[id]?.retime(shift)
    }

    // --- other bests ------------------------------------------------------------------------

    private fun farthest(world: World, vessel: Vessel, trip: TripLog, attractor: CelestialBody, home: Boolean, altitude: Double, now: Double) {
        val far = if (home) altitude else {
            // A system without Terra has nothing to be far from.
            val terra = world.system.bodies[SolarSystem.HOMEWORLD_ID] ?: return
            world.system.positionOf(attractor.id, now).addInPlace(vessel.body.position)
                .subInPlace(world.system.positionOf(terra.id, now)).length - terra.radius
        }
        offer(trip, Best.FARTHEST, far, now)
        // A probe that never turns back still gets it written down, a step at a time.
        val held = of(vessel.owner).best(Best.FARTHEST)
        if (held == null || far > held.value * FARTHER) write(world, vessel, trip, Best.FARTHEST, far, now)
    }

    private fun dive(world: World, vessel: Vessel, trip: TripLog, now: Double) {
        val depth = world.depthOf(vessel)
        if (depth > Program.DIVED) trip.deepest = maxOf(trip.deepest, depth)
        else if (depth < Program.SURFACED && trip.deepest > 0.0) surfaced(trip, now)
    }

    /** Back at the top, so the dive counts. */
    private fun surfaced(trip: TripLog, now: Double) {
        offer(trip, Best.DEEPEST, trip.deepest, now)
        trip.deepest = 0.0
    }

    /** [vessel] passed into [bodyId]'s pull at [at]. */
    fun crossed(world: World, vessel: Vessel, bodyId: String, at: Double) {
        if (bodyId == SolarSystem.HOMEWORLD_ID) return
        for (seat in vessel.crew) for (id in seat) trips[id]?.let { if (it.leftGround != NOT_YET && it.leftTerra == NOT_YET) it.leftTerra = at }
        if (isSuit(vessel) || world.isDebris(vessel)) return
        reached(world, vessel.owner, bodyId, Reached.PASSED, world.dateFor(vessel, at))
    }

    /** Crew member [who], in [suit], climbed aboard [into], so the walk is over. */
    fun boarded(world: World, who: Long, suit: Vessel, into: Vessel) {
        val shift = world.clockOf(into) - world.clockOf(suit)
        if (shift != 0.0) trips[who]?.retime(shift)
        val trip = suit.trip ?: return
        settle(world, suit, trip, world.clockOf(suit), all = true)
    }

    /** [vessel] is docking to a base that stands on its world, so it has landed there. */
    fun dockedDown(world: World, vessel: Vessel, base: Vessel) {
        val trip = vessel.trip ?: return
        if (!trip.airborne || isSuit(vessel)) return
        val attractor = world.attractorFor(vessel)
        cameDown(
            world, vessel, trip, attractor, attractor.id == SolarSystem.HOMEWORLD_ID, ground = !base.afloat,
            attractor.altitudeOf(vessel.body.position), world.clockOf(vessel),
        )
    }

    /** [absorbed] became part of [keeper]. [shift] takes its clock to the keeper's. */
    fun joined(keeper: Vessel, absorbed: Vessel, shift: Double) {
        val came = absorbed.trip ?: return
        came.retime(shift)
        val trip = keeper.trip ?: came.duplicate().also { keeper.trip = it }
        if (came.started > trip.started) { trip.started = came.started; trip.fromHome = came.fromHome }
        if (absorbed.owner == keeper.owner) trip.own = trip.own or came.own
        trip.airborne = trip.airborne || came.airborne
    }

    /** [piece] came off [vessel], so it's on the same flight. [undocked] if it was only joined to it. */
    fun cameOff(world: World, vessel: Vessel, piece: Vessel, undocked: Boolean) {
        val shift = world.clockOf(piece) - world.clockOf(vessel)
        retime(piece, shift)
        val trip = vessel.trip ?: return
        if (piece.trip != null || world.isDebris(piece)) return
        val own = trip.duplicate()
        own.retime(shift)
        own.untold = 0
        own.climbing = 0
        if (undocked) own.flown = 0.0
        if (piece.owner != vessel.owner && piece.owner.isNotBlank()) own.own = 0
        piece.trip = own
    }

    // --- writing down ------------------------------------------------------------------

    private fun put(book: Logbook) { if (keeps(book.owner)) books[book.owner] = book }

    /** Holds [value] on the craft if it's the best this flight has seen. */
    private fun offer(trip: TripLog, best: Best, value: Double, now: Double) {
        val held = trip.pending[best.ordinal]
        if (value > 0.0 && (held.isNaN() || best.beats(value, held))) {
            trip.pending[best.ordinal] = value
            trip.pendingAt[best.ordinal] = now
        }
    }

    /** Writes down what has stopped climbing, or with [all], everything held, and tells the player. */
    private fun settle(world: World, vessel: Vessel, trip: TripLog, now: Double, all: Boolean) {
        for (i in trip.pending.indices) {
            val value = trip.pending[i]
            if (value.isNaN() || (!all && now - trip.pendingAt[i] < SETTLED)) continue
            trip.pending[i] = Double.NaN
            write(world, vessel, trip, Best.entries[i], value, now)
            if (trip.climbing and (1 shl i) != 0) {
                trip.climbing = trip.climbing and (1 shl i).inv()
                trip.untold = trip.untold or (1 shl i)
            }
        }
        if (trip.untold != 0 && (all || trip.toldAt == NOT_YET || now - trip.toldAt >= TELL_EVERY)) tell(world, vessel, trip, now)
    }

    /**
     * Puts [value] in the owner's logbook if it beats what's there. It's told once a flight, and
     * only when it clearly beats one from an earlier flight.
     */
    private fun write(world: World, vessel: Vessel, trip: TripLog, best: Best, value: Double, now: Double) {
        val book = of(vessel.owner)
        val held = book.best(best)
        if (held != null && !best.beats(value, held.value)) return
        val bit = 1 shl best.ordinal
        if (held == null) trip.own = trip.own or bit
        else if (trip.own and bit == 0 && best.beats(value, held.value * (if (best.lowerIsBetter) 1.0 - CLEARLY else 1.0 + CLEARLY))) {
            trip.own = trip.own or bit
            trip.climbing = trip.climbing or bit
        }
        put(book.copy(bests = book.bests + (best.id to BestEntry(value, vessel.name, world.dateFor(vessel, now)))))
    }

    private fun tell(world: World, vessel: Vessel, trip: TripLog, now: Double) {
        val told = Best.entries.filter { trip.untold and (1 shl it.ordinal) != 0 }
        trip.untold = 0
        trip.toldAt = now
        val book = of(vessel.owner)
        val first = told.first()
        val text = if (told.size == 1) "${first.title}, ${book.best(first)?.let { first.text(it.value) }}"
        else told.take(TOLD_AT_ONCE).joinToString(", ") { it.title } + if (told.size > TOLD_AT_ONCE) " and ${told.size - TOLD_AT_ONCE} more" else ""
        world.raise(WorldEvent.Noted(vessel.owner, if (told.size == 1) "New best" else "New bests", text))
    }

    /** [owner] has been to [bodyId] as [how] says. */
    private fun reached(world: World, owner: String, bodyId: String, how: Reached, at: Double) {
        if (!keeps(owner)) return
        val book = of(owner)
        val had = book.worlds[bodyId]
        if (had != null && had.most >= how) return
        put(book.copy(worlds = book.worlds + (bodyId to WorldEntry(how, had?.at ?: at))))
        val name = world.system.bodies[bodyId]?.displayName ?: bodyId
        // A career tells of orbits and landings itself.
        if (had == null && (how == Reached.PASSED || world.program == null)) world.raise(WorldEvent.Noted(owner, name, "First time here"))
        else if (how == Reached.LANDED && world.program == null) world.raise(WorldEvent.Noted(owner, name, "First landing"))
    }

    // --- what a craft is ---------------------------------------------------------------

    private fun isSuit(vessel: Vessel) = vessel.defs.size == 1 && vessel.defs[0].id == World.SUIT_PART

    private fun wheeled(vessel: Vessel) = vessel.defs.any { it.hasModule<Wheel>() }

    private fun flies(vessel: Vessel) = vessel.defs.any { it.hasModule<AeroSurface>() || it.hasModule<Rotor>() || it.hasModule<LiftGas>() }

    private fun upright(vessel: Vessel): Boolean =
        (vessel.body.orientation.rotate(vessel.design.orientation.up, scratch) dot vessel.body.position) > Program.UPRIGHT * vessel.body.position.length

    /** Whether [vessel]'s orbit stays above the air and the highest ground. */
    private fun clearOrbit(vessel: Vessel, attractor: CelestialBody): Boolean {
        val mu = attractor.gravitationalParameter
        val r = vessel.body.position
        val v = vessel.body.linearVelocity
        val energy = v.lengthSq / 2.0 - mu / r.length
        if (energy >= 0.0) return false
        val hx = r.y * v.z - r.z * v.y
        val hy = r.z * v.x - r.x * v.z
        val hz = r.x * v.y - r.y * v.x
        val e = sqrt(maxOf(0.0, 1.0 + 2.0 * energy * (hx * hx + hy * hy + hz * hz) / (mu * mu)))
        val clearance = maxOf(if (attractor.atmosphere != null) attractor.atmosphereHeight else 0.0, attractor.terrain?.maxElevation ?: 0.0)
        return -mu / (2.0 * energy) * (1.0 - e) > attractor.radius + clearance
    }

    // --- older saves -------------------------------------------------------------------

    /**
     * Logbooks for a save from before there were any, from its careers' visits and world firsts, the
     * places found, and what's been surveyed if only one player has been there to do it.
     */
    private fun filledFrom(save: WorldSave): List<Logbook> {
        val worlds = LinkedHashMap<String, LinkedHashMap<String, WorldEntry>>()
        fun add(owner: String, body: String, how: Reached, at: Double = -1.0) {
            if (!keeps(owner) || body == SolarSystem.HOMEWORLD_ID) return
            val book = worlds.getOrPut(owner) { LinkedHashMap() }
            val had = book[body]
            val first = when {
                had == null || had.at < 0.0 -> at
                at < 0.0 -> had.at
                else -> minOf(had.at, at)
            }
            book[body] = WorldEntry(if (had != null && had.most > how) had.most else how, first)
        }
        for (career in save.careers) for (visit in career.visits) {
            val (body, how) = visit.split(":").takeIf { it.size == 2 } ?: continue
            val most = when (how) {
                Visit.ORBIT.id -> Reached.ORBITED
                Visit.LAND.id -> Reached.LANDED
                Visit.RETURN.id -> Reached.RETURNED
                else -> continue
            }
            add(career.owner, body, most, save.firsts.firstOrNull { it.bodyId == body && it.visit == how && it.owner == career.owner }?.time ?: -1.0)
        }
        for ((owner, places) in save.wondersFound) for (place in places) Wonders.byId(place)?.let { add(owner, it.bodyId, Reached.PASSED) }
        val players = LinkedHashSet<String>()
        save.careers.mapTo(players) { it.owner }
        save.crew.mapTo(players) { it.owner }
        players.addAll(save.lastFlown.keys)
        players.addAll(save.wondersFound.keys)
        if (save.formatVersion >= 2) save.vessels.mapTo(players) { it.owner }
        // It takes an orbit to survey one, but the save doesn't say whose.
        players.filter { keeps(it) }.singleOrNull()?.let { only -> for (body in save.surveyed) add(only, body, Reached.ORBITED) }
        return worlds.map { (owner, reached) -> Logbook(owner, worlds = reached) }
    }

    /** Trips for a save from before there were any: in a career, everyone aboard has been where their craft landed. */
    private fun tripsFrom(save: WorldSave): Map<Long, CrewTrip> {
        val found = LinkedHashMap<Long, CrewTrip>()
        for (vessel in save.vessels) {
            val log = vessel.log ?: continue
            for (seat in vessel.crew) for (id in seat) found[id] = CrewTrip(worlds = ArrayList(log.landedOn), up = log.airborne)
        }
        return found
    }

    companion object {
        /** How far a craft has to come down for its landing to count as one, in metres. */
        const val FALL = 100.0

        /** Clear of the highest ground by this much, in metres, speed starts to lose the world's turning. */
        private const val NEAR_GROUND = 10_000.0

        /** How long a value has to go without climbing to be written down, in seconds. */
        private const val SETTLED = 10.0

        /** At least this long between lines to the player, in seconds, and how many bests one names. */
        private const val TELL_EVERY = 30.0
        private const val TOLD_AT_ONCE = 2

        /** By what share a best has to be beaten to be told. */
        private const val CLEARLY = 0.01

        /** How much farther than the last one a craft still going out writes down its distance. */
        private const val FARTHER = 1.05

        /** On foot: faster than the first is moving, and faster than the second is falling or sliding, in m/s. */
        private const val STANDING = 0.2
        private const val RUNNING = 4.0
    }
}
