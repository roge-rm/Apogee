package com.rm.apogee.core.world

import com.rm.apogee.core.craft.CraftDesign
import com.rm.apogee.core.craft.StockCraft
import com.rm.apogee.core.orbit.Orbit
import com.rm.apogee.core.part.StockParts
import org.junit.Assert.assertTrue
import org.junit.Test

/** Working out the joints of several different craft at once takes no more memory a tick than of alike ones. */
class StressOrderTest {
    private val catalog = StockParts.catalog

    /** Bytes a tick with [designs] awake in orbit, well apart. */
    private fun bytesPerTick(designs: List<CraftDesign>): Double {
        val threads = java.lang.management.ManagementFactory.getThreadMXBean() as com.sun.management.ThreadMXBean
        val world = World.default(catalog)
        val mu = world.system.body("terra").gravitationalParameter
        val craft = designs.mapIndexed { i, design -> world.spawnInOrbit(design, "terra", Orbit.circular(900_000.0 + 50_000.0 * i, mu)) }
        fun run(ticks: Int) = repeat(ticks) {
            // Turning gently, so none is put on rails.
            for (c in craft) { c.control.sasEnabled = false; c.control.pitch = 0.1 }
            world.step(1.0 / 60.0)
        }
        run(300)
        val id = Thread.currentThread().threadId()
        val before = threads.getThreadAllocatedBytes(id)
        run(300)
        return (threads.getThreadAllocatedBytes(id) - before) / 300.0
    }

    @Test
    fun `different craft awake together keep their own joint order`() {
        val a = StockCraft.moonshot(catalog)
        val b = StockCraft.wayfarer(catalog)
        bytesPerTick(listOf(a, b))
        val alike = (bytesPerTick(listOf(a, a)) + bytesPerTick(listOf(b, b))) / 2.0
        val mixed = bytesPerTick(listOf(a, b))
        println("bytes a tick: alike $alike, mixed $mixed")
        assertTrue("alike $alike, mixed $mixed", mixed < alike + 2_000.0)
    }
}
