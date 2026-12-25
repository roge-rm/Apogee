package com.rm.apogee.desktop

import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.unit.Density
import com.rm.apogee.game.tutorial.Tutorials
import com.rm.apogee.ui.screens.TutorialsScreen
import com.rm.apogee.ui.theme.ApogeeTheme
import org.jetbrains.skia.EncodedImageFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The scroll bar on a list with headings and gaps, when only a little of it is out of view. */
@OptIn(ExperimentalComposeUiApi::class)
class ScrollbarTest {
    /** The brightness down the bar's column, on a screen this many pixels [high]. */
    private fun bar(high: Int): List<Int> {
        val density = 1.35f
        val scene = ImageComposeScene(800, high, Density(density)) {
            ApogeeTheme { TutorialsScreen(Tutorials.all, { false }, {}) }
        }
        try {
            repeat(12) { scene.render(it * 100_000_000L); Thread.sleep(10) }
            val image = scene.render(2_000_000_000L)
            File("../build/scroll-review").apply { mkdirs() }.resolve("tutorials-$high.png").writeBytes(image.encodeToData(EncodedImageFormat.PNG)!!.bytes)
            val pixels = org.jetbrains.skia.Bitmap.makeFromImage(image)
            // The page is 560 dp wide with 32 dp margins, and the bar 2 dp inside the list's edge and 4 wide.
            val x = (400 + (560 / 2 - 32 - 4) * density).toInt()
            return (0 until high).map { y -> pixels.getColor(x, y) shr 8 and 0xFF }
        } finally { scene.close() }
    }

    @Test fun theTutorialsShowABarWhenALittleIsOutOfView() {
        // The Fire's screen, and shorter ones.
        for (high in listOf(1280, 1100, 800)) {
            val thumb = bar(high).count { it > 100 }
            assertTrue("$high px high: a thumb $thumb px long", thumb in high / 4 until high)
        }
        assertEquals("all in view, no bar", 0, bar(3000).count { it > 100 })
    }
}
