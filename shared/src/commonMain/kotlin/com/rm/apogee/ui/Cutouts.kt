package com.rm.apogee.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.geometry.Rect

/** The screen's camera holes and notches, in window pixels. Empty if unknown, as in a browser. */
@Composable
expect fun displayCutouts(): List<Rect>

/** Holes to go by instead of the screen's own, for the layout tests. */
val LocalCutouts = androidx.compose.runtime.staticCompositionLocalOf<List<Rect>?> { null }

/** The holes the controls keep clear of. */
@Composable
fun cutouts(): List<Rect> = LocalCutouts.current ?: displayCutouts()
