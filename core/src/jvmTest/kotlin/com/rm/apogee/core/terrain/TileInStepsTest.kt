package com.rm.apogee.core.terrain

import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.orbit.SolarSystem
import org.junit.Assert.assertEquals
import org.junit.Test

/** A collider tile built a row at a time, with other ground asked for in between, is the same tile. */
class TileInStepsTest {

    @Test
    fun `a tile built in steps between others is the same tile`() {
        for (world in listOf("terra", "luna", "rubra")) {
            val field = SolarSystem.defaultSystem().body(world).terrain!!
            val n = field.tiles.tilesPerFace
            val whole = List(2) { TerrainTile.build(field, 0, n / 2 + it, n / 3, n) }
            val making = List(2) { TerrainTile.Making(field, 0, n / 2 + it, n / 3, n) }
            var going = true
            var k = 0
            while (going) {
                going = !making[0].step()
                making[1].step()
                field.elevation(Vec3(1.0, 0.001 * k++, 0.2).normalizeInPlace())
            }
            for (t in 0..1) {
                val made = making[t].tile()
                val a = GroundPoint(); val b = GroundPoint(); val scratch = TerrainTile.Scratch()
                for (q in 0..127) for (p in 0..127) {
                    val u = p * 0.5 + 0.1; val v = q * 0.5 + 0.2
                    val at = CubeSphere.direction(0, -1.0 + 2.0 * (n / 2 + t + u / 64) / n, -1.0 + 2.0 * (n / 3 + v / 64) / n, Vec3())
                    whole[t].ground(at, u, v, field.bodyRadius, a, scratch)
                    made.ground(at, u, v, field.bodyRadius, b, scratch)
                    assertEquals(a.radius, b.radius, 0.0)
                    assertEquals(a.material, b.material)
                }
            }
        }
    }
}
