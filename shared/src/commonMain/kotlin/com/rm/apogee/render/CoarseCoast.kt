package com.rm.apogee.render

import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.terrain.Terrain

/**
 * The coast on ground too coarse to hold it. Each grid point near the shore moves along one of its
 * edges to where the ground meets the sea, so the triangles meet along the coast and each one is
 * all land or all sea. Land or sea smaller than a cell goes. Only drawn, never stood on: the
 * collider's samples are far finer.
 *
 * Points are numbered over the chunk's grid with its one-cell border, [side] across.
 */
internal class CoarseCoast(
    private val terrain: Terrain,
    private val key: ChunkKey,
    private val dx: DoubleArray,
    private val dy: DoubleArray,
    private val dz: DoubleArray,
    private val heights: DoubleArray,
    private val side: Int,
) {
    /** Points moved onto the coast. */
    private val onShore = BooleanArray(side * side)

    /** How deep to draw the water at each wet or shore point, in metres: its and its wet neighbours' average. */
    val depth = DoubleArray(side * side)

    /** Which point's height each point's land is coloured by: for a shore point, its highest neighbour's. */
    val ground = IntArray(side * side) { it }

    fun moved(v: Int) = onShore[v]

    // The height at each edge's middle, asked once so its two ends agree. NaN is not asked yet.
    private val middles = DoubleArray(side * side * 3) { Double.NaN }
    private val at = Vec3()

    init {
        // The points move only once every one has been looked at, since each looks at its neighbours.
        val moved = ArrayList<Pair<Int, Vec3>>()
        for (q in 1..TerrainChunk.SIDE) for (p in 1..TerrainChunk.SIDE) shore(p, q)?.let { moved += (q * side + p) to it }
        for ((v, to) in moved) { dx[v] = to.x; dy[v] = to.y; dz[v] = to.z }
    }

    /** Whether point [v] is drawn as water where its triangles are sea: under it, or on its edge. */
    fun wet(v: Int): Boolean = onShore[v] || heights[v] < 0.0

    /** Where grid point ([p], [q]) goes on the coast, or null if it stays put. */
    private fun shore(p: Int, q: Int): Vec3? {
        val v = q * side + p
        val h = heights[v]
        val land = h >= 0.0
        // The next face's grid lines up only along the cube's edge, so points on it move only along it.
        val last = (1 shl key.level) - 1
        val alongT = (p == 1 && key.i == 0) || (p == TerrainChunk.SIDE && key.i == last)
        val alongS = (q == 1 && key.j == 0) || (q == TerrainChunk.SIDE && key.j == last)
        var nearest = 1.0; var other = -1; var half = 0.0
        var water = if (land) 0.0 else -h
        var waters = if (land) 0 else 1
        var highest = v
        for (n in 0 until 6) {
            val dp = STEP_P[n]; val dq = STEP_Q[n]
            val w = v + dq * side + dp
            val there = heights[w]
            if (there < 0.0) { water -= there; waters++ }
            if (there > heights[highest]) highest = w
            if ((there >= 0.0) == land || (alongT && dp != 0) || (alongS && dq != 0)) continue
            // The end whose half the coast crosses is the one that moves.
            val m = middle(v, w, n)
            if ((m >= 0.0) == land) continue
            val t = 0.5 * h / (h - m)
            if (t < nearest) { nearest = t; other = w; half = m }
        }
        if (!land) depth[v] = (water / waters).coerceIn(1.0, TerrainChunk.MAX_DEPTH_CODE)
        if (other < 0) return null
        // One more sample, then a straight line across what's left.
        val m = height(v, other, nearest)
        val share = if ((m >= 0.0) == land) nearest + (0.5 - nearest) * m / (m - half) else nearest * h / (h - m)
        height(v, other, share.coerceIn(0.0, FURTHEST))
        onShore[v] = true
        depth[v] = (water / waters).coerceIn(1.0, TerrainChunk.MAX_DEPTH_CODE)
        ground[v] = highest
        return at.copy()
    }

    private fun height(v: Int, w: Int, t: Double): Double {
        at.setTo(dx[v] + (dx[w] - dx[v]) * t, dy[v] + (dy[w] - dy[v]) * t, dz[v] + (dz[w] - dz[v]) * t).normalizeInPlace()
        return terrain.elevation(at)
    }

    private fun middle(v: Int, w: Int, n: Int): Double {
        val slot = minOf(v, w) * 3 + n / 2
        if (middles[slot].isNaN()) {
            at.setTo(dx[v] + dx[w], dy[v] + dy[w], dz[v] + dz[w]).normalizeInPlace()
            middles[slot] = terrain.elevation(at)
        }
        return middles[slot]
    }

    /**
     * Which of the two triangles wet point [v] colours are land: [LOWER_LAND], [UPPER_LAND], both
     * or 0. [p] and [q] are its place on the chunk's own grid.
     */
    fun landFacets(v: Int, p: Int, q: Int): Int {
        var facets = 0
        if (q > 0 && p < TerrainChunk.CELLS && landTriangle(v, v - side, v - side + 1)) facets = LOWER_LAND
        if (p > 0 && q < TerrainChunk.CELLS && landTriangle(v, v + side, v + side - 1)) facets = facets or UPPER_LAND
        return facets
    }

    private fun landTriangle(a: Int, b: Int, c: Int): Boolean {
        var land = false; var sea = false
        for (v in intArrayOf(a, b, c)) if (!onShore[v]) { if (heights[v] >= 0.0) land = true else sea = true }
        if (land != sea) return land
        // All three on the coast, or a cube's edge kept one from moving: whatever its middle is.
        at.setTo(dx[a] + dx[b] + dx[c], dy[a] + dy[b] + dy[c], dz[a] + dz[b] + dz[c]).normalizeInPlace()
        return terrain.elevation(at) >= 0.0
    }

    companion object {
        const val LOWER_LAND = 1
        const val UPPER_LAND = 2

        /** How far along an edge a point can move. Short of half, so no triangle turns over. */
        private const val FURTHEST = 0.46

        // The grid's edges out of a point, each way of one direction together.
        val STEP_P = intArrayOf(1, -1, 0, 0, 1, -1)
        val STEP_Q = intArrayOf(0, 0, 1, -1, -1, 1)
    }
}
