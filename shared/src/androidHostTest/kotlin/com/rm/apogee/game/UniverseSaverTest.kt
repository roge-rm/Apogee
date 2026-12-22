package com.rm.apogee.game

import com.rm.apogee.game.UniverseSaver.Outcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class UniverseSaverTest {
    private val saver = UniverseSaver()

    @Test
    fun `an older save never lands after a newer one`() {
        var file = ""
        val autosave = saver.ticket()
        val leaving = saver.ticket()
        assertEquals(Outcome.Saved, saver.write("solo", leaving) { file = "left" })
        assertEquals(Outcome.Stale, saver.write("solo", autosave) { file = "autosave" })
        assertEquals("left", file)
        assertEquals(Outcome.Saved, saver.write("solo", saver.ticket()) { file = "later" })
    }

    @Test
    fun `a newer save that failed still keeps an older one out`() {
        val autosave = saver.ticket()
        saver.write("solo", saver.ticket()) { error("No room") }
        assertEquals(Outcome.Stale, saver.write("solo", autosave) {})
    }

    @Test
    fun `universes and save points don't hold each other back`() {
        val first = saver.ticket()
        saver.write("solo-2", saver.ticket()) {}
        saver.write("solo-savepoint", saver.ticket()) {}
        assertEquals(Outcome.Saved, saver.write("solo", first) {})
    }

    @Test
    fun `a save on its way doesn't bring back a deleted universe`() {
        val autosave = saver.ticket()
        saver.delete("solo-2") {}
        assertEquals(Outcome.Stale, saver.write("solo-2", autosave) {})
        assertEquals("and a new one under the same name saves", Outcome.Saved, saver.write("solo-2", saver.ticket()) {})
    }

    @Test
    fun `a save waits for the one being written`() {
        val writing = CountDownLatch(1)
        val release = CountDownLatch(1)
        val order = java.util.Collections.synchronizedList(ArrayList<String>())
        val autosave = saver.ticket()
        val slow = thread {
            saver.write("solo", autosave) { writing.countDown(); release.await(10, TimeUnit.SECONDS); order += "autosave" }
        }
        assertTrue(writing.await(10, TimeUnit.SECONDS))
        // A ticket is there at once, however long the write takes.
        val leaving = saver.ticket()
        val leave = thread { saver.write("solo", leaving) { order += "left" } }
        leave.join(100)
        assertTrue(order.isEmpty())
        release.countDown()
        slow.join(10_000); leave.join(10_000)
        assertEquals(listOf("autosave", "left"), order)
    }

    @Test
    fun `a failure that isn't an Exception is still an outcome`() {
        val full = Throwable("No room")
        val outcome = saver.write("solo", saver.ticket()) { throw full } as Outcome.Failed
        assertEquals(full, outcome.cause)
        assertEquals(Outcome.Saved, saver.write("solo", saver.ticket()) {})
    }

    @Test
    fun `a failure is the first until a save works again`() {
        fun fail() = (saver.write("solo", saver.ticket()) { error("No room") } as Outcome.Failed).first
        assertTrue(fail())
        assertFalse(fail())
        assertFalse(fail())
        saver.write("solo", saver.ticket()) {}
        assertTrue(fail())
    }
}
