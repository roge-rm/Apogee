package com.rm.apogee.audio

import com.rm.apogee.core.career.Grade

/** What a success sound is for, the least first. The order is p0 of SUCCESS in recipes.h. */
enum class Success {
    LANDING, FEAT, SILVER, GOLD;

    companion object {
        /** For a feat of [grade], as the server words it: blank for an ungraded one. */
        fun feat(grade: String): Success = when (grade) {
            Grade.GOLD.title -> GOLD
            Grade.SILVER.title -> SILVER
            else -> FEAT
        }
    }
}

/**
 * Which success sound to play and when, so that several at once are one sound, the best of them.
 * Times are real seconds. Main thread only.
 */
class Successes {
    private var waiting: Success? = null
    private var playAt = 0.0
    private var played: Success? = null
    private var playedAt = Double.NEGATIVE_INFINITY

    fun earned(what: Success, now: Double) {
        val last = played
        // It was part of the one just heard.
        if (last != null && now - playedAt < TOGETHER && what <= last) return
        val held = waiting
        if (held == null) playAt = maxOf(now + GATHER, playedAt + RINGING)
        if (held == null || what > held) waiting = what
    }

    /** The one to play now, once each, or null. */
    fun next(now: Double): Success? {
        val what = waiting ?: return null
        if (now < playAt) return null
        waiting = null
        played = what
        playedAt = now
        return what
    }

    companion object {
        /** How long one waits for a better one to come with it, and how long the last has to ring out. */
        const val GATHER = 0.4
        const val RINGING = 2.5
        /** How long after one sounds another no better counts as the same moment. */
        const val TOGETHER = 6.0
    }
}
