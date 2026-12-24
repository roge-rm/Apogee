package com.rm.apogee.game

import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.orbit.SolarSystem
import com.rm.apogee.core.terrain.CubeSphere
import com.rm.apogee.render.QualityTier
import com.rm.apogee.render.ScatterDraw
import com.rm.apogee.render.ScatterMeshes
import org.junit.Assert.*
import org.junit.Test

/** Loose stones: small, on the ground, and off the bases. */
class LooseStonesTest {
    private val body = SolarSystem.defaultSystem().body("rubra")
    private val terrain = body.terrain!!
    private val scatter = terrain.scatter!!
    private val at = Vec3(0.88, -0.34, 0.32).normalizeInPlace()

    private fun build(clear: DoubleArray): ScatterDraw {
        val c = Vec3(); val face = CubeSphere.locate(at, c); val n = scatter.tilesPerFace
        return LooseStones(QualityTier.HIGH).build(terrain, face, ((c.x + 1) / 2 * n).toInt(), ((c.y + 1) / 2 * n).toInt(), scatter.blockMetres, clear, 1L, 0)
    }

    private fun places(draw: ScatterDraw) = (draw.instances.indices step ScatterDraw.INSTANCE_FLOATS).map {
        Vec3(draw.instances[it].toDouble(), draw.instances[it + 1].toDouble(), draw.instances[it + 2].toDouble()).addInPlace(draw.centre)
    }

    @Test fun `they lie on the ground`() {
        val stones = places(build(DoubleArray(0)))
        assertTrue("only ${stones.size}", stones.size > 20)
        for (p in stones) assertEquals(terrain.bodyRadius + terrain.elevation(p.normalized()), p.length, 0.6)
    }

    @Test fun `they keep off a base`() {
        val all = places(build(DoubleArray(0)))
        val base = all[all.size / 2]
        val left = places(build(doubleArrayOf(base.x, base.y, base.z, 30.0)))
        assertEquals(all.filter { it.distanceTo(base) >= 30.0 }.size, left.size)
        assertTrue(left.size < all.size && left.all { it.distanceTo(base) >= 30.0 })
    }

    /** With the biggest size drawn, nothing stands higher than a wheel rolls over. */
    @Test fun `none stands high`() {
        for ((kind, size) in listOf(ScatterDraw.STONES to 1.5f, ScatterDraw.SLABS to 1.4f)) {
            val data = ScatterMeshes.build(kind)
            val top = (data.vertices.indices step 9).maxOf { data.vertices[it + 1] } * size
            assertTrue("$kind is $top m", top <= 0.25f)
        }
    }
}
