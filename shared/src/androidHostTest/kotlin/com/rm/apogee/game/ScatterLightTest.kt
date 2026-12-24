package com.rm.apogee.game

import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.orbit.SolarSystem
import com.rm.apogee.render.QualityTier
import com.rm.apogee.render.ScatterDraw
import com.rm.apogee.render.ScatterSource
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

/** What scatter's light depends on: a right-handed basis, and the slope under each piece. */
class ScatterLightTest {
    private fun axis(b: FloatArray, k: Int) = Vec3(b[k].toDouble(), b[k + 1].toDouble(), b[k + 2].toDouble())

    @Test fun `every world's scatter is lit from the sun's side and knows its slope`() = runBlocking {
        for (world in listOf("terra", "luna", "rubra", "fornax")) {
            val body = SolarSystem.defaultSystem().body(world)
            val terrain = body.terrain!!
            val source = ScatterSource()
            val streamer = ScatterStreamer(source, QualityTier.LOW)
            val scope = CoroutineScope(Dispatchers.Default + Job())
            try {
                // Somewhere on high ground, with rocks.
                val at = (0 until 200).map { Vec3(1.0, -0.3 + it * 0.003, 0.4 - it * 0.002).normalizeInPlace() }.maxBy { terrain.elevation(it) }
                var blocks: List<ScatterDraw> = emptyList()
                withTimeout(30_000) {
                    while (blocks.sumOf { it.counts.sum() } < 5) {
                        streamer.follow(body, Vec3().setTo(at).mulInPlace(body.radius + terrain.elevation(at)), 0.0, emptySet(), 0, scope)
                        blocks = source.drawList(); delay(10)
                    }
                }
                var checked = 0
                for (block in blocks) {
                    val east = axis(block.basis, 0); val up = axis(block.basis, 3); val third = axis(block.basis, 6)
                    assertTrue("$world is mirrored", (east.cross(up) dot third) > 0.99)
                    val data = block.instances
                    for (o in data.indices step ScatterDraw.INSTANCE_FLOATS) {
                        val foot = Vec3(data[o].toDouble(), data[o + 1].toDouble(), data[o + 2].toDouble()).addInPlace(block.centre)
                        val climb = data[o + 5]
                        if (block.loose) continue
                        // A metre to the east, the ground is as much higher as its slope says.
                        val here = foot.length
                        val next = Vec3().setTo(foot).addScaledInPlace(east, 1.0)
                        val rise = (next.normalized().let { body.radius + terrain.elevation(it) } - here)
                        assertEquals("$world", rise, climb.toDouble(), 0.5)
                        checked++
                    }
                }
                assertTrue("$world has $checked", checked > 0)
            } finally { streamer.stop(); scope.cancel() }
        }
    }
}
