package com.rm.apogee.render

import com.rm.apogee.core.orbit.SolarSystem
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test

/** Chunks built with what was kept from the last ones come out exactly as when built alone. */
class RecentGroundTest {

    @Test
    fun `kept ground never changes a chunk`() {
        for (world in listOf("terra", "luna", "rubra")) {
            val field = SolarSystem.defaultSystem().body(world).terrain!!
            val finest = TerrainChunk.finestLevel(field.tiles.tilesPerFace)
            // Smaller than the walk, so some squares are dropped and worked out again.
            val recent = RecentGround(capacity = 6)
            for (level in listOf(1, 4, 7, finest - 1, finest)) {
                val n = 1 shl level
                for (k in 0 until 12) {
                    val key = ChunkKey(k / 6 + 2, level, (n * 37 / 64 + k % 3).coerceAtMost(n - 1), (n * 21 / 64 + k % 2).coerceAtMost(n - 1))
                    val alone = TerrainChunk.geometry(field, key)
                    val built = TerrainChunk.build(field, key, recent)
                    assertArrayEquals("$world $key", alone.vertices!!, built.vertices!!, 0f)
                    assertEquals(alone.centre.x, built.centre.x, 0.0)
                    val parent = TerrainChunk.geometry(field, key.parent!!)
                    assertArrayEquals("$world $key", TerrainChunk.parentSurface(alone, parent, field.bodyRadius, field.world), built.coarseVertices!!, 0f)
                    // Letting go of the uploaded arrays leaves the kept ones alone.
                    built.vertices = null
                }
            }
        }
    }
}
