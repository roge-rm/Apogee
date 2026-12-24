package com.rm.apogee.core.career

import com.rm.apogee.core.fixed
import kotlinx.serialization.Serializable

/** The most a player has done at a world, least first. Sent by position, so the order stays. */
enum class Reached(val title: String) {
    PASSED("Passed by"),
    ORBITED("Orbited"),
    LANDED("Landed"),
    RETURNED("Returned from"),
}

/** What a personal best is measured in. */
enum class BestUnit { DISTANCE, SPEED, GENTLE_SPEED, TIME, MASS }

/** The personal bests a logbook keeps, by [id]. */
enum class Best(val id: String, val title: String, val unit: BestUnit, val lowerIsBetter: Boolean = false) {
    FARTHEST("farthest", "Farthest from Terra", BestUnit.DISTANCE),
    FASTEST("fastest", "Fastest flight", BestUnit.SPEED),
    LONGEST_FLIGHT("longest-flight", "Longest flight", BestUnit.TIME),
    GENTLEST("gentlest", "Gentlest landing", BestUnit.GENTLE_SPEED, lowerIsBetter = true),
    HEAVIEST("heaviest", "Heaviest landing off Terra", BestUnit.MASS),
    AIRCRAFT_HIGHEST("aircraft-highest", "Highest by aircraft", BestUnit.DISTANCE),
    AIRCRAFT_FASTEST("aircraft-fastest", "Fastest by aircraft", BestUnit.SPEED),
    AIRCRAFT_FARTHEST("aircraft-farthest", "Farthest by aircraft", BestUnit.DISTANCE),
    WHEELS("wheels", "Fastest on wheels", BestUnit.SPEED),
    WATER("water", "Fastest on water", BestUnit.SPEED),
    DEEPEST("deepest", "Deepest dive", BestUnit.DISTANCE),
    WALK("walk", "Longest walk", BestUnit.DISTANCE);

    fun beats(value: Double, held: Double): Boolean = if (lowerIsBetter) value < held else value > held

    /** [value] as the page and the notice write it. */
    fun text(value: Double): String = when (unit) {
        BestUnit.DISTANCE -> distanceText(value)
        BestUnit.SPEED -> if (value < 100.0) "${fixed(value, 1)} m/s" else "${fixed(value, 0)} m/s"
        BestUnit.GENTLE_SPEED -> "${fixed(value, 2)} m/s"
        BestUnit.TIME -> timeText(value)
        BestUnit.MASS -> "${fixed(value / 1000.0, 1)} t"
    }

    companion object {
        private fun distanceText(metres: Double): String = when {
            metres >= 1.0e9 -> "${fixed(metres / 1.0e9, 1)} Gm"
            metres >= 1.0e6 -> "${fixed(metres / 1.0e6, 1)} Mm"
            metres >= 1_000.0 -> "${fixed(metres / 1_000.0, 1)} km"
            else -> "${fixed(metres, 0)} m"
        }

        /** [seconds] as its two largest units, like "3 d 4 h". */
        fun timeText(seconds: Double): String {
            val total = seconds.toLong()
            return when {
                total >= DAY -> "${total / DAY} d ${total % DAY / 3_600} h"
                total >= 3_600 -> "${total / 3_600} h ${total % 3_600 / 60} min"
                total >= 60 -> "${total / 60} min ${total % 60} s"
                else -> "$total s"
            }
        }

        /** The universe's day at [time], counted from 1. */
        fun dayText(time: Double): String = "Day ${(time / DAY).toLong() + 1}"

        private const val DAY = 86_400L
    }
}

/** A best: [value] in metres, m/s, seconds or kg, the craft (or the walker), and when, universe time. */
@Serializable
data class BestEntry(val value: Double, val craft: String = "", val at: Double = -1.0)

/** A world reached: the most done there, and when it was first reached, universe time, or -1 for not known. */
@Serializable
data class WorldEntry(val most: Reached, val at: Double = -1.0)

/** A trip from Terra to other worlds and home: the ones landed on, in order, and how long it took in seconds. */
@Serializable
data class TripEntry(val seconds: Double, val worlds: List<String> = emptyList(), val craft: String = "", val at: Double = -1.0)

/**
 * One player's record in a universe, in free play or a career. Never changed in place. Places found
 * are kept by the world, see [com.rm.apogee.core.world.World.wondersFound].
 */
@Serializable
data class Logbook(
    val owner: String,
    /** By world id. */
    val worlds: Map<String, WorldEntry> = emptyMap(),
    /** By [Best.id]. */
    val bests: Map<String, BestEntry> = emptyMap(),
    /** Flights begun: taking off, until down on Terra again. */
    val flights: Int = 0,
    val longestTrip: TripEntry? = null,
    val fastestTrip: TripEntry? = null,
) {
    fun best(best: Best): BestEntry? = bests[best.id]
}

/**
 * A time that hasn't come yet. Leaving a warp bubble moves times back by days, so a real one can be
 * below 0, but never this far. NaN and infinity don't go in JSON.
 */
const val NOT_YET = -1.0e300

/** What earlier saves have for [NOT_YET]. */
private const val SAVED_NOT_YET = -1.0

private fun loaded(time: Double) = if (time == SAVED_NOT_YET) NOT_YET else time

/** [time] on a clock [shift] further on. A real one never lands on [SAVED_NOT_YET]. */
private fun moved(time: Double, shift: Double): Double {
    if (time == NOT_YET) return NOT_YET
    val at = time + shift
    return if (at == SAVED_NOT_YET) at + 1e-6 else at
}

/**
 * Where one crew member is on their way from Terra and back, whatever craft they're in. Kept by the
 * server and saved, by crew id. Universe seconds, or [NOT_YET]. It ends when they're down on
 * Terra again, or lost.
 */
@Serializable
class CrewTrip(
    /** When they last left the ground on Terra. [NOT_YET] as well for someone who didn't start there. */
    var leftGround: Double = NOT_YET,
    /** When they first passed into another world's pull since. */
    var leftTerra: Double = NOT_YET,
    /** Worlds they've landed on, each once, in order. */
    val worlds: MutableList<String> = ArrayList(),
    /** The world they last stood or sat still on, blank for not known. */
    var ground: String = "",
    /** Taken up by a craft, and not down since. */
    var up: Boolean = false,
) {
    init {
        leftGround = loaded(leftGround)
        leftTerra = loaded(leftTerra)
    }

    fun duplicate(): CrewTrip = CrewTrip(leftGround, leftTerra, ArrayList(worlds), ground, up)

    /** Moves its times by [shift], when they change clocks. */
    fun retime(shift: Double) {
        leftGround = moved(leftGround, shift)
        leftTerra = moved(leftTerra, shift)
    }
}

/**
 * What one craft is part way through, which its owner's bests are written from. Saved with the
 * craft. Metres and universe seconds, [NOT_YET] for a time that hasn't come.
 */
@Serializable
class TripLog(
    /** When this flight began. With craft docked together, the latest of theirs, so it's never too long. */
    var started: Double = NOT_YET,
    /** Whether it began on Terra. */
    var fromHome: Boolean = false,
    /** Off the ground since it last rested. */
    var airborne: Boolean = false,
    /** Its altitude when last on the ground, -1e9 for not seen there, and its highest since. */
    var groundAltitude: Double = NO_GROUND,
    var top: Double = 0.0,
    /** Distance through the air as an aircraft since taking off, and walked since climbing out. */
    var flown: Double = 0.0,
    var walked: Double = 0.0,
    /** Deepest since it was last at the surface. */
    var deepest: Double = 0.0,
    /** The hardest it has touched the ground since taking off, in m/s. */
    var hit: Double = 0.0,
    /** When it came down on water. */
    var wetAt: Double = NOT_YET,
    /** Bests this flight has already set or been told of, as bits by [Best.ordinal]. */
    var own: Int = 0,
    /** Bests beaten but still climbing, and ones waiting to be told, the same way. */
    var climbing: Int = 0,
    var untold: Int = 0,
    var toldAt: Double = NOT_YET,
    /** Asleep since the last look. */
    var parked: Boolean = false,
) {
    /** The best seen of each [Best] and not written down yet, NaN for none, and when it was seen. */
    @kotlinx.serialization.Transient
    internal val pending = DoubleArray(Best.entries.size) { Double.NaN }
    @kotlinx.serialization.Transient
    internal val pendingAt = DoubleArray(Best.entries.size)
    @kotlinx.serialization.Transient
    internal var lastSpeed = 0.0
    @kotlinx.serialization.Transient
    internal var lookedAt = NOT_YET

    init {
        started = loaded(started)
        wetAt = loaded(wetAt)
        toldAt = loaded(toldAt)
    }

    /** A copy for saving, or for a craft coming off this one, without what's half done. */
    fun duplicate(): TripLog = TripLog(
        started, fromHome, airborne, groundAltitude, top, flown, walked, deepest, hit, wetAt,
        own, climbing, untold, toldAt, parked,
    )

    /** Moves the times it keeps by [shift], when its craft changes clocks. */
    fun retime(shift: Double) {
        started = moved(started, shift)
        wetAt = moved(wetAt, shift)
        toldAt = moved(toldAt, shift)
        lookedAt = moved(lookedAt, shift)
        for (i in pendingAt.indices) pendingAt[i] += shift
    }

    companion object {
        const val NO_GROUND = -1.0e9
    }
}
