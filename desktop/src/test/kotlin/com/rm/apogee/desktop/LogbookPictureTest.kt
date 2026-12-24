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
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.unit.Density
import com.rm.apogee.core.career.Best
import com.rm.apogee.core.career.BestEntry
import com.rm.apogee.core.career.CareerState
import com.rm.apogee.core.career.Logbook
import com.rm.apogee.core.career.Reached
import com.rm.apogee.core.career.TripEntry
import com.rm.apogee.core.career.WorldEntry
import com.rm.apogee.core.orbit.SolarSystem
import com.rm.apogee.core.world.Wonders
import com.rm.apogee.game.HudState
import com.rm.apogee.ui.screens.FlightScreen
import com.rm.apogee.ui.screens.LogbookScreen
import com.rm.apogee.ui.screens.PlayScreen
import com.rm.apogee.ui.screens.ProgramScreen
import com.rm.apogee.ui.theme.ApogeeTheme
import org.jetbrains.skia.EncodedImageFormat
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** The logbook's pages empty, part filled and full, where they open from, and its line in flight. */
@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class LogbookPictureTest {
    private val worlds = SolarSystem.defaultSystem().bodies.keys.filter { it != SolarSystem.HOMEWORLD_ID }
    private val values = mapOf(
        Best.FARTHEST to 4.21e9, Best.FASTEST to 11_240.0, Best.LONGEST_FLIGHT to 9_120_000.0, Best.GENTLEST to 0.34,
        Best.HEAVIEST to 48_300.0, Best.AIRCRAFT_HIGHEST to 14_210.0, Best.AIRCRAFT_FASTEST to 412.0, Best.AIRCRAFT_FARTHEST to 182_400.0,
        Best.WHEELS to 31.4, Best.WATER to 18.2, Best.DEEPEST to 1_240.0, Best.WALK to 812.0,
    )
    private val craft = listOf("Moonshot", "Wayfarer", "Sparrow", "Trundler", "Skiff", "Nautilus")
    private fun bests(count: Int) = values.entries.take(count).withIndex().associate { (i, e) -> e.key.id to BestEntry(e.value, craft[i % craft.size], 86_400.0 * i * 7) }

    private val empty = Logbook("me")
    private val part = Logbook(
        "me",
        worlds = mapOf("luna" to WorldEntry(Reached.RETURNED, 200_000.0), "rubra" to WorldEntry(Reached.PASSED)),
        bests = bests(5), flights = 6,
        longestTrip = TripEntry(612_000.0, listOf("luna"), "Moonshot", 700_000.0), fastestTrip = TripEntry(431_000.0, listOf("luna"), "Moonshot", 700_000.0),
    )
    private val full = Logbook(
        "me",
        worlds = worlds.withIndex().associate { (i, id) -> id to WorldEntry(Reached.entries[i % 4], i * 400_000.0) },
        bests = bests(12), flights = 214,
        longestTrip = TripEntry(9_120_000.0, worlds.drop(1).take(9), "Wayfarer with a long name", 9.0e6), fastestTrip = TripEntry(431_000.0, listOf("luna"), "Moonshot", 700_000.0),
    )
    private val somePlaces = Wonders.byBody.values.flatMap { it.take(1) }.map { it.id }.take(3).toSet()
    private val allPlaces = Wonders.byBody.values.flatten().map { it.id }.toSet()

    private fun scene(width: Int, height: Int, content: @Composable () -> Unit) =
        ImageComposeScene(width, height, Density(2.625f)) { ApogeeTheme { content() } }

    @Composable
    private fun Flight(hud: HudState) = Box(Modifier.fillMaxSize().background(Color(0xFF35506B))) {
        FlightScreen(
            hud = hud, controlOpacity = 1f, showDebugOverlay = false, leftHandMode = false,
            onThrottleChange = {}, onAttitude = { _, _ -> }, onRoll = {}, onStage = {}, onToggleSas = {},
            onToggleBrakes = {}, onToggleMap = {}, onJoin = {}, onExit = {},
        )
    }

    private fun flying() = HudState().apply {
        connecting = false
        surfaceReady = true
        ownedCraft = 1
        crewSeats = 1
        logbook = part
    }

    @Test fun pictures() {
        val out = File("/srv/downloads/temp/debug/apogee").apply { mkdirs() }
        val screens = LinkedHashMap<String, @Composable () -> Unit>()
        for ((name, book, places) in listOf(Triple("empty", empty, emptySet()), Triple("part", part, somePlaces), Triple("full", full, allPlaces))) {
            for ((tab, label) in listOf("worlds", "places", "bests").withIndex()) screens["$name-$label"] = { LogbookScreen(book, places, onClose = {}, startTab = tab) }
        }
        screens["play"] = { PlayScreen({}, worldName = "Universe 1") }
        screens["program"] = { ProgramScreen(CareerState("me", insight = 10), emptyList(), "me", { null }, logbook = part, onClose = {}) }
        screens["flight-line"] = { Flight(flying().apply { banner = HudState.Banner("New best", "Farthest from Terra, 412.0 km", good = true, id = 1, quiet = true) }) }
        screens["flight-menu"] = { Flight(flying().apply { exitMenuOpen = true }) }
        for ((shape, width) in listOf("phone" to 2400, "square" to 1240)) for ((name, content) in screens) {
            val scene = scene(width, 1080, content)
            scene.render()
            scene.render(200_000_000L)
            val image = scene.render(500_000_000L)
            File(out, "logbook-$name-$shape.png").writeBytes(image.encodeToData(EncodedImageFormat.PNG)!!.bytes)
            scene.close()
        }
        // Tall enough for the whole list.
        for ((tab, label) in listOf("worlds", "bests").withIndex()) {
            val scene = scene(1240, 3_400) { LogbookScreen(full, allPlaces, onClose = {}, startTab = tab * 2) }
            scene.render()
            File(out, "logbook-full-$label-tall.png").writeBytes(scene.render(500_000_000L).encodeToData(EncodedImageFormat.PNG)!!.bytes)
            scene.close()
        }
    }

    /** Down a controller's way, one Tab at a time, every list scrolls to its end. */
    @Test fun aControllerScrollsToTheEnd() {
        val pages = mapOf<String, @Composable () -> Unit>(
            "worlds" to { LogbookScreen(full, allPlaces, onClose = {}, startTab = 0) },
            "places" to { LogbookScreen(full, allPlaces, onClose = {}, startTab = 1) },
            "bests" to { LogbookScreen(full, allPlaces, onClose = {}, startTab = 2) },
            "program" to { ProgramScreen(CareerState("me", insight = 10), emptyList(), "me", { null }, logbook = full, onClose = {}, startTab = 3) },
            "tree" to { ProgramScreen(CareerState("me", insight = 10), emptyList(), "me", { null }, onClose = {}, startTab = 0) },
            // All done, so there's nothing on the feats to pin.
            "feats" to { ProgramScreen(CareerState("me", feats = com.rm.apogee.core.career.Feat.entries.associate { it.id to 2 }), emptyList(), "me", { null }, onClose = {}, startTab = 1) },
            "program worlds" to { ProgramScreen(CareerState("me", insight = 10), emptyList(), "me", { null }, onClose = {}, startTab = 2) },
        )
        for ((name, content) in pages) {
            val scene = scene(1240, 1080, content)
            var now = 0L
            fun settle() = repeat(12) { now += 100_000_000L; scene.render(now) }
            // The scroll bar's thumb, down the right edge: how far its lowest bright pixel is.
            fun thumb(): Int {
                val shot = org.jetbrains.skia.Bitmap.makeFromImage(scene.render(now))
                return (0 until 1080).last { y -> (1220 until 1240).any { x -> shot.getColor(x, y).let { c -> (c shr 8 and 0xFF) > 100 } } }
            }
            settle()
            val top = thumb()
            var lowest = top
            repeat(130) {
                lowest = maxOf(lowest, thumb())
                scene.sendKeyEvent(KeyEvent(Key.Tab, KeyEventType.KeyDown)); scene.sendKeyEvent(KeyEvent(Key.Tab, KeyEventType.KeyUp))
                repeat(4) { now += 100_000_000L; scene.render(now) }
            }
            assertTrue("$name: the scroll bar went from $top to $lowest of 1080", top < 700 && lowest > 1040)
            scene.close()
        }
    }

    /** The page's pixels change as a controller opens each tab, and B's way out closes it in flight. */
    @Test fun aControllerOpensEachTab() {
        val scene = scene(1240, 1080) { LogbookScreen(part, somePlaces, onClose = {}) }
        var now = 0L
        fun shot(): ByteArray { repeat(8) { now += 100_000_000L; scene.render(now) }; return scene.render(now).encodeToData(EncodedImageFormat.PNG)!!.bytes }
        fun press(key: Key) {
            scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown))
            scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp))
        }
        // Past Back and Worlds to Places, and on to Bests.
        shot()
        press(Key.Tab); press(Key.Tab); press(Key.Tab)
        val worlds = shot()
        press(Key.Enter)
        val places = shot()
        assertFalse("Places didn't open", worlds.contentEquals(places))
        press(Key.Tab); press(Key.Enter)
        assertFalse("Bests didn't open", places.contentEquals(shot()))
        scene.close()

        val hud = flying().apply { logbookOpen = true }
        assertTrue(hud.panelOpen)
        hud.closePanel()
        assertFalse(hud.logbookOpen)
    }
}
