package com.rm.apogee.render

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProgramsTest {

    private val made = ArrayList<ProgramKind>()
    private val programs = Programs<ProgramKind>({ made += it; it }, { made -= it })

    @Test
    fun `a tier makes only its own programs`() {
        val low = Programs.forFlight(QualityTier.LOW, shadows = false)
        val high = Programs.forFlight(QualityTier.HIGH, shadows = true)
        assertTrue(ProgramKind.TERRAIN_LOW in low)
        assertFalse(ProgramKind.TERRAIN in low)
        assertFalse(ProgramKind.SEA in low)
        assertFalse(low.any { "DEPTH" in it.name })
        assertFalse(ProgramKind.TERRAIN_LOW in high)
        assertEquals(ProgramKind.entries.toSet() - ProgramKind.TERRAIN_LOW, high.toSet())
    }

    @Test
    fun `programs are made one a frame, and a new tier makes only what's missing`() {
        val low = Programs.forFlight(QualityTier.LOW, shadows = false)
        for (k in 1 until low.size) {
            assertFalse(programs.warm(low))
            assertEquals(k, made.size)
        }
        assertTrue(programs.warm(low))
        assertTrue(programs.warm(low))
        assertEquals(low, made)
        val medium = Programs.forFlight(QualityTier.MEDIUM, shadows = false)
        assertFalse(programs.warm(medium))
        assertTrue(programs.warm(medium))
        assertEquals(listOf(ProgramKind.TERRAIN, ProgramKind.SEA), made.drop(low.size))
        programs.release()
        assertTrue(made.isEmpty())
    }
}
