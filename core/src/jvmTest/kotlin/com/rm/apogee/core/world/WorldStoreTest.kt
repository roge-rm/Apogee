package com.rm.apogee.core.world

import com.rm.apogee.core.craft.StockCraft
import com.rm.apogee.core.part.StockParts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WorldStoreTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val catalog = StockParts.catalog

    private fun world(): World {
        val world = World.default(catalog)
        world.spawnOnSurface(StockCraft.starterRocket(catalog), World.launchSites.first())
            .owner = "Alice"
        repeat(120) { world.step(1.0 / 60.0) }
        return world
    }

    private fun store() = WorldStore(File(folder.newFolder("state"), "world.json"))

    @Test
    fun `a world survives a save and load`() {
        val store = store()
        assertFalse("nothing saved yet", store.exists)

        store.save(world().save()).getOrThrow()
        assertTrue(store.exists)

        val loaded = store.load().getOrThrow()
        assertEquals(1, loaded.vessels.size)
        assertEquals("Alice", loaded.vessels.first().owner)
    }

    @Test
    fun `saving twice keeps one step back`() {
        val store = store()
        val first = world()
        store.save(first.save()).getOrThrow()

        val second = world()
        repeat(600) { second.step(1.0 / 60.0) }
        store.save(second.save()).getOrThrow()

        val opened = store.open() as WorldStore.Opened.Loaded
        val loaded = opened.save
        val warning = opened.warning
        assertNull(warning)
        assertEquals(second.time, loaded.universeTime, 1e-9)
    }

    @Test
    fun `a corrupt save falls back to the backup`() {
        val store = store()
        val original = world()
        store.save(original.save()).getOrThrow()
        // A second save is what creates the backup of the first.
        store.save(original.save()).getOrThrow()

        // Something truncated the live file.
        File(store.path).writeText("{ this is not a world")

        val opened = store.open() as WorldStore.Opened.Loaded
        val loaded = opened.save
        val warning = opened.warning
        assertNotNull("should say it fell back: $warning", warning)
        assertEquals(
            "and the recovered world should be the real one",
            original.vessels.size,
            loaded.vessels.size,
        )
    }

    @Test
    fun `an empty directory loads as nothing instead of failing`() {
        assertEquals("a first run has no world to load", WorldStore.Opened.Nothing, store().open())
    }

    @Test
    fun `a failed load doesn't throw`() {
        val store = store()
        File(store.path).parentFile.mkdirs()
        File(store.path).writeText("nonsense")
        assertTrue(store.load().isFailure)
    }

    private fun names(store: WorldStore) = File(store.path).parentFile.list()!!.toSet()

    @Test
    fun `a corrupt save is kept when the backup is used`() {
        val store = store()
        store.save(world().save()).getOrThrow()
        store.save(world().save()).getOrThrow()
        File(store.path).writeText("{ this is not a world")

        store.open()
        store.save(world().save()).getOrThrow()

        assertEquals("{ this is not a world", File(store.path + ".unreadable").readText())
        // The good backup wasn't replaced by the corrupt save.
        File(store.path).writeText("broken again")
        assertTrue(store.open() is WorldStore.Opened.Loaded)
        assertEquals("the first bad file is still there", "{ this is not a world", File(store.path + ".unreadable").readText())
        assertEquals("broken again", File(store.path + ".unreadable-2").readText())
    }

    @Test
    fun `a save and backup that can't be read are both kept under other names`() {
        val store = store()
        val bytes = byteArrayOf(0, -1, -2, 7)
        File(store.path).writeBytes(bytes)
        File(store.path + ".bak").writeText("also nonsense")

        assertEquals(WorldStore.Opened.SetAside, store.open())
        assertEquals(setOf("world.json.unreadable", "world.json.bak.unreadable"), names(store))
        assertTrue("every byte kept", bytes.contentEquals(File(store.path + ".unreadable").readBytes()))
        assertEquals("and it opens as new from then on", WorldStore.Opened.Nothing, store.open())
    }

    @Test
    fun `a file that can't be renamed is left where it is`() {
        val files = hashMapOf("world.json" to "nonsense")
        val full = object : com.rm.apogee.core.Folder {
            override fun names() = files.keys.toList()
            override fun read(name: String) = files[name]
            override fun write(name: String, text: String) = error("No room")
            override fun delete(name: String) = files.remove(name) != null
            override fun exists(name: String) = name in files
            override fun lastModified(name: String) = 0L
            override fun size(name: String) = 0L
            override fun path(name: String) = name
        }
        assertEquals(WorldStore.Opened.Stuck, WorldStore(full, "world.json").open())
        assertEquals("nonsense", files["world.json"])
    }

    @Test
    fun `a newer version's save is left alone, readable or not`() {
        val store = store()
        store.save(world().save()).getOrThrow()
        val good = File(store.path).readText()
        File(store.path + ".bak").writeText(good)
        val newer = WorldSave.FORMAT_VERSION + 1
        val text = good.replace("\"formatVersion\": ${WorldSave.FORMAT_VERSION}", "\"formatVersion\": $newer")
        // The version is only written when it isn't the default.
        val asNewer = if (text != good) text else good.replaceFirst("{", "{ \"formatVersion\": $newer,")
        for (save in listOf(asNewer, "{ \"formatVersion\": $newer, \"vessels\": \"packed another way\" }")) {
            File(store.path).writeText(save)
            assertEquals(newer, (store.open() as WorldStore.Opened.Newer).formatVersion)
            assertEquals(save, File(store.path).readText())
            assertEquals(setOf("world.json", "world.json.bak"), names(store))
            assertTrue(store.load().exceptionOrNull() is NewerSaveException)
        }
        // The same when only the backup is newer.
        File(store.path).writeText("nonsense")
        File(store.path + ".bak").writeText(asNewer)
        assertTrue(store.open() is WorldStore.Opened.Newer)
        assertEquals(setOf("world.json", "world.json.bak"), names(store))
    }

    @Test
    fun `a copy is kept once`() {
        val store = store()
        store.save(world().save()).getOrThrow()
        assertTrue(store.keepCopy())
        assertTrue(store.keepCopy())
        assertEquals(setOf("world.json", "world.json.kept"), names(store))
        store.save(world().save()).getOrThrow()
        File(store.path).appendText("\n")
        assertTrue(store.keepCopy())
        assertTrue("world.json.kept-2" in names(store))
    }

    @Test
    fun `a full browser storage fails without throwing`() {
        val files = hashMapOf<String, String>()
        var full = false
        val storage = object : com.rm.apogee.core.Folder {
            override fun names() = files.keys.toList()
            override fun read(name: String) = files[name]
            // Not an Exception, as the browser's isn't.
            override fun write(name: String, text: String) { if (full) throw Throwable("No room"); files[name] = text }
            override fun delete(name: String) = files.remove(name) != null
            override fun exists(name: String) = name in files
            override fun lastModified(name: String) = 0L
            override fun size(name: String) = 0L
            override fun path(name: String) = name
        }
        val store = WorldStore(storage, "world.json")
        store.save(world().save()).getOrThrow()
        full = true
        assertTrue(store.save(world().save()).isFailure)
        assertFalse(store.keepCopy())
        files["world.json"] = "nonsense"
        assertEquals(WorldStore.Opened.Stuck, store.open())
        assertEquals("nonsense", files["world.json"])
    }
}
