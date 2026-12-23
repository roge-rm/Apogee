package com.rm.apogee.input

/** A key that does one thing on a tap and another once it's held. The host says when it goes down and up. */
class HeldKey {
    private var down = false
    private var used = false
    private var since = 0L

    /** Down at [nanos]. True if it wasn't already, since a held key repeats. */
    fun press(nanos: Long): Boolean {
        if (down) return false
        down = true
        used = false
        since = nanos
        return true
    }

    /** Looked at each frame: true once, when it's been down long enough. */
    fun held(nanos: Long): Boolean {
        if (!down || used || nanos - since < PadInput.HOLD_NANOS) return false
        used = true
        return true
    }

    /** Up. True if it was a tap. */
    fun release(): Boolean {
        val tap = down && !used
        down = false
        return tap
    }

    /** This press has done its work, so letting go isn't a tap. */
    fun used() { used = true }

    /** Let go without a tap, when its key-up won't come. */
    fun clear() { down = false }
}
