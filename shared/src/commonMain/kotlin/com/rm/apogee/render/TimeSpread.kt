package com.rm.apogee.render

import com.rm.apogee.platform.format
import com.rm.apogee.platform.synchronized

/** Debug: a spread of times since the last [take], for the performance log. Takes any thread. */
class TimeSpread {
    private val lock = Any()
    private val nanos = LongArray(1_024)
    private var count = 0

    fun add(time: Long) = synchronized(lock) { nanos[count % nanos.size] = time; count++ }

    /** How many there were, and the middle, 95th, 99th and longest of the last 1024, in ms. Null for none. */
    fun take(): String? = synchronized(lock) {
        if (count == 0) return null
        val sorted = nanos.copyOf(minOf(count, nanos.size)).also { it.sort() }
        fun at(share: Double) = sorted[((sorted.size - 1) * share).toInt()] / 1e6
        val line = "%d p50 %.1f p95 %.1f p99 %.1f max %.1f ms".format(count, at(0.5), at(0.95), at(0.99), at(1.0))
        count = 0
        line
    }
}
