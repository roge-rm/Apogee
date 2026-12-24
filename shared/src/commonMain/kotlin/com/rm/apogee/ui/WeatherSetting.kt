package com.rm.apogee.ui

import androidx.compose.runtime.staticCompositionLocalOf
import com.rm.apogee.core.weather.WeatherIntensity

/** The weather setting now: the world's being flown in, else this player's own. */
val LocalWeatherSetting = staticCompositionLocalOf<() -> WeatherIntensity> { { WeatherIntensity.EXTREME } }
