package com.rm.apogee.render

import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.terrain.CubeSphere
import com.rm.apogee.core.terrain.Terrain
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The whole planet at orbital resolution, sampled from its [Terrain]. This is the far view; near the
 * ground it's [TerrainChunk]s. A world with ground is every chunk of one level, so the two show the
 * same triangles where one takes over from the other. A giant is a grid of latitude and longitude,
 * for its bands. Vertices are in body radii, so the scaled model matrix applies.
 */
object PlanetMesh {

    /** Indices are 32-bit: at 256 rings there are more vertices than a short can count. */
    class Data(val vertices: FloatArray, val indices: IntArray, val patches: Patches? = null)

    /** A globe's squares, a chunk's worth of triangles each, so only those in view are drawn. */
    class Patches(
        /** x, y, z and radius of a sphere round each, in body radii. */
        val spheres: FloatArray,
        /** The lowest and highest drawn ground, in body radii from the centre. */
        val lowest: Double,
        val highest: Double,
    ) {
        val count: Int get() = spheres.size / 4
    }

    /** Vertices and indices in each of a globe's squares. */
    private const val PATCH_VERTICES = TerrainChunk.SIDE * TerrainChunk.SIDE
    const val PATCH_INDICES = TerrainChunk.CELLS * TerrainChunk.CELLS * 6

    /** The level of chunk a globe of [rings] is made of: the coarsest with cells as small. */
    fun levelFor(rings: Int): Int {
        var level = 0
        while ((TerrainChunk.CELLS * 2 shl level) < rings) level++
        return level
    }

    private inline fun buildSquares(field: Terrain, bodyRadius: Double, level: Int, blend: Boolean, pause: () -> Unit): Data {
        val stride = TerrainChunk.STRIDE_FLOATS
        val n = 1 shl level
        val count = 6 * n * n
        val vertices = FloatArray(count * PATCH_VERTICES * stride)
        val indices = IntArray(count * PATCH_INDICES)
        val spheres = FloatArray(count * 4)
        var lowest = Double.MAX_VALUE; var highest = 0.0
        var patch = 0; var i = 0
        val tones = if (blend) GroundTones(field) else null
        for (face in 0 until 6) for (row in 0 until n) for (column in 0 until n) {
            pause()
            val chunk = TerrainChunk.geometry(field, ChunkKey(face, level, column, row))
            val from = chunk.vertices!!
            val first = patch * PATCH_VERTICES
            for (v in 0 until PATCH_VERTICES) {
                if (blend && v % TerrainChunk.SIDE == 0) pause()
                val s = v * stride
                val o = (first + v) * stride
                from.copyInto(vertices, o, s, s + stride)
                val x = from[s] + chunk.centre.x; val y = from[s + 1] + chunk.centre.y; val z = from[s + 2] + chunk.centre.z
                vertices[o] = (x / bodyRadius).toFloat(); vertices[o + 1] = (y / bodyRadius).toFloat(); vertices[o + 2] = (z / bodyRadius).toFloat()
                // Water is drawn at the datum, whatever its bed.
                val r = if (from[s + 9] >= 0.5f) 1.0 else sqrt(x * x + y * y + z * z) / bodyRadius
                lowest = minOf(lowest, r); highest = maxOf(highest, r)
                val land = from[s + 9] < 0.5f || from[s + 9] >= TerrainChunk.LAND_FACETS
                if (tones != null && land) blended(field, tones, chunk.key, v % TerrainChunk.SIDE, v / TerrainChunk.SIDE, vertices, o + 6)
            }
            for (q in 0 until TerrainChunk.CELLS) for (p in 0 until TerrainChunk.CELLS) {
                // As in [TerrainChunk.indices], each corner colouring its own triangle.
                val a = first + q * TerrainChunk.SIDE + p
                val b = a + 1; val c = a + TerrainChunk.SIDE; val d = c + 1
                indices[i++] = a; indices[i++] = b; indices[i++] = c
                indices[i++] = d; indices[i++] = c; indices[i++] = b
            }
            spheres[patch * 4] = (chunk.centre.x / bodyRadius).toFloat()
            spheres[patch * 4 + 1] = (chunk.centre.y / bodyRadius).toFloat()
            spheres[patch * 4 + 2] = (chunk.centre.z / bodyRadius).toFloat()
            spheres[patch * 4 + 3] = (chunk.waterRadius / bodyRadius).toFloat()
            patch++
        }
        return Data(vertices, indices, Patches(spheres, lowest, highest))
    }

    /**
     * @param rings latitude divisions. Longitude gets twice as many. A world with ground has at least
     *     as many cells over the same angle.
     * @param blend for a globe seen from far off: each point's ground colour is the average over its
     *     own cell, so detail smaller than a cell doesn't show as single-cell specks.
     */
    fun buildGlobe(field: Terrain?, bodyRadius: Double, rings: Int, world: String = "terra", blend: Boolean = false): Data {
        if (field != null) return buildSquares(field, bodyRadius, levelFor(rings), blend) {}
        return buildBands(rings, world) {}
    }

    /** The same globe as [buildGlobe], calling [pause] every few milliseconds of work or less. */
    suspend fun buildGlobeInSlices(
        field: Terrain?, bodyRadius: Double, rings: Int, world: String = "terra", blend: Boolean = false, pause: suspend () -> Unit,
    ): Data = if (field != null) buildSquares(field, bodyRadius, levelFor(rings), blend) { pause() } else buildBands(rings, world) { pause() }

    /** A globe with no ground, in rings of latitude. */
    private inline fun buildBands(rings: Int, world: String, pause: () -> Unit): Data {
        val segments = rings * 2
        val stride = TerrainChunk.STRIDE_FLOATS
        val vertices = FloatArray((rings + 1) * (segments + 1) * stride)
        val indices = IntArray(rings * segments * 6)

        val direction = Vec3()
        var v = 0

        for (ring in 0..rings) {
            pause()
            val phi = PI * ring / rings
            val y = cos(phi)
            val ringRadius = sin(phi)

            for (segment in 0..segments) {
                val theta = 2.0 * PI * segment / segments
                direction.setTo(ringRadius * cos(theta), y, ringRadius * sin(theta))

                vertices[v] = direction.x.toFloat()
                vertices[v + 1] = direction.y.toFloat()
                vertices[v + 2] = direction.z.toFloat()
                vertices[v + 3] = direction.x.toFloat()
                vertices[v + 4] = direction.y.toFloat()
                vertices[v + 5] = direction.z.toFloat()
                // A giant has no ground, just its bands of cloud.
                if (GiantLook.isGiant(world)) GiantLook.colour(world, direction, vertices, v + 6)
                else TerrainPalette.water(0.0, vertices, v + 6)
                v += stride
            }
        }

        var i = 0
        val rowStride = segments + 1
        for (ring in 0 until rings) {
            for (segment in 0 until segments) {
                val a = ring * rowStride + segment
                val b = a + rowStride
                // Anticlockwise seen from outside, or culling shows the inside of the far half.
                indices[i++] = a; indices[i++] = a + 1; indices[i++] = b
                indices[i++] = a + 1; indices[i++] = b + 1; indices[i++] = b
            }
        }
        return Data(vertices, indices)
    }

    /**
     * The ground's average colour over a cell round grid point ([p], [q]) of [square], into [out] at
     * [o]. Sea in the cell is left out, since the shader colours the sea itself, and with no ground
     * but the point itself [out] keeps its colour.
     */
    private fun blended(field: Terrain, tones: GroundTones, square: ChunkKey, p: Int, q: Int, out: FloatArray, o: Int) {
        val cells = TerrainChunk.CELLS shl square.level
        val column = square.i * TerrainChunk.CELLS + p
        val row = square.j * TerrainChunk.CELLS + q
        val key = (square.face * 1_009 + row) * 7_919 + column
        val sample = FloatArray(3)
        val at = Vec3()
        val metres = TerrainChunk.size(field.bodyRadius, square.level) / TerrainChunk.CELLS / BLEND
        var r = 0f; var g = 0f; var b = 0f; var n = 0
        for (i in 0 until BLEND) for (j in 0 until BLEND) {
            CubeSphere.direction(
                square.face, -1.0 + 2.0 * (column + (i + 0.5) / BLEND - 0.5) / cells,
                -1.0 + 2.0 * (row + (j + 0.5) / BLEND - 0.5) / cells, at,
            )
            val elevation = field.elevation(at)
            if (field.hasOcean && elevation < 0.0) continue
            val jitterKey = key * BLEND * BLEND + i * BLEND + j
            if (!tones.colour(at, elevation, 0.0, metres, jitterKey, sample, 0))
                TerrainPalette.colour(field.groundMaterial(at, elevation, 0.0), elevation, jitterKey, sample, 0, field.world)
            r += sample[0]; g += sample[1]; b += sample[2]; n++
        }
        if (n == 0) return
        out[o] = r / n; out[o + 1] = g / n; out[o + 2] = b / n
    }

    /** Samples a side of a far globe's cell, for [blended]. */
    private const val BLEND = 3
}
