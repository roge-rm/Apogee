package com.rm.apogee.render

import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.orbit.SolarSystem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** The coast from orbit: whole triangles of land and sea that meet along the shore. */
class CoarseCoastTest {
    private val terra = SolarSystem.defaultSystem().body("terra")
    private val field = terra.terrain!!
    private val stride = TerrainChunk.STRIDE_FLOATS

    /** The grid triangles of a chunk, three vertices each, the last one colouring it. */
    private fun triangles() = TerrainChunk.indices.asList().chunked(3).map { t -> t.map { it.toInt() } }
        .filter { t -> t.all { it < TerrainChunk.SIDE * TerrainChunk.SIDE } }

    private fun ChunkData.point(v: Int): Vec3 {
        val a = vertices!!
        return Vec3(a[v * stride].toDouble(), a[v * stride + 1].toDouble(), a[v * stride + 2].toDouble()).addInPlace(centre)
    }

    private fun ChunkData.sea(t: List<Int>): Boolean {
        val code = vertices!![t[2] * stride + 9]
        if (code < 0.5f) return false
        // The lower triangle's last corner is C, two rows' first; the upper's is B.
        val lower = t[2] == t[0] + TerrainChunk.SIDE
        val facets = (code / TerrainChunk.LAND_FACETS).toInt()
        return facets and (if (lower) CoarseCoast.LOWER_LAND else CoarseCoast.UPPER_LAND) == 0
    }

    @Test
    fun `no triangle turns over, and the middles are land or sea as drawn`() {
        val triangles = triangles()
        for (level in 2..5) {
            val n = 1 shl level
            var wrong = 0; var plain = 0; var all = 0
            for (k in 0 until 60) {
                val chunk = TerrainChunk.geometry(field, ChunkKey(k % 6, level, k * 7 % n, k * 13 % n))
                assertTrue(chunk.coarseCoast)
                for (t in triangles) {
                    val (a, b, c) = t.map { chunk.point(it).normalizeInPlace() }
                    val facing = b.copy().subInPlace(a).crossInPlace(c.copy().subInPlace(a)) dot a
                    assertTrue("level $level chunk ${chunk.key} triangle $t: $facing", facing > 0.0)
                    val middle = a.copy().addInPlace(b).addInPlace(c).normalizeInPlace()
                    val sea = field.elevation(middle) < 0.0
                    if (sea != chunk.sea(t)) wrong++
                    if (sea != (chunk.vertices!![t[2] * stride + 9] >= 0.5f)) plain++
                    all++
                }
            }
            println("level $level: $wrong of $all middles wrong, $plain by the corner alone")
            assertTrue("level $level: $wrong of $all", wrong < all * 0.02)
        }
    }

    @Test
    fun `the globe shows the chunks' own triangles`() {
        val globe = PlanetMesh.buildGlobe(field, terra.radius, 128)
        val level = PlanetMesh.levelFor(128)
        val n = 1 shl level
        assertEquals(2, level)
        assertEquals(6 * n * n, globe.patches!!.count)
        val key = ChunkKey(3, level, 1, 2)
        val chunk = TerrainChunk.geometry(field, key)
        val first = (key.face * n * n + key.j * n + key.i) * TerrainChunk.SIDE * TerrainChunk.SIDE
        for (v in 0 until TerrainChunk.SIDE * TerrainChunk.SIDE) {
            val o = (first + v) * stride
            val at = Vec3(globe.vertices[o].toDouble(), globe.vertices[o + 1].toDouble(), globe.vertices[o + 2].toDouble()).mulInPlace(terra.radius)
            assertTrue("vertex $v", at.distanceTo(chunk.point(v)) < 0.2)
            for (n in 3 until stride) assertEquals(chunk.vertices!![v * stride + n], globe.vertices[o + n], 0f)
        }
    }
}
