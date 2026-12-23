package com.rm.apogee.audio

/** The synth over JNI, from the desktop's native library (desktop/native), on miniaudio. */
internal actual object Synth {
    actual fun load(): Boolean {
        System.loadLibrary("apogee_audio")
        return true
    }

    actual fun sounding(): Boolean = true

    actual external fun nativeActiveVoices(): Int
    actual external fun nativeStart(voiceBudget: Int): Boolean
    actual external fun nativeStop()
    actual external fun nativePause(paused: Boolean)
    actual external fun nativeScene(count: Int, keys: IntArray, recipes: IntArray, flags: IntArray, params: FloatArray)
    actual external fun nativeEvent(recipe: Int, flags: Int, seed: Int, delay: Float, params: FloatArray)
    actual external fun nativeBusGains(gains: FloatArray)
    actual external fun nativeRoom(amount: Float)
    actual external fun nativeMusic(piece: Int, start: Int, fadeSeconds: Float)

    actual fun loadMusic(piece: Int, path: String) {
        val file = runCatching { Synth::class.java.classLoader?.getResourceAsStream(path)?.use { it.readBytes() } }.getOrNull()
        nativeMusicLoad(piece, file)
        checkNotNull(file) { path }
    }

    /** Null when there's no such file, so the synth stops waiting for it. */
    external fun nativeMusicLoad(piece: Int, file: ByteArray?)
}
