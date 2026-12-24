package com.rm.apogee.render

import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.terrain.ScatterKind
import com.rm.apogee.platform.AtomicInteger
import com.rm.apogee.platform.AtomicReference

/**
 * One block of scatter, ready to draw, instances grouped by kind. Each is [INSTANCE_FLOATS]:
 * position from [centre] (body-fixed), size, yaw, and how much the ground climbs along the
 * [basis]'s two level axes, to
 * darken it on a slope turned from the sun and for loose stones to lie along. Past the [ScatterKind]s come the loose stones and slabs,
 * only drawn (see [com.rm.apogee.game.LooseStones]). [offsets] and [counts] give each kind's run.
 */
class ScatterDraw(
    val key: Long,
    val revision: Int,
    val centre: Vec3,
    /** East, up and north at the block, body-fixed: the frame the instances turn in. */
    val basis: FloatArray,
    val boundingRadius: Double,
    /** Kept once uploaded, a few kilobytes, so a new renderer or one that dropped the block can upload it again. */
    val instances: FloatArray,
    val offsets: IntArray,
    val counts: IntArray,
    /** Whose ground it lies on, for its colour. See [ScatterTints]. */
    val world: String = "",
    /** For loose stones, how far off the last of them goes, in metres. They thin out toward it. 0 draws all. */
    val reach: Double = 0.0,
) {
    /** Its own number, so the renderer can tell a block built again from the one it uploaded. */
    val serial: Int = serials.incrementAndGet()

    /** Loose stones, which lie along the ground. Everything else stands upright. */
    val loose: Boolean get() = reach > 0.0

    /** How many of kind [k] to draw from [distance] metres away. */
    fun shown(k: Int, distance: Double): Int {
        if (reach <= 0.0) return counts[k]
        val share = ((reach + boundingRadius - distance) / reach).coerceIn(0.0, 1.0)
        return (counts[k] * share).toInt()
    }

    companion object {
        private val serials = AtomicInteger()
        const val INSTANCE_FLOATS = 7
        val STONES = ScatterKind.entries.size
        val SLABS = STONES + 1
        val KINDS = SLABS + 1

        /** East at unit [up]. */
        fun east(up: Vec3): Vec3 =
            Vec3(0.0, 1.0, 0.0).crossInPlace(up).let { if (it.lengthSq < 1e-9) Vec3(1.0, 0.0, 0.0) else it.normalizeInPlace() }

        fun basis(east: Vec3, up: Vec3, south: Vec3) = floatArrayOf(
            east.x.toFloat(), east.y.toFloat(), east.z.toFloat(),
            up.x.toFloat(), up.y.toFloat(), up.z.toFloat(),
            south.x.toFloat(), south.y.toFloat(), south.z.toFloat(),
        )
    }
}

/** The hand-off from the scatter streamer to the GL thread. */
class ScatterSource {
    private val drawListRef = AtomicReference<List<ScatterDraw>>(emptyList())
    fun publish(list: List<ScatterDraw>) = drawListRef.set(list)
    fun drawList(): List<ScatterDraw> = drawListRef.get()
    fun clear() = drawListRef.set(emptyList())
}
