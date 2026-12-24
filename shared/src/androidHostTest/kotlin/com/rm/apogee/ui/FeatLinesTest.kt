package com.rm.apogee.ui

import com.rm.apogee.core.career.Feat
import com.rm.apogee.core.career.NextUnlock
import com.rm.apogee.core.career.TechTree
import com.rm.apogee.core.weather.WeatherIntensity
import com.rm.apogee.ui.components.wanted
import com.rm.apogee.ui.screens.weatherLine
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** What the program says about an unlock, and about a feat the weather setting seldom or never brings. */
class FeatLinesTest {
    private val tree = TechTree.stock

    @Test fun `an unlock says whether it's all the feat takes`() {
        val balloons = tree.node("balloons")!!
        assertEquals("Unlock for ${balloons.cost} to try Up and Away", wanted(NextUnlock(balloons, Feat.UP_AND_AWAY)))
        val tanks = tree.node("tanks")!!
        assertEquals("Unlock for ${tanks.cost}, on the way to Orbit", wanted(NextUnlock(tanks, Feat.ORBIT, more = true)))
    }

    @Test fun `the weather a feat needs`() {
        for (feat in listOf(Feat.STORM_LANDING, Feat.RIDE_THE_WAVE, Feat.STAND_FAST, Feat.DUST_DRIVE)) {
            assertEquals("Needs Wild weather", weatherLine(feat, WeatherIntensity.NORMAL))
            assertEquals("Rare in Wild weather", weatherLine(feat, WeatherIntensity.WILD))
            assertNull(weatherLine(feat, WeatherIntensity.EXTREME))
        }
        assertEquals("Needs Normal weather", weatherLine(Feat.HAIL_RUN, WeatherIntensity.CALM))
        assertNull(weatherLine(Feat.HAIL_RUN, WeatherIntensity.NORMAL))
        assertNull(weatherLine(Feat.HOP, WeatherIntensity.CALM))
    }
}
