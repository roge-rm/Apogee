package com.rm.apogee.core.terrain

import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.terrain.Noise.simplex
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt
import com.rm.apogee.core.math.Math

/**
 * The shapes worlds are made of, as pure functions of a place on the sphere. Each [WorldLand] is a
 * handful of these. Positions are metres on the datum sphere, or unit directions where only
 * direction matters. All seeded, so every machine grows the same ground.
 */
internal object Landforms {

    /** A unit direction from a latitude and longitude, in degrees. */
    fun at(latDegrees: Double, lonDegrees: Double): DoubleArray {
        val la = Math.toRadians(latDegrees); val lo = Math.toRadians(lonDegrees)
        return doubleArrayOf(cos(la) * cos(lo), sin(la), cos(la) * sin(lo))
    }

    /** Metres along the ground from unit [nx],[ny],[nz] to unit [c], on a body of [radius]. */
    fun distance(nx: Double, ny: Double, nz: Double, c: DoubleArray, radius: Double): Double {
        // Chord to arc: exact at any distance and well behaved up close.
        val dx = nx - c[0]; val dy = ny - c[1]; val dz = nz - c[2]
        val chord = sqrt(dx * dx + dy * dy + dz * dz)
        return 2.0 * asin((chord / 2.0).coerceAtMost(1.0)) * radius
    }

    /** Fractal simplex, about -1..1, [octaves] deep, starting at [frequency] per metre. */
    fun fbm(seed: Int, x: Double, y: Double, z: Double, frequency: Double, octaves: Int): Double {
        var total = 0.0; var amplitude = 1.0; var f = frequency; var norm = 0.0
        for (o in 0 until octaves) {
            total += simplex(seed + o, x * f, y * f, z * f) * amplitude
            norm += amplitude
            amplitude *= 0.5
            f *= 2.03
        }
        return total / norm
    }

    /** Ridged fractal, 0..1, sharp where the simplex crosses zero. For mountain chains and folds. */
    fun ridged(seed: Int, x: Double, y: Double, z: Double, frequency: Double, octaves: Int): Double {
        var total = 0.0; var amplitude = 1.0; var f = frequency; var norm = 0.0
        for (o in 0 until octaves) {
            val r = 1.0 - abs(simplex(seed + o, x * f, y * f, z * f))
            total += r * r * amplitude
            norm += amplitude
            amplitude *= 0.5
            f *= 2.1
        }
        return total / norm
    }

    fun smooth(t: Double) = Noise.smoothstep(t.coerceIn(0.0, 1.0))

    /** 1 inside [edge], falling to 0 over [width] beyond it. */
    fun within(d: Double, edge: Double, width: Double): Double = 1.0 - smooth((d - edge) / width)

    /**
     * A shield volcano [d] metres from its summit: a broad dome out to [radius], [height] tall, with
     * a caldera [calderaRadius] across sunk [calderaDepth] into its top.
     */
    fun shield(d: Double, radius: Double, height: Double, calderaRadius: Double = 0.0, calderaDepth: Double = 0.0): Double {
        if (d >= radius) return 0.0
        val x = d / radius
        var h = height * (1.0 - x) * (1.0 - x) * (1.0 + 2.0 * x) * 0.5 + height * 0.5 * (1.0 - x * x) * (1.0 - x)
        if (calderaRadius > 0.0 && d < calderaRadius * 1.3) {
            val c = d / calderaRadius
            h -= calderaDepth * (1.0 - smooth((c - 0.85) / 0.45))
        }
        return h
    }

    /**
     * A great basin [d] metres from its middle: a bowl [radius] across and [depth] deep, ringed by
     * [rings] low ridges beyond its rim.
     */
    fun basin(d: Double, radius: Double, depth: Double, rings: Int = 0, ringHeight: Double = 0.0): Double {
        val x = d / radius
        var h = if (x < 1.0) -depth * (1.0 - x * x) * (1.0 - 0.3 * x * x) else 0.0
        // A rim, rounded.
        h += depth * 0.15 * exp(-((x - 1.0) / 0.12) * ((x - 1.0) / 0.12))
        for (k in 1..rings) {
            val at = 1.0 + 0.35 * k
            val e = (x - at) / 0.05
            h += ringHeight * exp(-e * e) / k
        }
        return h
    }

    /** How far unit [n] is from the great-circle arc from unit [a] to [b], in metres. */
    fun arcDistance(nx: Double, ny: Double, nz: Double, a: DoubleArray, b: DoubleArray, radius: Double): Double {
        // The arc's pole.
        var px = a[1] * b[2] - a[2] * b[1]; var py = a[2] * b[0] - a[0] * b[2]; var pz = a[0] * b[1] - a[1] * b[0]
        val pl = sqrt(px * px + py * py + pz * pz)
        if (pl < 1e-12) return distance(nx, ny, nz, a, radius)
        px /= pl; py /= pl; pz /= pl
        val off = nx * px + ny * py + nz * pz
        // The nearest point of the whole circle.
        var qx = nx - px * off; var qy = ny - py * off; var qz = nz - pz * off
        val ql = sqrt(qx * qx + qy * qy + qz * qz)
        if (ql < 1e-12) return Math.PI / 2 * radius
        qx /= ql; qy /= ql; qz /= ql
        // Within the arc when a to q and q to b both turn the arc's way.
        val s1 = (a[1] * qz - a[2] * qy) * px + (a[2] * qx - a[0] * qz) * py + (a[0] * qy - a[1] * qx) * pz
        val s2 = (qy * b[2] - qz * b[1]) * px + (qz * b[0] - qx * b[2]) * py + (qx * b[1] - qy * b[0]) * pz
        if (s1 >= 0.0 && s2 >= 0.0) return abs(asin(off.coerceIn(-1.0, 1.0))) * radius
        return minOf(distance(nx, ny, nz, a, radius), distance(nx, ny, nz, b, radius))
    }

    /** How far unit [n] is from a path through [points], in metres. */
    fun pathDistance(nx: Double, ny: Double, nz: Double, points: List<DoubleArray>, radius: Double): Double {
        var best = Double.MAX_VALUE
        for (k in 0 until points.size - 1) best = minOf(best, arcDistance(nx, ny, nz, points[k], points[k + 1], radius))
        return best
    }

    /** A canyon [d] metres off its line: [depth] down, [width] across, steep walls, flat bottom. */
    fun canyon(d: Double, width: Double, depth: Double): Double {
        val x = d / (width / 2)
        if (x >= 1.4) return 0.0
        return -depth * (1.0 - smooth((x - 0.55) / 0.85))
    }

    /** A long cliff [height] tall, stepping up on one side of a line, [signed] metres off it. */
    fun scarp(signed: Double, width: Double, height: Double): Double =
        height * smooth(0.5 + signed / width)

    /** Signed metres from the great circle with pole [p], positive on the pole's side. */
    fun signedFromCircle(nx: Double, ny: Double, nz: Double, p: DoubleArray, radius: Double): Double =
        asin((nx * p[0] + ny * p[1] + nz * p[2]).coerceIn(-1.0, 1.0)) * radius

    /**
     * Dunes: crests across the wind, [wavelength] apart and [height] tall, sharp on the lee side, and
     * bent by noise so they look like sand.
     */
    fun dunes(seed: Int, x: Double, y: Double, z: Double, wx: Double, wy: Double, wz: Double, wavelength: Double, height: Double): Double {
        val bend = fbm(seed, x, y, z, 1.0 / (wavelength * 8), 2) * wavelength * 1.5
        val along = (x * wx + y * wy + z * wz + bend) / wavelength
        val phase = along - floor(along)
        // A gentle windward slope and a steep slip face.
        val profile = if (phase < 0.8) phase / 0.8 else (1.0 - phase) / 0.2
        val patch = 0.5 + 0.5 * fbm(seed + 7, x, y, z, 1.0 / (wavelength * 20), 2)
        return height * profile * profile * patch
    }

    /** Where in a dune of [dunes] the point is: 0 in the trough to 1 at the crest, up the windward side and down the lee. */
    fun duneCrest(seed: Int, x: Double, y: Double, z: Double, wx: Double, wy: Double, wz: Double, wavelength: Double): Double {
        val bend = fbm(seed, x, y, z, 1.0 / (wavelength * 8), 2) * wavelength * 1.5
        val along = (x * wx + y * wy + z * wz + bend) / wavelength
        val phase = along - floor(along)
        return if (phase < 0.8) phase / 0.8 else (1.0 - phase) / 0.2
    }

    /**
     * Double ridges along great circles, like the cracks on an icy moon: [count] arcs from [seed],
     * each a pair of low ridges [width] across with a trough between. Puts how close the nearest
     * crack is, 0..1, in [near] for staining the ice.
     */
    fun lineae(seed: Int, nx: Double, ny: Double, nz: Double, count: Int, radius: Double, width: Double, height: Double, near: DoubleArray): Double {
        var h = 0.0
        var closest = Double.MAX_VALUE
        for (k in 0 until count) {
            val p = pole(seed, k)
            // Each one goes only part of the way round.
            val reach = 0.4 + 0.6 * Noise.hash(seed + 11, k, 0, 0)
            val phase = Noise.hash(seed + 12, k, 0, 0) * 2 * Math.PI
            val along = kotlin.math.atan2(ny * p[0] - nx * p[1], nz) + phase
            if (sin(along) < 1.0 - 2.0 * reach) continue
            val d = abs(signedFromCircle(nx, ny, nz, p, radius))
            closest = minOf(closest, d)
            if (d > width * 2) continue
            val x = d / width
            h += height * (exp(-((x - 0.5) / 0.25) * ((x - 0.5) / 0.25)) - 0.4 * exp(-(x / 0.2) * (x / 0.2)))
        }
        near[0] = 1.0 - smooth(closest / (width * 1.5))
        return h
    }

    /** A pole from [seed] and an index: somewhere on the sphere, unit length. */
    fun pole(seed: Int, k: Int): DoubleArray {
        val u = Noise.hash(seed, k, 1, 0) * 2 - 1
        val t = Noise.hash(seed, k, 2, 0) * 2 * Math.PI
        val s = sqrt(1 - u * u)
        return doubleArrayOf(s * cos(t), u, s * sin(t))
    }

    /** Grooved ground: parallel troughs [wavelength] apart and [depth] deep, running across [axis]. */
    fun grooves(x: Double, y: Double, z: Double, axis: DoubleArray, wavelength: Double, depth: Double): Double {
        val along = (x * axis[0] + y * axis[1] + z * axis[2]) / wavelength
        return -depth * (0.5 + 0.5 * cos(along * 2 * Math.PI))
    }

    /**
     * Broken ground: blocks [cell] across at heights up to [height], like a shattered, refrozen
     * crust.
     */
    fun chaos(seed: Int, x: Double, y: Double, z: Double, cell: Double, height: Double): Double {
        val bx = floor(x / cell).toInt(); val by = floor(y / cell).toInt(); val bz = floor(z / cell).toInt()
        val lift = Noise.hash(seed, bx, by, bz)
        // Sloped block edges.
        val fx = x / cell - bx; val fy = y / cell - by; val fz = z / cell - bz
        val edge = minOf(minOf(fx, 1 - fx), minOf(minOf(fy, 1 - fy), minOf(fz, 1 - fz)))
        return height * lift * smooth(edge / 0.15)
    }

    /**
     * A scatter of round landforms (domes, mesas, pits) on a lattice of [cell]-metre cells, at most
     * one per cell with chance [chance]. Calls [action] with (metres from its middle, size 0..1, which
     * one) for each one near the point.
     */
    inline fun scattered(
        seed: Int, px: Double, py: Double, pz: Double, radius: Double, cell: Double, chance: Double,
        action: (Double, Double, Int) -> Unit,
    ) {
        val cx = floor(px / cell).toInt(); val cy = floor(py / cell).toInt(); val cz = floor(pz / cell).toInt()
        for (i in -1..1) for (j in -1..1) for (k in -1..1) {
            val x = cx + i; val y = cy + j; val z = cz + k
            if (Noise.hash(seed, x, y, z) > chance) continue
            val vx = (x + Noise.hash(seed + 1, x, y, z)) * cell
            val vy = (y + Noise.hash(seed + 2, x, y, z)) * cell
            val vz = (z + Noise.hash(seed + 3, x, y, z)) * cell
            val vl = sqrt(vx * vx + vy * vy + vz * vz)
            if (abs(vl - radius) > cell * 0.4) continue
            val sx = vx / vl * radius; val sy = vy / vl * radius; val sz = vz / vl * radius
            val dx = px - sx; val dy = py - sy; val dz = pz - sz
            action(sqrt(dx * dx + dy * dy + dz * dz), Noise.hash(seed + 4, x, y, z), Noise.hashInt(seed + 5, x, y, z))
        }
    }

    /**
     * A pancake dome [d] metres from its middle: flat-topped, [radius] across, [height] tall, steep
     * sides.
     */
    fun pancake(d: Double, radius: Double, height: Double): Double = height * (1.0 - smooth((d / radius - 0.8) / 0.25))

    /**
     * A mesa [d] metres from its middle: [radius] across the top, [height] tall, cliffs [skirt]
     * wide.
     */
    fun mesa(d: Double, radius: Double, height: Double, skirt: Double): Double = height * (1.0 - smooth((d - radius) / skirt))

    /**
     * River channels: winding troughs where noise crosses zero, [depth] deep, [width] a share of
     * the pattern.
     */
    fun rivers(seed: Int, x: Double, y: Double, z: Double, scale: Double, width: Double, depth: Double): Double {
        val w = simplex(seed + 1, x / (scale / 5), y / (scale / 5), z / (scale / 5)) * scale * 0.1
        val c = abs(simplex(seed, (x + w) / scale, (y - w) / scale, (z + w) / scale))
        return -depth * (1.0 - smooth(c / width))
    }

    /**
     * Cellular ground: shallow pits packed edge to edge, like a nitrogen glacier's cells. 0 at a
     * cell's middle, rising to 1 on the ridges between.
     */
    fun cells(seed: Int, x: Double, y: Double, z: Double, cell: Double): Double {
        val cx = floor(x / cell).toInt(); val cy = floor(y / cell).toInt(); val cz = floor(z / cell).toInt()
        var d1 = Double.MAX_VALUE; var d2 = Double.MAX_VALUE
        for (i in -1..1) for (j in -1..1) for (k in -1..1) {
            val gx = cx + i; val gy = cy + j; val gz = cz + k
            val fx = (gx + Noise.hash(seed, gx, gy, gz)) * cell - x
            val fy = (gy + Noise.hash(seed + 1, gx, gy, gz)) * cell - y
            val fz = (gz + Noise.hash(seed + 2, gx, gy, gz)) * cell - z
            val d = fx * fx + fy * fy + fz * fz
            if (d < d1) { d2 = d1; d1 = d } else if (d < d2) d2 = d
        }
        // Near a boundary the two nearest are almost equally close.
        return 1.0 - smooth((sqrt(d2) - sqrt(d1)) / (cell * 0.35))
    }
}

/**
 * Craters in size classes on a lattice, Luna's way, for any world: one or none per cell of a 3D
 * lattice, from cells near the surface only. See [LunaLand].
 */
internal class Craters(private val seed: Int, private val radius: Double, private val classes: List<CraterClass>) {

    class CraterClass(val cell: Double, val chance: Double, val minRadius: Double, val maxRadius: Double)

    /**
     * Every crater near the point summed, keeping [keep] of them, so younger ground has fewer. The
     * ones on the edge of being kept are faded, or a crater would pop in whole as [keep] changes.
     */
    fun height(px: Double, py: Double, pz: Double, keep: Double): Double {
        var total = 0.0
        for (c in classes.indices) forEach(px, py, pz, c, keep, EJECTA_REACH) { x01, r, age, _, _, _, drawn ->
            val fade = Landforms.smooth((classes[c].chance * keep - drawn) / (classes[c].chance * KEEP_FADE))
            if (fade > 0.0) total += profile(x01, r) * age * fade
        }
        return total
    }

    /**
     * Whether the point is on a fresh crater's rim or apron (0.85..1.6 radii) of class [upTo] or
     * bigger.
     */
    fun onRim(px: Double, py: Double, pz: Double, keep: Double, upTo: Int = 2): Boolean {
        for (c in 0..minOf(upTo, classes.size - 1)) {
            var rubble = false
            forEach(px, py, pz, c, keep) { x01, _, age -> if (age > 0.88 && x01 > 0.85 && x01 < 1.6) rubble = true }
            if (rubble) return true
        }
        return false
    }

    /** Whether the point is on a crater's floor (under [floor] radii) of class [upTo] or bigger. */
    fun onFloor(px: Double, py: Double, pz: Double, keep: Double, floor: Double = 0.6, upTo: Int = 2): Boolean {
        for (c in 0..minOf(upTo, classes.size - 1)) {
            var inside = false
            forEach(px, py, pz, c, keep) { x01, _, _ -> if (x01 < floor) inside = true }
            if (inside) return true
        }
        return false
    }

    /**
     * Whether the point lies on a ray of bright rubble thrown out by a fresh crater of class [upTo]
     * or bigger, out to [reach] radii. Rays run straight out from the middle.
     */
    fun onRay(px: Double, py: Double, pz: Double, keep: Double = 1.0, upTo: Int = 1, reach: Double = 4.5, from: Int = 0): Boolean {
        for (c in from..minOf(upTo, classes.size - 1)) {
            var rayed = false
            forEach(px, py, pz, c, keep, reach, fresh = RAYED_AGE) { x01, _, _, ux, uy, uz, _ ->
                if (!rayed && x01 > 1.15) {
                    val streak = abs(Noise.simplex(seed + 31 + c, ux * 30.0, uy * 30.0, uz * 30.0))
                    if (streak > 0.58 + 0.06 * (x01 - 1.15)) rayed = true
                }
            }
            if (rayed) return true
        }
        return false
    }

    /**
     * The rims, floors, fresh rubble and rays at the point, for [Terrain.look]. The craters round a
     * lattice cell are kept in [out], since the next point drawn is nearly always in the same one.
     */
    fun look(px: Double, py: Double, pz: Double, keep: Double, cell: Double, out: GroundLook, rays: Boolean = false) {
        for (c in classes.indices) {
            val cls = classes[c]
            if (cls.maxRadius < cell * 1.2) break
            val near = out.near[c]
            gather(px, py, pz, c, near)
            val list = near.list
            for (k in 0 until near.count) {
                val o = k * GroundLook.Near.EACH
                val drawn = list[o + 5]
                if (drawn > cls.chance * keep) continue
                val dx = px - list[o]; val dy = py - list[o + 1]; val dz = pz - list[o + 2]
                val r = list[o + 3]; val age = list[o + 4]
                val square = dx * dx + dy * dy + dz * dz
                val rayed = rays && c <= 1 && age >= RAYED_AGE
                val reach = r * (if (rayed) RAY_REACH else EJECTA_REACH)
                if (square >= reach * reach) continue
                val d = sqrt(square)
                val x01 = d / r
                val kept = Landforms.smooth((cls.chance * keep - drawn) / (cls.chance * KEEP_FADE))
                val seen = kept * GroundLook.shows(r, cell)
                if (seen > 0.0 && x01 < EJECTA_REACH) look(x01, age, seen, out)
                if (rayed && x01 > 1.0) {
                    val ray = ray(seed + 31 + c, dx / d, dy / d, dz / d, 0.58 + 0.06 * (x01 - 1.15), d, cell)
                    out.ray = maxOf(out.ray, ray * Landforms.smooth((x01 - 1.0) / 0.2) * Landforms.smooth((RAY_REACH - x01) / 0.8))
                }
            }
        }
    }

    /** The craters of class [c] in the lattice cells round the point, as [forEach] places them, into [near]. */
    private fun gather(px: Double, py: Double, pz: Double, c: Int, near: GroundLook.Near) {
        val cls = classes[c]
        val cell = cls.cell
        val cx = floor(px / cell).toInt(); val cy = floor(py / cell).toInt(); val cz = floor(pz / cell).toInt()
        if (near.holds(this, cx, cy, cz)) return
        near.set(this, cx, cy, cz)
        val s = seed + c * 977
        for (i in -1..1) for (j in -1..1) for (k in -1..1) {
            val x = cx + i; val y = cy + j; val z = cz + k
            val drawn = Noise.hash(s, x, y, z)
            if (drawn > cls.chance) continue
            val vx = (x + Noise.hash(s + 1, x, y, z)) * cell
            val vy = (y + Noise.hash(s + 2, x, y, z)) * cell
            val vz = (z + Noise.hash(s + 3, x, y, z)) * cell
            val vl = sqrt(vx * vx + vy * vy + vz * vz)
            if (abs(vl - radius) > cell * 0.4) continue
            near.add(
                vx / vl * radius, vy / vl * radius, vz / vl * radius,
                cls.minRadius + (cls.maxRadius - cls.minRadius) * Noise.hash(s + 4, x, y, z),
                0.35 + 0.65 * Noise.hash(s + 5, x, y, z), drawn,
            )
        }
    }

    private inline fun forEach(px: Double, py: Double, pz: Double, c: Int, keep: Double, action: (Double, Double, Double) -> Unit) =
        forEach(px, py, pz, c, keep, EJECTA_REACH) { x01, r, age, _, _, _, _ -> action(x01, r, age) }

    /** As the other, out to [reach] radii, also giving the unit way out from the crater's middle. */
    private inline fun forEach(
        px: Double, py: Double, pz: Double, c: Int, keep: Double, reach: Double, fresh: Double = 0.0,
        action: (Double, Double, Double, Double, Double, Double, Double) -> Unit,
    ) {
        val cls = classes[c]
        val cell = cls.cell
        val cx = floor(px / cell).toInt(); val cy = floor(py / cell).toInt(); val cz = floor(pz / cell).toInt()
        val s = seed + c * 977
        for (i in -1..1) for (j in -1..1) for (k in -1..1) {
            val x = cx + i; val y = cy + j; val z = cz + k
            val drawn = Noise.hash(s, x, y, z)
            if (drawn > cls.chance * keep) continue
            val age = 0.35 + 0.65 * Noise.hash(s + 5, x, y, z)
            if (age < fresh) continue
            val vx = (x + Noise.hash(s + 1, x, y, z)) * cell
            val vy = (y + Noise.hash(s + 2, x, y, z)) * cell
            val vz = (z + Noise.hash(s + 3, x, y, z)) * cell
            val vl = sqrt(vx * vx + vy * vy + vz * vz)
            if (abs(vl - radius) > cell * 0.4) continue
            val sx = vx / vl * radius; val sy = vy / vl * radius; val sz = vz / vl * radius
            val dx = px - sx; val dy = py - sy; val dz = pz - sz
            val d = sqrt(dx * dx + dy * dy + dz * dz)
            val r = cls.minRadius + (cls.maxRadius - cls.minRadius) * Noise.hash(s + 4, x, y, z)
            val x01 = d / r
            if (x01 >= reach) continue
            val inv = if (d > 1e-9) 1.0 / d else 0.0
            action(x01, r, age, dx * inv, dy * inv, dz * inv, drawn)
        }
    }

    private fun profile(x: Double, r: Double): Double = bowl(x, r, complexRadius)

    /** Past this radius (a fiftieth of the world's) a crater has a flat floor and a central peak. */
    private val complexRadius = radius / 50.0

    companion object {
        const val EJECTA_REACH = 2.6

        /** How much of a crater class's chance its craters fade across as [height]'s keep changes. */
        const val KEEP_FADE = 0.15

        /** How far a crater's rays run, in its radii. */
        private const val RAY_REACH = 4.5

        /** Only craters younger than this, by their 0.35..1 age, still show rays. */
        const val RAYED_AGE = 0.92

        /**
         * A crater's height at [x] radii from its middle, [r] in radius, with a flat floor and a
         * central peak past [complexRadius]. See [LunaLand]'s.
         */
        fun bowl(x: Double, r: Double, complexRadius: Double): Double {
            val complex = r > complexRadius
            val depth = r * (if (complex) 0.1 else 0.2)
            val rim = depth * 0.25
            if (x < 1.0) {
                val s = if (complex) Noise.smoothstep(((x - 0.7) / 0.3).coerceIn(0.0, 1.0)) else { val q = 1.0 - x * x; 1.0 - q * q }
                var h = -depth + (depth + rim) * s
                if (complex) h += depth * 0.55 * exp(-(x / 0.13) * (x / 0.13))
                return h
            }
            val e = (x - 1.0) / 0.3
            val h = rim * (0.6 * exp(-e * e) + 0.4 / (1.0 + 4.0 * (x - 1.0) * (x - 1.0)))
            if (x < 1.4) return h
            return h * Noise.smoothstep(((EJECTA_REACH - x) / (EJECTA_REACH - 1.4)).coerceIn(0.0, 1.0))
        }

        /** Adds what a crater [x] radii away shows to [out], as much as [seen]. Fresh ones show most. */
        fun look(x: Double, age: Double, seen: Double, out: GroundLook) {
            val young = Landforms.smooth((age - 0.7) / 0.2)
            val rim = if (x < 1.0) Landforms.smooth((x - 0.72) / 0.22) else 1.0 - Landforms.smooth((x - 1.0) / 0.5)
            out.rim = maxOf(out.rim, seen * rim * (0.35 + 0.65 * young))
            out.floor = maxOf(out.floor, seen * (1.0 - Landforms.smooth((x - 0.4) / 0.35)))
            out.rubble = maxOf(out.rubble, seen * young * (if (x < 1.0) rim else 1.0 - Landforms.smooth((x - 1.0) / 1.2)))
        }

        /**
         * How bright a crater's rays are out along unit way ([ux], [uy], [uz]), [away] metres off:
         * fine streaks where their noise is over [edge], in a few broad ones that show from orbit.
         */
        fun ray(seed: Int, ux: Double, uy: Double, uz: Double, edge: Double, away: Double, cell: Double): Double {
            val streak = abs(Noise.simplex(seed, ux * 30.0, uy * 30.0, uz * 30.0))
            val fine = Landforms.smooth((streak - edge + 0.1) / 0.2)
            val even = Landforms.smooth((1.1 - edge) / 0.6) * 0.55
            val broad = GroundLook.shows(away / 6.0, cell) * Noise.simplex(seed + 7, ux * 4.0, uy * 4.0, uz * 4.0)
            return ((even + (fine - even) * GroundLook.shows(away / 40.0, cell)) * (1.0 + 1.1 * broad)).coerceIn(0.0, 1.0)
        }

        /** Luna's crater classes scaled to a world of [radius]. */
        fun scaledFrom(radius: Double, density: Double = 1.0): List<CraterClass> {
            val k = radius / 200_000.0
            return listOf(
                CraterClass(90_000.0 * k, 0.30 * density, 8_000.0 * k, 25_000.0 * k),
                CraterClass(22_000.0 * k, 0.40 * density, 1_500.0 * k, 6_000.0 * k),
                CraterClass(4_000.0 * k, 0.45 * density, 200.0 * k, 1_000.0 * k),
                // The smallest stay their size on any world.
                CraterClass(700.0, 0.45 * density, 30.0, 160.0),
                CraterClass(120.0, 0.30 * density, 5.0, 22.0),
            )
        }
    }
}

/** A world's own land: its height and its ground at each place. */
internal interface WorldLand {
    /** Height above datum at unit direction [nx],[ny],[nz], in metres. */
    fun height(nx: Double, ny: Double, nz: Double): Double
    /** What the ground is at that place, [elevation] up and [slope] steep (0 flat, 1 a wall). */
    fun material(nx: Double, ny: Double, nz: Double, elevation: Double, slope: Double): SurfaceMaterial

    /** The close-up relief over [base], the [height] there, in metres: what you drive on. */
    fun detail(nx: Double, ny: Double, nz: Double, base: Double): Double = 0.0

    /** See [Terrain.look]. */
    fun look(nx: Double, ny: Double, nz: Double, elevation: Double, slope: Double, cell: Double, out: GroundLook): Boolean = false
}

/**
 * The [Terrain] of any world but Terra and Luna: its [land]'s height and ground, tiled the same way.
 * Lifeless, and dry unless it has seas ([hasSea], like Aurantia's methane).
 */
class WorldField internal constructor(
    override val bodyRadius: Double,
    override val maxElevation: Double,
    private val land: WorldLand,
    private val hasSea: Boolean = false,
    override val world: String = "",
) : Terrain {
    override val generation: Int get() = TerrainField.GENERATION
    override val hasOcean: Boolean get() = hasSea
    override val barren: Boolean get() = true
    override val tiles: TerrainTileCache by lazy { TerrainTileCache(this) }
    private val scatterField: ScatterField by lazy { ScatterField(this) }
    override val scatter: ScatterField? get() = scatterField

    /** Where the close-up relief stays out. */
    private val quiet = Quiet(Worlds.spots(world), bodyRadius)

    override fun isKeptClear(direction: Vec3): Boolean {
        val l = sqrt(direction.x * direction.x + direction.y * direction.y + direction.z * direction.z)
        return quiet.near(direction.x / l, direction.y / l, direction.z / l, Worlds.KEPT_CLEAR)
    }

    override fun ventField(direction: Vec3): Double {
        val s = seabed ?: return 0.0
        val l = sqrt(direction.x * direction.x + direction.y * direction.y + direction.z * direction.z)
        return s.ventField(direction.x / l, direction.y / l, direction.z / l)
    }

    /** Under its sea is the open ocean floor, as on Terra. See [Seabed]. */
    private val seabed: Seabed? = if (hasSea) Seabed(world.hashCode(), bodyRadius) else null

    override fun elevation(direction: Vec3): Double {
        val l = sqrt(direction.x * direction.x + direction.y * direction.y + direction.z * direction.z)
        val nx = direction.x / l; val ny = direction.y / l; val nz = direction.z / l
        val base = land.height(nx, ny, nz)
        val q = quiet.at(nx, ny, nz)
        val h = if (q > 0.0) base + q * land.detail(nx, ny, nz, base) else base
        return if (seabed != null && h < 0.0) seabed.global(nx, ny, nz, h) else h
    }

    /** The height without the close-up relief, for tests. */
    internal fun withoutDetail(direction: Vec3): Double {
        val l = sqrt(direction.x * direction.x + direction.y * direction.y + direction.z * direction.z)
        val nx = direction.x / l; val ny = direction.y / l; val nz = direction.z / l
        val h = land.height(nx, ny, nz)
        return if (seabed != null && h < 0.0) seabed.global(nx, ny, nz, h) else h
    }

    override fun material(direction: Vec3, elevation: Double, slope: Double): SurfaceMaterial {
        val l = sqrt(direction.x * direction.x + direction.y * direction.y + direction.z * direction.z)
        val nx = direction.x / l; val ny = direction.y / l; val nz = direction.z / l
        if (seabed != null && elevation < -Seabed.SEA_EDGE) return seabed.material(nx, ny, nz, elevation, slope)
        return land.material(nx, ny, nz, elevation, slope)
    }

    override fun look(direction: Vec3, elevation: Double, slope: Double, cell: Double, out: GroundLook): Boolean {
        val l = sqrt(direction.x * direction.x + direction.y * direction.y + direction.z * direction.z)
        return land.look(direction.x / l, direction.y / l, direction.z / l, elevation, slope, cell, out)
    }
}
