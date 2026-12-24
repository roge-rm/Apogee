package com.rm.apogee.game

import kotlin.coroutines.ContinuationInterceptor
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.yield

/**
 * Background building on a page's one thread: jobs wait here and [run] gives them a few
 * milliseconds a frame. A long job calls [pauseIfDue] between pieces and goes on next frame. Jobs
 * for the [ground] go ahead of the [rest]. One thread only.
 *
 * @param clock the time now, in ns.
 * @param onWaiting called when a job's added.
 */
class SliceQueue(private val clock: () -> Long, private val onWaiting: () -> Unit = {}) {

    /** Where a job waits. A dispatcher, so it's launched on like any pool of threads. */
    inner class Lane : CoroutineDispatcher() {
        internal val waiting = ArrayDeque<Runnable>()
        internal val queue: SliceQueue get() = this@SliceQueue

        override fun dispatch(context: CoroutineContext, block: Runnable) {
            waiting.addLast(block)
            onWaiting()
        }
    }

    /** The ground near the craft. */
    val ground = Lane()

    /** The sea, the sky and everything else. */
    val rest = Lane()

    val isEmpty: Boolean get() = ground.waiting.isEmpty() && rest.waiting.isEmpty()

    private var until = 0L
    private var started = 0L
    private var running = false
    private var worked = 0L

    /** Whether the job running now should stop until next frame. */
    val timeIsUp: Boolean get() = running && clock() >= until

    /** Time spent running jobs, in ns, for a job to time itself by its own work. */
    val workNanos: Long get() = worked + if (running) clock() - started else 0L

    /**
     * Runs waiting jobs for about [budgetNanos]. The ground gets up to [GROUND_SHARE] of it, and
     * whatever the rest doesn't need.
     */
    fun run(budgetNanos: Long) {
        if (running || isEmpty) return
        started = clock()
        running = true
        val end = started + budgetNanos
        val groundEnd = started + (budgetNanos * GROUND_SHARE).toLong()
        try {
            while (!isEmpty) {
                val now = clock()
                if (now >= end) break
                val restWaits = rest.waiting.isNotEmpty()
                val groundFirst = ground.waiting.isNotEmpty() && (!restWaits || now < groundEnd)
                until = if (groundFirst && restWaits) groundEnd else end
                (if (groundFirst) ground else rest).waiting.removeFirst().run()
            }
        } finally {
            worked += clock() - started
            running = false
        }
    }

    private companion object {
        const val GROUND_SHARE = 0.6
    }
}

/** The queue this job is being run in slices by, or null on a thread of its own. */
internal suspend fun sliceQueue(): SliceQueue? =
    (currentCoroutineContext()[ContinuationInterceptor] as? SliceQueue.Lane)?.queue

/** Stops until next frame if this frame's time is up. Does nothing with null. */
internal suspend inline fun SliceQueue?.pauseIfDue() {
    if (this != null && timeIsUp) yield()
}
