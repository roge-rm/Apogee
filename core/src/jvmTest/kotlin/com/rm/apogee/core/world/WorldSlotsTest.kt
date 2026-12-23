package com.rm.apogee.core.world

import com.rm.apogee.core.FileFolder
import com.rm.apogee.core.part.StockParts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** More than one world of each kind, kept apart, named, and deleted. */
class WorldSlotsTest {
    private fun folder() = FileFolder(kotlin.io.path.createTempDirectory("slots").toFile())

    @Test
    fun `the first world is there from the start, and new ones keep apart from it and the career`() {
        val folder = folder()
        val sandbox = WorldSlots(folder, "solo")
        val career = WorldSlots(folder, "career")
        assertEquals(listOf("Universe 1"), sandbox.list().map { it.name })

        val world = World.default(StockParts.catalog)
        sandbox.store(sandbox.list().first()).save(world.save())
        val second = sandbox.create("Moon base")
        assertEquals(listOf("Universe 1", "Moon base"), sandbox.list().map { it.name })
        assertEquals("solo-2", second.id)
        assertFalse("nothing saved in it yet", sandbox.store(second).exists)
        assertEquals("the career has its own", listOf("Career 1"), career.list().map { it.name })

        sandbox.rename(second, "Luna")
        assertEquals("Luna", sandbox.find("solo-2").name)
    }

    @Test
    fun `deleting a world takes its save point too, and the first is only emptied`() {
        val folder = folder()
        val slots = WorldSlots(folder, "solo")
        val world = World.default(StockParts.catalog).save()
        val second = slots.create("Two")
        slots.store(second).save(world)
        slots.savePointStore(second).save(world)
        slots.delete(second)
        assertEquals(listOf("solo"), slots.list().map { it.id })
        assertFalse(folder.exists("solo-2-savepoint.json"))

        val first = slots.list().first()
        slots.store(first).save(world)
        assertTrue(slots.store(first).exists)
        slots.delete(first)
        assertEquals("still there, empty", 1, slots.list().size)
        assertFalse(slots.store(first).exists)
    }

    @Test
    fun `deleting a world takes its set-aside files, and no other world's`() {
        val folder = folder()
        val slots = WorldSlots(folder, "solo")
        fun files(id: String) = listOf(
            "$id.json", "$id.json.bak", "$id.json.unreadable", "$id.json.unreadable-2", "$id.json.bak.unreadable",
            "$id.json.kept", "$id-savepoint.json", "$id-savepoint.json.unreadable", "$id-savepoint.json.bak.unreadable",
            "$id-savepoint.txt",
        )
        val ids = listOf("solo", "solo-2", "solo-10")
        for (id in ids) files(id).forEach { folder.write(it, "x") }
        slots.delete(slots.find("solo"))
        assertEquals((files("solo-2") + files("solo-10")).toSet(), folder.names().toSet())
        slots.delete(slots.find("solo-2"))
        assertEquals((files("solo-10") + "worlds.json").toSet(), folder.names().toSet())
    }

    /** Writing [refused] fails with no Exception, as in a full browser storage. */
    private class Full(private val folder: com.rm.apogee.core.Folder, var refused: (String) -> Boolean = { false }) :
        com.rm.apogee.core.Folder by folder {
        override fun write(name: String, text: String) { if (refused(name)) throw Throwable("No room"); folder.write(name, text) }
    }

    private fun fails(block: () -> Unit) = assertTrue("didn't fail", runCatching(block).isFailure)

    @Test
    fun `a world there's no room for leaves nothing behind`() {
        val save = World.default(StockParts.catalog).save()
        for (refused in listOf("solo-2.json", "worlds.json")) {
            val folder = Full(folder()) { it == refused }
            val slots = WorldSlots(folder, "solo")
            fails { slots.create("Moon base", save) }
            assertEquals(refused, listOf("Universe 1"), slots.list().map { it.name })
            assertTrue(folder.names().toString(), folder.names().isEmpty())
            folder.refused = { false }
            val made = slots.create("Moon base", save)
            assertEquals("solo-2", made.id)
            assertTrue(slots.store(made).load().isSuccess)
        }
    }

    @Test
    fun `a rename there's no room for keeps the old name`() {
        val folder = Full(folder())
        val slots = WorldSlots(folder, "solo")
        val second = slots.create("Two")
        folder.refused = { true }
        fails { slots.rename(second, "Luna") }
        assertEquals("Two", slots.find("solo-2").name)
    }

    @Test
    fun `a world whose file can't be deleted keeps its name`() {
        val files = folder()
        val stuck = object : com.rm.apogee.core.Folder by files { override fun delete(name: String) = false }
        val slots = WorldSlots(stuck, "solo")
        val second = slots.create("Two", World.default(StockParts.catalog).save())
        fails { slots.delete(second) }
        assertEquals("Two", slots.find("solo-2").name)
    }
}
