package com.rm.apogee.game

import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.orbit.SolarSystem
import com.rm.apogee.render.QualityTier
import com.rm.apogee.render.ScatterSource
import com.rm.apogee.render.TerrainSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Test

/** A frame still being built as a game ends mustn't start its background work again. */
class StreamerStopTest {
    private val terra = SolarSystem.defaultSystem().bodies.values.first { it.terrain?.scatter != null && it.ocean != null }
    private val at = Vec3(terra.radius + 10.0, 0.0, 0.0)

    private fun check(follow: (CoroutineScope) -> Unit, stop: () -> Unit) = runBlocking {
        val job = Job()
        val scope = CoroutineScope(Dispatchers.Default + job)
        try {
            follow(scope)
            assertEquals("working", true, job.children.any())
            stop()
            withTimeout(5_000) { while (job.children.any()) delay(5) }
            follow(scope)
            assertEquals("started again", 0, job.children.count())
        } finally { scope.cancel() }
    }

    @Test
    fun `scatter stays stopped`() {
        val streamer = ScatterStreamer(ScatterSource(), QualityTier.LOW)
        check({ streamer.follow(terra, at, 10.0, emptySet(), 0, it) }, streamer::stop)
    }

    @Test
    fun `terrain stays stopped`() {
        val builder = TerrainBuilder(TerrainSource(), QualityTier.LOW)
        check({ builder.followCraft(terra, at, 10.0, it) }, builder::stop)
    }
}
