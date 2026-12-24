package com.rm.apogee.game

import com.rm.apogee.core.math.Quat
import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.orbit.CelestialBody
import com.rm.apogee.core.orbit.SolarSystem
import com.rm.apogee.render.QualityTier
import com.rm.apogee.render.ScatterDraw
import com.rm.apogee.render.ScatterSource
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test

/** Which blocks of scatter are drawn as the craft drives, and how many are kept. */
class ScatterStreamerTest {
    private val system = SolarSystem.defaultSystem()

    /** Follows a craft on [body] until everything in range is built, and hands back what's drawn. */
    private class Drive(val body: CelestialBody, tier: QualityTier) {
        val source = ScatterSource()
        val streamer = ScatterStreamer(source, tier)
        val scope = CoroutineScope(Dispatchers.Default + Job())
        fun follow(at: Vec3) = streamer.follow(body, at, 0.0, emptySet(), 0, scope)
        suspend fun settle(at: Vec3): List<ScatterDraw> = withTimeout(60_000) {
            var last = -1; var still = 0
            while (still < 15) {
                follow(at)
                val n = source.drawList().size
                assertTrue("standing still it went from $last to $n", n >= last)
                if (n == last && n > 0) still++ else { still = 0; last = n }
                delay(4)
            }
            source.drawList()
        }
        fun close() { streamer.stop(); scope.cancel() }
    }

    private fun place(body: CelestialBody, metres: Double): Vec3 {
        val start = Vec3(1.0, 0.1, 0.15).normalizeInPlace()
        val way = Vec3(-0.15, 0.0, 1.0).normalizeInPlace()
        return start.addScaledInPlace(way, metres / body.radius).normalizeInPlace().let { it.mulInPlace(body.radius + body.terrain!!.elevation(it)) }
    }

    @Test fun `what's in range is few and small on every tier`() = runBlocking {
        for (world in system.bodies.values.filter { it.terrain?.scatter != null }.map { it.id }) for (tier in QualityTier.entries) {
            val drive = Drive(system.body(world), tier)
            try {
                // The worst of a few places, across a block.
                val seen = (0 until 6).map { drive.settle(place(drive.body, it * 1_037.0)) }
                val most = seen.maxOf { it.size }
                val stones = seen.maxOf { list -> list.count { it.loose } }
                val bytes = seen.maxOf { list -> list.sumOf { it.instances.size * 4 } }
                println("SCATTER $world $tier: $most blocks in range, $stones of stones, ${bytes / 1024} KB")
                // Well under what the streamer and the renderer hold on to, or they'd build and upload them over and over.
                assertTrue("$world $tier has $most", most in 1..500)
                assertTrue("$world $tier has $bytes bytes", bytes < 1_500_000)
                assertEquals("$world $tier", world == "luna" || world == "rubra", stones > 0)
            } finally { drive.close() }
        }
    }

    @Test fun `a long drive keeps a bounded number and drops nothing in range`() = runBlocking {
        val drive = Drive(system.body("luna"), QualityTier.HIGH)
        try {
            var before = drive.settle(place(drive.body, 0.0)).associateBy { it.key }
            val first = before.keys
            var most = 0
            for (step in 1..150) {
                val at = place(drive.body, step * 120.0)
                drive.follow(at)
                val now = drive.source.drawList().mapTo(HashSet()) { it.key }
                // At most the trailing edge goes: two rows of blocks, and the stones'.
                assertTrue("step $step went from ${before.size} to ${now.size}", before.keys.count { it !in now } < before.size / 4)
                before = drive.settle(at).associateBy { it.key }
                most = maxOf(most, drive.streamer.kept)
            }
            assertTrue("kept $most", most in 800..1_400)
            val back = drive.settle(place(drive.body, 0.0))
            assertEquals(first, back.mapTo(HashSet()) { it.key })
            assertTrue(back.all { it.instances.size == it.counts.sum() * ScatterDraw.INSTANCE_FLOATS })
        } finally { drive.close() }
    }

    @Test fun `bases are only looked for where there are loose stones`() = runBlocking {
        for ((world, wanted) in listOf("terra" to false, "luna" to true)) {
            val body = system.body(world)
            val drive = Drive(body, QualityTier.LOW)
            try {
                var asked = 0
                val ask = { asked++; DoubleArray(0) }
                drive.streamer.follow(body, place(body, 0.0), 0.0, emptySet(), 0, drive.scope, ask)
                assertEquals(world, if (wanted) 1 else 0, asked)
                // Too high for stones to be drawn.
                drive.streamer.follow(body, place(body, 0.0), 200.0, emptySet(), 0, drive.scope, ask)
                assertEquals(world, if (wanted) 1 else 0, asked)
            } finally { drive.close() }
        }
    }

    @Test fun `a base is measured once and again when it changes`() {
        val catalog = com.rm.apogee.core.part.StockParts.catalog
        val body = system.body("luna")
        val radii = DesignRadii(catalog)
        val design = com.rm.apogee.core.craft.StockCraft.starterRocket(catalog)
        val vessel = com.rm.apogee.net.ClientVessel(7L, design, "Base", anchored = true)
        val at = place(body, 0.0)
        vessel.observe(com.rm.apogee.core.world.VesselKinematics(
            vessel = 7L, position = at.copy(), velocity = Vec3(), rotation = Quat.identity(), angularVelocity = Vec3(), referenceBodyId = body.id,
        ))
        val clearings = StoneClearings()
        val seen = (0 until 50).map { clearings.around(body, at, listOf(vessel)) { v -> radii.of(v.design) } }
        assertEquals(1, radii.workedOut)
        assertTrue(seen.all { it === seen[0] } && seen[0].size == 4)
        vessel.design = design.copy(parts = design.parts.take(1))
        val after = clearings.around(body, at, listOf(vessel)) { v -> radii.of(v.design) }
        assertEquals(2, radii.workedOut)
        assertTrue("${after[3]} after ${seen[0][3]}", after[3] < seen[0][3])
    }
}
