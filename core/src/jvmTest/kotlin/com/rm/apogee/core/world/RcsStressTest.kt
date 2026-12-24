package com.rm.apogee.core.world

import com.rm.apogee.core.craft.CraftDesign
import com.rm.apogee.core.craft.PlacedPart
import com.rm.apogee.core.craft.Stage
import com.rm.apogee.core.craft.StockCraft
import com.rm.apogee.core.math.Quat
import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.orbit.Orbit
import com.rm.apogee.core.part.Rcs
import com.rm.apogee.core.part.StockParts
import com.rm.apogee.core.scenario.GrandTourCraft
import org.junit.Assert.assertTrue
import org.junit.Test

/** Turning or sliding on thruster blocks loads a craft's joints with only what they carry. */
class RcsStressTest {
    private val catalog = StockParts.catalog
    private val dt = 1.0 / 60.0

    /** A shielded capsule on a broad tank and engine, with [blocks] thruster blocks round the tank's foot. */
    private fun shielded(blocks: Int): CraftDesign {
        val parts = ArrayList<PlacedPart>()
        fun add(partId: String, y: Double, parent: Int, x: Double = 0.0, z: Double = 0.0): Int {
            parts.add(PlacedPart(partId, Vec3(x, y, z), Quat.identity(), parentIndex = parent))
            return parts.size - 1
        }
        val pod = add("pod-halo", 11.8, -1)
        val shield = add("shield-halo", 11.1, pod)
        val ring = add("decoupler-ring", 10.9, shield)
        val taper = add("adapter-taper", 10.2, ring)
        val tank = add("tank-broad8", 5.6, taper)
        val engine = add("engine-lantern", 0.8, tank)
        for (k in 0 until blocks) {
            val a = 2.0 * Math.PI * (k % 4 + 0.5) / 4.0
            add("rcs-nudge", 2.6 - 0.5 * (k / 4), tank, 1.4 * kotlin.math.cos(a), 1.4 * kotlin.math.sin(a))
        }
        return CraftDesign(name = "Shielded $blocks", parts = parts, stages = listOf(Stage(listOf(engine)), Stage(listOf(ring))), manualStaging = true, catalogHash = catalog.contentHash)
    }

    /** The most the shield's joint carries over the first second of turning at full stick. */
    private fun shieldLoad(blocks: Int): Double {
        val world = World.default(catalog)
        val design = shielded(blocks)
        val craft = world.spawnInOrbit(design, "terra", Orbit.circular(900_000.0, world.system.body("terra").gravitationalParameter))
        world.stage(craft)
        craft.control.sasEnabled = false
        craft.control.rcsEnabled = true
        craft.control.pitch = 1.0
        val shield = design.parts.indexOfFirst { it.partId == "shield-halo" }
        var most = 0.0
        repeat(60) {
            world.step(dt)
            assertTrue("something came off with $blocks blocks", craft.defs.size == design.parts.size)
            most = maxOf(most, craft.jointLoad[shield].toDouble())
        }
        return most
    }

    @Test
    fun `turning on thrusters loads the shield only with the capsule it carries`() {
        val loads = listOf(4, 8, 16).associateWith { shieldLoad(it) }
        println("shield load $loads")
        assertTrue("$loads", loads.getValue(8) < LIMIT_8)
        assertTrue("$loads", loads.getValue(16) < 2.0 * LIMIT_8)
    }

    /** The Grand Tour's craft from its full upper stage up, with four more thruster blocks. */
    private fun heavyTourer(): CraftDesign {
        val whole = GrandTourCraft.design(catalog)
        val kept = whole.parts.indices.filter { whole.parts[it].partId == "decoupler-broad" }[2]
        val parts = whole.parts.take(kept).toMutableList()
        for (block in parts.filter { it.partId == "rcs-nudge" }) parts += block.copy(position = block.position + Vec3(0.0, -0.5, 0.0))
        return whole.copy(name = "Heavy tourer", parts = parts, stages = emptyList())
    }

    /** The most any joint of [design] carries over two seconds of sliding and turning on its thrusters alone. */
    private fun worstLoad(design: CraftDesign, slide: Vec3, pitch: Double): Double {
        val world = World.default(catalog)
        val craft = world.spawnInOrbit(design, "terra", Orbit.circular(900_000.0, world.system.body("terra").gravitationalParameter))
        craft.control.sasEnabled = false
        craft.control.rcsEnabled = true
        craft.control.translateX = slide.x
        craft.control.translateY = slide.y
        craft.control.translateZ = slide.z
        craft.control.pitch = pitch
        var most = 0.0
        repeat(120) {
            world.step(dt)
            assertTrue("${design.name} came apart sliding $slide", craft.defs.size == design.parts.size && craft.broken.none { it })
            most = maxOf(most, craft.jointLoad.maxOf { it }.toDouble())
        }
        return most
    }

    @Test
    fun `sliding on thrusters loads no joint`() {
        val stock = listOf(StockCraft.moduleTug(catalog), StockCraft.baseCoreLander(catalog), StockCraft.dockProbe(catalog), StockCraft.wayfarer(catalog))
            .filter { design -> design.parts.any { catalog.require(it.partId).hasModule<Rcs>() } }
        assertTrue(stock.isNotEmpty())
        for (design in stock + shielded(8) + heavyTourer()) {
            // The wheels turn it too, so what they load is there with no slide.
            val still = worstLoad(design, Vec3(), 0.0)
            val turning = worstLoad(design, Vec3(), TURN)
            for (slide in listOf(Vec3(1.0, 0.0, 0.0), Vec3(0.0, 1.0, 0.0), Vec3(0.0, 0.0, -1.0))) {
                val sliding = worstLoad(design, slide, 0.0)
                val both = worstLoad(design, slide, TURN)
                println("%s slide %s: still %.4f sliding %.4f turning %.4f both %.4f".format(design.name, slide, still, sliding, turning, both))
                assertTrue("${design.name} sliding $slide loads a joint to $sliding", sliding < still + 0.01)
                assertTrue("${design.name} sliding $slide while turning: $both, turning alone $turning", both < turning + 0.02)
            }
        }
    }

    private companion object {
        const val LIMIT_8 = 0.05

        /** Some stick, so the spin itself doesn't pull a small craft apart. */
        const val TURN = 0.2
    }
}
