package com.rm.apogee.render

import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.terrain.CubeSphere
import com.rm.apogee.core.terrain.SurfaceMaterial
import com.rm.apogee.core.terrain.Terrain
import com.rm.apogee.core.math.Math
import kotlin.concurrent.Volatile

/**
 * One square of a cube face at one level of detail: face, level, and column and row among the
 * 2^level chunks along a side. Always [TerrainChunk.CELLS] cells across. At the finest level the
 * samples are exactly the collider's, so the drawn ground is the ground a craft rests on.
 */
data class ChunkKey(
    val face: Int,
    val level: Int,
    val i: Int,
    val j: Int,
    /** Which body's ground this is, since the GPU cache outlives a flight. */
    val body: Int = 0,
) {
    fun child(di: Int, dj: Int) = ChunkKey(face, level + 1, i * 2 + di, j * 2 + dj, body)
    val parent: ChunkKey? get() = if (level == 0) null else ChunkKey(face, level - 1, i / 2, j / 2, body)
}

/**
 * One chunk in a draw list, and which quarters to draw: fewer than four when it stands in for
 * children and only some are ready. Bit `dj * 2 + di` is the quarter [ChunkKey.child] (di, dj)
 * covers.
 */
class DrawEntry(
    val chunk: ChunkData,
    val quadrants: Int = ALL_QUADRANTS,
    val detail: Float = 1f,
    private val parentCentre: Vec3? = null,
    private val parentSize: Double = 0.0,
    private val splitAt: Double = 0.0,
) {
    val key: ChunkKey get() = chunk.key

    /** Detail follows the craft every frame, even while the selected tree is unchanged. */
    fun detailAt(focus: Vec3?): Float {
        if (focus == null || parentCentre == null) return detail
        val distance = (focus.distanceTo(parentCentre) - parentSize * 0.75).coerceAtLeast(0.0)
        return (1.0 - GridMorph.smooth(splitAt * 0.65, splitAt, distance)).toFloat()
    }

    companion object {
        const val ALL_QUADRANTS = 0xF
    }
}

/** Built geometry for a chunk, ready to upload. */
class ChunkData(
    val key: ChunkKey,
    /** [TerrainChunk.STRIDE_FLOATS] per vertex, relative to [centre]. Cleared once uploaded. */
    @Volatile var vertices: FloatArray?,
    /** Body-fixed, in metres from the body's centre. */
    val centre: Vec3,
    /** The radius of a sphere around [centre] that holds every vertex, in metres. */
    var boundingRadius: Double,
    /** The parent's triangles at each vertex, measured from [centre]. Cleared after upload. */
    @Volatile var coarseVertices: FloatArray? = null,
    /** Lower bound for every fine/coarse triangle and skirt, metres above the datum. */
    var minimumHeight: Double = Double.NEGATIVE_INFINITY,
    /** Ground and datum-water positions, including every morph and skirt. Unknown bounds stay visible. */
    var waterRadius: Double = Double.POSITIVE_INFINITY,
    /** Whether a [CoarseCoast] drew its shore. */
    val coarseCoast: Boolean = false,
) {
    /** Whether its shore or its parent's, which it morphs from, is a [CoarseCoast]'s. */
    var drawsCoast = coarseCoast
    /** The same geometry in a chunk of its own, whose bounds can grow and vertices be let go. */
    internal fun forUpload() = ChunkData(key, vertices, centre, boundingRadius, null, minimumHeight, waterRadius, coarseCoast)
}

/** Dry even at the flood grid's maximum level, with room for the shader's float rounding. */
internal fun tsunamiSafeGround(chunk: ChunkData, radius: Double, tide: Double): Boolean =
    chunk.minimumHeight > TsunamiFlood.MAX_LEVEL + tide + maxOf(1.0, radius * 1e-6)

object TerrainChunk {

    /** Cells along each side. 32 was far too many triangles for a phone and the low-poly look. */
    const val CELLS = 16

    /** Vertices along a side. */
    const val SIDE = CELLS + 1

    /**
     * Depth code: the wet attribute is 0 on land, 1 + depth/1000 on the seabed (depth up to this
     * many metres), and 4 more on a skirt. A [CoarseCoast] adds [LAND_FACETS] times which of the
     * vertex's triangles are land.
     */
    const val MAX_DEPTH_CODE = 999.0
    const val LAND_FACETS = 8f

    /** Cells at least this wide, in metres, are only seen from far off: they get a [CoarseCoast] and no specks. */
    const val COARSE_CELL_METRES = 1_500.0

    /** Water deeper than this, in metres, hides its bed. */
    private const val BED_SHOWS_METRES = 60.0

    /** Position(3), normal(3), colour(3), wet(1). */
    const val STRIDE_FLOATS = 10

    /** Parent position(3), normal(3), lower colour(3), wet(1), water position(3), upper colour(3). */
    const val COARSE_STRIDE = 16

    /** Grid vertices plus four skirts of [SIDE] each. */
    const val VERTEX_COUNT = SIDE * SIDE + 4 * SIDE

    /**
     * The level whose samples line up with the collider's tiles. A tile is 64 cells and a chunk is
     * [CELLS], so there are 64 / CELLS chunks per tile along each side.
     */
    fun finestLevel(tilesPerFace: Int): Int =
        (tilesPerFace).countTrailingZeroBits() + (64 / CELLS).countTrailingZeroBits()

    /** Metres across a chunk at [level] on a body of [radius]. */
    fun size(radius: Double, level: Int): Double = radius * Math.PI / 2.0 / (1 shl level)

    /** How far each skirt hangs below its edge at [level], in metres: three cells. */
    fun skirtDrop(radius: Double, level: Int): Double = size(radius, level) / CELLS * 3.0

    /**
     * The triangle list every chunk shares: the grid, split on the collider's diagonal, and the
     * skirts. Laid out a quarter at a time (quarter `dj * 2 + di` holds the cells [ChunkKey.child]
     * (di, dj) covers, plus its skirt), so a chunk can draw only the quarters it needs.
     */
    val indices: ShortArray by lazy {
        val half = CELLS / 2
        val list = ArrayList<Int>(CELLS * CELLS * 6 + 4 * CELLS * 12)
        // Skirts: strips hanging from each edge to hide cracks against coarser neighbours, wound
        // both ways so they're double-sided.
        val edges = arrayOf(
            IntArray(SIDE) { it },                         // q = 0
            IntArray(SIDE) { CELLS * SIDE + it },         // q = CELLS
            IntArray(SIDE) { it * SIDE },                  // p = 0
            IntArray(SIDE) { it * SIDE + CELLS },          // p = CELLS
        )
        for (quarter in 0 until 4) {
            val di = quarter % 2
            val dj = quarter / 2
            for (q in dj * half until dj * half + half) for (p in di * half until di * half + half) {
                val a = q * SIDE + p
                val b = a + 1
                val c = a + SIDE
                val d = c + 1
                // The collider's u + v <= 1 split. u x v is outward, so this winds outward.
                list += a; list += b; list += c
                list += d; list += c; list += b
            }
            edges.forEachIndexed { e, edge ->
                // Which quarter each segment of edge e is in. Edges 0 and 1 run along p, 2 and 3
                // along q.
                val fixed = when (e) { 0 -> dj == 0; 1 -> dj == 1; 2 -> di == 0; else -> di == 1 }
                if (!fixed) return@forEachIndexed
                val along = if (e < 2) di else dj
                val skirtBase = SIDE * SIDE + e * SIDE
                for (k in along * half until along * half + half) {
                    val top0 = edge[k]; val top1 = edge[k + 1]
                    val low0 = skirtBase + k; val low1 = skirtBase + k + 1
                    // A lower vertex provokes each face, carrying the flat skirt flag.
                    list += top1; list += top0; list += low0
                    list += top1; list += low0; list += low1
                    list += top0; list += top1; list += low0
                    list += top1; list += low1; list += low0
                }
            }
        }
        ShortArray(list.size) { list[it].toShort() }
    }

    /** Indices in each quarter's block of [indices]. The blocks are all the same size. */
    val quadrantIndexCount: Int by lazy { indices.size / 4 }

    /**
     * Samples [terrain] into [key]'s geometry, with a one-cell border for normals and slope. Same
     * central differences as the collider's tiles, so materials line up. [recent] saves work between
     * chunks and never changes the result.
     */
    fun build(terrain: Terrain, key: ChunkKey, recent: RecentGround = RecentGround()): ChunkData {
        val parent = key.parent ?: return kept(terrain, key, recent, null).chunk.forUpload()
        val around = kept(terrain, parent, recent, null)
        val chunk = kept(terrain, key, recent, around).chunk.forUpload()
        val coarse = around.chunk
        chunk.coarseVertices = parentSurface(chunk, coarse, terrain.bodyRadius, terrain.world)
        chunk.drawsCoast = chunk.coarseCoast || coarse.coarseCoast
        val target = chunk.coarseVertices!!
        for (v in 0 until VERTEX_COUNT) {
            val o = v * COARSE_STRIDE
            val x = target[o].toDouble(); val y = target[o + 1].toDouble(); val z = target[o + 2].toDouble()
            chunk.boundingRadius = maxOf(chunk.boundingRadius, kotlin.math.sqrt(x * x + y * y + z * z))
            val wx = target[o + 10].toDouble(); val wy = target[o + 11].toDouble(); val wz = target[o + 12].toDouble()
            chunk.waterRadius = maxOf(chunk.waterRadius, chunk.boundingRadius, kotlin.math.sqrt(wx * wx + wy * wy + wz * wz))
            // Floods lift a coarse triangle's chord to the curved datum too.
            val px = x + chunk.centre.x; val py = y + chunk.centre.y; val pz = z + chunk.centre.z
            val length = kotlin.math.sqrt(px * px + py * py + pz * pz)
            if (length < terrain.bodyRadius) {
                val scale = terrain.bodyRadius / length
                val fx = px * scale - chunk.centre.x; val fy = py * scale - chunk.centre.y; val fz = pz * scale - chunk.centre.z
                chunk.waterRadius = maxOf(chunk.waterRadius, kotlin.math.sqrt(fx * fx + fy * fy + fz * fz))
            }
        }
        chunk.minimumHeight = minOf(chunk.minimumHeight, heightLowerBound(chunk.centre, target, COARSE_STRIDE, terrain.bodyRadius))
        return chunk
    }

    /** The same chunk as [build], calling [pause] between pieces of about a millisecond or less. */
    suspend fun buildInSlices(terrain: Terrain, key: ChunkKey, recent: RecentGround, pause: suspend () -> Unit): ChunkData {
        // Left in [recent] a piece at a time, for [build] to put together.
        val parent = key.parent
        val around = parent?.let { keptInSlices(terrain, it, recent, null, pause) }
        keptInSlices(terrain, key, recent, around, pause)
        pause()
        return build(terrain, key, recent)
    }

    private suspend fun keptInSlices(
        terrain: Terrain, key: ChunkKey, recent: RecentGround, parent: RecentGround.Kept?, pause: suspend () -> Unit,
    ): RecentGround.Kept {
        recent.get(terrain, key)?.let { return it }
        val side = SIDE + 2
        val heights = DoubleArray(side * side) { Double.NaN }
        if (parent != null) sharedHeights(key, parent.heights, heights)
        val n = 1 shl key.level
        fun warped(first: Int, k: Int) = CubeSphere.warp(-1.0 + 2.0 * (first + (k - 1).toDouble() / CELLS) / n)
        val direction = Vec3()
        for (q in 0 until side) {
            val t = warped(key.j, q)
            for (p in 0 until side) if (heights[q * side + p].isNaN()) {
                heights[q * side + p] = terrain.elevation(CubeSphere.directionWarped(key.face, warped(key.i, p), t, direction))
            }
            pause()
        }
        val chunk = recent.withTones(terrain) { geometry(terrain, key, heights, it) }
        pause()
        return RecentGround.Kept(chunk, heights).also { recent.put(terrain, key, it) }
    }

    /** [key]'s geometry from [recent], or worked out and put there. */
    private fun kept(terrain: Terrain, key: ChunkKey, recent: RecentGround, parent: RecentGround.Kept?): RecentGround.Kept {
        recent.get(terrain, key)?.let { return it }
        val heights = DoubleArray((SIDE + 2) * (SIDE + 2)) { Double.NaN }
        if (parent != null) sharedHeights(key, parent.heights, heights)
        val chunk = recent.withTones(terrain) { geometry(terrain, key, heights, it) }
        return RecentGround.Kept(chunk, heights).also { recent.put(terrain, key, it) }
    }

    /** Copies [parent]'s heights to the points of [key] that are its own points too: every other one. */
    private fun sharedHeights(key: ChunkKey, parent: DoubleArray, into: DoubleArray) {
        val side = SIDE + 2
        val i = (key.i and 1) * CELLS / 2 + 1
        val j = (key.j and 1) * CELLS / 2 + 1
        for (q in 0..CELLS step 2) for (p in 0..CELLS step 2) into[(q + 1) * side + p + 1] = parent[(j + q / 2) * side + i + p / 2]
    }

    /** [heights] is the grid's with its border: NaN where it's still to be worked out, all filled in after. */
    internal fun geometry(
        terrain: Terrain,
        key: ChunkKey,
        heights: DoubleArray = DoubleArray((SIDE + 2) * (SIDE + 2)) { Double.NaN },
        tones: GroundTones = GroundTones(terrain),
    ): ChunkData {
        val radius = terrain.bodyRadius
        val n = 1 shl key.level
        val bordered = SIDE + 2
        val warpedS = DoubleArray(bordered)
        val warpedT = DoubleArray(bordered)
        for (k in 0 until bordered) {
            val cell = (k - 1).toDouble()
            warpedS[k] = CubeSphere.warp(-1.0 + 2.0 * (key.i + cell / CELLS) / n)
            warpedT[k] = CubeSphere.warp(-1.0 + 2.0 * (key.j + cell / CELLS) / n)
        }

        val count = bordered * bordered
        val dx = DoubleArray(count); val dy = DoubleArray(count); val dz = DoubleArray(count)
        val direction = Vec3()
        for (q in 0 until bordered) for (p in 0 until bordered) {
            val index = q * bordered + p
            CubeSphere.directionWarped(key.face, warpedS[p], warpedT[q], direction)
            dx[index] = direction.x; dy[index] = direction.y; dz[index] = direction.z
            if (heights[index].isNaN()) heights[index] = terrain.elevation(direction)
        }

        val sea = terrain.hasOcean
        val coarse = size(radius, key.level) / CELLS >= COARSE_CELL_METRES
        val coast = if (coarse && sea) CoarseCoast(terrain, key, dx, dy, dz, heights, bordered) else null

        // The chunk's origin is its middle sample, so vertex coordinates stay small for floats.
        val mid = (SIDE / 2 + 1) * bordered + (SIDE / 2 + 1)
        // The seabed at its real depth. The shader lifts it to the water far off. See
        // [Shaders.TERRAIN_VERTEX].
        val centreRadius = radius + if (sea) kotlin.math.max(heights[mid], -MAX_DEPTH_CODE) else heights[mid]
        val centre = Vec3(dx[mid] * centreRadius, dy[mid] * centreRadius, dz[mid] * centreRadius)

        val vertices = FloatArray(VERTEX_COUNT * STRIDE_FLOATS)
        var bound = 0.0
        var waterBound = 0.0

        // No deeper than the shader can lift back up to the water.
        fun surface(index: Int): Double = radius + if (sea) kotlin.math.max(heights[index], -MAX_DEPTH_CODE) else heights[index]

        // Slope from the true ground, as the collider's tiles measure it. Not for the border.
        fun slopeAt(index: Int): Double {
            val right = index + 1; val left = index - 1
            val up = index + bordered; val down = index - bordered
            val tx = dx[right] * (radius + heights[right]) - dx[left] * (radius + heights[left])
            val ty = dy[right] * (radius + heights[right]) - dy[left] * (radius + heights[left])
            val tz = dz[right] * (radius + heights[right]) - dz[left] * (radius + heights[left])
            val ux = dx[up] * (radius + heights[up]) - dx[down] * (radius + heights[down])
            val uy = dy[up] * (radius + heights[up]) - dy[down] * (radius + heights[down])
            val uz = dz[up] * (radius + heights[up]) - dz[down] * (radius + heights[down])
            val cx = ty * uz - tz * uy
            val cy = tz * ux - tx * uz
            val cz = tx * uy - ty * ux
            val cl = kotlin.math.sqrt(cx * cx + cy * cy + cz * cz)
            val cosine = if (cl > 0.0) (cx * dx[index] + cy * dy[index] + cz * dz[index]) / cl else 1.0
            return (1.0 - kotlin.math.abs(cosine)).coerceIn(0.0, 1.0)
        }

        val cellMetres = size(radius, key.level) / CELLS
        // A world with its own tones fades out what's smaller than a cell by itself.
        val toned = terrain.look(direction, 0.0, 0.0, cellMetres, tones.look)
        // Every point's ground first where the cells are coarse, so a point can go by its neighbours'.
        val grounds = if (coarse && !toned) Array(count) { index ->
            direction.setTo(dx[index], dy[index], dz[index])
            val inner = index % bordered in 1..SIDE && index / bordered in 1..SIDE
            // The bed under deep water never shows.
            if (sea && heights[index] < -BED_SHOWS_METRES) SurfaceMaterial.OOZE
            else terrain.groundMaterial(direction, heights[index], if (inner) slopeAt(index) else 0.0)
        } else null
        val votes = IntArray(SurfaceMaterial.entries.size)
        /** The commonest ground at and round a point, its own counting twice, or a single patch smaller than a cell is a speck. */
        fun common(index: Int): SurfaceMaterial {
            votes.fill(0)
            val land = coast == null || coast.moved(index) || heights[index] >= 0.0
            var best = grounds!![index]
            if (coast?.moved(index) != true) votes[best.ordinal] = 2
            for (n in 0 until 6) {
                val w = index + CoarseCoast.STEP_Q[n] * bordered + CoarseCoast.STEP_P[n]
                if (coast != null && (heights[w] >= 0.0) != land) continue
                val other = grounds[w]
                if (++votes[other.ordinal] > votes[best.ordinal]) best = other
            }
            return best
        }

        for (q in 0 until SIDE) for (p in 0 until SIDE) {
            val index = (q + 1) * bordered + (p + 1)
            val wet = coast?.wet(index) ?: (sea && heights[index] < 0.0)
            val r = if (coast != null && wet) radius - coast.depth[index] else surface(index)
            val base = (q * SIDE + p) * STRIDE_FLOATS
            val x = dx[index] * r - centre.x
            val y = dy[index] * r - centre.y
            val z = dz[index] * r - centre.z
            vertices[base] = x.toFloat(); vertices[base + 1] = y.toFloat(); vertices[base + 2] = z.toFloat()
            bound = maxOf(bound, x * x + y * y + z * z)
            val water = if (wet) radius else r
            val wx = dx[index] * water - centre.x; val wy = dy[index] * water - centre.y; val wz = dz[index] * water - centre.z
            waterBound = maxOf(waterBound, wx * wx + wy * wy + wz * wz)

            // The normal comes from the drawn surface either side.
            val right = index + 1; val left = index - 1
            val up = index + bordered; val down = index - bordered
            val ex = dx[right] * surface(right) - dx[left] * surface(left)
            val ey = dy[right] * surface(right) - dy[left] * surface(left)
            val ez = dz[right] * surface(right) - dz[left] * surface(left)
            val fx = dx[up] * surface(up) - dx[down] * surface(down)
            val fy = dy[up] * surface(up) - dy[down] * surface(down)
            val fz = dz[up] * surface(up) - dz[down] * surface(down)
            var nx = ey * fz - ez * fy
            var ny = ez * fx - ex * fz
            var nz = ex * fy - ey * fx
            val length = kotlin.math.sqrt(nx * nx + ny * ny + nz * nz)
            if (length > 0.0) { nx /= length; ny /= length; nz /= length }
            if (nx * dx[index] + ny * dy[index] + nz * dz[index] < 0.0) { nx = -nx; ny = -ny; nz = -nz }
            vertices[base + 3] = nx.toFloat(); vertices[base + 4] = ny.toFloat(); vertices[base + 5] = nz.toFloat()

            val height = heights[index]
            // The land's own colour, sea floor included. Paving is drawn over it (see Paving).
            val from = coast?.ground?.get(index) ?: index
            direction.setTo(dx[index], dy[index], dz[index])
            // Keyed on the global grid position, so shared vertices get the same jitter.
            val jitterKey = jitterKeyFor(key, p, q)
            val slope = if (coarse && !toned) 0.0 else slopeAt(index)
            if (!toned || !tones.colour(direction, height, slope, cellMetres, jitterKey, vertices, base + 6)) {
                val material = if (coarse) common(index) else terrain.groundMaterial(direction, height, slope)
                TerrainPalette.colour(material, heights[from], jitterKey, vertices, base + 6, terrain.world)
            }
            val landFacets = if (coast != null && wet) coast.landFacets(index, p, q) else 0
            // A shore point with no land to colour takes the bed's colour instead.
            if (coast?.moved(index) == true && landFacets == 0) TerrainPalette.shoreBed(terrain.world).copyInto(vertices, base + 6)
            // Under the sea, the bed's depth, so the shader can lift it to the water past the waves.
            vertices[base + 9] = when {
                !wet -> 0f
                coast != null -> (1.0 + coast.depth[index] / 1_000.0).toFloat() + LAND_FACETS * landFacets
                else -> (1.0 + kotlin.math.min(-height, MAX_DEPTH_CODE) / 1_000.0).toFloat()
            }
        }

        // Skirts: each edge vertex dropped a few cells straight down, keeping normal and colour.
        val drop = skirtDrop(radius, key.level).toFloat()
        val edgeIndex = arrayOf(
            IntArray(SIDE) { it }, IntArray(SIDE) { CELLS * SIDE + it },
            IntArray(SIDE) { it * SIDE }, IntArray(SIDE) { it * SIDE + CELLS },
        )
        edgeIndex.forEachIndexed { e, edge ->
            for (k in 0 until SIDE) {
                val from = edge[k] * STRIDE_FLOATS
                val to = (SIDE * SIDE + e * SIDE + k) * STRIDE_FLOATS
                vertices.copyInto(vertices, to, from, from + STRIDE_FLOATS)
                // Down is towards the body's centre.
                val px = vertices[from] + centre.x; val py = vertices[from + 1] + centre.y; val pz = vertices[from + 2] + centre.z
                val l = kotlin.math.sqrt(px * px + py * py + pz * pz)
                vertices[to] -= (px / l * drop).toFloat()
                vertices[to + 1] -= (py / l * drop).toFloat()
                vertices[to + 2] -= (pz / l * drop).toFloat()
                // +4 marks a skirt, so the shader lights it with the ground's normal, not its own
                // vertical face, which would show as a dark line along the seam.
                vertices[to + 9] += 4f
            }
        }

        return ChunkData(key, vertices, centre, kotlin.math.sqrt(bound) + drop,
            minimumHeight = heightLowerBound(centre, vertices, STRIDE_FLOATS, radius),
            waterRadius = kotlin.math.sqrt(maxOf(bound, waterBound)) + drop, coarseCoast = coast != null)
    }

    /** A supporting plane bounds triangle interiors too, including during the parent morph. */
    internal fun heightLowerBound(centre: Vec3, vertices: FloatArray, stride: Int, radius: Double): Double {
        val length = centre.length
        val x = centre.x / length; val y = centre.y / length; val z = centre.z / length
        var height = Double.POSITIVE_INFINITY
        for (i in vertices.indices step stride) {
            height = minOf(height, length - radius + vertices[i] * x + vertices[i + 1] * y + vertices[i + 2] * z)
        }
        return height
    }

    /** Subdivide the parent's planes, including the far sea, without adding any relief yet. */
    internal fun parentSurface(chunk: ChunkData, parent: ChunkData, radius: Double, world: String = "terra"): FloatArray {
        val source = parent.vertices!!
        val water = FloatArray(SIDE * SIDE * 3)
        for (v in 0 until SIDE * SIDE) {
            val o = v * STRIDE_FLOATS
            val x = source[o] + parent.centre.x; val y = source[o + 1] + parent.centre.y; val z = source[o + 2] + parent.centre.z
            val scale = if (source[o + 9] >= 0.5f) radius / kotlin.math.sqrt(x * x + y * y + z * z) else 1.0
            water[v * 3] = (x * scale - chunk.centre.x).toFloat()
            water[v * 3 + 1] = (y * scale - chunk.centre.y).toFloat()
            water[v * 3 + 2] = (z * scale - chunk.centre.z).toFloat()
        }
        // On a coarse coast the parent's triangles say whether they're sea too.
        val coast = parent.coarseCoast
        val codes = FloatArray(SIDE * SIDE) { source[it * STRIDE_FLOATS + 9] % LAND_FACETS }
        val out = FloatArray(VERTEX_COUNT * COARSE_STRIDE)
        val sampled = FloatArray(STRIDE_FLOATS)
        for (q in 0 until SIDE) for (p in 0 until SIDE) {
            val x = ((chunk.key.i and 1) * CELLS + p) * 0.5
            val y = ((chunk.key.j and 1) * CELLS + q) * 0.5
            val o = (q * SIDE + p) * COARSE_STRIDE
            GridMorph.sample(source, SIDE, STRIDE_FLOATS, x, y, sampled, 0)
            sampled.copyInto(out, o)
            out[o] += (parent.centre.x - chunk.centre.x).toFloat()
            out[o + 1] += (parent.centre.y - chunk.centre.y).toFloat()
            out[o + 2] += (parent.centre.z - chunk.centre.z).toFloat()
            GridMorph.sample(codes, SIDE, 1, x, y, out, o + 9)
            GridMorph.sample(water, SIDE, 3, x, y, out, o + 10)
            // This vertex provokes a lower triangle as its C corner, or an upper one as B.
            // Keep both parent face colours so subdividing doesn't change the flat shading.
            fun faceColour(fx: Double, fy: Double, into: Int) {
                val px = fx.coerceIn(0.0, CELLS.toDouble())
                val py = fy.coerceIn(0.0, CELLS.toDouble())
                val i = kotlin.math.floor(px).toInt().coerceAtMost(CELLS - 1)
                val j = kotlin.math.floor(py).toInt().coerceAtMost(CELLS - 1)
                val lower = px - i + py - j <= 1.0
                val v = j * SIDE + i + if (lower) SIDE else 1
                source.copyInto(out, into, v * STRIDE_FLOATS + 6, v * STRIDE_FLOATS + 9)
                if (!coast) return
                // Red: 2 more is land, and below 0 is sea, 1 and its depth in kilometres with twice
                // its bed's red in hundredths.
                val facets = (source[v * STRIDE_FLOATS + 9] / LAND_FACETS).toInt()
                val dry = codes[v] < 0.5f || facets and (if (lower) CoarseCoast.LOWER_LAND else CoarseCoast.UPPER_LAND) != 0
                if (dry) {
                    out[into] += 2f
                } else {
                    if (facets != 0) TerrainPalette.shoreBed(world).copyInto(out, into)
                    out[into] = -(codes[v] + 2f * kotlin.math.round(out[into] * 100f))
                }
            }
            faceColour(x + 1.0 / 6.0, y - 1.0 / 3.0, o + 6)
            faceColour(x - 1.0 / 6.0, y + 1.0 / 3.0, o + 13)
        }
        val drop = skirtDrop(radius, chunk.key.level).toFloat()
        for (edge in 0..3) for (k in 0 until SIDE) {
            val v = when (edge) { 0 -> k; 1 -> CELLS * SIDE + k; 2 -> k * SIDE; else -> k * SIDE + CELLS }
            val from = v * COARSE_STRIDE
            val to = (SIDE * SIDE + edge * SIDE + k) * COARSE_STRIDE
            out.copyInto(out, to, from, from + COARSE_STRIDE)
            val x = out[from] + chunk.centre.x; val y = out[from + 1] + chunk.centre.y; val z = out[from + 2] + chunk.centre.z
            val length = kotlin.math.sqrt(x * x + y * y + z * z)
            for (n in 0..2) {
                val down = ((when (n) { 0 -> x; 1 -> y; else -> z }) / length * drop).toFloat()
                out[to + n] -= down
                out[to + 10 + n] -= down
            }
            out[to + 9] += 4f
        }
        return out
    }

    /** A stable id for grid point (p, q) of [key], shared by every chunk and level with that point. */
    private fun jitterKeyFor(key: ChunkKey, p: Int, q: Int): Int {
        val shift = 20 - key.level
        val gx = ((key.i * CELLS + p).toLong() shl shift.coerceAtLeast(0)).toInt()
        val gy = ((key.j * CELLS + q).toLong() shl shift.coerceAtLeast(0)).toInt()
        return gx * 73856093 xor gy * 19349663 xor key.face * 83492791
    }
}
