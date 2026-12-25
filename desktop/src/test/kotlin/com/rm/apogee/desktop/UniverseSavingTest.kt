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
import org.junit.experimental.categories.Category
import java.util.concurrent.ConcurrentHashMap

/** The app's universe on disk: saved in flight, failing to save, and not opening. */
@Category(RunAlone::class)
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

    /** The save there is once the world's been left or hidden half way through a tick's work. */
    private fun CoroutineScope.savedMidTick(app: ApogeeApp, host: Host, save: () -> Unit): WorldSave {
        val world = field(app, "soloWorld") as World
        val half = CompletableDeferred<Unit>()
        // On the tick thread, as a step is.
        app.session!!.betweenTicks {
            val whole = world.warpUntil
            world.warpUntil = 12_345.0
            world.vessels.forEach { it.name = "half ${it.name}" }
            half.complete(Unit)
            Thread.sleep(300)
            world.vessels.forEach { it.name = it.name.removePrefix("half ") }
            world.warpUntil = whole
        }
        runBlocking { withTimeout(10_000) { half.await() } }
        save()
        // Already written, with nothing left to do.
        return WorldStore(host.world, "solo.json").load().getOrThrow()
    }

    @Test fun leavingSavesTheWorldBetweenTicks() = fly { app, host ->
        val saved = savedMidTick(app, host) { app.navigateTo(AppScreen.MENU) }
        assertTrue(saved.vessels.isNotEmpty())
        assertTrue(saved.vessels.map { it.name }.toString(), saved.vessels.none { it.name.startsWith("half") })
    }

    @Test fun hidingSavesTheWorldBetweenTicksBeforeItReturns() = fly { app, host ->
        val saved = savedMidTick(app, host) { app.hidden() }
        assertTrue(saved.vessels.map { it.name }.toString(), saved.vessels.none { it.name.startsWith("half") })
    }

    @Test fun leavingWithTheServerStoppedStillSavesAtOnce() = fly { app, host ->
        val job = GameSession::class.java.getDeclaredField("serverJob").apply { isAccessible = true }.get(app.session) as Job
        job.cancelAndJoin()
        val started = System.nanoTime()
        app.navigateTo(AppScreen.MENU)
        assertTrue("waited for a server that had stopped", (System.nanoTime() - started) / 1e6 < 1_500)
        assertTrue(WorldStore(host.world, "solo.json").load().isSuccess)
    }

    @Test fun leavingWithTheServerStuckStillSaves() = fly { app, host ->
        val stuck = java.util.concurrent.CountDownLatch(1)
        app.session!!.betweenTicks { stuck.await(20, java.util.concurrent.TimeUnit.SECONDS) }
        try {
            val started = System.nanoTime()
            app.navigateTo(AppScreen.MENU)
            assertTrue("hung", (System.nanoTime() - started) / 1e9 < 10)
            assertNull(app.session)
            assertTrue(WorldStore(host.world, "solo.json").load().isSuccess)
        } finally {
            stuck.countDown()
        }
    }

    @Test fun theAutosaveFiresWaitsForOneGoingOnAndStopsWithTheFlight() = fly(autosaveMillis = 50) { app, host ->
        withTimeout(10_000) { while (host.world.writes.get() < 3) delay(10) }
        val job = field(app, "autosave") as Job
        val saver = field(app, "saver")!!
        fun asked() = (saver.javaClass.getDeclaredField("tickets").apply { isAccessible = true }.get(saver) as com.rm.apogee.platform.AtomicLong).get()

        val gate = java.util.concurrent.CountDownLatch(1)
        host.world.gate = gate
        withTimeout(10_000) { while (host.world.waiting.get() == 0) delay(10) }
        val before = asked()
        delay(500)
        assertEquals("another was started with one still being written", before, asked())
        host.world.gate = null
        gate.countDown()
        withTimeout(10_000) { while (asked() < before + 2) delay(10) }

        app.navigateTo(AppScreen.MENU)
        assertTrue(job.isCancelled)
        delay(200)
        val after = asked()
        delay(300)
        assertEquals("saved with the flight over", after, asked())
    }

    @Test fun theSavePointIsOnlyLookedForWhenItMayHaveChanged() = fly { app, host ->
        fun point() = app.javaClass.getDeclaredMethod("currentSavePoint").apply { isAccessible = true }.invoke(app)
        assertNull(point())
        val listed = host.world.listed.get()
        repeat(100) { point() }
        assertEquals(listed, host.world.listed.get())

        call(app, "takeSavePoint")
        withTimeout(10_000) { while (point() == null) delay(10) }
        call(app, "loadSavePoint")
        assertNotNull(app.session)
        assertNotNull("still there once loaded", point())

        app.navigateTo(AppScreen.WORLDS)
        app.javaClass.getDeclaredMethod("newWorld", String::class.java).apply { isAccessible = true }.invoke(app, "Two")
        assertNull("another universe has none", point())
        play(app, slot(host, "solo"))
        assertNotNull("and back", point())
        delete(app, slot(host, "solo"))
        assertNull("deleted", point())
        app.importFile("""{ "catalogHash": "", "universeTime": 0.0, "nextVesselId": 1 }""", "Three.json")
        assertEquals("Three", slot(host, "solo-3").name)
        assertNull("imported", point())
    }

    @Test fun aFullStoreLeavesTheUniversesAsTheyWere() = runBlocking {
        val host = Host(scope)
        val app = ApogeeApp(host)
        val imported = """{ "catalogHash": "", "universeTime": 0.0, "nextVesselId": 1 }"""
        fun shown() = (field(app, "worldsShown") as List<*>).map { (it as com.rm.apogee.core.world.WorldSlots.Slot).name }
        fun make(name: String) = app.javaClass.getDeclaredMethod("newWorld", String::class.java).apply { isAccessible = true }.invoke(app, name)
        try {
            app.navigateTo(AppScreen.WORLDS)
            make("Two")
            assertEquals(listOf("Universe 1", "Two"), shown())
            assertEquals("solo-2", host.settings.sandboxWorld)

            host.world.full = true
            make("Three")
            assertEquals("Couldn't make that universe", host.toasts.last())
            app.javaClass.getDeclaredMethod("renameWorld", slot(host, "solo-2").javaClass, String::class.java)
                .apply { isAccessible = true }.invoke(app, slot(host, "solo-2"), "Luna")
            assertEquals("Couldn't rename Two", host.toasts.last())
            app.importFile(imported, "Four.json")
            assertEquals("Couldn't keep that universe", host.toasts.last())
            delete(app, slot(host, "solo-2"))
            assertEquals("Couldn't delete Two", host.toasts.last())
            assertEquals(listOf("Universe 1", "Two"), shown())
            assertEquals(shown(), com.rm.apogee.core.world.WorldSlots(host.world, "solo").list().map { it.name })
            assertEquals("solo-2", host.settings.sandboxWorld)

            // No room to remember which is played, so only until the app closes.
            host.world.full = false
            host.settingsFull = true
            play(app, slot(host, "solo"))
            assertEquals("solo", host.settings.sandboxWorld)

            host.settingsFull = false
            play(app, slot(host, "solo-2"))
            delete(app, slot(host, "solo-2"))
            assertEquals(listOf("Universe 1"), shown())
            assertEquals("solo", host.settings.sandboxWorld)
        } finally {
            scope.cancel()
        }
    }

    private fun slot(host: Host, id: String) = com.rm.apogee.core.world.WorldSlots(host.world, "solo").list().single { it.id == id }
    private fun play(app: ApogeeApp, slot: com.rm.apogee.core.world.WorldSlots.Slot) {
        app.javaClass.getDeclaredMethod("playWorld", slot.javaClass).apply { isAccessible = true }.invoke(app, slot)
    }
    private fun delete(app: ApogeeApp, slot: com.rm.apogee.core.world.WorldSlots.Slot) {
        app.javaClass.getDeclaredMethod("deleteWorld", slot.javaClass).apply { isAccessible = true }.invoke(app, slot)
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

    @Test fun aPinnedFeatIsKeptWithItsCareerUntilItsEarned() = runBlocking {
        val host = Host(scope)
        host.settings.careerMode = true
        val feat = com.rm.apogee.core.career.Feat.HOP
        fun pin(app: ApogeeApp, career: String) = app.javaClass
            .getDeclaredMethod("pin", String::class.java, com.rm.apogee.core.career.Feat::class.java)
            .apply { isAccessible = true }.invoke(app, career, feat)
        val first = ApogeeApp(host)
        first.navigateTo(AppScreen.PLAY)
        assertNull("nothing pinned in a career from before pins", field(first, "careerGoal"))
        pin(first, "career")

        val app = ApogeeApp(host)
        try {
            app.navigateTo(AppScreen.PLAY)
            assertEquals("still there after starting again", feat, field(app, "careerGoal"))
            // In flight it comes with the career.
            app.navigateTo(AppScreen.FLIGHT)
            val hud = field(app, "hudState") as HudState
            withTimeout(20_000) { while (hud.goal == null) { call(app, "frameTick"); delay(10) } }
            assertEquals(feat, hud.goal)
            hud.statusOpen = HudState.STATUS_GOAL
            val world = field(app, "soloWorld") as World
            val career = world.program!!.careerOf(host.settings.clientId)
            app.session!!.takeBetweenTicks(5_000L) {
                world.program!!.restore(listOf(career.copy(feats = mapOf(feat.id to 0))), emptyList())
            }
            withTimeout(20_000) { while (hud.goal != null) { call(app, "frameTick"); delay(10) } }
            assertNull("its detail closes with it", hud.statusOpen)
            app.navigateTo(AppScreen.PLAY)
            assertNull("earned", field(app, "careerGoal"))

            // Another career has its own, and takes it along when it's deleted.
            call(app, "newWorld", "Second")
            assertNull(field(app, "careerGoal"))
            pin(app, "career-2")
            call(app, "refreshProgram")
            assertEquals(feat, field(app, "careerGoal"))
            val slot = com.rm.apogee.core.world.WorldSlots(host.world, "career").find("career-2")
            app.javaClass.getDeclaredMethod("deleteWorld", slot.javaClass).apply { isAccessible = true }.invoke(app, slot)
            assertFalse(host.settings.careerPins, "career-2" in host.settings.careerPins)

            call(app, "switchMode", false)
            assertNull("none in the sandbox", field(app, "careerGoal"))
        } finally {
            app.navigateTo(AppScreen.MENU)
            scope.cancel()
        }
    }

    @Test fun keysFlyButNotWhileTyping() = fly { app, _ ->
        val hud = field(app, "hudState") as HudState
        withTimeout(20_000) { while (!hud.warpAllowed || app.padMode() != com.rm.apogee.input.PadMode.FLIGHT) { call(app, "frameTick"); delay(10) } }
        fun press(code: String): Boolean { val used = app.key(code, true); app.key(code, false); return used }
        suspend fun warpIs(rate: Double) = withTimeout(20_000) { while (hud.warpRequested != rate) { call(app, "frameTick"); delay(10) } }
        assertTrue(press("Period")); warpIs(2.0)
        assertTrue(press("Period")); warpIs(4.0)
        assertTrue(press("Comma")); warpIs(2.0)
        assertTrue(press("KeyN")); warpIs(1.0)

        // Held down, a key works once.
        app.key("KeyT", true); app.key("KeyT", true); app.key("KeyT", false)
        assertTrue(hud.sasEnabled)

        val typing = com.rm.apogee.ui.components.Typing
        val fields = typing.javaClass.getDeclaredField("fields").apply { isAccessible = true }
        for ((where, set) in listOf<Pair<String, (Boolean) -> Unit>>(
            "chat" to { on -> hud.chatOpen = on },
            "a text field" to { on -> fields.setInt(typing, if (on) 1 else 0) },
        )) {
            set(true)
            try {
                for (code in listOf("KeyT", "Period", "KeyN", "KeyL", "Digit1", "KeyB", "KeyJ", "KeyH", "KeyK", "Space", "KeyG")) {
                    assertFalse("$code in $where", press(code))
                }
            } finally {
                set(false)
            }
        }
        repeat(20) { call(app, "frameTick"); delay(10) }
        assertTrue("SAS as it was", hud.sasEnabled)
        assertEquals(1.0, hud.warpRequested, 0.0)

        // Where the warp button isn't shown, its keys do nothing.
        hud.warpAllowed = false
        press("Period")
        repeat(20) { call(app, "frameTick"); delay(10) }
        assertEquals(1.0, hud.warpRequested, 0.0)
    }

    @Test fun keysLeaveTheCraftAloneWhileAPanelIsOpen() = fly { app, _ ->
        val hud = field(app, "hudState") as HudState
        suspend fun frames(until: () -> Boolean = { false }) { var n = 0; while (n++ < 20 && !until()) { call(app, "frameTick"); delay(10) } }
        withTimeout(60_000) { while (app.padMode() != com.rm.apogee.input.PadMode.FLIGHT) { call(app, "frameTick"); delay(10) } }
        fun press(code: String): Boolean { val used = app.key(code, true); app.key(code, false); return used }
        val panels = listOf<Pair<String, (Boolean) -> Unit>>(
            "flight menu" to { on -> hud.exitMenuOpen = on },
            "program" to { on -> hud.programOpen = on },
            "logbook" to { on -> hud.logbookOpen = on },
            "grand tour" to { on -> hud.tourOpen = on },
            "craft list" to { on -> hud.craftListOpen = on },
            "warp picker" to { on -> hud.warpPickerOpen = on },
            "light settings" to { on -> hud.lightPickerOpen = on },
            "retire question" to { on -> hud.retireAsked = on },
            "crew card" to { on -> hud.statusOpen = if (on) HudState.STATUS_CREW else null },
            "goal card" to { on -> hud.statusOpen = if (on) HudState.STATUS_GOAL else null },
        )
        val stage = app.session!!.telemetry.stage
        val sas = hud.sasEnabled
        val map = hud.mapMode
        for ((name, set) in panels) {
            // Held as it opens, they're let go.
            assertTrue(app.key("ShiftLeft", true)); assertTrue(app.key("KeyD", true)); assertTrue(app.key("KeyT", true))
            assertEquals(1f, field(app, "commandedYaw") as Float, 0f)
            set(true)
            for (code in listOf("ShiftLeft", "KeyD", "KeyT")) assertFalse("$code up over the $name", app.key(code, false))
            assertEquals("$name steering", 0f, field(app, "commandedYaw") as Float, 0f)
            val throttle = hud.throttle
            for (code in listOf("KeyT", "KeyM", "KeyZ", "KeyC", "ShiftLeft", "KeyW", "Period")) assertFalse("$code over the $name", press(code))
            // Still down when it closes, a key does nothing until it's pressed again.
            assertFalse("Space over the $name", app.key("Space", true))
            assertFalse(app.key("KeyZ", true))
            frames()
            assertEquals(name, throttle, hud.throttle, 0f)
            app.javaClass.getDeclaredMethod("flightBack").apply { isAccessible = true }.invoke(app)
            assertFalse("Esc closes the $name", hud.panelOpen)
            app.key("Space", true); app.key("KeyZ", true)
            app.key("Space", false); app.key("KeyZ", false)
            assertEquals(name, throttle, hud.throttle, 0f)
            assertEquals("$name SAS", sas, hud.sasEnabled)
            assertEquals("$name map", map, hud.mapMode)
            frames()
            assertEquals("staged behind the $name", stage, app.session!!.telemetry.stage)
        }
        // The opened strip stays up while flying, as with a controller.
        hud.stripOpen = true
        press("KeyZ")
        assertEquals(1f, hud.throttle, 0f)
        press("KeyX")
        assertTrue(press("Space"))
        withTimeout(20_000) { while (app.session!!.telemetry.stage == stage) { call(app, "frameTick"); delay(10) } }
    }

    /** Opened in flight once a medal, again for a better one, and at the next flight if it was left before then. */
    @Test fun theGrandToursPageOpensOnceForEachMedal() = fly { app, host ->
        val hud = field(app, "hudState") as HudState
        val worlds = listOf("luna", "rubra", "celer", "crusta", "fornax", "aurantia", "cicatrix")
        fun earn(count: Int?) {
            val session = app.session!!
            val client = session.javaClass.getDeclaredField("client").apply { isAccessible = true }.get(session) as com.rm.apogee.net.GameClient
            val tour = count?.let { com.rm.apogee.core.career.GrandTour(worlds.take(it), 9.0e6, 1.0e7, "Ada Mercer", "Lander") }
            client.javaClass.getDeclaredField("career").apply { isAccessible = true }
                .set(client, com.rm.apogee.core.career.CareerState("me", grandTour = tour))
        }
        // On the pad, asleep or awake, with nothing up, so only the page's own two seconds are waited for.
        suspend fun opens(within: Long = 4): Boolean {
            val until = System.nanoTime() + within * 1_000_000_000L
            while (!hud.tourOpen && System.nanoTime() < until) { hud.banner = null; call(app, "frameTick"); delay(10) }
            return hud.tourOpen
        }
        suspend fun flying() = withTimeout(60_000) {
            fun down() = app.session!!.controlledGrounded || app.session!!.controlledParked
            while (app.padMode() != com.rm.apogee.input.PadMode.FLIGHT || !hud.nothingUp || !down()) { hud.banner = null; call(app, "frameTick"); delay(10) }
        }
        flying()
        suspend fun again() {
            app.navigateTo(AppScreen.MENU)
            assertFalse(hud.tourOpen)
            app.navigateTo(AppScreen.FLIGHT)
            groundReady(app.session!!)
            flying()
        }
        fun state() = "grounded=${app.session!!.controlledGrounded} parked=${app.session!!.controlledParked} up=${hud.nothingUp} speed=${hud.telemetry.surfaceSpeed} height=${hud.telemetry.heightAboveGround}"

        earn(null)
        assertFalse("nothing earned", opens())
        // Earned with the flight menu up, then left.
        hud.exitMenuOpen = true
        earn(3)
        assertFalse("over the flight menu", opens())
        again()
        earn(3)
        assertTrue("at the next flight: ${state()}", opens(30))
        assertTrue(hud.closePanel())
        assertFalse("a second time", opens())
        earn(4)
        assertFalse("for no better a medal", opens())
        again()
        earn(4)
        assertFalse("again after leaving", opens())
        earn(5)
        assertTrue("for silver: ${state()}", opens(30))
        // Reverted to before it, then earned again.
        earn(null)
        call(app, "frameTick")
        assertFalse("taken back while it's open", hud.tourOpen)
        earn(3)
        assertTrue("earned again: ${state()}", opens(30))
        assertTrue(host.settings.toursShown.endsWith("=${com.rm.apogee.core.career.Grade.BRONZE.ordinal}"))
    }

    @Test fun aKeyboardsKeysHaveTheBrowsersNames() {
        val keys = mapOf(
            androidx.compose.ui.input.key.Key.Period to "Period", androidx.compose.ui.input.key.Key.Comma to "Comma",
            androidx.compose.ui.input.key.Key.One to "Digit1", androidx.compose.ui.input.key.Key.Three to "Digit3",
            androidx.compose.ui.input.key.Key.N to "KeyN", androidx.compose.ui.input.key.Key.Spacebar to "Space",
        )
        for ((key, code) in keys) assertEquals(code, keyCode(key))
    }

    /** A solo flight, up and running, then left. */
    private fun fly(autosaveMillis: Long = 60_000L, test: suspend CoroutineScope.(ApogeeApp, Host) -> Unit) = runBlocking {
        val host = Host(scope, autosaveMillis)
        val app = ApogeeApp(host)
        try {
            app.navigateTo(AppScreen.FLIGHT)
            assertNotNull(app.session)
            groundReady(app.session!!)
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

    private fun call(app: ApogeeApp, name: String, with: Any) {
        app.javaClass.declaredMethods.single { it.name == name && it.parameterCount == 1 }.apply { isAccessible = true }.invoke(app, with)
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
        /** A write waits for this while it's set. */
        @Volatile var gate: java.util.concurrent.CountDownLatch? = null
        val waiting = java.util.concurrent.atomic.AtomicInteger()
        val writes = java.util.concurrent.atomic.AtomicInteger()
        val listed = java.util.concurrent.atomic.AtomicInteger()
        override fun names(): List<String> { listed.incrementAndGet(); return files.keys.toList() }
        override fun write(name: String, text: String) {
            if (full) throw Throwable("No room")
            gate?.let { waiting.incrementAndGet(); it.await(10, java.util.concurrent.TimeUnit.SECONDS) }
            files[name] = text
            writes.incrementAndGet()
        }
        override fun delete(name: String) = files.remove(name) != null
        override fun exists(name: String) = files.containsKey(name)
        override fun lastModified(name: String) = 0L
        override fun size(name: String) = files[name]?.length?.toLong() ?: 0L
        override fun path(name: String) = name
    }

    private class Host(override val scope: CoroutineScope, override val autosaveMillis: Long = 60_000L) : AppHost {
        /** Settings can't be kept while it's set. */
        @Volatile var settingsFull = false
        val world = Files()
        private val folders = HashMap<String, Folder>()
        override val settings = GameSettings(object : Preferences {
            private val values = HashMap<String, Any>()
            override fun getString(key: String, default: String?) = values[key] as? String ?: default
            override fun getBoolean(key: String, default: Boolean) = values[key] as? Boolean ?: default
            override fun getFloat(key: String, default: Float) = values[key] as? Float ?: default
            override fun getInt(key: String, default: Int) = values[key] as? Int ?: default
            override fun putString(key: String, value: String?) {
                if (settingsFull) throw Throwable("No room")
                if (value == null) values.remove(key) else values[key] = value
            }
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

/** Nothing draws here, so the ground the flight waits for is said to be built. */
private fun groundReady(session: GameSession) {
    val builder = com.rm.apogee.game.TerrainBuilder(com.rm.apogee.render.TerrainSource(), com.rm.apogee.render.QualityTier.entries.first())
    builder.javaClass.getDeclaredField("patchReady").apply { isAccessible = true }.setBoolean(builder, true)
    session.javaClass.getDeclaredField("terrainBuilder").apply { isAccessible = true }.set(session, builder)
}
