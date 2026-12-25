package com.rm.apogee.game

import org.junit.Assert.assertEquals
import org.junit.Test

/** The marks along a craft's course on the map. */
class CourseMarksTest {
    @Test
    fun `ten minutes ahead has a mark each minute at any speed`() {
        for (i in 0..200_000) {
            val speed = 0.5 + i * 0.0137
            val marks = GameSession.courseMarks(speed, speed * 600.0)
            assertEquals("at $speed m/s", 10, marks.size)
            assertEquals("at $speed m/s", speed * 60.0, marks.first(), 1e-6)
        }
    }

    @Test
    fun `a course cut short keeps a mark a minute`() {
        assertEquals(listOf(6_000.0, 12_000.0), GameSession.courseMarks(100.0, 13_000.0))
    }

    @Test
    fun `a longer course has one every few minutes`() {
        assertEquals(List(10) { (it + 1) * 12_000.0 }, GameSession.courseMarks(100.0, 120_000.0))
    }
}
