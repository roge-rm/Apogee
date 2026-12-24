package com.rm.apogee.render

/** The programs [GlRenderer] draws with. Their GLSL is in [Shaders]. */
internal enum class ProgramKind(val label: String, val vertex: () -> String, val fragment: () -> String) {
    VESSEL("vessel", { Shaders.VESSEL_VERTEX }, { Shaders.VESSEL_FRAGMENT }),
    CLOUD("cloud", { Shaders.CLOUD_INSTANCED_VERTEX }, { Shaders.CLOUD_INSTANCED_FRAGMENT }),
    SKY("sky", { Shaders.SKY_VERTEX }, { Shaders.SKY_FRAGMENT }),
    TERRAIN("terrain", { Shaders.TERRAIN_VERTEX_TEXTURE }, { Shaders.TERRAIN_FRAGMENT }),
    /** The terrain without tsunami work, for frames with none near. See [Shaders.TERRAIN_VERTEX_CALM]. */
    TERRAIN_CALM("terrain-calm", { Shaders.TERRAIN_VERTEX_CALM }, { Shaders.TERRAIN_FRAGMENT_CALM }),
    /** The calm one for ground with nothing cut out of it. See [Shaders.TERRAIN_FRAGMENT_WHOLE]. */
    TERRAIN_WHOLE("terrain-whole", { Shaders.TERRAIN_VERTEX_CALM }, { Shaders.TERRAIN_FRAGMENT_WHOLE }),
    /** The whole one for chunks with no coarse coast. See [Shaders.TERRAIN_FRAGMENT_PLAIN]. */
    TERRAIN_PLAIN("terrain-plain", { Shaders.TERRAIN_VERTEX_CALM }, { Shaders.TERRAIN_FRAGMENT_PLAIN }),
    /** The terrain with a tsunami near on the LOW tier. See [Shaders.TERRAIN_FRAGMENT_LOW]. */
    TERRAIN_LOW("terrain-low", { Shaders.TERRAIN_VERTEX_TEXTURE }, { Shaders.TERRAIN_FRAGMENT_LOW }),
    LINE("line", { Shaders.LINE_VERTEX }, { Shaders.LINE_FRAGMENT }),
    PARTICLES("particles", { Shaders.PARTICLE_VERTEX }, { Shaders.PARTICLE_FRAGMENT }),
    SCATTER("scatter", { Shaders.SCATTER_VERTEX }, { Shaders.SCATTER_FRAGMENT }),
    /** The same trees and rocks, swaying the same way, drawn as depth only into a shadow map. */
    SCATTER_DEPTH("scatter-depth", { Shaders.SCATTER_VERTEX }, { Shaders.DEPTH_FRAGMENT }),
    SEA("sea", { Shaders.SEA_VERTEX }, { Shaders.SEA_FRAGMENT }),
    SEA_BAKED("sea-baked", { Shaders.SEA_VERTEX_BAKED }, { Shaders.SEA_FRAGMENT_BAKED }),
    VESSEL_DEPTH("vessel-depth", { Shaders.VESSEL_VERTEX }, { Shaders.DEPTH_FRAGMENT }),
    VESSEL_DEPTH_INSTANCED("vessel-depth-instanced", { Shaders.CLOUD_INSTANCED_VERTEX }, { Shaders.DEPTH_FRAGMENT }),
    TERRAIN_DEPTH("terrain-depth", { Shaders.TERRAIN_VERTEX }, { Shaders.DEPTH_FRAGMENT }),
}

/**
 * Programs compiled when first drawn with, or ahead of that by [warm]. GL thread only. [T] is
 * [ShaderProgram], or a stand-in for tests.
 */
internal class Programs<T : Any>(private val make: (ProgramKind) -> T, private val free: (T) -> Unit) {
    private val made = arrayOfNulls<Any>(ProgramKind.entries.size)

    @Suppress("UNCHECKED_CAST")
    operator fun get(kind: ProgramKind): T = (made[kind.ordinal] ?: make(kind).also { made[kind.ordinal] = it }) as T

    /** [kind]'s program if it's been made. */
    @Suppress("UNCHECKED_CAST")
    fun peek(kind: ProgramKind): T? = made[kind.ordinal] as T?

    /** Compiles the first of [kinds] that isn't yet, one a call to spread the time. True once they all are. */
    fun warm(kinds: List<ProgramKind>): Boolean {
        val next = kinds.firstOrNull { made[it.ordinal] == null } ?: return true
        get(next)
        return kinds.all { made[it.ordinal] != null }
    }

    @Suppress("UNCHECKED_CAST")
    fun release() {
        for (k in made.indices) made[k]?.let { free(it as T); made[k] = null }
    }

    companion object {
        /** What a flight on [tier] can come to draw with, a tsunami's included, what it starts with first. */
        fun forFlight(tier: QualityTier, shadows: Boolean): List<ProgramKind> = flights[tier.ordinal * 2 + if (shadows) 1 else 0]

        private val flights = QualityTier.entries.flatMap { listOf(listFor(it, false), listFor(it, true)) }

        private fun listFor(tier: QualityTier, shadows: Boolean) = buildList {
            add(ProgramKind.VESSEL); add(ProgramKind.CLOUD); add(ProgramKind.SKY)
            add(ProgramKind.TERRAIN_PLAIN); add(ProgramKind.TERRAIN_WHOLE); add(ProgramKind.TERRAIN_CALM); add(ProgramKind.SEA_BAKED); add(ProgramKind.LINE)
            add(ProgramKind.SCATTER); add(ProgramKind.PARTICLES)
            if (shadows) { add(ProgramKind.VESSEL_DEPTH); add(ProgramKind.VESSEL_DEPTH_INSTANCED); add(ProgramKind.SCATTER_DEPTH); add(ProgramKind.TERRAIN_DEPTH) }
            if (tier == QualityTier.LOW) add(ProgramKind.TERRAIN_LOW) else { add(ProgramKind.TERRAIN); add(ProgramKind.SEA) }
        }
    }
}
