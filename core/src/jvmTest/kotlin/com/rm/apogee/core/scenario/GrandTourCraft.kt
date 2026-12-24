package com.rm.apogee.core.scenario

import com.rm.apogee.core.craft.CraftDesign
import com.rm.apogee.core.craft.PlacedPart
import com.rm.apogee.core.craft.Stage
import com.rm.apogee.core.math.Quat
import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.part.PartCatalog
import kotlin.math.sqrt

/**
 * A craft for several landings in one trip: the Wayfarer's launcher with a longer upper stage, a
 * crossing stage, and a 2.5 m lander on legs with a shielded capsule on top to come home in.
 */
internal object GrandTourCraft {

    /** Every tech node its parts and its mass need, with the ones those stand on. */
    val NODES = listOf(
        "tanks", "pad-2", "vacuum", "reentry", "attitude", "landing", "broad", "grand", "pad-3", "pad-4",
        "electrics", "flight-computer",
    )

    /** Stage numbers, once the ones before have gone. */
    const val CROSSING = 3
    const val LANDER = 4

    /** The lander by itself, its engine the first stage. */
    fun lander(catalog: PartCatalog): CraftDesign = top(design(catalog), "decoupler-broad", 1, LANDER, "Grand Tourer Lander")

    /** The lander on its crossing stage, whose engine is the first stage. */
    fun crossing(catalog: PartCatalog): CraftDesign = top(design(catalog), "decoupler-broad", 2, CROSSING, "Grand Tourer Crossing")

    /** What's above the [nth] part [ring], with the first [fired] stages gone. */
    private fun top(design: CraftDesign, ring: String, nth: Int, fired: Int, name: String): CraftDesign {
        val kept = design.parts.indices.filter { design.parts[it].partId == ring }[nth - 1]
        return design.copy(name = name, parts = design.parts.take(kept), stages = design.stages.drop(fired).map { s -> Stage(s.activatedParts.filter { it < kept }) })
    }

    fun design(catalog: PartCatalog): CraftDesign {
        val parts = ArrayList<PlacedPart>()
        fun add(partId: String, y: Double, parent: Int, x: Double = 0.0, z: Double = 0.0): Int {
            parts.add(PlacedPart(partId, Vec3(x, y, z), Quat.identity(), parentIndex = parent))
            return parts.size - 1
        }
        /** [partId] four times round [parent], [out] metres off the axis, turned an eighth if [diagonal]. */
        fun around(partId: String, y: Double, parent: Int, out: Double, diagonal: Boolean = false): List<Int> =
            (if (diagonal) listOf(1.0 to 1.0, -1.0 to 1.0, -1.0 to -1.0, 1.0 to -1.0).map { it.first / sqrt(2.0) to it.second / sqrt(2.0) }
            else listOf(1.0 to 0.0, 0.0 to 1.0, -1.0 to 0.0, 0.0 to -1.0))
                .map { (x, z) -> add(partId, y, parent, x * out, z * out) }

        // The lander, from [foot] up. Its capsule is the root.
        val foot = 59.0
        val pod = add("pod-halo", foot + 11.8, -1)
        val chute = add("chute-canopy", foot + 12.6, pod)
        val shield = add("shield-halo", foot + 11.1, pod)
        val capsuleRing = add("decoupler-ring", foot + 10.9, shield)
        val taper = add("adapter-taper", foot + 10.2, capsuleRing)
        val landerTank = add("tank-broad8", foot + 5.6, taper)
        val landerEngine = add("engine-lantern", foot + 0.8, landerTank)
        around("leg-stilt", foot + 0.2, landerTank, 1.36)
        around("panel-glint", foot + 6.4, landerTank, 1.28, diagonal = true)
        around("battery-hoard", foot + 4.4, landerTank, 1.375, diagonal = true)
        around("rcs-nudge", foot + 2.6, landerTank, 1.4, diagonal = true)

        // The crossing stage. Each ring hangs from the tank above it.
        val release = add("decoupler-broad", foot - 0.15, landerTank)
        val crossTank = add("tank-broad8", foot - 4.3, release)
        val crossEngine = add("engine-lantern", foot - 9.1, crossTank)

        // The stage to orbit.
        val upperRing = add("decoupler-broad", foot - 10.05, crossTank)
        val upperA = add("tank-broad8", foot - 14.2, upperRing)
        val upperB = add("tank-broad8", foot - 22.2, upperA)
        val upperC = add("tank-broad8", foot - 30.2, upperB)
        val upperEngine = add("engine-forge", foot - 35.2, upperC)
        val coreRing = add("decoupler-broad", foot - 36.35, upperC)

        // The core and its boosters, as the Wayfarer has them.
        val top = foot - 36.5
        val adapter = add("adapter-grand", top - 0.75, coreRing)
        val coreA = add("tank-grand8", top - 5.5, adapter)
        val coreB = add("tank-grand8", top - 13.5, coreA)
        val anvil = add("engine-anvil", top - 19.0, coreB)
        val clamps = ArrayList<Int>()
        val boosters = ArrayList<Int>()
        for ((x, z) in listOf(1.0 to 0.0, 0.0 to 1.0, -1.0 to 0.0, 0.0 to -1.0)) {
            val clamp = add("decoupler-feed", top - 15.1, coreB, x * 2.025, z * 2.025)
            val tank = add("tank-broad8", top - 15.1, clamp, x * 3.425, z * 3.425)
            add("nosecone-broad", top - 10.0, tank, x * 3.425, z * 3.425)
            boosters.add(add("engine-ember", top - 19.8, tank, x * 3.425, z * 3.425))
            clamps.add(clamp)
        }
        val design = CraftDesign(
            name = "Grand Tourer",
            parts = parts,
            stages = listOf(
                Stage(listOf(anvil) + boosters),
                Stage(clamps),
                Stage(listOf(coreRing, upperEngine)),
                Stage(listOf(upperRing, crossEngine)),
                Stage(listOf(release, landerEngine)),
                Stage(listOf(capsuleRing)),
                Stage(listOf(chute)),
            ),
            manualStaging = true,
            catalogHash = catalog.contentHash,
        )
        return com.rm.apogee.core.craft.StockCraft.facingOutward(design, catalog)
    }
}
