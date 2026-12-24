package com.rm.apogee.core.terrain

import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.orbit.SolarSystem
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/** Luna's and Rubra's looks are only drawn, and settle down as they're seen from further off. */
class GroundLookTest {
    private val system = SolarSystem.defaultSystem()

    private val slopes = doubleArrayOf(0.0, 0.1, 0.3, 0.6)

    private fun spot(i: Int): Vec3 {
        val y = 1.0 - 2.0 * (i + 0.5) / 3_000
        val r = kotlin.math.sqrt(1.0 - y * y)
        return Vec3(r * cos(i * 2.399963), y, r * sin(i * 2.399963))
    }

    /** A digest of heights, grounds and solid rocks. */
    private fun digest(world: String): Long {
        val terrain = system.body(world).terrain!!
        var h = 17L
        for (i in 0 until 3_000) {
            val d = spot(i)
            val e = terrain.elevation(d)
            h = h * 31 + e.toRawBits()
            for (slope in slopes) h = h * 31 + terrain.material(d, e, slope).ordinal
        }
        val scatter = terrain.scatter!!
        for (k in 0 until 40) {
            val block = scatter.block(k % 6, (k * 37) % scatter.tilesPerFace, (k * 91) % scatter.tilesPerFace)
            h = h * 31 + block.count
            for (n in 0 until block.count) h = (h * 31 + block.x[n].toRawBits()) * 31 + block.kinds[n]
        }
        return h
    }

    @Test fun `heights, grounds and solid rocks are bit-for-bit what they were`() {
        assertEquals("regenerate these goldens deliberately", 12, TerrainField.GENERATION)
        assertEquals("luna -7295100183992004304 rubra -6188085866979787359", "luna ${digest("luna")} rubra ${digest("rubra")}")
    }

    @Test fun `only luna and rubra have their own look`() {
        val look = GroundLook()
        for (body in system.bodies.values) {
            val terrain = body.terrain ?: continue
            assertEquals(body.id, body.id == "luna" || body.id == "rubra", terrain.look(spot(700), 0.0, 0.0, 10.0, look))
        }
    }

    /** One dark point among pale ones colours two triangles, which shows as a speck from orbit. */
    @Test fun `rubra has no lone dark points from high up`() {
        val terrain = system.body("rubra").terrain!!
        val look = GroundLook()
        fun dark(d: Vec3, cell: Double): Double {
            terrain.look(d, terrain.elevation(d), 0.0, cell, look)
            return maxOf(look.dark, look.track)
        }
        for (cell in listOf(300.0, 1_000.0, 3_000.0)) for (i in 0 until 3_000) {
            val d = spot(i)
            val step = cell / terrain.bodyRadius
            val here = dark(d, cell)
            val round = listOf(Vec3(step, 0.0, 0.0), Vec3(-step, 0.0, 0.0), Vec3(0.0, step, 0.0), Vec3(0.0, -step, 0.0), Vec3(0.0, 0.0, step), Vec3(0.0, 0.0, -step))
                .maxOf { dark(it.addInPlace(d).normalizeInPlace(), cell) }
            assertTrue("a lone dark point at $d, $cell m cells: $here over $round", here - round < 0.3)
        }
    }
}
