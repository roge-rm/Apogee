package com.rm.apogee.audio

import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.orbit.Orbit
import com.rm.apogee.core.orbit.SolarSystem
import com.rm.apogee.settings.GameSettings
import com.rm.apogee.settings.Preferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt
import kotlin.random.Random

class MusicSceneTest {

    private val menu = MusicScene.Now(volume = 0.5)
    private val pad = MusicScene.Now(volume = 0.5, flying = true)
    private val orbit = pad.copy(calm = true)
    private val burn = orbit.copy(sudden = true)

    /** Plays through time a quarter second at a time, keeping each change of cue. */
    private class Player(seed: Int = 1) {
        var state = MusicScene.State()
        var at = 0.0
        val changes = ArrayList<Pair<Double, MusicCue>>()
        private val random = Random(seed)

        fun run(now: MusicScene.Now, seconds: Double): Player {
            repeat((seconds * 4).toInt()) {
                val before = state.cue
                state = MusicScene.next(state, now, 0.25, random)
                at += 0.25
                if (state.cue != before) changes += at to state.cue
            }
            return this
        }

        val piece get() = state.cue.piece
    }

    @Test
    fun theMenusHaveTheirPieceAndTheLaunchIsQuiet() {
        val p = Player().run(menu, 1.0)
        assertEquals(MusicPiece.MENU, p.piece)
        assertEquals(6.0, p.state.cue.fade, 0.0)
        p.run(pad, 1.0)
        assertNull(p.piece)
        assertEquals(3.0, p.state.cue.fade, 0.0)
        assertNull("sitting on the pad for ten minutes", p.run(pad, 600.0).piece)
        assertNull("and climbing away", p.run(pad.copy(sudden = true), 200.0).piece)
    }

    @Test
    fun orbitHasToBeCalmForAWhileFirst() {
        val p = Player().run(orbit, 19.0)
        assertNull(p.piece)
        p.run(orbit, 2.0)
        assertEquals(MusicPiece.ORBIT, p.piece)
        assertEquals(1, p.changes.size)
        // Broken up by an engine, it counts from nothing again.
        val q = Player().run(orbit, 15.0).run(burn, 1.0).run(orbit, 19.0)
        assertNull(q.piece)
        assertEquals(MusicPiece.ORBIT, q.run(orbit, 2.0).piece)
    }

    @Test
    fun anEngineCutsItShortAndItCarriesOnSoonAfter() {
        val p = Player().run(orbit, 60.0)
        val start = p.state.cue.start
        val played = p.state.tracks.getValue(MusicPiece.ORBIT).played
        p.run(burn, 0.25)
        assertNull(p.piece)
        assertTrue("quickly", p.state.cue.fade < 1.0)
        p.run(burn, 10.0).run(orbit, 21.0)
        assertEquals(MusicPiece.ORBIT, p.piece)
        assertEquals("from where it was", start, p.state.cue.start)
        assertEquals(played + 2.0, p.state.tracks.getValue(MusicPiece.ORBIT).played, 1.0)
        // Long gone, it's from the top.
        p.run(burn, 200.0).run(orbit, 21.0)
        assertEquals(start + 1, p.state.cue.start)
    }

    @Test
    fun anEngineLightingDuringASlowFadeHurriesIt() {
        val p = Player().run(orbit, 60.0).run(pad, 0.5)
        assertEquals(3.0, p.state.cue.fade, 0.0)
        p.run(burn, 0.25)
        assertTrue(p.state.cue.fade < 1.0)
        val changes = p.changes.size
        p.run(burn, 30.0)
        assertEquals("and that's all", changes, p.changes.size)
    }

    @Test
    fun elsewhereHasTheFarPieceAfterAQuietCrossing() {
        val far = orbit.copy(nearHome = false)
        val p = Player().run(orbit, 60.0).run(far, 1.0)
        assertNull(p.piece)
        p.run(far, 20.0)
        assertEquals(MusicPiece.FAR, p.piece)
        p.run(orbit, 21.0)
        assertEquals(MusicPiece.ORBIT, p.piece)
        assertEquals("on from where it was", 1, p.state.cue.start)
    }

    @Test
    fun itRestsAMinuteOrMoreAfterOnceOrTwiceThrough() {
        val rests = ArrayList<Double>()
        val lengths = ArrayList<Double>()
        for (seed in 1..20) {
            val p = Player(seed).run(orbit, 900.0)
            val (on, off, again) = p.changes
            assertEquals(MusicPiece.ORBIT, on.second.piece)
            assertNull(off.second.piece)
            assertEquals(MusicPiece.ORBIT, again.second.piece)
            assertEquals("from the top", on.second.start + 1, again.second.start)
            lengths += off.first - on.first
            rests += again.first - off.first
        }
        assertTrue(lengths.all { kotlin.math.abs(it - 208.0) < 1.0 || kotlin.math.abs(it - 416.0) < 1.0 })
        assertEquals("once and twice both", 2, lengths.map { (it / 208.0).toInt() }.toSet().size)
        assertTrue("$rests", rests.all { it in 60.0..184.0 })
        assertTrue("of varied length", rests.max() - rests.min() > 30.0)
    }

    @Test
    fun eachPieceHasItsOwnRest() {
        val p = Player().run(orbit, 60.0)
        while (p.piece != null) p.run(orbit, 0.25)
        val ended = p.at
        p.run(menu, 1.0)
        assertEquals("the menu doesn't wait for it", MusicPiece.MENU, p.piece)
        p.run(menu, 5.0).run(orbit, 30.0)
        assertNull("and it's still resting after", p.piece)
        while (p.piece == null) p.run(orbit, 0.25)
        assertEquals(MusicPiece.ORBIT, p.piece)
        assertTrue("${p.at - ended}", p.at - ended in 60.0..184.0)
    }

    @Test
    fun aNewRunOfTheAppNeverUsesAnOldStart() {
        // The synth keeps its places by piece and start number, and can outlive the app's window.
        val used = HashSet<Pair<MusicPiece, Int>>()
        for (run in 1..3) {
            val keeper = MusicKeeper(Random(run))
            val cue = keeper.next(true, menu, 0.25)!!
            assertTrue("run $run starts from the top", used.add(cue.piece!! to cue.start))
            repeat(200) { keeper.next(true, orbit, 0.25)?.let { c -> c.piece?.let { used.add(it to c.start) } } }
            // The same run carries on where it was.
            assertEquals(cue.start, keeper.next(true, menu, 0.25)!!.start)
        }
    }

    @Test
    fun nothingMovesOnUntilItIsHeard() {
        val keeper = MusicKeeper(Random(1))
        repeat(4 * 600) { assertNull(keeper.next(false, menu, 0.25)) }
        fun heardFor(quarters: Int) = (0 until quarters).all { keeper.next(true, menu, 0.25)!!.piece == MusicPiece.MENU }
        assertTrue("whole after a long wait for a touch", heardFor(4 * 60))
        // Held back again part way, it has the rest of its play left.
        repeat(4 * 600) { assertNull(keeper.next(false, menu, 0.25)) }
        assertTrue(heardFor(4 * 59))
    }

    @Test
    fun aPauseQuietsItAndKeepsItsPlace() {
        val p = Player().run(orbit, 60.0)
        val start = p.state.cue.start
        p.run(orbit.copy(paused = true), 600.0)
        assertNull(p.piece)
        p.run(orbit, 0.25)
        assertEquals("straight back", MusicPiece.ORBIT, p.piece)
        assertEquals(start, p.state.cue.start)
    }

    @Test
    fun turnedDownItStops() {
        val p = Player().run(menu, 10.0).run(menu.copy(volume = 0.0), 0.25)
        assertNull(p.piece)
        assertEquals(MusicPiece.MENU, p.run(menu, 0.25).piece)
    }

    @Test
    fun onlyOrbitsAndLongCoastsAreCalm() {
        val system = SolarSystem.defaultSystem()
        val terra = system.body(SolarSystem.HOMEWORLD_ID)
        fun at(altitude: Double, sideways: Double, up: Double = 0.0): Boolean {
            val r = terra.radius + altitude
            val round = sqrt(terra.gravitationalParameter / r)
            return MusicScene.coasting(Orbit(Vec3(r, 0.0, 0.0), Vec3(up, 0.0, round * sideways), terra.gravitationalParameter), terra)
        }
        val air = terra.atmosphereHeight
        assertFalse("on the pad", at(0.0, 0.05))
        assertFalse("in the air at orbital speed", at(air * 0.5, 1.0))
        assertTrue("in orbit", at(air + 20_000.0, 1.0))
        assertFalse("falling short just above the air", at(air + 5_000.0, 0.8))
        assertFalse("hopping over the top", at(air + 5_000.0, 0.3, 200.0))
        assertTrue("away for good", at(air + 20_000.0, 1.5, 500.0))
        assertTrue("falling from far off", at(terra.radius * 10.0, 0.05))

        val moon = system.bodies.values.first { it.parentId == terra.id }
        assertTrue(MusicScene.nearHome(terra))
        assertTrue(MusicScene.nearHome(moon))
        assertFalse(system.bodies.values.filter { it !== terra && it !== moon }.any { MusicScene.nearHome(it) })
        fun low(height: Double): Boolean {
            val r = moon.radius + height
            return MusicScene.coasting(Orbit(Vec3(r, 0.0, 0.0), Vec3(0.0, 0.0, sqrt(moon.gravitationalParameter / r)), moon.gravitationalParameter), moon)
        }
        assertTrue(low(15_000.0))
        assertFalse("landed, near enough", low(500.0))
    }

    @Test
    fun everyPieceIsPackedAndOnlyThem() {
        for (piece in MusicPiece.entries) {
            val file = javaClass.classLoader!!.getResourceAsStream("music/${piece.file}")
            assertNotNull(piece.file, file)
            val bytes = file!!.use { it.readBytes() }
            assertEquals("OggS", bytes.decodeToString(0, 4))
            // The last page's place in the stream is the length, little end first.
            val page = (bytes.size - 4 downTo 0).first { bytes[it] == 'O'.code.toByte() && bytes.decodeToString(it, it + 4) == "OggS" }
            val frames = (7 downTo 0).fold(0L) { n, i -> (n shl 8) or (bytes[page + 6 + i].toLong() and 0xff) }
            assertEquals(piece.seconds, frames / 48_000.0, 0.001)
        }
    }

    @Test
    fun settingsFromBeforeTheMusicLoad() {
        class Kept(val held: MutableMap<String, Any?>) : Preferences {
            override fun getString(key: String, default: String?) = held[key] as? String ?: default
            override fun getBoolean(key: String, default: Boolean) = held[key] as? Boolean ?: default
            override fun getFloat(key: String, default: Float) = held[key] as? Float ?: default
            override fun getInt(key: String, default: Int) = held[key] as? Int ?: default
            override fun putString(key: String, value: String?) { held[key] = value }
            override fun putBoolean(key: String, value: Boolean) { held[key] = value }
            override fun putFloat(key: String, value: Float) { held[key] = value }
            override fun putInt(key: String, value: Int) { held[key] = value }
        }
        val old = HashMap<String, Any?>()
        GameSettings(Kept(old)).apply { masterVolume = 0.5f; effectsVolume = 0.7f }
        assertFalse("nothing about music in it", old.keys.any { "music" in it })
        val settings = GameSettings(Kept(old))
        assertEquals(0.6f, settings.musicVolume, 0f)
        assertEquals(0.5f * 0.7f, settings.busGains()[Buses.VEHICLE], 1e-6f)
        assertEquals(0.5f * 0.6f, settings.busGains()[Buses.MUSIC], 1e-6f)
        settings.musicVolume = 0f
        assertEquals(0f, GameSettings(Kept(old)).musicVolume, 0f)
    }
}
