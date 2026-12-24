package com.rm.apogee.game

/**
 * Whether the world's clock is stopped for the player, going by what was asked for, since a
 * snapshot is always a little behind. One thread only.
 */
class WarpHold {
    private var paused = false
    private var held = false

    /** The player asked for [rate], which goes ahead of any hold. */
    fun asked(rate: Double) {
        paused = rate <= 0.0
        held = false
    }

    /** True if the clock should be stopped now. */
    fun hold(): Boolean {
        if (paused || held) return false
        held = true
        return true
    }

    /** True if the clock should be started again. */
    fun release(): Boolean = held.also { held = false }
}
