package com.rm.apogee

import com.rm.apogee.core.Folder
import com.rm.apogee.game.ServerBrowser
import com.rm.apogee.platform.PerfHints
import com.rm.apogee.render.GlRenderer
import com.rm.apogee.render.PictureStore
import com.rm.apogee.render.QualityTier
import com.rm.apogee.settings.GameSettings
import kotlinx.coroutines.CoroutineScope

/**
 * What [ApogeeApp] needs from its platform, an Android activity or a web page: storage, a surface
 * for the world, and the few things only it can do (sharing a file, system bars, perf hints).
 */
interface AppHost {
    /** Where the app's work runs, on the main thread, for as long as the app does. */
    val scope: CoroutineScope

    val settings: GameSettings

    /** A named folder of the app's own files: "craft", "world", and so on. */
    fun folder(name: String): Folder

    /** Where the part pictures are kept between runs. */
    val pictures: PictureStore

    /** Games found on the local network. */
    val serverBrowser: ServerBrowser

    /**
     * Puts up a surface under the screens that [renderer] draws every frame, with touches or mouse
     * going to [gestures].
     */
    fun showSurface(renderer: GlRenderer, gestures: WorldGestures)

    /** Takes the surface down again. */
    fun hideSurface()

    /** The device's quality tier. Called on the GL thread, once there's a context. */
    fun detectTier(): QualityTier

    /** Performance hints for the simulation's thread, where the platform has them. */
    fun perfHints(): PerfHints?

    /** Fullscreen for the world, or back to the ordinary window for the menus. */
    fun fullscreen(on: Boolean)

    /**
     * Whether the menus are full screen too, as on a phone. A web page is only full screen in the
     * world.
     */
    val fullscreenMenus: Boolean get() = false

    /** Whether typing is on a real keyboard: a desktop, or a browser without a touch screen. */
    val keyboardFirst: Boolean get() = false

    /** The interface size Auto picks, as a multiple of 1, where Settings can change the size; null elsewhere. */
    val autoInterfaceScale: Float? get() = null

    /** Whether the window can be put in full screen from Settings: a desktop or a browser. */
    val canFullScreen: Boolean get() = false

    /** Whether it's full screen by choice now, as Settings shows it. */
    val isFullScreen: Boolean get() = false

    /** Puts the window in or out of full screen, from Settings or a key. */
    fun setFullScreen(on: Boolean) {}

    /** Whether sending a craft or world saves a file, as on a desktop or in a browser, not a share sheet. */
    val savesToFiles: Boolean get() = false

    /** Sends a craft file somewhere: the share sheet, or a download. */
    fun shareCraft(name: String, text: String)

    /** Asks for a craft file to open, and gives its text to [ApogeeApp.importCraft] if one's chosen. */
    fun pickSharedCraft()

    /** A short note on screen. */
    fun toast(message: String)

    /** Whether this host can draw the 3D view at less than the screen's resolution ([renderAt]). */
    val canScaleRender: Boolean get() = false

    /** Draws the 3D view at [scale] of the screen's resolution, stretched to fill it. */
    fun renderAt(scale: Double) {}

    /** Whether the debug switch [name] is on ("debug-perf", "debug-sound", ...). */
    fun debugSwitch(name: String): Boolean

    /** The time now, the short way the device shows it, for a save point. */
    fun timeNow(): String

    /** A day and time, [epochMillis] since 1970, the short way the device shows it. */
    fun dateTime(epochMillis: Long): String = ""

    /** Sends a world's save somewhere: the share sheet, or a download. */
    fun shareWorld(name: String, text: String) = shareCraft(name, text)

    /** Runs [block] on the main thread. */
    fun runOnMain(block: () -> Unit)

    /**
     * Keeps a hosted game going while the app is out of sight, with a notice saying so: [title]
     * and [text]. A null [title] lets it go.
     */
    fun hostingInBackground(title: String?, text: String = "") {}

    /** Asks to be allowed to show notices, ahead of needing one. */
    fun askForNotices() {}

    /**
     * Whether the world's touches come through Compose ([WorldInputLayer]) because the screens sit
     * over the surface and take every pointer event, as on a web page. Android's surface takes its
     * own.
     */
    val worldInputInCompose: Boolean get() = false

    /** Whether games can be hosted and joined: not from a web page, which can't open sockets. */
    val networked: Boolean get() = true

    /** Whether everything runs on one thread, as in a browser, where a save holds up the game. */
    val oneThread: Boolean get() = false

    /** How often a world being flown is saved, in ms. Longer on one thread. */
    val autosaveMillis: Long get() = if (oneThread) 180_000L else 60_000L

    /** Whether the app can close itself. A web page can't. */
    val canQuit: Boolean get() = false

    /** Closes the app. The world saves as it goes out of sight. */
    fun quit() {}
}
