package com.rm.apogee.audio

import com.rm.apogee.core.orbit.CelestialBody
import com.rm.apogee.core.orbit.Orbit
import com.rm.apogee.core.orbit.SolarSystem
import kotlin.random.Random

/** The pieces of music, in resources/music. [id] is what the synth calls one, and [seconds] how long it goes before looping. */
enum class MusicPiece(val id: Int, val file: String, val seconds: Double) {
    ORBIT(1, "orbit.ogg", 208.0),
    FAR(2, "far.ogg", 201.6),
    MENU(3, "menu.ogg", 120.0),
}

/** What the engine's told to play: a piece, or null for none, changing over [fade] seconds. */
data class MusicCue(
    val piece: MusicPiece?,
    /** Goes up when the piece is to start from the top. The same number carries on from where it was. */
    val start: Int,
    val fade: Double,
)

/**
 * When there's music, and which. Worked out a few times a second from what's going on ([Now]) and
 * what's played so far ([State]). Pure, so it's tested as is.
 *
 * The menus and the builder have a piece. In flight it's only for a calm stretch, once there's been
 * [CALM_SECONDS] of it, so an engine, a warning or a crash is never talked over. A piece goes round
 * once or twice, then rests, and the others don't wait for it.
 */
object MusicScene {

    /** What's going on. Times are real seconds, so warp makes no difference. */
    data class Now(
        val volume: Double,
        /** Flying, not in the menus or the builder. */
        val flying: Boolean = false,
        /** The world stopped, in flight. */
        val paused: Boolean = false,
        /** In flight: in orbit or on a long coast (see [coasting]), with nothing pressing. */
        val calm: Boolean = false,
        /** An engine burning, a warning or a crash, just now. */
        val sudden: Boolean = false,
        /** Going round the home world or its moon, not elsewhere. */
        val nearHome: Boolean = true,
    )

    /** One piece so far: how far through its plays it is, how many it gets, and how long it's been off. */
    data class Track(
        val played: Double = 0.0,
        val plays: Int = 0,
        val away: Double = Double.POSITIVE_INFINITY,
        val start: Int = 0,
        /** Silence left before it can play again. */
        val rest: Double = 0.0,
    )

    data class State(
        val cue: MusicCue = MusicCue(null, 0, OUT_SECONDS),
        /** How long flight has been calm, and where that was. */
        val calm: Double = 0.0,
        val nearHome: Boolean = true,
        /** The last [MusicCue.start] given out. */
        val starts: Int = 0,
        /** The last piece heard, still fading out for [fading] seconds. */
        val last: MusicPiece? = null,
        val fading: Double = 0.0,
        val tracks: Map<MusicPiece, Track> = emptyMap(),
    )

    /** The next state, [dt] seconds after [was]. */
    fun next(was: State, now: Now, dt: Double, random: Random): State {
        // Held still while paused: the calm, the rest and the way back in are kept.
        if (now.flying && now.paused) return silence(was, PAUSE_SECONDS, dt)

        val calm = if (now.flying && now.calm && !now.sudden && now.nearHome == was.nearHome) was.calm + dt else 0.0
        val state = was.copy(
            calm = calm,
            nearHome = now.nearHome,
            tracks = was.tracks.mapValues { (piece, t) ->
                if (piece == was.cue.piece) t else t.copy(away = t.away + dt, rest = (t.rest - dt).coerceAtLeast(0.0))
            },
        )
        val piece = when {
            now.volume <= 0.0 -> null
            !now.flying -> MusicPiece.MENU
            calm < CALM_SECONDS -> null
            now.nearHome -> MusicPiece.ORBIT
            else -> MusicPiece.FAR
        }
        if (piece == null) return silence(state, if (now.sudden || now.volume <= 0.0) QUICK_SECONDS else OUT_SECONDS, dt)
        var track = state.tracks[piece] ?: Track()
        if (track.rest > 0.0) return silence(state, OUT_SECONDS, dt)
        var starts = state.starts
        if (track.plays == 0 || track.away > RESUME_SECONDS) {
            track = Track(plays = random.nextInt(1, 3), start = ++starts)
        }
        track = track.copy(played = track.played + dt, away = 0.0)
        if (track.played >= track.plays * piece.seconds) {
            // Its end runs on into its beginning, so it can fade there.
            val rest = OUT_SECONDS + random.nextDouble(REST_SHORTEST, REST_LONGEST)
            val rested = state.copy(starts = starts, tracks = state.tracks + (piece to track.copy(plays = 0, rest = rest)))
            return silence(rested, OUT_SECONDS, 0.0)
        }
        return state.copy(
            cue = MusicCue(piece, track.start, IN_SECONDS), last = piece, fading = 0.0, starts = starts,
            tracks = state.tracks + (piece to track),
        )
    }

    /** Fading out over [fade] seconds, or already quiet. The piece goes on while it fades. */
    private fun silence(state: State, fade: Double, dt: Double): State {
        val playing = state.cue.piece
        if (playing != null) return state.copy(cue = MusicCue(null, 0, fade), last = playing, fading = fade)
        // Something sudden cuts a slow fade short.
        val quicker = state.fading > fade
        val left = (if (quicker) fade else state.fading) - dt
        val last = state.last
        val tracks = if (last == null || state.fading <= 0.0) state.tracks else {
            val t = state.tracks[last] ?: Track()
            state.tracks + (last to t.copy(played = t.played + minOf(dt, state.fading)))
        }
        return state.copy(cue = if (quicker) state.cue.copy(fade = fade) else state.cue, fading = left.coerceAtLeast(0.0), tracks = tracks)
    }

    /**
     * Whether [orbit] round [body] is one to sit back in: clear of the air and the ground all the
     * way round, or a long time before it comes down to either.
     */
    fun coasting(orbit: Orbit, body: CelestialBody): Boolean {
        val floor = body.radius + maxOf(body.atmosphereHeight, CLEAR_OF_GROUND)
        if (orbit.position.length <= floor) return false
        if (orbit.periapsis > floor) return true
        val down = orbit.timeToRadiusDown(floor)
        // Never coming down through it means leaving.
        return down.isNaN() || down > LONG_COAST_SECONDS
    }

    /** Whether [body] is the home world or a moon of it. */
    fun nearHome(body: CelestialBody): Boolean =
        body.id == SolarSystem.HOMEWORLD_ID || body.parentId == SolarSystem.HOMEWORLD_ID

    const val IN_SECONDS = 6.0
    const val OUT_SECONDS = 3.0
    /** Out of the way of an engine or a warning. */
    const val QUICK_SECONDS = 0.8
    const val PAUSE_SECONDS = 1.0
    /** How long flight has to be calm first. */
    const val CALM_SECONDS = 20.0
    /** Back within this, a piece carries on from where it was. */
    const val RESUME_SECONDS = 180.0
    const val REST_SHORTEST = 60.0
    const val REST_LONGEST = 180.0
    /** How far off the air or the ground has to be for a coast to count, in the game's seconds. */
    const val LONG_COAST_SECONDS = 300.0
    /** How high over a world with no air the orbit has to stay, in metres. */
    const val CLEAR_OF_GROUND = 5_000.0
}

/** One run of the app's music, starting with nothing played. Main thread only. */
class MusicKeeper(private val random: Random = Random) {

    private var state = MusicScene.State(starts = lastStart)

    /**
     * What to play, [dt] seconds after the last time. While the sound isn't [heard], as in a browser
     * before the page is touched, nothing moves on and it's null.
     */
    fun next(heard: Boolean, now: MusicScene.Now, dt: Double): MusicCue? {
        if (!heard) return null
        state = MusicScene.next(state, now, dt, random)
        lastStart = maxOf(lastStart, state.starts)
        return state.cue
    }

    private companion object {
        /** The synth can outlive the app's window and remembers places by start number, so none is used twice. */
        var lastStart = 0
    }
}
