package com.rm.apogee.render

import com.rm.apogee.core.math.Quat
import com.rm.apogee.core.math.Vec3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FrameTimingTest {
    private val ms = 1_000_000L

    /** Runs builds of [lengths] ms and returns when each started. Waking is [late] after it's due. */
    private fun starts(lengths: List<Long>, drawn: Long = 0L, late: Long = 0L): List<Long> {
        val schedule = FrameSchedule()
        val out = ArrayList<Long>()
        var at = 1_000 * ms
        for (length in lengths) {
            out += at
            at = schedule.next(at, at + length * ms, drawn) + late
        }
        return out
    }

    @Test
    fun `frames start on a steady beat whatever a build takes`() {
        val starts = starts(List(200) { 2L + it % 4 })
        for ((a, b) in starts.zipWithNext()) assertEquals(FrameSchedule.LEAST, b - a)
    }

    @Test
    fun `waking late doesn't add up`() {
        val starts = starts(List(200) { 3L }, late = ms)
        // The first starts on time and the rest a millisecond late.
        assertEquals(FrameSchedule.LEAST * 199 + ms, starts.last() - starts.first())
    }

    @Test
    fun `a missed beat is skipped, with no burst after it`() {
        val starts = starts(List(20) { 3L } + 40L + List(20) { 3L })
        val gaps = starts.zipWithNext { a, b -> b - a }
        assertEquals("the beats it missed", FrameSchedule.LEAST * 3, gaps[20])
        for ((i, gap) in gaps.withIndex()) if (i != 20) assertEquals(FrameSchedule.LEAST, gap)
    }

    @Test
    fun `slow builds take no more of the processor than resting after each did`() {
        for (length in listOf(8L, 10L, 14L, 30L)) {
            val starts = starts(List(400) { length })
            val apart = (starts.last() - starts[300]) / 99.0 / ms
            assertTrue("$length ms builds every $apart", apart >= minOf(3.0 * length, length + 16.0) - 0.01)
        }
        val slowDisplay = starts(List(400) { 6L }, drawn = 40 * ms)
        assertEquals(22.0, (slowDisplay.last() - slowDisplay[300]) / 99.0 / ms, 0.01)
    }

    private fun frame(at: Long, run: Long = 1L, camera: Vec3 = Vec3(6.0e5, 0.0, 0.0), time: Double = at / 1e9, radius: Double = 6.0e5) =
        RenderFrame(0, at, camera, Quat.identity(), 1.0, emptyList(), blendRun = run, world = WorldView(
            radius = radius, atmosphereHeight = 0.0, atmosphereScaleHeight = 1.0, sunDirection = Vec3(1.0, 0.0, 0.0),
            homeDirection = Vec3(1.0, 0.0, 0.0), cameraAltitude = 0.0, bodyRotation = Quat.identity(), maxElevation = 0.0, time = time,
        ))

    /**
     * Draws at [hertz] for [seconds], with frames built every [LEAST][FrameSchedule.LEAST] that take
     * [build] and a stall of [stall] ns at one second. Gives the time now and the moment shown, each draw.
     */
    private fun play(hertz: Int, seconds: Double, build: (Int) -> Long, wake: (Int) -> Long = { 0L }, stall: Long = 0L): List<Pair<Long, Long>> {
        val bus = FrameBus()
        val playback = FramePlayback()
        val out = ArrayList<Pair<Long, Long>>()
        val start = 1_000 * ms
        var built = 0
        var starts = start
        var ready = starts + build(0)
        var draw = 0
        while (true) {
            val beat = start + draw * 1_000_000_000L / hertz
            if (beat - start > seconds * 1e9) return out
            val now = beat + wake(draw)
            while (ready <= now) {
                bus.publish(frame(starts), ready)
                built++
                starts += FrameSchedule.LEAST
                if (stall > 0 && starts - start in 1_000 * ms until 1_017 * ms) starts += stall
                ready = starts + build(built)
            }
            draw++
            val pair = playback.pick(bus.latest(), now) ?: continue
            bus.drawn(pair)
            val previous = pair.previous ?: continue
            out += now to (previous.timestampNanos + (playback.alpha * (pair.latest.timestampNanos - previous.timestampNanos)).toLong())
        }
    }

    @Test
    fun `motion is even at every display rate`() {
        for (hertz in listOf(60, 90, 120)) {
            val shown = play(hertz, 6.0, build = { (3 + it % 3) * ms }, wake = { (it * 7 % 5) * ms / 5 })
            val step = 1e9 / hertz
            val steps = shown.filter { it.first > 3_000 * ms }.zipWithNext { a, b -> (b.second - a.second).toDouble() }
            assertTrue("$hertz Hz: ${steps.minOf { it / step }} to ${steps.maxOf { it / step }}", steps.all { it in step * 0.8..step * 1.2 })
        }
    }

    @Test
    fun `alpha runs the whole way from one frame to the next`() {
        for ((hertz, parts) in listOf(60 to 1, 90 to 1, 120 to 2)) {
            val shown = play(hertz, 6.0, build = { 4 * ms }).filter { it.first > 3_000 * ms }
            // Within a frame's interval, evenly: 120 Hz lands on two moments an interval apart by half.
            val phases = shown.map { (it.second - 1_000 * ms) % FrameSchedule.LEAST / FrameSchedule.LEAST.toDouble() }
            if (hertz == 90) assertTrue(phases.min() < 0.35 && phases.max() > 0.65)
            val steps = shown.zipWithNext { a, b -> (b.second - a.second) / FrameSchedule.LEAST.toDouble() }
            if (hertz != 90) for (s in steps) assertEquals("$hertz Hz", 1.0 / parts, s, 0.06)
        }
        assertEquals(0.0, FramePlayback.between(100, 200, 90), 0.0)
        assertEquals(0.25, FramePlayback.between(100, 200, 125), 0.0)
        assertEquals(1.0, FramePlayback.between(100, 200, 260), 0.0)
        assertEquals("no time between them", 1.0, FramePlayback.between(100, 100, 100), 0.0)
    }

    @Test
    fun `it's drawn an interval and a build behind`() {
        for (hertz in listOf(60, 90, 120)) {
            val shown = play(hertz, 8.0, build = { 4 * ms })
            val behind = (shown.last().first - shown.last().second) / 1e6
            assertEquals("$hertz Hz", 20.7, behind, 1.5)
        }
    }

    @Test
    fun `a stall holds the last frame and then carries on from the right time`() {
        val shown = play(120, 6.0, build = { 4 * ms }, stall = 80 * ms)
        for ((a, b) in shown.zipWithNext()) assertTrue("never goes back", b.second >= a.second)
        assertTrue("held", shown.zipWithNext().any { (a, b) -> a.second == b.second })
        val after = shown.filter { it.first > 1_000 * ms + 1_400 * ms }
        for ((now, at) in after) assertTrue("caught up: ${(now - at) / 1e6} ms", now - at < 28 * ms)
    }

    @Test
    fun `cuts, jumps and other worlds aren't blended`() {
        val a = frame(1_000 * ms)
        val next = 1_017 * ms
        assertTrue(FramePlayback.blends(a, frame(next, camera = Vec3(6.0e5, 40.0, 0.0))))
        assertFalse("another run", FramePlayback.blends(a, frame(next, run = 2L)))
        assertFalse("unmarked", FramePlayback.blends(frame(1_000 * ms, run = 0L), frame(next, run = 0L)))
        assertFalse("another world", FramePlayback.blends(a, frame(next, radius = 2.0e5)))
        assertFalse("a jump, or high warp", FramePlayback.blends(a, frame(next, camera = Vec3(6.0e5, 2_000.0, 0.0))))
        assertFalse("rewound", FramePlayback.blends(a, frame(next, time = 0.5)))
    }

    @Test
    fun `an unmarked frame is drawn the moment it's out`() {
        val bus = FrameBus()
        val playback = FramePlayback()
        for (k in 1..5L) {
            val latest = frame(k * 16 * ms, run = 0L)
            bus.publish(latest, k * 16 * ms)
            assertTrue(playback.pick(bus.latest(), k * 16 * ms)!!.latest === latest)
            assertEquals(1.0, playback.alpha, 0.0)
        }
    }
}
