package com.rm.apogee.game

import com.rm.apogee.core.craft.CraftDesign
import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.part.PartCatalog

/**
 * How far designs reach, each worked out once. A craft or base that changes gets a new design, so
 * it's worked out again then. For the frame's thread.
 */
internal class DesignRadii(private val catalog: PartCatalog) {
    private val radii = com.rm.apogee.platform.identityMapOf<CraftDesign, Double>()

    /** How many it has worked out. */
    var workedOut = 0
        private set

    /** How far [design]'s parts are from its centre of mass, in metres. */
    fun of(design: CraftDesign): Double = radii[design] ?: run {
        if (radii.size >= MOST) radii.clear()
        workedOut++
        val centre = centreOfMass(design)
        (design.parts.maxOfOrNull { it.position.distanceTo(centre) + 0.8 } ?: 1.0).also { radii[design] = it }
    }

    /** [design]'s centre of mass with full tanks. Not kept. */
    fun centreOfMass(design: CraftDesign): Vec3 {
        val centre = Vec3.zero()
        var total = 0.0
        for (placed in design.parts) {
            val mass = (catalog[placed.partId] ?: continue).wetMass
            centre.addScaledInPlace(placed.position, mass)
            total += mass
        }
        return if (total > 0.0) centre.mulInPlace(1.0 / total) else centre
    }

    private companion object {
        const val MOST = 256
    }
}
