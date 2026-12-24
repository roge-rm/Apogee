package com.rm.apogee.core.world

import com.rm.apogee.core.craft.CraftDesign
import com.rm.apogee.core.craft.PlacedPart
import com.rm.apogee.core.craft.StockCraft
import com.rm.apogee.core.craft.Vessel
import com.rm.apogee.core.math.Quat
import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.math.quatFromTo
import com.rm.apogee.core.part.ResourceType
import com.rm.apogee.core.part.StockParts
import com.rm.apogee.core.scenario.GrandTourCraft
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Auto land with light, stock and long heavy landers over moons of every size and in Rubra's thin air. */
class HeavyLandingTest {
    private val catalog = StockParts.catalog
    private val dt = 1.0 / 60.0

    /** The Grand Tour's lander on [engine], with [tanks] broad tanks end to end. */
    private fun long(engine: String, tanks: Int): CraftDesign {
        val base = GrandTourCraft.lander(catalog)
        val parts = base.parts.toMutableList()
        val tank = parts.indexOfFirst { it.partId == "tank-broad8" }
        val under = parts.indexOfFirst { it.partId == "engine-lantern" }
        val taper = parts.indexOfFirst { it.partId == "adapter-taper" }
        parts[under] = parts[under].copy(partId = engine)
        val top = parts[tank].position.y + 3.9
        for (i in parts.indices) if (parts[i].position.y > top) {
            parts[i] = parts[i].copy(position = parts[i].position + Vec3(0.0, 8.0 * (tanks - 1), 0.0))
        }
        var above = taper
        for (k in tanks - 1 downTo 1) {
            parts += PlacedPart("tank-broad8", parts[tank].position + Vec3(0.0, 8.0 * k, 0.0), Quat.identity(), parentIndex = above)
            above = parts.size - 1
        }
        parts[tank] = parts[tank].copy(parentIndex = above)
        return base.copy(name = "$engine x$tanks", parts = parts)
    }

    /** Lands [design] by itself from [height] up, falling at [down] m/s and going [across] m/s, and returns how hard it touched. */
    private fun touchdown(design: CraftDesign, bodyId: String, height: Double, down: Double, across: Double, fuel: Double = 1.0): Double {
        val world = World.default(catalog)
        val body = world.system.body(bodyId)
        val fixed = Vec3(1.0, 0.1, 0.2).normalized()
        val up = body.rotationAt(world.time).rotate(fixed)
        val position = up * (body.radius + body.terrain!!.elevation(fixed) + height)
        val motion = up * -down + body.spinAxis.cross(up).normalizeInPlace() * across
        val craft = world.spawnAt(design, bodyId, position, body.surfaceVelocityAt(position, Vec3()) + motion, quatFromTo(Vec3.unitY(), motion.normalized() * -1.0))
        world.stage(craft)
        val engine = craft.activeEngines().first()
        craft.drainFromGroupOf(engine, ResourceType.PROPELLANT, craft.amountInGroupOf(engine, ResourceType.PROPELLANT) * (1.0 - fuel))
        craft.recomputeMass()
        world.apply(Command.SetAutopilot(craft.id.raw, autoBurn = false, autoLand = true))
        var hit = Double.NaN
        for (tick in 0 until 600 * 60) {
            val speed = (craft.body.linearVelocity - body.surfaceVelocityAt(craft.body.position, Vec3())).length
            world.step(dt)
            if (hit.isNaN() && craft.touchingGround) hit = speed
            if (!craft.control.autoLand || craft.defs.size != design.parts.size) break
        }
        val name = "${design.name} on $bodyId from $height m"
        println("$name: touched at $hit m/s, ${craft.control.autopilotNote}")
        assertEquals(name, "Landed", craft.control.autopilotNote)
        assertEquals("$name lost parts", design.parts.size, craft.defs.size)
        return hit
    }

    /** One landing: [design] over [bodyId] from [height] m, falling at [down] and going [across] m/s. [mono] false drains its monopropellant. */
    private class Case(
        val name: String, val design: CraftDesign, val bodyId: String, val height: Double, val down: Double, val across: Double,
        val mono: Boolean = true,
    )

    /** How it went: propellant used, kg, speed and level speed as it touched, m/s, and its lean ten seconds later, degrees. [seconds] is how long it took to land. */
    private class Landing(val used: Double, val hit: Double, val side: Double, val lean: Double, val braked: Double, val seconds: Double, val whole: Boolean, val note: String)

    private fun fly(case: Case, groupOff: Boolean = false): Landing {
        val world = World.default(catalog)
        val body = world.system.body(case.bodyId)
        val fixed = Vec3(1.0, 0.1, 0.2).normalized()
        val up = body.rotationAt(world.time).rotate(fixed)
        val position = up * (body.radius + body.terrain!!.elevation(fixed) + case.height)
        val motion = up * -case.down + body.spinAxis.cross(up).normalizeInPlace() * case.across
        val craft = world.spawnAt(case.design, case.bodyId, position, body.surfaceVelocityAt(position, Vec3()) + motion, quatFromTo(Vec3.unitY(), motion.normalized() * -1.0))
        world.stage(craft)
        if (groupOff) craft.groupStates[1] = -1
        if (!case.mono) for (i in craft.defs.indices) craft.drainFromGroupOf(i, ResourceType.MONOPROPELLANT, craft.amountInGroupOf(i, ResourceType.MONOPROPELLANT))
        craft.recomputeMass()
        val before = craft.body.mass
        world.apply(Command.SetAutopilot(craft.id.raw, autoBurn = false, autoLand = true))
        var hit = Double.NaN
        var side = Double.NaN
        var braked = Double.NaN
        var ticks = 0
        val across = Vec3()
        while (ticks < 7200 * 60 && craft.control.autoLand && craft.defs.size == case.design.parts.size) {
            val above = craft.body.position.normalized()
            across.setTo(craft.body.linearVelocity).subInPlace(body.surfaceVelocityAt(craft.body.position, Vec3()))
            val speed = across.length
            val level = across.addScaledInPlace(above, -(across dot above)).length
            world.step(dt)
            ticks++
            if (braked.isNaN() && craft.landBraking) braked = craft.body.position.length - position.length + case.height
            if (hit.isNaN() && craft.touchingGround) { hit = speed; side = level }
        }
        val used = before - craft.body.mass
        val note = craft.control.autopilotNote
        val seconds = ticks * dt
        repeat(600) { if (craft.defs.size == case.design.parts.size) world.step(dt) }
        val lean = Math.toDegrees(kotlin.math.acos((craft.forward() dot craft.body.position.normalized()).coerceIn(-1.0, 1.0)))
        return Landing(used, hit, side, lean, braked, seconds, craft.defs.size == case.design.parts.size && craft.broken.none { it }, note)
    }

    private fun cases(): List<Case> {
        val light = StockCraft.lander(catalog)
        val stock = StockCraft.baseCoreLander(catalog)
        val heavy = GrandTourCraft.lander(catalog)
        val out = ArrayList<Case>()
        for ((name, design) in listOf("light" to light, "stock" to stock, "heavy" to heavy)) {
            out += Case(name, design, "luna", if (name == "light") 60_000.0 else 300_000.0, 300.0, 0.0)
            out += Case(name, design, "luna", 15_000.0, 50.0, 540.0)
            out += Case(name, design, "luna", 800.0, 20.0, 24.0)
            out += Case(name, design, "rubra", 100_000.0, 300.0, 0.0)
            out += Case(name, design, "rubra", 20_000.0, 150.0, 700.0)
            out += Case(name, design, "rubra", 800.0, 20.0, 24.0)
            for (moon in listOf("timor", "pavor")) {
                out += Case(name, design, moon, 2_000.0, 10.0, 5.0)
                out += Case(name, design, moon, 300.0, 4.0, 3.0)
            }
        }
        for (height in listOf(300.0, 500.0, 1_000.0)) for (moon in listOf("luna", "rubra")) out += Case("heavy, no monopropellant", heavy, moon, height, 10.0, 24.0, mono = false)
        out += Case("heavy, no monopropellant", heavy, "luna", 15_000.0, 50.0, 540.0, mono = false)
        return out
    }

    /**
     * How a case went at commit c5a7fba: propellant used, kg, how hard it touched, m/s, how high it
     * began to brake, m, and how long it took, s. [most] is the propellant it may use now, which covers getting to flat ground.
     */
    private class Was(val used: Double, val hit: Double, val braked: Double, val seconds: Double, val most: Double)

    /** One for each of [cases], in order. */
    private val before = listOf(
        Was(477.0, 1.27, 9782.0, 186.0, 520.0), // light on luna from 60000 m
        Was(653.0, 1.38, 13191.0, 209.0, 715.0), // light on luna from 15000 m
        Was(68.8, 1.35, 165.0, 31.0, 115.0), // light on luna from 800 m
        Was(826.8, 1.26, 25437.0, 242.0, 890.0), // light on rubra from 100000 m
        Was(936.0, 1.31, 19998.0, 153.0, 1020.0), // light on rubra from 20000 m
        Was(111.7, 1.29, 300.0, 27.0, 155.0), // light on rubra from 800 m
        Was(16.3, 1.32, 157.0, 147.0, 35.0), // light on timor from 2000 m
        Was(6.5, 1.42, 106.0, 43.0, 20.0), // light on timor from 300 m
        Was(13.0, 4.47, 63.0, 204.0, 30.0), // light on pavor from 2000 m
        Was(6.5, 1.33, -3.0, 61.0, 20.0), // light on pavor from 300 m
        Was(2550.5, 1.04, 33948.0, 760.0, 2730.0), // stock on luna from 300000 m
        Was(2444.6, 1.05, 14999.0, 206.0, 2690.0), // stock on luna from 15000 m
        Was(273.6, 1.02, 289.0, 34.0, 415.0), // stock on luna from 800 m
        Was(3379.1, 1.51, 43912.0, 289.0, 3555.0), // stock on rubra from 100000 m
        Was(3476.0, 1.05, 19997.0, 181.0, 3700.0), // stock on rubra from 20000 m
        Was(482.2, 1.01, 504.0, 33.0, 550.0), // stock on rubra from 800 m
        Was(71.5, 1.03, 171.0, 149.0, 165.0), // stock on timor from 2000 m
        Was(23.8, 1.08, 109.0, 44.0, 80.0), // stock on timor from 300 m
        Was(47.8, 4.06, 74.0, 195.0, 105.0), // stock on pavor from 2000 m
        Was(35.6, 1.03, 3.0, 63.0, 70.0), // stock on pavor from 300 m
        Was(5042.8, 1.23, 21432.0, 733.0, 5635.0), // heavy on luna from 300000 m
        Was(5032.6, 1.23, 14999.0, 188.0, 5535.0), // heavy on luna from 15000 m
        Was(547.2, 1.22, 190.0, 32.0, 1075.0), // heavy on luna from 800 m
        Was(6459.7, 1.14, 28798.0, 250.0, 7075.0), // heavy on rubra from 100000 m
        Was(7130.6, 1.27, 19998.0, 158.0, 7760.0), // heavy on rubra from 20000 m
        Was(895.6, 1.16, 339.0, 27.0, 1210.0), // heavy on rubra from 800 m
        Was(148.8, 1.32, 162.0, 147.0, 270.0), // heavy on timor from 2000 m
        Was(74.4, 1.37, 109.0, 43.0, 165.0), // heavy on timor from 300 m
        Was(99.6, 4.42, 67.0, 198.0, 190.0), // heavy on pavor from 2000 m
        Was(74.4, 1.21, 1.0, 61.0, 190.0), // heavy on pavor from 300 m
        Was(346.6, 1.50, 119.0, 23.0, 1105.0), // heavy, no monopropellant on luna from 300 m
        Was(568.1, 3.15, 163.0, 22.0, 1410.0), // heavy, no monopropellant on rubra from 300 m
        Was(419.5, 1.21, 138.0, 29.0, 1205.0), // heavy, no monopropellant on luna from 500 m
        Was(598.8, 8.53, 225.0, 24.0, 1335.0), // heavy, no monopropellant on rubra from 500 m
        Was(547.2, 1.18, 176.0, 41.0, 1330.0), // heavy, no monopropellant on luna from 1000 m
        Was(867.6, 6.61, 390.0, 32.0, 1635.0), // heavy, no monopropellant on rubra from 1000 m
        Was(4955.1, 1.22, 14999.0, 188.0, 5730.0), // heavy, no monopropellant on luna from 15000 m
    )

    @Test
    fun `landers of every size come down softly and straight, stay up and don't waste fuel`() {
        val wrong = ArrayList<String>()
        for ((case, was) in cases().zip(before)) {
            val name = "${case.name} on ${case.bodyId} from ${case.height.toInt()} m"
            val r = fly(case)
            println("%-55s took %5.0f s (%5.0f), used %7.1f (%7.1f) touched %5.2f (%5.2f) sideways %5.2f leaning %5.1f braked at %8.0f (%8.0f)".format(name, r.seconds, was.seconds, r.used, was.used, r.hit, was.hit, r.side, r.lean, r.braked, was.braked))
            if (!r.whole || r.note != "Landed") wrong += "$name: ${r.note}, whole ${r.whole}"
            if (r.hit > maxOf(was.hit, GENTLE)) wrong += "$name: touched at ${r.hit} m/s"
            if (r.side > SIDEWAYS) wrong += "$name: going ${r.side} m/s sideways"
            if (r.braked > was.braked * 1.05 + 5.0) wrong += "$name: braked at ${r.braked} m, not ${was.braked}"
            if (r.seconds > maxOf(LONG, 1.5 * was.seconds)) wrong += "$name: took ${r.seconds} s"
            if (r.used > was.most) wrong += "$name: used ${r.used} kg"
            // With no monopropellant and hardly any flat ground in reach, that one still goes over.
            if (r.lean > STANDING && (case.mono || case.height < 15_000.0)) wrong += "$name: leaning ${r.lean} degrees after"
        }
        assertTrue(wrong.joinToString("\n"), wrong.isEmpty())
    }

    @Test
    fun `a heavy lander coming in low and fast over Rubra stops in time`() {
        for ((design, fuel) in listOf(long("engine-ember", 2) to 1.0, long("engine-ember", 2) to 0.5, long("engine-lantern", 3) to 0.5)) {
            assertTrue(touchdown(design, "rubra", 20_000.0, 200.0, 1_000.0, fuel) < SOFT)
            // Full, the first has too little thrust to stop from lower down.
            if (fuel < 1.0) assertTrue(touchdown(design, "rubra", 12_000.0, 60.0, 850.0, fuel) < SOFT)
        }
    }

    @Test
    fun `a small lander close over a tiny moon comes down`() {
        for (moon in listOf("timor", "pavor")) assertTrue(touchdown(StockCraft.lander(catalog), moon, 60.0, 1.0, 0.0) < SOFT)
    }

    /** The light stock lander with two more engines on tanks of their own, in action group 1, staged with the first if [lit]. */
    private fun threeEngined(lit: Boolean = true): CraftDesign {
        val base = StockCraft.lander(catalog)
        val parts = base.parts.toMutableList()
        val tank = parts.indexOfFirst { it.partId == "tank-cask2" }
        val engine = parts.indexOfFirst { it.partId == "engine-vesper" }
        val more = ArrayList<Int>()
        for (side in listOf(1.3, -1.3)) {
            parts += parts[tank].copy(position = parts[tank].position + Vec3(side, 0.0, side), parentIndex = tank)
            parts += parts[engine].copy(position = parts[engine].position + Vec3(side, 0.0, side), parentIndex = parts.size - 1, group = 1)
            more += parts.size - 1
        }
        return base.copy(name = "Three-engined", parts = parts, stages = base.stages.map { s -> if (lit && engine in s.activatedParts) s.copy(activatedParts = s.activatedParts + more) else s })
    }

    @Test
    fun `with two of its three engines switched off, a lander comes down as it does with them never lit`() {
        for ((bodyId, height, across) in listOf(Triple("luna", 6_000.0, 540.0), Triple("luna", 4_000.0, 350.0), Triple("luna", 2_500.0, 350.0), Triple("rubra", 14_000.0, 500.0))) {
            val case = Case("three-engined", threeEngined(), bodyId, height, 150.0, across)
            val off = fly(case, groupOff = true)
            val without = fly(Case("three-engined", threeEngined(lit = false), bodyId, height, 150.0, across))
            val how = "$bodyId from $height m going $across: used ${off.used} and ${without.used} kg, touched at ${off.hit} and ${without.hit} m/s, braked at ${off.braked} and ${without.braked} m, ${off.note} and ${without.note}"
            println(how)
            assertTrue(how, off.whole && off.note == without.note && kotlin.math.abs(off.used - without.used) < 0.01 * without.used && kotlin.math.abs(off.hit - without.hit) < 0.1)
        }
    }

    @Test
    fun `a lander that touches off its spot on a small moon stays there`() {
        for (moon in listOf("timor", "pavor")) {
            val world = World.default(catalog)
            val body = world.system.body(moon)
            val fixed = Vec3(1.0, 0.1, 0.2).normalized()
            val up = body.rotationAt(world.time).rotate(fixed)
            val position = up * (body.radius + body.terrain!!.elevation(fixed) + 60.0)
            val craft = world.spawnAt(StockCraft.lander(catalog), moon, position, body.surfaceVelocityAt(position, Vec3()) + up * -2.0, quatFromTo(Vec3.unitY(), up))
            world.stage(craft)
            world.apply(Command.SetAutopilot(craft.id.raw, autoBurn = false, autoLand = true))
            var ticks = 0
            while (!craft.landSpotChosen && ticks++ < 6_000) world.step(dt)
            repeat(60) { world.step(dt) }
            // Its spot's put 40 m off, and it's sent down too hard to get there, so it bounces.
            val side = body.spinAxis.cross(up).normalizeInPlace() * 40.0
            val here = craft.body.position.copy()
            craft.control.keepPoint.setTo(body.toBodyFixed(here + side, body.rotationAt(world.time)))
            craft.landSpotMoved = true
            while (!craft.touchingGround && ticks++ < 12_000) {
                if (craft.body.linearVelocity.distanceTo(body.surfaceVelocityAt(craft.body.position, Vec3())) < 3.0) craft.body.linearVelocity.addInPlace(up * -1.0)
                craft.landSpotMoved = true
                world.step(dt)
            }
            val touched = body.toBodyFixed(craft.body.position, body.rotationAt(world.time)).normalized()
            var seconds = 0.0
            var highest = 0.0
            while (craft.control.autoLand && seconds < 300.0) {
                world.step(dt); seconds += dt
                if (!craft.touchingGround) highest = maxOf(highest, craft.body.position.length - body.radius - body.terrain!!.elevation(body.toBodyFixed(craft.body.position, body.rotationAt(world.time)).normalized()))
            }
            val off = body.toBodyFixed(craft.body.position, body.rotationAt(world.time)).normalized().distanceTo(touched) * body.radius
            val how = "$moon: ${craft.control.autopilotNote} after $seconds s, $off m from where it touched, up to $highest m"
            println(how)
            assertEquals(how, "Landed", craft.control.autopilotNote)
            assertTrue(how, !craft.landSpotMoved && highest < 20.0 && seconds < 75.0)
        }
    }

    private companion object {
        const val SOFT = 5.0
        const val GENTLE = 1.4
        const val SIDEWAYS = 0.3
        const val LONG = 180.0
        const val STANDING = 25.0
    }
}
