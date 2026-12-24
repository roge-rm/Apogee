package com.rm.apogee.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.unit.Density
import com.rm.apogee.core.career.*
import com.rm.apogee.core.craft.CraftDesign
import com.rm.apogee.core.craft.StockCraft
import com.rm.apogee.core.part.StockParts
import com.rm.apogee.game.HudState
import com.rm.apogee.render.FrameBus
import com.rm.apogee.render.GlRenderer
import com.rm.apogee.render.PartThumbnails
import com.rm.apogee.render.PictureStore
import com.rm.apogee.render.QualityTier
import com.rm.apogee.ui.screens.CraftPictures
import com.rm.apogee.ui.screens.FlightScreen
import com.rm.apogee.ui.screens.GrandTourScreen
import com.rm.apogee.ui.screens.ProgramScreen
import com.rm.apogee.ui.theme.ApogeeTheme
import org.jetbrains.skia.EncodedImageFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The Grand Tour's page on a phone and a square screen, its entry in the Program, and a controller's way through it. */
@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class GrandTourPictureTest {
    private val seven = listOf("luna", "rubra", "celer", "crusta", "fornax", "aurantia", "cicatrix")
    private val lander = StockCraft.lander(StockParts.catalog)
    private fun tour(count: Int, design: CraftDesign? = lander) =
        GrandTour(seven.take(count), 9_120_000.0, 1.9e7, "Ada Mercer", design?.name ?: "", design)

    private fun state(count: Int, feats: Int) = CareerState(
        "me", insight = 45,
        feats = Feat.entries.filter { it != Feat.GRAND_TOUR }.take(feats).withIndex().associate { (i, f) -> f.id to if (f.graded) i % 3 else 0 } +
            (Feat.GRAND_TOUR.id to tour(count).grade.ordinal),
        grandTour = tour(count),
    )

    private val book = Logbook(
        "me", worlds = seven.associateWith { WorldEntry(Reached.RETURNED, 200_000.0) }, flights = 214,
        longestTrip = TripEntry(9_120_000.0, seven, "Lander", 1.9e7), fastestTrip = TripEntry(431_000.0, listOf("luna"), "Moonshot", 700_000.0),
    )

    private fun scene(width: Int, height: Int, content: @Composable () -> Unit) =
        ImageComposeScene(width, height, Density(2.625f)) { ApogeeTheme { content() } }

    /** [lander] as the game draws it, or none without a display. */
    private fun drawn(): ImageBitmap? = runCatching {
        TestGl.current()
        val thumbs = PartThumbnails(object : PictureStore {
            override fun load(folder: String, key: String): ImageBitmap? = null
            override fun save(folder: String, key: String, argb: IntArray, size: Int) {}
        })
        val renderer = GlRenderer({ QualityTier.MEDIUM }, FrameBus())
        renderer.thumbnails = thumbs
        renderer.onSurfaceCreated(); renderer.onSurfaceChanged(256, 256)
        thumbs.requestLargeCraft(lander, StockParts.catalog)
        val until = System.nanoTime() + 20_000_000_000L
        while (thumbs.pictures[thumbs.largeCraftKey(lander)] == null && System.nanoTime() < until) { renderer.onDrawFrame(); Thread.sleep(20) }
        thumbs.pictures[thumbs.largeCraftKey(lander)]
    }.onFailure { println("no craft picture: $it") }.getOrNull()

    @Test fun pictures() {
        val out = File("/srv/downloads/temp/debug/apogee").apply { mkdirs() }
        val picture = drawn()
        val pictures = CraftPictures(of = { picture })
        val screens = LinkedHashMap<String, @Composable () -> Unit>()
        screens["three"] = { GrandTourScreen(tour(3), state(3, 31), book.copy(flights = 38), pictures) {} }
        screens["seven"] = { GrandTourScreen(tour(7), state(7, 60), book, pictures) {} }
        screens["suit"] = { GrandTourScreen(tour(3, null), state(3, 31), book, pictures) {} }
        screens["program"] = { ProgramScreen(state(3, 31), emptyList(), "me", { null }, logbook = book, onClose = {}, startTab = 1) }
        screens["flight"] = {
            Box(Modifier.fillMaxSize().background(Color(0xFF35506B))) {
                FlightScreen(
                    hud = HudState().apply { connecting = false; surfaceReady = true; ownedCraft = 1; career = state(3, 31); logbook = book; tourOpen = true },
                    controlOpacity = 1f, showDebugOverlay = false, leftHandMode = false,
                    onThrottleChange = {}, onAttitude = { _, _ -> }, onRoll = {}, onStage = {}, onToggleSas = {},
                    onToggleBrakes = {}, onToggleMap = {}, onJoin = {}, onExit = {}, craftPictures = pictures,
                )
            }
        }
        for ((shape, width) in listOf("phone" to 2400, "square" to 1240)) for ((name, content) in screens) {
            val scene = scene(width, 1080, content)
            scene.render()
            scene.render(200_000_000L)
            File(out, "grand-tour-$name-$shape.png").writeBytes(scene.render(500_000_000L).encodeToData(EncodedImageFormat.PNG)!!.bytes)
            scene.close()
        }
    }

    /** One Tab at a time the page scrolls to its end, and the button at the last of them closes it. */
    @Test fun aControllerScrollsToTheEndAndCloses() {
        for (width in listOf(2400, 1240)) {
            var closed = 0
            val scene = scene(width, 1080) { GrandTourScreen(tour(7), state(7, 60), book, CraftPictures()) { closed++ } }
            var now = 0L
            fun settle() = repeat(8) { now += 100_000_000L; scene.render(now) }
            fun press(key: Key) {
                scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown)); scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp))
                settle()
            }
            settle()
            // How far down the scroll bar's thumb reaches, on the square screen, where the page is longer.
            fun thumb(): Int {
                val shot = org.jetbrains.skia.Bitmap.makeFromImage(scene.render(now))
                return (130 until 880).last { y -> (shot.getColor(1187, y) shr 8 and 0xFF) > 100 }
            }
            val top = if (width == 1240) thumb() else 0
            var lowest = top
            var presses = 0
            while (closed == 0 && presses++ < 8) {
                press(Key.Tab)
                if (width == 1240) lowest = maxOf(lowest, thumb())
                press(Key.Enter)
            }
            if (width == 1240) assertTrue("the scroll bar went from $top to $lowest", top < 700 && lowest > 860)
            assertEquals("Keep flying never reached at $width", 1, closed)
            scene.close()
        }
    }
}
