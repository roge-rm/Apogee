package com.rm.apogee.game

import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.orbit.CelestialBody
import com.rm.apogee.core.terrain.CubeSphere
import com.rm.apogee.core.terrain.GroundLook
import com.rm.apogee.core.terrain.ScatterBlock
import com.rm.apogee.core.terrain.ScatterField
import com.rm.apogee.core.terrain.ScatterKind
import com.rm.apogee.render.QualityTier
import com.rm.apogee.render.ScatterDraw
import com.rm.apogee.render.ScatterSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import com.rm.apogee.platform.synchronized
import kotlin.concurrent.Volatile

/**
 * Chooses which blocks of scatter to draw and builds them, off the render thread. Only draw
 * distance depends on the quality tier: every object exists and collides on every device, so a
 * phone and its server always agree on what's solid.
 */
class ScatterStreamer(
    private val source: ScatterSource,
    quality: QualityTier,
) {
    private val drawMetres = when (quality) {
        QualityTier.LOW -> 260.0
        QualityTier.MEDIUM -> 450.0
        QualityTier.HIGH -> 700.0
    }

    private val stones = LooseStones(quality)
    /** Bases to keep loose stones off, as [LooseStones.build] takes them, and the ones the built stones know. */
    private var clear = DoubleArray(0)

    private val lock = Any()
    /** To build, nearest first. The worker takes from it, so nothing's built twice. */
    private var wanted = ArrayList<Want>()

    /** A block to build, of scatter or of loose [stones]. */
    private class Want(val face: Int, val i: Int, val j: Int, val stones: Boolean, val key: Long)

    private val building = HashSet<Long>()
    private val built = com.rm.apogee.core.concurrentMapOf<Long, ScatterDraw>()
    /** How many blocks it's holding. */
    internal val kept: Int get() = built.size
    private var field: ScatterField? = null
    private var felled: Set<Long> = emptySet()
    @Volatile private var felledRevision = 0
    private var clearRevision = 0
    private val look = GroundLook()
    private var worker: Job? = null
    private var stopped = false
    private val scratch = Vec3()

    /**
     * Picks blocks again around [bodyFixedPosition]. Cheap: building happens on the worker. [bases],
     * as [StoneClearings.around] gives them, are only asked for where loose stones would be drawn.
     */
    fun follow(body: CelestialBody, bodyFixedPosition: Vec3, altitude: Double, felledIds: Set<Long>, revision: Int, scope: CoroutineScope, bases: () -> DoubleArray = { NO_BASES }) {
        val scatter = body.terrain?.scatter
        if (scatter == null || altitude > drawMetres) {
            source.publish(emptyList())
            return
        }
        val unit = scratch.setTo(bodyFixedPosition).normalizeInPlace()
        val stoneReach = (stones.reach - altitude) / scatter.blockMetres
        val stony = stoneReach > 0.0 && body.terrain?.look(unit, 0.0, 0.0, 1.0, look) == true
        val keepOff = if (stony) bases() else null
        synchronized(lock) {
            if (field !== scatter) { field = scatter; built.clear() }
            if (revision != felledRevision) {
                felled = felledIds.toSet()
                felledRevision = revision
                // Something was knocked down, so rebuild what's on screen.
                built.clear()
            }
            if (keepOff != null && !keepOff.contentEquals(clear)) {
                clear = keepOff
                built.keys.filter { it and STONES_KEY != 0L }.forEach { built.remove(it) }
                clearRevision++
            }
        }
        // A frame still being built as the game ends can get here after [stop].
        synchronized(lock) {
            if (stopped) return
            if (worker == null) worker = scope.launch(Dispatchers.Default) { work() }
        }

        val coords = Vec3()
        val face = CubeSphere.locate(unit, coords)
        val n = scatter.tilesPerFace
        val gx = (coords.x + 1.0) * 0.5 * n
        val gy = (coords.y + 1.0) * 0.5 * n
        val reach = drawMetres / scatter.blockMetres
        val keys = ArrayList<Want>()
        val draw = ArrayList<ScatterDraw>()
        for (i in kotlin.math.floor(gx - reach).toInt()..kotlin.math.floor(gx + reach).toInt()) {
            for (j in kotlin.math.floor(gy - reach).toInt()..kotlin.math.floor(gy + reach).toInt()) {
                if (i !in 0 until n || j !in 0 until n) continue
                val di = (i + 0.5 - gx); val dj = (j + 0.5 - gy)
                if (di * di + dj * dj > (reach + 0.75) * (reach + 0.75)) continue
                val key = key(face, i, j)
                val ready = built[key]
                if (ready != null && ready.revision == felledRevision) draw += ready else keys += Want(face, i, j, false, key)
                if (stony && di * di + dj * dj <= (stoneReach + 0.6) * (stoneReach + 0.6)) {
                    val stoneKey = key or STONES_KEY
                    val laid = built[stoneKey]
                    if (laid != null && laid.revision == clearRevision) draw += laid else keys += Want(face, i, j, true, stoneKey)
                }
            }
        }
        // Nearest first.
        keys.sortBy { (it.i + 0.5 - gx) * (it.i + 0.5 - gx) + (it.j + 0.5 - gy) * (it.j + 0.5 - gy) }
        synchronized(lock) {
            if (stopped) return
            if (built.size > MAX_BUILT) {
                // Only what's in range stays, far fewer than the limit, so it can't come round every frame.
                val near = draw.mapTo(HashSet()) { it.key }
                built.keys.filter { it !in near }.forEach { built.remove(it) }
            }
            wanted = keys
            source.publish(draw)
        }
    }

    private suspend fun work() {
        while (true) {
            val next = synchronized(lock) {
                wanted.firstOrNull { it.key !in building }?.also { wanted.remove(it); building += it.key }
            }
            val scatter = field
            if (next == null || scatter == null) {
                delay(IDLE_MILLIS)
                continue
            }
            try {
                val draw = if (next.stones) {
                    val (bases, revision) = synchronized(lock) { clear to clearRevision }
                    stones.build(scatter.terrain, next.face, next.i, next.j, scatter.blockMetres, bases, next.key, revision)
                } else {
                    val revision = felledRevision
                    build(scatter.block(next.face, next.i, next.j), felled, revision)
                }
                // Not if the craft has gone to another world meanwhile.
                synchronized(lock) { if (field === scatter && !stopped) built[next.key] = draw }
            } finally {
                synchronized(lock) { building -= next.key }
            }
            // One block at a time, yielding between them, for a browser's one thread.
            kotlinx.coroutines.yield()
        }
    }

    /** A block's instances, grouped by kind, leaving out anything felled. */
    private fun build(block: ScatterBlock, felled: Set<Long>, revision: Int): ScatterDraw {
        // Centre on the average base position so instance coordinates stay small.
        var cx = 0.0; var cy = 0.0; var cz = 0.0
        val count = block.count.coerceAtLeast(1)
        for (k in 0 until block.count) { cx += block.x[k]; cy += block.y[k]; cz += block.z[k] }
        val centre = if (block.count == 0) Vec3(1.0, 0.0, 0.0) else Vec3(cx / count, cy / count, cz / count)
        val up = centre.normalized()
        val east = ScatterDraw.east(up)
        // Right-handed, or the shapes come out mirrored and lit from behind.
        val south = east.cross(up).normalizeInPlace()

        val kinds = ScatterDraw.KINDS
        val counts = IntArray(kinds)
        for (k in 0 until block.count) if (block.ids[k] !in felled) counts[block.kinds[k].toInt()]++
        val offsets = IntArray(kinds)
        for (k in 1 until kinds) offsets[k] = offsets[k - 1] + counts[k - 1]
        val total = offsets[kinds - 1] + counts[kinds - 1]
        val instances = FloatArray(total * ScatterDraw.INSTANCE_FLOATS)
        val cursor = offsets.copyOf()
        var bound = 0.0
        for (k in 0 until block.count) {
            if (block.ids[k] in felled) continue
            val kind = block.kinds[k].toInt()
            val at = cursor[kind]++ * ScatterDraw.INSTANCE_FLOATS
            val x = block.x[k] - centre.x; val y = block.y[k] - centre.y; val z = block.z[k] - centre.z
            instances[at] = x.toFloat(); instances[at + 1] = y.toFloat(); instances[at + 2] = z.toFloat()
            instances[at + 3] = block.sizes[k]
            instances[at + 4] = block.yaws[k]
            val nx = block.normals[k * 3]; val ny = block.normals[k * 3 + 1]; val nz = block.normals[k * 3 + 2]
            val steep = (nx * up.x + ny * up.y + nz * up.z).coerceAtLeast(0.2)
            instances[at + 5] = (-(nx * east.x + ny * east.y + nz * east.z) / steep).toFloat()
            instances[at + 6] = (-(nx * south.x + ny * south.y + nz * south.z) / steep).toFloat()
            bound = maxOf(bound, kotlin.math.sqrt(x * x + y * y + z * z))
        }
        val basis = ScatterDraw.basis(east, up, south)
        return ScatterDraw(
            key(block.face, block.i, block.j), revision, centre, basis,
            bound + ScatterKind.CONIFER.height * 1.5, instances, offsets, counts, field?.world ?: "",
        )
    }

    /** Stops it for good. */
    fun stop() {
        synchronized(lock) {
            stopped = true
            worker?.cancel()
            worker = null
            built.clear()
            source.clear()
        }
    }

    private fun key(face: Int, i: Int, j: Int): Long = (face.toLong() shl 48) or (i.toLong() shl 24) or j.toLong()

    private companion object {
        const val IDLE_MILLIS = 12L
        /** Blocks kept, drawn or behind. At most about 410 are in range at once, on Fornax, and 1,000 take a megabyte or two. */
        const val MAX_BUILT = 1_000
        /** Marks a key as a block's loose stones. */
        const val STONES_KEY = 1L shl 62
        val NO_BASES = DoubleArray(0)
    }
}
