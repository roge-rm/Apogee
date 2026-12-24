package com.rm.apogee.game

import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.terrain.CubeSphere
import com.rm.apogee.core.terrain.GroundLook
import com.rm.apogee.core.terrain.Noise
import com.rm.apogee.core.terrain.Terrain
import com.rm.apogee.net.ClientVessel
import com.rm.apogee.core.orbit.CelestialBody
import com.rm.apogee.core.math.Quat
import com.rm.apogee.render.QualityTier
import com.rm.apogee.render.ScatterDraw
import kotlin.math.abs
import kotlin.math.sqrt

/** The founded bases near the camera, for [LooseStones] to keep off. For the frame's thread. */
internal class StoneClearings {
    private var ids = LongArray(0)
    private var clear = DoubleArray(0)
    private val at = Vec3()
    private val rotation = Quat.identity()

    /** The bases on [body] round [camera] (body-fixed), as [LooseStones.build] takes them. The same array until one comes, goes or moves. */
    fun around(body: CelestialBody, camera: Vec3, vessels: Collection<ClientVessel>, radius: (ClientVessel) -> Double): DoubleArray {
        var n = 0
        var same = true
        val near = ArrayList<ClientVessel>()
        for (vessel in vessels) {
            if (!vessel.anchored || !place(vessel, body) || at.distanceTo(camera) > NEAR_METRES) continue
            near += vessel
            val o = n * 4
            // A little drift between snapshots isn't a move.
            same = same && n < ids.size && ids[n] == vessel.id && abs(clear[o] - at.x) < MOVED && abs(clear[o + 1] - at.y) < MOVED &&
                abs(clear[o + 2] - at.z) < MOVED && clear[o + 3] == radius(vessel) + MARGIN
            n++
        }
        if (same && n == ids.size) return clear
        ids = LongArray(n) { near[it].id }
        clear = DoubleArray(n * 4)
        near.forEachIndexed { k, vessel ->
            place(vessel, body)
            clear[k * 4] = at.x; clear[k * 4 + 1] = at.y; clear[k * 4 + 2] = at.z; clear[k * 4 + 3] = radius(vessel) + MARGIN
        }
        return clear
    }

    /** Puts [vessel]'s body-fixed place in [at], or false if it isn't on [body]. */
    private fun place(vessel: ClientVessel, body: CelestialBody): Boolean {
        val seen = vessel.observed ?: return false
        if (seen.kinematics.referenceBodyId != body.id) return false
        body.toBodyFixed(seen.kinematics.position, body.rotationAt(seen.time, rotation), at)
        return true
    }

    private companion object {
        const val NEAR_METRES = 1_500.0
        const val MOVED = 1.0
        const val MARGIN = 2.0
    }
}

/**
 * Small stones and flat slabs on worlds with their own [GroundLook]. Only drawn: nothing collides
 * with them, so none stands higher than a wheel rolls over. They lie on the same triangles the
 * ground is drawn with up close, thickest round young craters and on bare rock.
 */
internal class LooseStones(quality: QualityTier) {
    /** How far off they're drawn, in metres. */
    val reach = when (quality) {
        QualityTier.LOW -> 80.0
        QualityTier.MEDIUM -> 130.0
        QualityTier.HIGH -> 200.0
    }

    /** Square metres to each place a cluster might lie. */
    private val room = when (quality) {
        QualityTier.LOW -> 130.0
        QualityTier.MEDIUM -> 55.0
        QualityTier.HIGH -> 35.0
    }

    private val look = GroundLook()

    /**
     * One block of the scatter grid, [metres] across, on [terrain], keeping off [clear]: x, y, z
     * (body-fixed) and radius for each base.
     */
    fun build(terrain: Terrain, face: Int, i: Int, j: Int, metres: Double, clear: DoubleArray, key: Long, revision: Int): ScatterDraw {
        val tiles = terrain.tiles.tilesPerFace
        val grid = tiles * CELLS
        val cell = metres / CELLS
        val radius = terrain.bodyRadius
        val middle = CubeSphere.direction(face, -1.0 + 2.0 * (i + 0.5) / tiles, -1.0 + 2.0 * (j + 0.5) / tiles, Vec3())
        val centre = middle.copy().mulInPlace(radius + terrain.elevation(middle))
        val east = ScatterDraw.east(middle)
        val south = east.cross(middle)
        val found = arrayOf(ArrayList<Float>(), ArrayList<Float>())
        val a = Vec3(); val b = Vec3(); val c = Vec3(); val at = Vec3()
        val seedX = face * 7919 + i; val seedY = j

        /** The drawn ground's point ([p], [q]) of the whole face's grid, body-fixed. */
        fun corner(p: Int, q: Int, out: Vec3) {
            CubeSphere.direction(face, -1.0 + 2.0 * p / grid, -1.0 + 2.0 * q / grid, out)
            out.mulInPlace(radius + terrain.elevation(out))
        }

        val luna = terrain.world == "luna"
        val tries = (metres * metres / room).toInt()
        for (n in 0 until tries) {
            val u = Noise.hash(SEED, seedX, seedY, n) * CELLS
            val v = Noise.hash(SEED + 1, seedX, seedY, n) * CELLS
            CubeSphere.direction(face, -1.0 + 2.0 * (i * CELLS + u) / grid, -1.0 + 2.0 * (j * CELLS + v) / grid, at)
            // They gather in patches. Decided first, since it's the cheapest test.
            val roll = Noise.hash(SEED + 2, seedX, seedY, n)
            val patch = 0.55 + 0.75 * Noise.simplex(SEED + 5, at.x * radius / 45.0, at.y * radius / 45.0, at.z * radius / 45.0)
            if (roll > patch || terrain.isKeptClear(at)) continue

            val fu = u - kotlin.math.floor(u); val fv = v - kotlin.math.floor(v)
            val p = i * CELLS + u.toInt(); val q = j * CELLS + v.toInt()
            // The collider's split: the half next to (p, q), or the far one.
            val near = fu + fv <= 1.0
            if (near) corner(p, q, a) else corner(p + 1, q + 1, a)
            corner(p + 1, q, b); corner(p, q + 1, c)
            val wb = if (near) fu else 1.0 - fv
            val wc = if (near) fv else 1.0 - fu
            val wa = 1.0 - wb - wc
            val x = a.x * wa + b.x * wb + c.x * wc; val y = a.y * wa + b.y * wb + c.y * wc; val z = a.z * wa + b.z * wb + c.z * wc
            if (isBuilt(x, y, z, clear)) continue
            val normal = b.copy().subInPlace(a).crossInPlace(c.copy().subInPlace(a)).normalizeInPlace()
            val up = normal dot at
            if (up < 0.0) normal.mulInPlace(-1.0)
            val slope = 1.0 - abs(up)
            if (slope > STEEPEST) continue
            if (!terrain.look(at, sqrt(x * x + y * y + z * z) - radius, slope, cell, look)) break
            val rocky = maxOf(look.rock, look.layers, 0.6 * look.flank)
            // Few on the plains, many round a young crater and below bare rock, hardly any on dunes.
            val plain = if (luna) 0.5 else 0.30
            val odds = (plain + 0.12 * look.high + 0.9 * look.rubble + 0.5 * look.rim + 0.7 * rocky) * (1.0 - 0.9 * look.dark * if (luna) 0.35 else 1.0)
            if (roll > patch * odds) continue
            val slab = Noise.hash(SEED + 3, seedX, seedY, n) < 0.12 + 0.6 * rocky
            // Mostly small, a few twice as wide.
            val s = Noise.hash(SEED + 4, seedX, seedY, n)
            val size = if (slab) 0.6 + 0.8 * s else 0.55 + 0.35 * s + 0.6 * s * s * s
            val steep = (normal dot middle).coerceAtLeast(0.3)
            val out = found[if (slab) 1 else 0]
            out += (x - centre.x).toFloat(); out += (y - centre.y).toFloat(); out += (z - centre.z).toFloat()
            out += size.toFloat()
            out += (Noise.hash(SEED + 6, seedX, seedY, n) * 2.0 * kotlin.math.PI).toFloat()
            out += (-(normal dot east) / steep).toFloat(); out += (-(normal dot south) / steep).toFloat()
        }

        val floats = ScatterDraw.INSTANCE_FLOATS
        val instances = FloatArray(found[0].size + found[1].size)
        var o = 0
        for (list in found) for (f in list) instances[o++] = f
        var bound = 0.0
        for (k in instances.indices step floats) {
            val x = instances[k].toDouble(); val y = instances[k + 1].toDouble(); val z = instances[k + 2].toDouble()
            bound = maxOf(bound, sqrt(x * x + y * y + z * z))
        }
        val offsets = IntArray(ScatterDraw.KINDS); val counts = IntArray(ScatterDraw.KINDS)
        counts[ScatterDraw.STONES] = found[0].size / floats
        counts[ScatterDraw.SLABS] = found[1].size / floats
        offsets[ScatterDraw.SLABS] = counts[ScatterDraw.STONES]
        return ScatterDraw(key, revision, centre, ScatterDraw.basis(east, middle, south), bound + 3.0, instances, offsets, counts, terrain.world, reach)
    }

    private fun isBuilt(x: Double, y: Double, z: Double, clear: DoubleArray): Boolean {
        for (k in clear.indices step 4) {
            val dx = x - clear[k]; val dy = y - clear[k + 1]; val dz = z - clear[k + 2]
            if (dx * dx + dy * dy + dz * dz < clear[k + 3] * clear[k + 3]) return true
        }
        return false
    }

    private companion object {
        const val SEED = 0x570E5
        /** The collider's cells along a block's side. */
        const val CELLS = 64
        /** Steeper than this, 1 less the cosine, they'd have rolled off. */
        const val STEEPEST = 0.3
    }
}
