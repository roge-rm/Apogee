package com.rm.apogee.render

import com.rm.apogee.platform.System
import kotlin.math.abs

/**
 * When each frame is built: on a steady beat, whatever a build takes. Nanoseconds throughout.
 *
 * The beat is [LEAST] apart, and longer where builds are slow or the display can't keep up, so
 * building never takes a bigger share of a slow device than a [REST] after each build would. A
 * build that runs past its beat skips the ones it missed. For the thread that builds.
 */
class FrameSchedule {
    /** A usual build's length. It moves a little each build, so one slow one hardly shifts it. */
    private var work = FIRST_WORK
    private var due = 0L

    /** How far apart frames are built now. */
    var interval = LEAST
        private set

    /**
     * When to start the next build, after one from [started] to [ended], with the display drawing
     * every [drawn], 0 if it isn't known.
     */
    fun next(started: Long, ended: Long, drawn: Long): Long {
        if (due == 0L) due = started
        work += (ended - started - work).coerceIn(-WORK_STEP, WORK_STEP)
        interval = maxOf(LEAST, if (drawn > SLOW_DRAW) work + REST else minOf(work * 3, work + REST))
        due += interval
        val short = ended + BREATHER - due
        if (short > 0) due += (short + interval - 1) / interval * interval
        return due
    }

    companion object {
        /** 60 a second. A faster display blends between them. */
        const val LEAST = 16_666_667L
        const val REST = 16_000_000L
        /** The least wait between two builds, so a browser's one thread gets to draw. */
        const val BREATHER = 2_000_000L
        /** Drawing slower than 40 a second. */
        const val SLOW_DRAW = 25_000_000L
        private const val FIRST_WORK = 4_000_000L
        private const val WORK_STEP = 200_000L
    }
}

/** How long to wait for [due], in whole milliseconds, rounded up. */
fun waitMillis(due: Long, now: Long = System.nanoTime()): Long = ((due - now + 999_999L) / 1_000_000L).coerceAtLeast(1L)

/**
 * Which two frames to draw between, and how far from one to the other. It shows the moment about
 * one frame's interval and one build ago, the least that has the next frame there in time. GL
 * thread only, nanoseconds throughout.
 */
class FramePlayback {
    /** This draw's time, with the jitter of when the thread woke taken out. */
    private var clock = 0L
    private var lastNow = 0L
    private var period = 0L
    private var shown = Long.MIN_VALUE
    private var delay = FIRST_DELAY
    private var pair: FrameBus.Pair? = null

    /** How far to draw from the previous frame (0) to the latest (1). */
    var alpha = 1.0
        private set

    /** Whether the two frames blend. If not, the latest is drawn as it is. */
    var blending = false
        private set

    /** The time between draws, eased. 0 until there have been two. */
    val drawInterval: Long get() = period

    /** How far behind the present the picture is. */
    val behind: Long get() = delay

    /** The frames to draw at [now], given the [newest] two. */
    fun pick(newest: FrameBus.Pair?, now: Long): FrameBus.Pair? {
        tick(now)
        val held = pair
        if (newest == null) { pair = null; return null }
        val before = newest.previous
        if (newest.latestSequence != held?.latestSequence && before != null && newest.latest.blendRun != 0L) {
            // The last frame has to last until this one's here.
            val needed = newest.publishedNanos - before.timestampNanos
            if (needed in 0..LONGEST_DELAY) delay += (needed - delay).coerceIn(-DELAY_FALL, DELAY_RISE)
        }
        shown = maxOf(shown, clock - delay)
        // A frame that came early waits for the one before it to have its time.
        val early = held != null && before != null && held.latest === before && newest.latest.blendRun != 0L &&
            shown < before.timestampNanos
        val chosen = if (early) held!! else newest
        pair = chosen
        blending = chosen.previous?.let { blends(it, chosen.latest) } ?: false
        alpha = if (blending) between(chosen.previous!!.timestampNanos, chosen.latest.timestampNanos, shown) else 1.0
        return chosen
    }

    private fun tick(now: Long) {
        if (lastNow == 0L) { lastNow = now; clock = now; return }
        val passed = now - lastNow
        lastNow = now
        period = if (period == 0L) passed else period + (passed - period).coerceIn(-period / 20 - 1, period / 20 + 1)
        clock += period
        val off = now - clock
        // A dropped frame, or a new display rate: start again from now.
        if (abs(off) > period / 2) clock = now else clock += off / 10
    }

    companion object {
        private const val FIRST_DELAY = 22_000_000L
        private const val LONGEST_DELAY = 120_000_000L
        /** It grows quickly when frames come late and shrinks slowly, so one frame in twenty is late. */
        private const val DELAY_RISE = 1_000_000L
        private const val DELAY_FALL = 50_000L

        /** How far [at] is from [from] (0) to [to] (1). */
        fun between(from: Long, to: Long, at: Long): Double =
            if (to <= from) 1.0 else ((at - from).toDouble() / (to - from)).coerceIn(0.0, 1.0)

        /** How far a straight line between two frames may cut inside the curve really flown, in metres. */
        private const val CHORD = 0.01

        /** How far time can slip back between two frames of one flight, in seconds. */
        private const val TIME_SLIP = 0.1

        /**
         * Whether [latest] carries on from [previous]: the same run of frames, round the same
         * world, with no jump back in time. Under high warp, or across a jump, the camera goes so
         * far that a straight line would dip into the ground, so those don't blend.
         */
        fun blends(previous: RenderFrame, latest: RenderFrame): Boolean {
            if (latest.blendRun == 0L || previous.blendRun != latest.blendRun) return false
            val before = previous.world; val now = latest.world
            if (before == null || now == null) return before == null && now == null
            if (before.radius != now.radius || now.time < before.time - TIME_SLIP) return false
            val step = previous.cameraPosition.distanceTo(latest.cameraPosition)
            return step * step <= 8.0 * CHORD * latest.cameraPosition.length
        }
    }
}
