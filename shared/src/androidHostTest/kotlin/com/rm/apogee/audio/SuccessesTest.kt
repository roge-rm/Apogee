package com.rm.apogee.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** When a success is heard, and when it isn't. */
class SuccessesTest {
    /** What plays, and when, with [earned] coming in at their times. */
    private fun heard(vararg earned: Pair<Double, Success>): List<Pair<Double, Success>> {
        val successes = Successes()
        val waiting = earned.toMutableList()
        val out = ArrayList<Pair<Double, Success>>()
        for (tick in 0..3000) {
            val now = tick / 100.0
            while (waiting.isNotEmpty() && waiting[0].first <= now) successes.earned(waiting.removeAt(0).second, now)
            successes.next(now)?.let { out += now to it }
        }
        return out
    }

    @Test
    fun aFeatIsHeardByItsGrade() {
        assertEquals(Success.GOLD, Success.feat("Gold"))
        assertEquals(Success.SILVER, Success.feat("Silver"))
        assertEquals(Success.FEAT, Success.feat("Bronze"))
        assertEquals(Success.FEAT, Success.feat(""))
        assertEquals(listOf(Success.SILVER), heard(1.0 to Success.SILVER).map { it.second })
    }

    @Test
    fun severalAtOnceAreOneSoundTheBest() {
        val all = heard(1.0 to Success.LANDING, 1.0 to Success.FEAT, 1.1 to Success.GOLD, 1.2 to Success.FEAT, 1.3 to Success.SILVER, 3.0 to Success.FEAT, 5.0 to Success.GOLD)
        assertEquals(listOf(Success.GOLD), all.map { it.second })
    }

    @Test
    fun aBetterOneWaitsForTheLastToRingOut() {
        val all = heard(1.0 to Success.LANDING, 1.8 to Success.FEAT, 2.0 to Success.GOLD)
        assertEquals(listOf(Success.LANDING, Success.GOLD), all.map { it.second })
        assertTrue("${all[1].first - all[0].first}", all[1].first - all[0].first >= Successes.RINGING)
    }

    @Test
    fun laterOnesAreHeardAgain() {
        assertEquals(2, heard(1.0 to Success.FEAT, 10.0 to Success.FEAT).size)
    }
}
