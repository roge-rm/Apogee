package com.rm.apogee.core.world

import com.rm.apogee.core.craft.StockCraft
import com.rm.apogee.core.math.Quat
import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.orbit.CelestialBody
import com.rm.apogee.core.part.StockParts
import com.rm.apogee.core.terrain.Terrain
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** A rocket's search for flat ground to land on. */
class ClearGroundTest {
    private class Counting(private val ground: Terrain) : Terrain by ground {
        var samples = 0
        override fun elevation(direction: Vec3): Double { samples++; return ground.elevation(direction) }
    }

    @Test
    fun `looking for flat ground samples no more than its share a tick, and finds the same spot however it's split up`() {
        val world = World.default(StockParts.catalog)
        val self = world.spawnOnSurface(StockCraft.lander(StockParts.catalog), World.launchSites.first())
        for (id in listOf("celer", "timor", "rubra")) {
            val real = world.system.body(id)
            val ground = Counting(real.terrain!!)
            val body = CelestialBody(id, id, real.gravitationalParameter, real.radius, terrain = ground)
            val random = java.util.Random(7)
            repeat(8) {
                val from = Vec3(random.nextGaussian(), random.nextGaussian(), random.nextGaussian()).normalized()
                val spots = listOf(World.LAND_SPOT_SAMPLES, 1_000_000).map { share ->
                    val search = ClearGround()
                    search.gather(body, from, 300.0, emptySet(), listOf(self), self, Quat.identity())
                    search.startLevel(from, 6.0, 2.5, 0.05, 300.0, floats = false)
                    var most = 0
                    do {
                        ground.samples = 0
                        val done = search.seekLevel(body, share)
                        most = maxOf(most, ground.samples)
                    } while (!done)
                    if (share == World.LAND_SPOT_SAMPLES) assertTrue("$id: $most samples in a tick", most <= share + 2 * ClearGround.RIM_POINTS + 1)
                    search.level.copy()
                }
                assertEquals("$id: a different spot", 0.0, spots[0].distanceTo(spots[1]), 0.0)
            }
        }
    }
}
