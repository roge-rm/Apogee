package com.rm.apogee.core.world

import com.rm.apogee.core.craft.Vessel
import com.rm.apogee.core.math.Quat
import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.orbit.CelestialBody
import com.rm.apogee.core.terrain.ScatterKind
import com.rm.apogee.core.terrain.SurfaceMaterial
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Somewhere clear to set a craft down: land (or water, if it floats), near level, not lava, with no
 * tree, rock or other craft on it. Auto land looks for one near where it is before coming down.
 *
 * Works in the body-fixed frame. Ground and trees are the same on every machine, but other craft
 * are only as each sees them, so a client's choice can differ from the server's near another craft.
 */
internal class ClearGround {
    /** Everything standing near the search, gathered once: x, y, z, reach, per thing. */
    private var things = DoubleArray(0)
    private var thingCount = 0

    /** The solid parts of other craft near the search, body-fixed: x, y, z, reach, per part. */
    private var parts = DoubleArray(0)
    private var partCount = 0

    private val east = Vec3()
    private val north = Vec3()
    private val probe = Vec3()
    private val scratch = Vec3()
    private val world = Vec3()

    /**
     * Gathers what stands within [reach] metres of body-fixed [centre] on [attractor]: trees and
     * rocks (less [felled]) and the solid parts of [others] besides [self], with the body turned to
     * [rotation]. Done once before a search.
     */
    fun gather(attractor: CelestialBody, centre: Vec3, reach: Double, felled: Set<Long>, others: Collection<Vessel>, self: Vessel, rotation: Quat) {
        thingCount = 0
        partCount = 0
        val radius = attractor.radius
        attractor.terrain?.scatter?.forEachBlockNear(centre, reach + SCATTER_MARGIN, scratch) { block ->
            for (k in 0 until block.count) {
                if (block.ids[k] in felled) continue
                val kind = ScatterKind.of(block.kinds[k].toInt())
                // Shrubs and stones don't matter, or a forest's clearings would never be clear
                // enough.
                if (kind in SMALL) continue
                val size = block.sizes[k].toDouble()
                // A tree's crown, which is what a rotor or wing meets.
                val reachOf = max(kind.radius * size, kind.height * size * CROWN_SHARE)
                addThing(block.x[k], block.y[k], block.z[k], reachOf)
            }
        }
        val inverse = rotation.conjugate()
        scratch.setTo(centre).normalizeInPlace().mulInPlace(radius)
        for (other in others) {
            if (other === self || other.referenceBodyId != self.referenceBodyId) continue
            inverse.rotate(other.body.position, world)
            if (world.distanceTo(scratch) > other.contactRadius + reach + SCATTER_MARGIN) continue
            for (i in other.defs.indices) {
                val def = other.defs[i]
                if (!def.solid || other.isBroken(i)) continue
                other.partPositionWorld(i, probe)
                inverse.rotate(probe, world)
                if (world.distanceTo(scratch) > reach + SCATTER_MARGIN + 50.0) continue
                val h = def.boundsHalfExtents
                addPart(world.x, world.y, world.z, max(h.x, max(h.y, h.z)))
            }
        }
    }

    private fun addThing(x: Double, y: Double, z: Double, r: Double) {
        if (things.size < (thingCount + 1) * 4) things = things.copyOf(max(64, things.size * 2))
        val o = thingCount * 4
        things[o] = x; things[o + 1] = y; things[o + 2] = z; things[o + 3] = r
        thingCount++
    }

    private fun addPart(x: Double, y: Double, z: Double, r: Double) {
        if (parts.size < (partCount + 1) * 4) parts = parts.copyOf(max(64, parts.size * 2))
        val o = partCount * 4
        parts[o] = x; parts[o + 1] = y; parts[o + 2] = z; parts[o + 3] = r
        partCount++
    }

    /**
     * Whether a circle [radius] metres across from body-fixed unit [direction] is clear to land on,
     * against what [gather] found. On water only if the craft [floats]. The ground rises or falls no
     * more than [most] of the radius to its edge.
     */
    fun isClear(attractor: CelestialBody, direction: Vec3, radius: Double, floats: Boolean, most: Double = MOST_SLOPE): Boolean {
        val terrain = attractor.terrain ?: return true
        return edgeRise(attractor, direction, radius, floats, terrain.elevation(direction), most) <= most
    }

    /**
     * How much the ground rises or falls to the edge of a circle [radius] metres round [direction],
     * [centre] metres high in the middle, as a share of its radius. 0 on water, +inf where it isn't
     * clear to land on or as soon as it's more than [over].
     */
    private fun edgeRise(attractor: CelestialBody, direction: Vec3, radius: Double, floats: Boolean, centre: Double, over: Double): Double {
        val terrain = attractor.terrain ?: return 0.0
        val r = attractor.radius
        val wet = terrain.hasOcean && centre < 0.0
        if (wet && !floats) return Double.POSITIVE_INFINITY
        if (!nothingStands(direction, radius) || !noCraftOn(direction, radius, r + (if (wet) 0.0 else centre))) return Double.POSITIVE_INFINITY
        sampled++
        if (!wet && terrain.material(direction, centre, 0.0) == SurfaceMaterial.LAVA) return Double.POSITIVE_INFINITY
        // Level enough, and on the same footing all round: all land, or all water.
        tangents(direction)
        var most = 0.0
        for (i in 0 until RIM_POINTS) {
            val e = rimElevation(terrain, direction, radius, r, i)
            if ((terrain.hasOcean && e < 0.0) != wet) return Double.POSITIVE_INFINITY
            if (!wet) most = max(most, abs(e - centre) / radius)
            if (most > over) return Double.POSITIVE_INFINITY
        }
        return most
    }

    /** Whether no tree or rock [gather] found stands in a circle [radius] metres round [direction]. */
    private fun nothingStands(direction: Vec3, radius: Double): Boolean {
        for (k in 0 until thingCount) {
            val o = k * 4
            if (flatDistance(direction, things[o], things[o + 1], things[o + 2]) < radius + things[o + 3]) return false
        }
        return true
    }

    /** Whether no craft [gather] found is on the ground there, [ground] metres from the middle of the world. */
    private fun noCraftOn(direction: Vec3, radius: Double, ground: Double): Boolean {
        probe.setTo(direction).normalizeInPlace().mulInPlace(ground)
        for (k in 0 until partCount) {
            val o = k * 4
            // Only what's on the ground there, not something flying over.
            val height = sqrt(parts[o] * parts[o] + parts[o + 1] * parts[o + 1] + parts[o + 2] * parts[o + 2]) - ground
            if (height > PART_ABOVE) continue
            if (flatDistance(probe, parts[o], parts[o + 1], parts[o + 2]) < radius + parts[o + 3]) return false
        }
        return true
    }

    /**
     * The nearest clear spot to body-fixed [from], a circle [radius] across, searched in rings out
     * to [reach] metres, into [out] as a body-fixed unit direction. Null if there's none.
     */
    fun find(attractor: CelestialBody, from: Vec3, radius: Double, reach: Double, floats: Boolean, out: Vec3): Vec3? {
        val centre = Vec3().setTo(from).normalizeInPlace()
        if (isClear(attractor, centre, radius, floats)) return out.setTo(centre)
        val r = attractor.radius
        val step = max(radius, MIN_STEP)
        tangents(centre)
        val e = Vec3().setTo(east)
        val n = Vec3().setTo(north)
        var ring = step
        while (ring <= reach) {
            val count = max(6, (2.0 * PI * ring / step).toInt())
            for (k in 0 until count) {
                val a = k * 2.0 * PI / count
                out.setTo(centre).mulInPlace(r).addScaledInPlace(e, cos(a) * ring).addScaledInPlace(n, sin(a) * ring).normalizeInPlace()
                if (isClear(attractor, out, radius, floats)) return out
            }
            ring += step
        }
        return null
    }

    /**
     * Starts a search for the nearest clear spot to body-fixed [from], [radius] across, whose ground
     * under a craft's feet, [feet] metres round, is no steeper than [stance] and [STEEPEST] either. With
     * nowhere like that out to [reach], the flattest clear spot, counting [FAR_SLOPE] more for the
     * furthest. [seekLevel] carries it on.
     */
    fun startLevel(from: Vec3, radius: Double, feet: Double, stance: Double, reach: Double, floats: Boolean) {
        levelFrom.setTo(from).normalizeInPlace()
        levelRadius = radius
        levelFeet = feet
        levelMost = min(stance, STEEPEST)
        levelReach = reach.coerceAtLeast(1.0)
        levelFloats = floats
        levelRing = 0.0
        levelNext = 0
        levelBest = Double.POSITIVE_INFINITY
    }

    /** Tries more spots until it has sampled [samples] points of ground. True once it's done, with the spot in [level] unless [foundLevel] is false. */
    fun seekLevel(attractor: CelestialBody, samples: Int): Boolean {
        val terrain = attractor.terrain
        if (terrain == null) {
            if (find(attractor, levelFrom, levelRadius, levelReach, levelFloats, level) != null) levelBest = 0.0
            return true
        }
        val r = attractor.radius
        val step = max(levelRadius, MIN_STEP)
        sampled = 0
        var tries = 0
        while (sampled < samples && tries++ < samples) {
            if (levelRing > levelReach) return true
            val count = if (levelRing == 0.0) 1 else max(6, (2.0 * PI * levelRing / step).toInt())
            val a = levelNext * 2.0 * PI / count
            tangents(levelFrom)
            scratch.setTo(levelFrom).mulInPlace(r).addScaledInPlace(east, cos(a) * levelRing).addScaledInPlace(north, sin(a) * levelRing).normalizeInPlace()
            val far = FAR_SLOPE * levelRing / levelReach
            // A spot with a tree or rock on it costs no samples.
            val slope = if (nothingStands(scratch, levelRadius)) steepness(terrain, scratch, levelFeet, r, max(levelMost, levelBest - far))
                else Double.POSITIVE_INFINITY
            if (slope <= levelMost || slope + far < levelBest) {
                // Its edge can be any slope if it's flatter than the best so far.
                val rise = edgeRise(attractor, scratch, levelRadius, levelFloats, levelCentre, if (slope + far < levelBest) Double.MAX_VALUE else STEEPEST)
                if (slope <= levelMost && rise <= STEEPEST) {
                    levelBest = slope
                    level.setTo(scratch)
                    return true
                }
                if (slope + far < levelBest && rise < Double.POSITIVE_INFINITY) {
                    levelBest = slope + far
                    level.setTo(scratch)
                }
            }
            if (++levelNext >= count) {
                levelNext = 0
                levelRing += step
            }
        }
        return levelRing > levelReach
    }

    /** The spot [seekLevel] found, as a body-fixed unit direction, and whether there was one. */
    val level = Vec3()
    val foundLevel: Boolean get() = levelBest < Double.POSITIVE_INFINITY

    /** Where the search is from, as a body-fixed unit direction. */
    val levelFrom = Vec3()
    private var levelRadius = 0.0
    private var levelFeet = 0.0
    private var levelMost = 0.0
    private var levelReach = 0.0
    private var levelFloats = false
    private var levelRing = 0.0
    private var levelNext = 0
    private var levelBest = Double.POSITIVE_INFINITY

    /** How high the middle of the spot [steepness] last measured is, in metres. */
    private var levelCentre = 0.0

    /** How many points of ground have been sampled this tick. */
    private var sampled = 0

    /**
     * How steep the ground is across a circle [radius] metres round [direction], rise over run: its
     * overall slope plus its worst bump. 0 on water, +inf as soon as it's clearly more than [over].
     */
    private fun steepness(terrain: com.rm.apogee.core.terrain.Terrain, direction: Vec3, radius: Double, r: Double, over: Double): Double {
        tangents(direction)
        val half = RIM_POINTS / 2
        for (i in 0 until half) {
            rim[i] = rimElevation(terrain, direction, radius, r, i)
            rim[i + half] = rimElevation(terrain, direction, radius, r, i + half)
            // One slope across it is enough to rule it out.
            if (abs(rim[i] - rim[i + half]) > 2.0 * radius * over && !(terrain.hasOcean && min(rim[i], rim[i + half]) < 0.0)) return Double.POSITIVE_INFINITY
        }
        sampled++
        val centre = terrain.elevation(direction)
        levelCentre = centre
        if (terrain.hasOcean && centre < 0.0) return 0.0
        var alongEast = 0.0
        var alongNorth = 0.0
        var mean = 0.0
        for (i in 0 until RIM_POINTS) {
            val a = i * 2.0 * PI / RIM_POINTS
            val rise = rim[i] - centre
            rim[i] = rise
            mean += rise / RIM_POINTS
            alongEast += rise * cos(a) * 2.0 / RIM_POINTS
            alongNorth += rise * sin(a) * 2.0 / RIM_POINTS
        }
        var bump = abs(mean)
        for (i in 0 until RIM_POINTS) {
            val a = i * 2.0 * PI / RIM_POINTS
            bump = max(bump, abs(rim[i] - mean - alongEast * cos(a) - alongNorth * sin(a)))
        }
        return (sqrt(alongEast * alongEast + alongNorth * alongNorth) + bump) / radius
    }

    /** The ground's height at point [i] of [RIM_POINTS] round [direction], [radius] metres out, in metres. */
    private fun rimElevation(terrain: com.rm.apogee.core.terrain.Terrain, direction: Vec3, radius: Double, r: Double, i: Int): Double {
        val a = i * 2.0 * PI / RIM_POINTS
        probe.setTo(direction).mulInPlace(r).addScaledInPlace(east, cos(a) * radius).addScaledInPlace(north, sin(a) * radius).normalizeInPlace()
        sampled++
        return terrain.elevation(probe)
    }

    private val rim = DoubleArray(RIM_POINTS)

    /**
     * Whether a straight strip [length] metres long and [halfWidth] metres either side of its line,
     * from body-fixed [start] along the level direction [along], is clear to land and roll out on.
     */
    fun stripClear(attractor: CelestialBody, start: Vec3, along: Vec3, length: Double, halfWidth: Double, floats: Boolean): Boolean {
        val r = attractor.radius
        val terrain = attractor.terrain
        val first = terrain?.elevation(start) ?: 0.0
        var d = 0.0
        while (d <= length) {
            scratch.setTo(start).normalizeInPlace().mulInPlace(r).addScaledInPlace(along, d).normalizeInPlace()
            if (!isClear(attractor, scratch, halfWidth, floats)) return false
            // And no hill or dip along it a wheel would run into.
            if (terrain != null && !(terrain.hasOcean && first < 0.0) && abs(terrain.elevation(scratch) - first) > max(STRIP_RISE, d * STRIP_SLOPE)) return false
            d += STRIP_STEP
        }
        return true
    }

    /** Level east and north at body-fixed [direction], into [east] and [north]. */
    private fun tangents(direction: Vec3) {
        probe.setTo(direction).normalizeInPlace()
        east.setTo(0.0, 1.0, 0.0).crossInPlace(probe)
        if (east.lengthSq < 1e-12) east.setTo(1.0, 0.0, 0.0).crossInPlace(probe)
        east.normalizeInPlace()
        north.setTo(probe).crossInPlace(east)
    }

    /** How far apart [a] and the point [x], [y], [z] are across the level at [a], in metres. */
    private fun flatDistance(a: Vec3, x: Double, y: Double, z: Double): Double {
        val len = a.length
        val ux = a.x / len; val uy = a.y / len; val uz = a.z / len
        val dx = x - a.x; val dy = y - a.y; val dz = z - a.z
        val along = dx * ux + dy * uy + dz * uz
        val fx = dx - along * ux; val fy = dy - along * uy; val fz = dz - along * uz
        return sqrt(fx * fx + fy * fy + fz * fz)
    }

    companion object {
        /** A tree's crown, as a share of its height, out from its trunk. */
        const val CROWN_SHARE = 0.3

        /** How much further than asked to gather what's standing, in metres. */
        const val SCATTER_MARGIN = 20.0

        /** What stands too small to matter to a landing. */
        private val SMALL = setOf(ScatterKind.SHRUB, ScatterKind.BOULDER_SMALL, ScatterKind.NODULE)

        /** How many points round the edge of a spot are tried for level ground. */
        const val RIM_POINTS = 6

        /**
         * The most the ground can rise or fall across a spot, as a share of its radius: about 8
         * degrees.
         */
        const val MOST_SLOPE = 0.14

        /** The steepest a rocket is set down on, however wide it stands: about 11 degrees. */
        const val STEEPEST = 0.2

        /** What the furthest spot's slope has to be better by than one right below. */
        const val FAR_SLOPE = 0.03

        /** The closest spots are tried to each other, in metres. */
        const val MIN_STEP = 8.0

        /**
         * Above this height over the ground, in metres, another craft's part is flying, not in the
         * way.
         */
        const val PART_ABOVE = 40.0

        /** A landing strip's points, how far apart, and how much it can rise or fall along it. */
        const val STRIP_STEP = 25.0
        const val STRIP_RISE = 3.0
        const val STRIP_SLOPE = 0.03
    }
}
