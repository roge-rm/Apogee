package com.rm.apogee.render

/** What a chunk needs of its shader, cheapest first. */
internal enum class ChunkShade {
    /** Ground, or water with a fine shore. */
    PLAIN,
    /** A [CoarseCoast]. */
    COAST,
    /** Ground a tsunami may reach. */
    TSUNAMI,
}

/**
 * The order to draw the ground's chunks in: by shader, each one's nearest first, so near ground
 * hides far ground before it's shaded. Kept between frames to allocate nothing.
 */
internal class ChunkOrder {
    private var keys = LongArray(256)
    var size = 0
        private set

    fun clear() { size = 0 }

    /** Entry [index] of the draw list, whose nearest point is [distance] metres off. */
    fun add(index: Int, distance: Double, shade: ChunkShade) {
        if (size == keys.size) keys = keys.copyOf(size * 2)
        val near = distance.coerceAtLeast(0.0).toFloat().toRawBits().toLong()
        keys[size++] = (shade.ordinal.toLong() shl SHADE_SHIFT) or (near shl INDEX_BITS) or index.toLong()
    }

    fun sort() = keys.sort(0, size)

    fun index(k: Int): Int = (keys[k] and INDEX_MASK).toInt()
    fun shade(k: Int): ChunkShade = ChunkShade.entries[(keys[k] shr SHADE_SHIFT).toInt()]

    private companion object {
        const val INDEX_BITS = 24
        const val INDEX_MASK = (1L shl INDEX_BITS) - 1
        const val SHADE_SHIFT = 60
    }
}
