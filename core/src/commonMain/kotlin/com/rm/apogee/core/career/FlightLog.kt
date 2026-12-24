package com.rm.apogee.core.career

import kotlinx.serialization.Serializable

/**
 * What one craft has done since it last left the ground, which career feats are read from. Saved
 * with the craft, so a restart doesn't lose a flight. Metres and kilograms; -1 means "not yet" for
 * a time.
 */
@Serializable
data class FlightLog(
    /** Mass at launch in kg, and part count at the last look. */
    var launchMass: Double = 0.0,
    var parts: Int = 0,
    /** A stage fired since the last look. Whether it dropped anything shows in the part count. */
    var stagePending: Boolean = false,
    var stagesDropped: Int = 0,
    /** The highest it has been above the ground, in metres. */
    var peak: Double = 0.0,
    /** Whether it left Terra's air, and orbited it, this flight. */
    var aboveAir: Boolean = false,
    var orbitedHome: Boolean = false,
    /** Worlds it has landed on this flight with crew. */
    var landedOn: MutableList<String> = ArrayList(),
    /** Distance flown, driven and sailed, in metres. */
    var flown: Double = 0.0,
    var driven: Double = 0.0,
    var sailed: Double = 0.0,
    /** Distance sailed on wind alone since an engine last ran, in metres. */
    var underSail: Double = 0.0,
    /** Distance towed on its winch line, in metres. */
    var towed: Double = 0.0,
    /**
     * Hovering by hand: the body-fixed spot held, when it started (-1 for not), and the furthest it
     * strayed, in metres.
     */
    var hoverSpot: com.rm.apogee.core.math.SerialVec3 = com.rm.apogee.core.math.Vec3(),
    var hoverSince: Double = -1.0,
    var hoverWorst: Double = 0.0,
    /**
     * Floating on gas: the height it started rising from with nothing running (NaN for not), and
     * the distance travelled aloft, in metres.
     */
    var floatFrom: Double = Double.NaN,
    var floated: Double = 0.0,
    /** Whether it was on a runway at the last look, and whether this flight started from one. */
    var onRunway: Boolean = false,
    var fromRunway: Boolean = false,
    /** Resting: its landing has been counted. Airborne: off the ground since it last rested. */
    var resting: Boolean = true,
    var airborne: Boolean = false,
    /**
     * Apoapsis in metres when it entered an atmosphere (or -1), and whether it has used an engine
     * since.
     */
    var airApoapsis: Double = -1.0,
    var airUnbound: Boolean = false,
    var airThrust: Boolean = false,
    /**
     * The world it's passing close to, its energy relative to that world's parent on the way in,
     * and any thrust since.
     */
    var flybyBody: String = "",
    var flybyEnergy: Double = 0.0,
    var flybyThrust: Boolean = false,
    /**
     * Propellant at the last look (on another world, the lowest it's had there), and whether it's
     * been topped up there since.
     */
    var propellant: Double = 0.0,
    var refuelledAway: Boolean = false,
    /** Universe time at the last look. */
    var lookedAt: Double = -1.0,
    /** When it came down on water at the end of a flight, universe time, or -1. */
    var wetAt: Double = -1.0,
    /**
     * Since it was last at the surface: the deepest it has been, in metres, and whether it settled
     * on the sea floor.
     */
    var deepest: Double = 0.0,
    var seafloor: Boolean = false,
    /**
     * For someone in a suit: the craft they stepped out of, by id, and any that has joined it or
     * come off it since. Empty if not known.
     */
    var stepped: List<Long> = emptyList(),
    /**
     * Craft it was one with, by id, until they've been [Program.APART_RANGE] from each other.
     * Meeting one of them again before then is no rendezvous.
     */
    var partedFrom: List<Long> = emptyList(),
    /** Distance driven faster than [Program.ROAD_FAST], and sailed over deep sea, in metres. */
    var drivenFast: Double = 0.0,
    var deepSailed: Double = 0.0,
    /** Everyone aboard while bad weather or a quake was hitting it, by crew id. */
    var hitCrew: List<Long> = emptyList(),
    /** Seconds flown in hail, and the strongest hurricane wind since it last touched down, in m/s. */
    var hailSeconds: Double = 0.0,
    var stormWind: Double = 0.0,
    /** Distance driven in a dust storm, in metres. */
    var dustDriven: Double = 0.0,
    /**
     * A quake it's standing through: the worst shaking in % of the world's gravity (0 for none, -1
     * once it has fallen or broken), when it last shook, and its parts and broken parts when it hit.
     */
    var quakeWorst: Double = 0.0,
    var quakeAt: Double = -1.0,
    var quakeParts: Int = 0,
    var quakeBroken: Int = 0,
    /** The highest tsunami passing under it, in metres, 0 for none, or -1 once it has capsized or lost someone to it. */
    var waveWorst: Double = 0.0,
    /** Which distances the feats asked for when it started. Below [RULES] is a log from before they got shorter. */
    var rules: Int = 0,
    /** Logs of other players' craft docked into this one, by owner, for when they undock. */
    var guests: MutableMap<String, FlightLog> = LinkedHashMap(),
) {
    /** A copy sharing nothing with this one. */
    fun duplicate(): FlightLog = copy(
        landedOn = ArrayList(landedOn), hoverSpot = hoverSpot.copy(),
        guests = guests.mapValuesTo(LinkedHashMap()) { it.value.duplicate() },
    )

    /** Whether a quake or a tsunami is still being counted. */
    val riding: Boolean get() = quakeWorst != 0.0 || waveWorst > 0.0

    /** Forgets who was aboard once nothing they went through is left to count. */
    fun clearHitCrew() {
        if (hailSeconds == 0.0 && stormWind == 0.0 && dustDriven == 0.0 && !riding) hitCrew = emptyList()
    }

    /** Forgets what the weather and quakes have done to it. */
    fun clearHits() {
        hitCrew = emptyList()
        hailSeconds = 0.0
        stormWind = 0.0
        dustDriven = 0.0
        quakeWorst = 0.0
        waveWorst = 0.0
    }

    /** Moves its times on by [shift] seconds, as its craft goes onto another clock. */
    fun retime(shift: Double) {
        if (lookedAt >= 0.0) lookedAt += shift
        if (hoverSince >= 0.0) hoverSince += shift
        if (wetAt >= 0.0) wetAt += shift
        if (quakeAt >= 0.0) quakeAt += shift
        for (guest in guests.values) guest.retime(shift)
    }

    /**
     * Brings a log from before the distances got shorter under the first medal of each, so none is
     * earned without going further. [home] is whether it's on Terra.
     */
    fun renew(home: Boolean) {
        if (rules < RULES) {
            driven = minOf(driven, KEPT * if (home) Program.ROAD_TRIP else Program.OFF_WORLD_DRIVE)
            flown = minOf(flown, KEPT * Program.LONG_HAUL)
            sailed = minOf(sailed, KEPT * Program.SEAWORTHY)
            underSail = minOf(underSail, KEPT * Program.UNDER_SAIL)
            floated = minOf(floated, KEPT * Program.LONG_FLOAT)
            rules = RULES
        }
        for (guest in guests.values) guest.renew(home)
    }

    /** Adds what [other], the log of a craft of the same owner that joined this one, has done. */
    fun merge(other: FlightLog) {
        for (body in other.landedOn) if (body !in landedOn) landedOn.add(body)
        aboveAir = aboveAir || other.aboveAir
        orbitedHome = orbitedHome || other.orbitedHome
        peak = maxOf(peak, other.peak)
    }

    /**
     * Starts a new flight, forgetting the last. [mass] is its mass now. Off another world it's
     * still on its way back, so with [fromHome] unset it keeps where it has landed.
     */
    fun relaunch(mass: Double, fromHome: Boolean) {
        launchMass = mass
        stagesDropped = 0
        peak = 0.0
        aboveAir = false
        orbitedHome = false
        if (fromHome) landedOn.clear()
        flown = 0.0
        driven = 0.0
        sailed = 0.0
        underSail = 0.0
        drivenFast = 0.0
        deepSailed = 0.0
        floated = 0.0
        clearHits()
        fromRunway = onRunway
        airApoapsis = -1.0
        airThrust = false
        flybyBody = ""
        refuelledAway = false
        for (guest in guests.values) guest.relaunch(mass, fromHome)
    }

    companion object {
        const val RULES = 1

        /** How much of a first medal's distance an older log keeps. */
        private const val KEPT = 0.9
    }
}
