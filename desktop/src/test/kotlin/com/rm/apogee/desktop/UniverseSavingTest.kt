package com.rm.apogee.desktop

import androidx.compose.ui.graphics.ImageBitmap
import com.rm.apogee.ApogeeApp
import com.rm.apogee.AppHost
import com.rm.apogee.WorldGestures
import com.rm.apogee.core.Folder
import com.rm.apogee.core.part.StockParts
import com.rm.apogee.core.world.World
import com.rm.apogee.core.world.WorldSave
import com.rm.apogee.core.world.WorldStore
import com.rm.apogee.game.DiscoveredServer
import com.rm.apogee.game.GameSession
import com.rm.apogee.game.HudState
import com.rm.apogee.game.ServerBrowser
import com.rm.apogee.game.tutorial.Tutorial
import com.rm.apogee.game.tutorial.Tutorials
import com.rm.apogee.render.GlRenderer
import com.rm.apogee.render.PictureStore
import com.rm.apogee.render.QualityTier
import com.rm.apogee.settings.GameSettings
import com.rm.apogee.settings.Preferences
import com.rm.apogee.ui.screens.AppScreen
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.ConcurrentHashMap

/** The app's universe on disk: saved in flight, failing to save, and not opening. */
class UniverseSavingTest {
    /** Apart from the test's own, so a frame still being built as a flight's left can't keep it waiting. */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Test fun anAutosaveIsWrittenAndAFailureIsToldOnce() = fly { app, host ->
        val hud = field(app, "hudState") as HudState
        val job = field(app, "autosave") as Job
        assertTrue(job.isActive)
        saveInFlight(app)
        assertTrue(WorldStore(host.world, "solo.json").load().isSuccess)
        assertNull("nothing said of a save that worked", hud.banner)

        host.world.full = true
        saveInFlight(app)
        assertEquals("NOT SAVED", hud.banner?.title)
        hud.banner = null
        saveInFlight(app)
        assertNull("said once", hud.banner)
        host.world.full = false
        saveInFlight(app)
        host.world.full = true
        saveInFlight(app)
        assertEquals("and again after one has worked", "NOT SAVED", hud.banner?.title)

        app.navigateTo(AppScreen.MENU)
        assertFalse("no autosave once it's left", job.isActive)
    }

    @Test fun aSavePointIsOnlySaidToBeTakenOnceItIs() = fly { app, host ->
        val hud = field(app, "hudState") as HudState
        host.world.full = true
        call(app, "takeSavePoint")
        withTimeout(10_000) { while (hud.banner == null) delay(10) }
        assertEquals("NOT SAVED", hud.banner?.title)
        assertNull((field(app, "savePoints") as Map<*, *>)["solo"])

        host.world.full = false
        hud.banner = null
        call(app, "takeSavePoint")
        withTimeout(10_000) { while (hud.banner == null) delay(10) }
        assertEquals("SAVE POINT", hud.banner?.title)
        assertTrue(host.world.exists("solo-savepoint.json"))
        assertNotNull((field(app, "savePoints") as Map<*, *>)["solo"])
    }

    @Test fun leavingWithNowhereToSaveStillFinishes() = fly { app, host ->
        val job = field(app, "autosave") as Job
        host.world.full = true
        app.navigateTo(AppScreen.MENU)
        assertNull(app.session)
        assertEquals(AppScreen.MENU, field(app, "appScreen"))
        assertEquals(false, field(app, "leaving"))
        assertFalse(job.isActive)
        assertTrue(host.toasts.toString(), "Couldn't save the universe" in host.toasts)
    }

    @Test fun aUniverseWhoseCopyCantBeKeptIsNotPlayed() = runBlocking {
        val host = Host(scope)
        val world = World.default(StockParts.catalog)
        world.spawnAtSite(com.rm.apogee.core.craft.StockCraft.wayfarer(StockParts.catalog), World.launchSites.first())
        WorldStore(host.world, "solo.json").save(world.save()).getOrThrow()
        val part = world.vessels.first().design.parts.first().partId
        val saved = host.world.read("solo.json")!!.replace("\"$part\"", "\"no-such-part\"")
        host.world.write("solo.json", saved)
        host.world.full = true
        val app = ApogeeApp(host)
        try {
            app.navigateTo(AppScreen.CREW)
            assertNotEquals(AppScreen.CREW, field(app, "appScreen"))
            assertTrue(field(app, "universeNotice").toString(), "Nothing in it was changed" in field(app, "universeNotice").toString())
            assertEquals(saved, host.world.read("solo.json"))
        } finally {
            scope.cancel()
        }
    }

    @Test fun aTutorialLeavesTheUniverseAlone() = runBlocking {
        val host = Host(scope)
        val app = ApogeeApp(host)
        try {
            app.javaClass.getDeclaredMethod("startTutorial", Tutorial::class.java).apply { isAccessible = true }
                .invoke(app, Tutorials.all.first())
            val first = app.session!!
            assertNull(field(app, "autosave"))
            app.hidden()
            // Started over from its own flight, as the crash card does.
            app.javaClass.getDeclaredMethod("startTutorial", Tutorial::class.java).apply { isAccessible = true }
                .invoke(app, Tutorials.all.first())
            assertNotSame(first, app.session)
            assertEquals(AppScreen.FLIGHT, field(app, "appScreen"))
            assertNotNull(field(app, "tutorialRun"))
            delay(200)
            app.navigateTo(AppScreen.TUTORIALS)
            assertTrue("nothing written: ${host.world.names()}", host.world.names().isEmpty())
        } finally {
            app.navigateTo(AppScreen.MENU)
            scope.cancel()
        }
    }

    @Test fun anUnreadableUniverseIsKeptAndSaid() = runBlocking {
        val host = Host(scope)
        host.world.write("solo.json", "nonsense")
        host.world.write("solo.json.bak", "more nonsense")
        val app = ApogeeApp(host)
        try {
            app.navigateTo(AppScreen.CREW)
            assertEquals(AppScreen.CREW, field(app, "appScreen"))
            assertTrue(field(app, "universeNotice").toString(), "Couldn't open Universe 1" in field(app, "universeNotice").toString())
            call(app, "saveSoloWorld")
            assertEquals("nonsense", host.world.read("solo.json.unreadable"))
            assertEquals("more nonsense", host.world.read("solo.json.bak.unreadable"))
            assertTrue(WorldStore(host.world, "solo.json").load().isSuccess)
        } finally {
            scope.cancel()
        }
    }

    @Test fun aNewerUniverseIsNeitherPlayedNorReplaced() = runBlocking {
        val host = Host(scope)
        val newer = """{ "formatVersion": ${WorldSave.FORMAT_VERSION + 1}, "universeTime": 5.0 }"""
        host.world.write("solo.json", newer)
        val app = ApogeeApp(host)
        try {
            app.navigateTo(AppScreen.PLAY)
            (field(app, "quickLoad") as Job).join()
            for (screen in listOf(AppScreen.FLIGHT, AppScreen.QUICK_LAUNCH, AppScreen.RESUME_FLIGHT, AppScreen.CREW, AppScreen.BUILDER)) {
                app.navigateTo(screen)
                assertEquals("$screen refused", AppScreen.PLAY, field(app, "appScreen"))
            }
            assertTrue("from a newer version" in field(app, "universeNotice").toString())
            call(app, "saveSoloWorld")
            app.hidden()
            assertEquals(newer, host.world.read("solo.json"))
            assertEquals(listOf("solo.json"), host.world.names())

            // Another universe still plays.
            host.world.write("solo-2.json", """{ "catalogHash": "", "universeTime": 0.0, "nextVesselId": 1 }""")
            val slot = com.rm.apogee.core.world.WorldSlots(host.world, "solo").find("solo-2")
            app.javaClass.getDeclaredMethod("playWorld", slot.javaClass).apply { isAccessible = true }.invoke(app, slot)
            app.navigateTo(AppScreen.CREW)
            assertEquals(AppScreen.CREW, field(app, "appScreen"))
            assertEquals(newer, host.world.read("solo.json"))
        } finally {
            scope.cancel()
        }
    }

    /** What a save of a busy world costs, printed for the notes. */
    @Test fun costOfASave() {
        val world = World.default(StockParts.catalog)
        repeat(12) { world.spawnAtSite(com.rm.apogee.core.craft.StockCraft.wayfarer(StockParts.catalog), World.launchSites.first()) }
        val store = WorldStore(Files(), "solo.json")
        repeat(20) { store.save(world.save()).getOrThrow() }
        val t0 = System.nanoTime()
        val save = world.save()
        val t1 = System.nanoTime()
        store.save(save).getOrThrow()
        val t2 = System.nanoTime()
        println("SAVECOST ${save.vessels.sumOf { it.design.parts.size }} parts, take ${(t1 - t0) / 1e6} ms, write ${(t2 - t1) / 1e6} ms, ${store.sizeBytes / 1024} K chars")
    }

    /** A solo flight, up and running, then left. */
    private fun fly(test: suspend CoroutineScope.(ApogeeApp, Host) -> Unit) = runBlocking {
        val host = Host(scope)
        val app = ApogeeApp(host)
        try {
            app.navigateTo(AppScreen.FLIGHT)
            assertNotNull(app.session)
            test(app, host)
        } finally {
            host.world.full = false
            app.navigateTo(AppScreen.MENU)
            scope.cancel()
        }
    }

    /** One autosave, waited for. */
    private suspend fun saveInFlight(app: ApogeeApp) {
        val done = CompletableDeferred<Unit>()
        val finished: () -> Unit = { done.complete(Unit) }
        app.javaClass.getDeclaredMethod("saveBetweenTicks", GameSession::class.java, World::class.java, kotlin.jvm.functions.Function0::class.java)
            .apply { isAccessible = true }.invoke(app, app.session, field(app, "soloWorld"), finished)
        withTimeout(10_000) { done.await() }
    }

    private fun call(app: ApogeeApp, name: String) {
        app.javaClass.getDeclaredMethod(name).apply { isAccessible = true }.invoke(app)
    }

    private fun field(app: ApogeeApp, name: String): Any? {
        val field = ApogeeApp::class.java.declaredFields.first { it.name == name || it.name == name + "\$delegate" }
        field.isAccessible = true
        val value = field.get(app)
        return if (value is androidx.compose.runtime.State<*>) value.value else value
    }

    private class Files : Folder {
        private val files = ConcurrentHashMap<String, String>()
        /** Every write fails while it's set, with no Exception, as in a full browser storage. */
        @Volatile var full = false
        override fun read(name: String): String? = files[name]
        override fun names() = files.keys.toList()
        override fun write(name: String, text: String) { if (full) throw Throwable("No room"); files[name] = text }
        override fun delete(name: String) = files.remove(name) != null
        override fun exists(name: String) = files.containsKey(name)
        override fun lastModified(name: String) = 0L
        override fun size(name: String) = files[name]?.length?.toLong() ?: 0L
        override fun path(name: String) = name
    }

    private class Host(override val scope: CoroutineScope) : AppHost {
        val world = Files()
        private val folders = HashMap<String, Folder>()
        override val settings = GameSettings(object : Preferences {
            private val values = HashMap<String, Any>()
            override fun getString(key: String, default: String?) = values[key] as? String ?: default
            override fun getBoolean(key: String, default: Boolean) = values[key] as? Boolean ?: default
            override fun getFloat(key: String, default: Float) = values[key] as? Float ?: default
            override fun getInt(key: String, default: Int) = values[key] as? Int ?: default
            override fun putString(key: String, value: String?) { if (value == null) values.remove(key) else values[key] = value }
            override fun putBoolean(key: String, value: Boolean) { values[key] = value }
            override fun putFloat(key: String, value: Float) { values[key] = value }
            override fun putInt(key: String, value: Int) { values[key] = value }
        })
        override fun folder(name: String) = if (name == "world") world else folders.getOrPut(name) { Files() }
        override val pictures = object : PictureStore {
            override fun load(folder: String, key: String): ImageBitmap? = null
            override fun save(folder: String, key: String, argb: IntArray, size: Int) {}
        }
        override val serverBrowser = object : ServerBrowser {
            override val servers = emptyList<DiscoveredServer>()
            override val scanning = false
            override fun start(scope: CoroutineScope) {}
            override fun stop() {}
            override fun reasonFor(server: DiscoveredServer): String? = null
        }
        override fun showSurface(renderer: GlRenderer, gestures: WorldGestures) {}
        override fun hideSurface() {}
        override fun detectTier() = QualityTier.LOW
        override fun perfHints(): com.rm.apogee.platform.PerfHints? = null
        override fun fullscreen(on: Boolean) {}
        override fun shareCraft(name: String, text: String) {}
        override fun pickSharedCraft() {}
        val toasts = java.util.concurrent.CopyOnWriteArrayList<String>()
        override fun toast(message: String) { toasts += message }
        override fun debugSwitch(name: String) = false
        override fun timeNow() = "14:05"
        override fun runOnMain(block: () -> Unit) = block()
    }
}
