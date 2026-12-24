package com.rm.apogee.game

import com.rm.apogee.core.orbit.SolarSystem
import com.rm.apogee.core.weather.CloudLobe
import com.rm.apogee.core.weather.CloudShape
import com.rm.apogee.core.weather.CloudType
import com.rm.apogee.core.weather.WeatherConfig
import com.rm.apogee.core.weather.WeatherIntensity
import com.rm.apogee.core.math.Vec3
import com.rm.apogee.render.ChunkKey
import com.rm.apogee.render.CloudShadowGrid
import com.rm.apogee.render.PlanetMesh
import com.rm.apogee.render.QualityTier
import com.rm.apogee.render.RecentGround
import com.rm.apogee.render.SeaSurface
import com.rm.apogee.render.TerrainChunk
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Building in slices keeps to its budget, and makes just what building in one go does. */
class SliceQueueTest {

    private val ms = 1_000_000L

    /** A queue on a clock that only moves as jobs work. */
    private class Clocked {
        var now = 0L
        val queue = SliceQueue({ now })
        val scope = CoroutineScope(SupervisorJob())

        /** A job of [pieces] pieces, each taking [nanos], adding [name] to [log] with each. */
        fun job(lane: SliceQueue.Lane, name: String, pieces: Int, nanos: Long, log: MutableList<String>) = scope.launch(lane) {
            val slices = sliceQueue()
            repeat(pieces) {
                now += nanos
                log += name
                slices.pauseIfDue()
            }
        }
    }

    @Test
    fun `a turn stops within a piece of its budget and the job goes on next turn`() {
        val c = Clocked(); val log = ArrayList<String>()
        c.job(c.queue.rest, "sea", 40, ms / 2, log)
        var turns = 0
        while (!c.queue.isEmpty) {
            val before = c.now
            c.queue.run(6 * ms)
            assertTrue("a turn of ${(c.now - before) / 1e6} ms", c.now - before <= 6 * ms + ms / 2)
            turns++
        }
        assertEquals(40, log.size)
        assertEquals("20 ms of work, 6 a turn", 4, turns)
        assertEquals("only its own work counts", 20 * ms, c.queue.workNanos)
    }

    @Test
    fun `the ground goes first, and the rest still gets a share`() {
        val c = Clocked(); val log = ArrayList<String>()
        c.job(c.queue.rest, "sea", 100, ms, log)
        c.job(c.queue.ground, "ground", 100, ms, log)
        c.queue.run(10 * ms)
        assertEquals("ground", log.first())
        assertEquals(6, log.count { it == "ground" })
        assertEquals(4, log.count { it == "sea" })
        c.scope.cancel()
    }

    @Test
    fun `with nothing else waiting one job gets the whole turn`() {
        for (ground in listOf(true, false)) {
            val c = Clocked(); val log = ArrayList<String>()
            c.job(if (ground) c.queue.ground else c.queue.rest, "it", 100, ms, log)
            c.queue.run(10 * ms)
            assertEquals(10, log.size)
            c.scope.cancel()
        }
    }

    /** Runs [block] on a queue in short turns, checking it took more than one. */
    private fun <T> sliced(block: suspend (pause: suspend () -> Unit) -> T): T = runBlocking {
        // A tick each time it's looked at, so every turn is a few pieces however fast the machine is.
        var ticks = 0L
        val queue = SliceQueue({ ticks++ })
        var result: Result<T>? = null
        launch(queue.rest) {
            val slices = sliceQueue()
            result = runCatching { block { slices.pauseIfDue() } }
        }
        delay(1)
        var turns = 0
        while (result == null) { queue.run(5); turns++; if (queue.isEmpty) delay(1) }
        assertTrue("done in slices", turns > 1)
        result!!.getOrThrow()
    }

    @Test
    fun `sliced ground is the same ground`() {
        for (world in listOf("terra", "luna", "rubra")) {
            val field = SolarSystem.defaultSystem().body(world).terrain!!
            val finest = TerrainChunk.finestLevel(field.tiles.tilesPerFace)
            val recent = RecentGround(capacity = 6)
                        val keys = listOf(0, 1, 4, finest - 1, finest).flatMap { level ->
                val n = 1 shl level
                (0 until 4).map { k -> ChunkKey(2, level, (n * 37 / 64 + k % 2).coerceAtMost(n - 1), (n * 21 / 64 + k / 2).coerceAtMost(n - 1)) }
            }
            for (key in keys.distinct()) {
                val whole = TerrainChunk.build(field, key)
                val inSlices = sliced { TerrainChunk.buildInSlices(field, key, recent, it) }
                assertArrayEquals("$world $key", whole.vertices!!, inSlices.vertices!!, 0f)
                assertEquals(whole.centre.x, inSlices.centre.x, 0.0)
                assertEquals(whole.boundingRadius, inSlices.boundingRadius, 0.0)
                assertEquals(whole.waterRadius, inSlices.waterRadius, 0.0)
                assertEquals(whole.minimumHeight, inSlices.minimumHeight, 0.0)
                assertEquals(whole.drawsCoast, inSlices.drawsCoast)
                if (key.level > 0) assertArrayEquals(whole.coarseVertices!!, inSlices.coarseVertices!!, 0f)
            }
        }
    }

    @Test
    fun `sliced globes are the same globes`() {
        val system = SolarSystem.defaultSystem()
        for ((world, blend) in listOf("terra" to false, "rubra" to true)) {
            val body = system.body(world)
            val whole = PlanetMesh.buildGlobe(body.terrain, body.radius, 48, world, blend)
            val inSlices = sliced { PlanetMesh.buildGlobeInSlices(body.terrain, body.radius, 48, world, blend, it) }
            assertArrayEquals(world, whole.vertices, inSlices.vertices, 0f)
            assertArrayEquals(world, whole.indices, inSlices.indices)
            assertArrayEquals(world, whole.patches!!.spheres, inSlices.patches!!.spheres, 0f)
        }
        val bands = PlanetMesh.buildGlobe(null, 1e6, 64)
        assertArrayEquals(bands.vertices, sliced { PlanetMesh.buildGlobeInSlices(null, 1e6, 64, pause = it) }.vertices, 0f)
    }

    @Test
    fun `sliced cloud shadows are the same shadows`() {
        val up = Vec3(0.3, 0.8, 0.52).normalizeInPlace()
        val shapes = (0 until 60).map { k ->
            CloudShape(CloudType.CUMULUS, 0.4 + k / 100.0).also {
                it.lobes.add(CloudLobe(up.copy().mulInPlace(601_500.0 + k * 10).addInPlace(Vec3(k * 300.0 - 9_000.0, 0.0, k * 97.0)), 900.0 + k, 400.0, 1.0))
            }
        }
        val whole = CloudShadowGrid.build(shapes, up, 600_000.0, 0.0, up, 0.6f, 128, 20_000.0, 1)!!
        val inSlices = sliced { CloudShadowGrid.buildInSlices(shapes, up, 600_000.0, 0.0, up, 0.6f, 128, 20_000.0, 1, it) }!!
        assertArrayEquals(whole.data, inSlices.data)
    }

    @Test
    fun `a sliced sea is the same sea, coast and all`() {
        val system = SolarSystem.defaultSystem()
        val terra = system.body("terra")
        val config = WeatherConfig(intensity = WeatherIntensity.WILD)
        val scope = CoroutineScope(SupervisorJob())
        var ticks = 0L
        val queue = SliceQueue({ ticks++ })
        try {
            var coasts = 0
            // Open sea, and a shore: shallows with land close by.
            fun somewhere(wanted: (Double) -> Boolean): Vec3 = (0 until 200_000).asSequence().map { k ->
                val y = 1.6 * ((k * 0.6180339887) % 1.0) - 0.8; val r = kotlin.math.sqrt(1.0 - y * y)
                Vec3(kotlin.math.cos(k * 2.4) * r, y, kotlin.math.sin(k * 2.4) * r)
            }.first { wanted(terra.terrain!!.elevation(it)) }
            for (at in listOf(somewhere { it < -500.0 }, somewhere { it in -3.0..-0.5 })) {
                val centre = at.mulInPlace(terra.radius + 40.0)
                val whole = SeaScene(terra, system.body("luna"), config, QualityTier.LOW, scope)
                val inSlices = SeaScene(terra, system.body("luna"), config, QualityTier.LOW, scope, queue.rest)
                whole.outerBudgetNanos = Long.MAX_VALUE / 4; inSlices.outerBudgetNanos = Long.MAX_VALUE / 4
                // A second build too, on what the first one kept.
                for (time in listOf(5_000.0, 5_000.4)) {
                    val a = runBlocking { whole.buildNow(centre, time) }
                    var b: SeaSurface? = null
                    scope.launch(queue.rest) { b = inSlices.buildNow(centre, time) }
                    var turns = 0
                    while (b == null) { queue.run(50); turns++ }
                    assertTrue("done in slices", turns > 3)
                    assertEquals(whole.lastCoastCount, inSlices.lastCoastCount)
                    coasts += whole.lastCoastCount
                    assertArrayEquals(a.vertices.copyOf(a.vertexCount * SeaSurface.STRIDE), b!!.vertices.copyOf(a.vertexCount * SeaSurface.STRIDE), 0f)
                    assertArrayEquals(a.indices, b!!.indices)
                }
            }
            assertTrue("some of it has a coast", coasts > 0)
        } finally { scope.cancel() }
    }
}
