package com.rm.apogee.core.terrain

/**
 * How much of each feature a place on Luna or Rubra shows, 0 to 1, for its colour and loose stones.
 * Drawing only: what a craft drives on and stands on is its [SurfaceMaterial] and the terrain's
 * height. See [Terrain.look]. Not for sharing between threads.
 */
class GroundLook {
    var material = SurfaceMaterial.REGOLITH
    /** Dark lava on Luna, dark sand on Rubra. */
    var dark = 0.0
    /** Old high country, against the low plains. */
    var high = 0.0
    /** A crater's rim, its floor, and the fresh rubble round a young one. */
    var rim = 0.0
    var floor = 0.0
    var rubble = 0.0
    /** Bright rubble thrown out in rays. */
    var ray = 0.0
    /** Bare rock too steep for dust. */
    var rock = 0.0
    /** Rock laid down in layers. */
    var layers = 0.0
    /** Up a dune's windward side, 1 at its crest. */
    var crest = 0.0
    /** A volcano's dark flank. */
    var flank = 0.0
    /** A dust devil's track. */
    var track = 0.0
    var salt = 0.0

    /** The craters round the last point asked about, by size class. */
    internal val near = Array(5) { Near() }

    /** Craters round one lattice cell: middle (x, y, z), radius, age and draw for each. */
    internal class Near {
        val list = DoubleArray(27 * EACH)
        var count = 0
            private set
        private var of: Any? = null
        private var x = 0
        private var y = 0
        private var z = 0

        fun holds(whose: Any, cx: Int, cy: Int, cz: Int) = of === whose && x == cx && y == cy && z == cz
        fun set(whose: Any, cx: Int, cy: Int, cz: Int) { of = whose; x = cx; y = cy; z = cz; count = 0 }
        fun add(px: Double, py: Double, pz: Double, radius: Double, age: Double, drawn: Double) {
            val o = count++ * EACH
            list[o] = px; list[o + 1] = py; list[o + 2] = pz; list[o + 3] = radius; list[o + 4] = age; list[o + 5] = drawn
        }

        companion object { const val EACH = 6 }
    }

    fun clear() {
        dark = 0.0; high = 0.0; rim = 0.0; floor = 0.0; rubble = 0.0; ray = 0.0
        rock = 0.0; layers = 0.0; crest = 0.0; flank = 0.0; track = 0.0; salt = 0.0
    }

    companion object {
        /** How much of a feature [size] metres across shows on points [cell] metres apart. */
        fun shows(size: Double, cell: Double): Double = Landforms.smooth((size / cell - 1.2) / 2.0)
    }
}
