package com.rm.apogee.audio

import com.rm.apogee.platform.Log
import com.rm.apogee.platform.System
import com.rm.apogee.platform.format
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlin.concurrent.Volatile

/**
 * The sound engine: the C++ synth on its own low-latency audio thread, driven from here. The game
 * never waits on it: the scene is handed over once a frame, one-shots are queued, and with no synth
 * the game plays silent. Reached through [Synth]: JNI on Android, WebAssembly in a browser.
 */
object AudioEngine {

    private const val TAG = "ApogeeAudio"

    private val available: Boolean = runCatching { Synth.load() }
        .onFailure { Log.w(TAG, "No sound engine: ${it.message}") }
        .getOrDefault(false)

    @Volatile
    var running = false
        private set

    /** Sound's really coming out. A browser holds it back until the page is touched. */
    val sounding: Boolean get() = running && Synth.sounding()

    /** Opens the output and starts the synth with room for [voiceBudget] voices at once. */
    fun start(voiceBudget: Int) {
        if (!available || running) return
        running = Synth.nativeStart(voiceBudget)
        // A new engine hasn't heard the room yet.
        lastRoom = Float.NaN
        lastCue = null
        loadedPiece = null
    }

    fun stop() {
        if (!available || !running) return
        Synth.nativeStop()
        running = false
    }

    /** In the background the stream stops, then picks up where it was. */
    fun pause(paused: Boolean) {
        if (running) Synth.nativePause(paused)
    }

    /**
     * This frame's held sounds: [count] of them, each with a key that's stable while the sound
     * lasts, its recipe, flags, and [SharedParams.COUNT] parameters in [params].
     */
    fun scene(count: Int, keys: IntArray, recipes: IntArray, flags: IntArray, params: FloatArray) {
        if (logging) logScene(count, recipes, params)
        if (running) Synth.nativeScene(count, keys, recipes, flags, params)
    }

    /** A one-shot, [delay] seconds from now. */
    fun event(recipe: Int, flags: Int, seed: Int, delay: Float, params: FloatArray) {
        if (logging) eventsSince[recipe] = (eventsSince[recipe] ?: 0) + 1
        if (running) Synth.nativeEvent(recipe, flags, seed, delay, params)
    }

    /** Logs what's playing every two seconds under "ApogeeSound", for the `debug-sound` switch. */
    @Volatile
    var logging = false
    private var loggedNanos = 0L
    private val eventsSince = HashMap<Int, Int>()

    private fun logScene(count: Int, recipes: IntArray, params: FloatArray) {
        val now = System.nanoTime()
        if (now - loggedNanos < 2_000_000_000L) return
        loggedNanos = now
        val held = (0 until count).joinToString(" ") { i ->
            val o = i * SharedParams.COUNT
            "r${recipes[i]}[" + (0 until SharedParams.COUNT).joinToString(",") { "%.2f".format(params[o + it]) } + "]"
        }
        Log.i("ApogeeSound", "held $held · shots $eventsSince")
        eventsSince.clear()
    }

    /** Loudness of each [Buses] entry, 0..1. */
    fun busGains(gains: FloatArray) {
        if (running) Synth.nativeBusGains(gains)
    }

    /** How much room the mix is in: close and boxy inside a hull, open outdoors. */
    fun room(amount: Float) {
        // Only on change: it's nearly always one of two values.
        if (running && amount != lastRoom) { lastRoom = amount; Synth.nativeRoom(amount) }
    }

    private var lastRoom = Float.NaN

    /**
     * Plays [cue]'s music, or fades it out. A piece's file is read off this thread, the first time
     * and after another has played, and without one it's just quiet. Called from the main thread.
     */
    fun music(cue: MusicCue) {
        if (!running || cue == lastCue) return
        lastCue = cue
        val piece = cue.piece
        if (piece != null && piece != loadedPiece) {
            loadedPiece = piece
            files.launch {
                runCatching { Synth.loadMusic(piece.id, "music/${piece.file}") }
                    .onFailure { Log.w(TAG, "No music: ${it.message}") }
            }
        }
        if (logging) Log.i("ApogeeSound", "music $cue")
        Synth.nativeMusic(piece?.id ?: 0, cue.start, cue.fade.toFloat())
    }

    private var lastCue: MusicCue? = null
    private var loadedPiece: MusicPiece? = null
    /** One file at a time, so the last one asked for is the last to arrive. */
    private val files = CoroutineScope(SupervisorJob() + Dispatchers.Default.limitedParallelism(1))

    /** Voices sounding now, for the diagnostics overlay. */
    val activeVoices: Int get() = if (running) Synth.nativeActiveVoices() else 0
}

/** The synth itself, the same C++ on every platform. [load] says whether it's there to use. */
internal expect object Synth {
    fun load(): Boolean
    /** Started, the output is playing and not held back. */
    fun sounding(): Boolean
    fun nativeActiveVoices(): Int
    fun nativeStart(voiceBudget: Int): Boolean
    fun nativeStop()
    fun nativePause(paused: Boolean)
    fun nativeScene(count: Int, keys: IntArray, recipes: IntArray, flags: IntArray, params: FloatArray)
    fun nativeEvent(recipe: Int, flags: Int, seed: Int, delay: Float, params: FloatArray)
    fun nativeBusGains(gains: FloatArray)
    fun nativeRoom(amount: Float)
    /** Fades to a piece of music, or out with 0. `MusicPlayer::play` in music.h. */
    fun nativeMusic(piece: Int, start: Int, fadeSeconds: Float)
    /** Reads [piece]'s file from the app's resources at [path] and hands it over. */
    fun loadMusic(piece: Int, path: String)
}
