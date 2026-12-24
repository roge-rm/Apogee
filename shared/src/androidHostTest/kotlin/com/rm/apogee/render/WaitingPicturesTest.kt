package com.rm.apogee.render

import androidx.compose.ui.graphics.ImageBitmap
import com.rm.apogee.core.craft.StockCraft
import com.rm.apogee.core.part.StockParts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** A picture caught by the graphics going is drawn once they're back. */
class WaitingPicturesTest {
    private fun waiting(): PartThumbnails {
        val pictures = PartThumbnails(object : PictureStore {
            override fun load(folder: String, key: String): ImageBitmap? = null
            override fun save(folder: String, key: String, argb: IntArray, size: Int) {}
        })
        pictures.requestCraft(StockCraft.sounder(), StockParts.catalog)
        val deadline = System.currentTimeMillis() + 10_000
        while (!pictures.waiting && System.currentTimeMillis() < deadline) Thread.sleep(5)
        assertTrue("queued", pictures.waiting)
        return pictures
    }

    @Test
    fun `one that fails or comes back empty without a context waits again`() {
        val pictures = waiting()
        val asked = ArrayList<String>()
        pictures.drawWaiting(3, { true }) { asked += it.key; error("Failed to compile") }
        assertTrue(pictures.waiting)
        pictures.drawWaiting(3, { true }) { asked += it.key; IntArray(it.size * it.size) }
        assertTrue(pictures.waiting)
        assertEquals("the same one, once a turn", 2, asked.size)
        assertEquals(1, asked.toSet().size)
    }

    @Test
    fun `a real failure isn't hidden or tried again`() {
        val pictures = waiting()
        assertTrue(runCatching { pictures.drawWaiting(1, { false }) { error("broken") } }.isFailure)
        assertFalse(pictures.waiting)
    }
}
