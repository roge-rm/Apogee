package com.rm.apogee.game

import com.rm.apogee.platform.AtomicLong
import com.rm.apogee.platform.synchronized

/**
 * Puts saves in order, so an older one that's slow to be written never replaces a newer one. Take
 * a [ticket] when a save is asked for, then [write] it from any thread. Files are told apart by
 * key, and only one is written at a time.
 */
class UniverseSaver {
    sealed interface Outcome {
        data object Saved : Outcome

        /** A newer save of the same file was written first, so this one was dropped. */
        data object Stale : Outcome

        /** It couldn't be written. [first] unless the last save of the file failed too. */
        class Failed(val cause: Throwable, val first: Boolean) : Outcome
    }

    /** Held for as long as a write takes. */
    private val lock = Any()
    private val tickets = AtomicLong(0L)
    private val latest = HashMap<String, Long>()
    private val failing = HashSet<String>()

    /** A place in the order. Doesn't wait for a write that's going on. */
    fun ticket(): Long = tickets.incrementAndGet()

    /** Runs [block] to write the file [key], unless a newer ticket got there first. [block] throws if it fails. */
    fun write(key: String, ticket: Long, block: () -> Unit): Outcome = synchronized(lock) {
        if (ticket <= (latest[key] ?: 0L)) {
            Outcome.Stale
        } else {
            latest[key] = ticket
            try {
                block()
                failing.remove(key)
                Outcome.Saved
            } catch (e: Throwable) {
                // Throwable, since a full browser storage throws one that isn't an Exception.
                Outcome.Failed(e, first = failing.add(key))
            }
        }
    }

    /** Runs [block] to delete the file [key], with any save of it still on its way dropped. */
    fun delete(key: String, block: () -> Unit) {
        synchronized(lock) {
            latest[key] = ticket()
            failing.remove(key)
            block()
        }
    }

    /** Runs [block] with nothing being written. */
    fun <R> read(block: () -> R): R = synchronized(lock) { block() }
}
