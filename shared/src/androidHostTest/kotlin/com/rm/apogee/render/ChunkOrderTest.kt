package com.rm.apogee.render

import org.junit.Assert.assertEquals
import org.junit.Test

class ChunkOrderTest {

    @Test
    fun `chunks go nearest first, one shader's after the other's`() {
        val order = ChunkOrder()
        repeat(2) {
            order.clear()
            order.add(0, 900.0, ChunkShade.PLAIN)
            order.add(1, 5.0, ChunkShade.TSUNAMI)
            order.add(2, -40.0, ChunkShade.PLAIN)
            order.add(3, 1.5e6, ChunkShade.PLAIN)
            order.add(4, 2.0, ChunkShade.TSUNAMI)
            order.add(5, 60.0, ChunkShade.PLAIN)
            order.add(6, 1.0, ChunkShade.COAST)
            order.sort()
            assertEquals(listOf(2, 5, 0, 3, 6, 4, 1), (0 until order.size).map(order::index))
            assertEquals(List(4) { ChunkShade.PLAIN } + ChunkShade.COAST + List(2) { ChunkShade.TSUNAMI }, (0 until order.size).map(order::shade))
        }
    }

    @Test
    fun `it holds any number of chunks`() {
        val order = ChunkOrder()
        for (k in 0 until 1_000) order.add(k, (999 - k) * 10.0, ChunkShade.PLAIN)
        order.sort()
        assertEquals((999 downTo 0).toList(), (0 until order.size).map(order::index))
    }
}
