package com.rm.apogee.game

import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.orbit.CelestialBody
import com.rm.apogee.core.terrain.SurfaceMaterial
import com.rm.apogee.core.terrain.Terrain
import com.rm.apogee.core.terrain.TerrainTileCache
import com.rm.apogee.render.ChunkKey
import com.rm.apogee.render.PlanetMesh
import com.rm.apogee.render.QualityTier
import com.rm.apogee.render.TerrainChunk
import com.rm.apogee.render.TerrainSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch

class TerrainBuilderTest {
    @Test
    fun `waiting for refinements still reaches full ground detail and finishes loading`() {
        val field = object : Terrain {
            override val bodyRadius = 1_000.0
            override val maxElevation = 0.0
            override val generation = 0
            override val hasOcean = false
            override val tiles = TerrainTileCache(this)
            override fun elevation(direction: Vec3) = 0.0
            override fun material(direction: Vec3, elevation: Double, slope: Double) = SurfaceMaterial.GRASS
        }
        val body = CelestialBody("test", "Ground", 10_000.0, field.bodyRadius, terrain = field)
        val source = TerrainSource()
        val builder = TerrainBuilder(source, QualityTier.LOW)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val frames = HashMap<ChunkKey, Int>()
        var waited = false
        try {
            val deadline = System.currentTimeMillis() + 10_000
            while (!builder.patchReady && System.currentTimeMillis() < deadline) {
                builder.collect()
                builder.followCraft(body, Vec3(body.radius + 2.0, 0.0, 0.0), 2.0, scope)
                while (true) {
                    val chunk = source.nextToUpload() ?: break
                    source.markUploaded(chunk.key)
                }
                // Stand in for frames from the GPU, leaving each refinement unsettled briefly.
                for (entry in source.drawList()) {
                    val age = (frames[entry.key] ?: 0) + 1
                    frames[entry.key] = age
                    if (age >= 3) source.markSettled(entry.key) else waited = true
                }
                Thread.sleep(5)
            }
            assertTrue("a refinement was held", waited)
            assertTrue("loading finished", builder.patchReady)
            val finest = TerrainChunk.finestLevel(field.tiles.tilesPerFace)
            assertTrue("full detail under the craft", source.drawList().any { it.key.face == 0 && it.key.level == finest })
        } finally {
            builder.stop()
            scope.cancel()
        }
    }

    /** A world of [radius] metres whose ground can't be worked out until [ready]. */
    private fun world(radius: Double, ready: CountDownLatch? = null): CelestialBody {
        val field = object : Terrain {
            override val bodyRadius = radius
            override val maxElevation = 0.0
            override val generation = 0
            override val hasOcean = false
            override val tiles = TerrainTileCache(this)
            override fun elevation(direction: Vec3): Double { ready?.await(); return 0.0 }
            override fun material(direction: Vec3, elevation: Double, slope: Double) = SurfaceMaterial.GRASS
        }
        return CelestialBody("test-$radius", "Ground", 10_000.0, radius, terrain = field)
    }

    private fun globes(check: suspend (TerrainSource, CoroutineScope, Job) -> Unit) = runBlocking {
        val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Default)
        try { withTimeout(30_000) { check(TerrainSource(), scope, job) } } finally { scope.cancel() }
    }

    private suspend fun Job.finished() { while (children.any { !it.isCompleted }) delay(5) }

    @Test
    fun `back on the last world its ground is there at once`() = globes { source, scope, _ ->
        val builder = TerrainBuilder(source, QualityTier.LOW)
        val first = world(1_000.0)
        val finest = TerrainChunk.finestLevel(first.terrain!!.tiles.tilesPerFace)
        fun follow(body: CelestialBody) {
            builder.collect()
            builder.followCraft(body, Vec3(body.radius + 2.0, 0.0, 0.0), 2.0, scope)
            while (true) source.markUploaded((source.nextToUpload() ?: break).key)
            for (entry in source.drawList()) source.markSettled(entry.key)
        }
        fun drawn(body: CelestialBody) = source.drawList().any { it.key.body == body.terrain.hashCode() && it.key.level == finest }
        // Until everything it wants is built.
        var still = 0
        while (still < 100) {
            val before = source.changes.get()
            follow(first); delay(2)
            still = if (drawn(first) && source.changes.get() == before) still + 1 else 0
        }
        val second = world(2_000.0)
        // From too high for any ground of its own, which would share the budget.
        builder.followCraft(second, Vec3(1e6, 0.0, 0.0), 1e6, scope)
        assertTrue(source.drawList().isEmpty())
        follow(first)
        // Shown a level at a time.
        repeat(finest + 1) { follow(first) }
        assertTrue("${source.drawList().map { it.key }}", drawn(first))
        builder.stop()
    }

    @Test
    fun `a globe finished after a newer one is dropped`() = globes { source, scope, job ->
        val ready = CountDownLatch(1)
        val builder = TerrainBuilder(source, QualityTier.LOW)
        builder.requestGlobe(world(1_000.0, ready), scope)
        delay(100)
        builder.requestGlobe(world(2_000.0), scope)
        while (source.globe(0) == null) delay(5)
        ready.countDown()
        job.finished()
        assertEquals(2_000.0, source.globe(0)!!.radius, 0.0)
        builder.stop()
    }

    @Test
    fun `a stopped builder's globe is dropped and it starts no more`() = globes { source, scope, job ->
        val ready = CountDownLatch(1)
        val builder = TerrainBuilder(source, QualityTier.LOW)
        builder.requestGlobe(world(1_000.0, ready), scope)
        delay(100)
        builder.stop()
        ready.countDown()
        builder.requestGlobe(world(2_000.0), scope)
        job.finished()
        assertNull(source.globe(0))
    }

    @Test
    fun `the source keeps the newest globe asked for`() {
        val source = TerrainSource()
        val data = PlanetMesh.Data(FloatArray(0), IntArray(0))
        source.askGlobe(2)
        source.publishGlobe(1, data)
        assertNull("older than the one coming", source.globe(0))
        source.publishGlobe(2, data)
        source.publishGlobe(1, data)
        assertEquals(2, source.globe(0)!!.revision)
    }
}
