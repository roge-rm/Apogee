package com.rm.apogee.game.tutorial

import com.rm.apogee.core.world.SasMode

/**
 * What a tutorial's steps look at, taken a few times a second. Plain values, so a step's check is
 * a pure function and easy to test. Heights in metres, speeds in m/s, angles in degrees.
 */
data class TutorialView(
    val agl: Double = 0.0,
    val altitude: Double = 0.0,
    val surfaceSpeed: Double = 0.0,
    val verticalSpeed: Double = 0.0,
    val apoapsis: Double = 0.0,
    val periapsis: Double = 0.0,
    val inOrbit: Boolean = false,
    val inAir: Boolean = true,
    val stage: Int = 0,
    val throttle: Double = 0.0,
    val sasEnabled: Boolean = false,
    val sasMode: SasMode? = null,
    val heading: Double = 0.0,
    /** How far the craft's motion leans from straight up. */
    val lean: Double = 0.0,
    val mapMode: Boolean = false,
    val burnPlanned: Boolean = false,
    val chute: String? = null,
    val brakes: Boolean = false,
    val rcsArmed: Boolean = false,
    /** Fuel left in the stage burning now, 0 to 1. */
    val stageFuel: Double = 1.0,
    val afloat: Boolean = false,
    val grounded: Boolean = false,
    val anchored: Boolean = false,
    val isSuit: Boolean = false,
    val docked: Boolean = false,
    val onApproach: Boolean = false,
    val targetName: String? = null,
    val targetDistance: Double = 0.0,
    val closingSpeed: Double = 0.0,
    /** How fast it's moving past the target, whichever way, and whether the navball reads against it. */
    val relativeSpeed: Double = 0.0,
    val navTarget: Boolean = false,
    /** How near its path, or the planned burn's, passes the craft targeted, in metres, and in how many seconds. NaN for none. */
    val passes: Double = Double.NaN,
    val passesIn: Double = Double.NaN,
    /** The world it's round, by id, and the world targeted. */
    val body: String = "",
    val targetBody: String = "",
    /** The moon its path meets next, by id: as it coasts, and after the planned burn. */
    val reaches: String = "",
    val burnReaches: String = "",
    /** How high the planned burn passes over that moon, in metres, below 0 to hit it. NaN for none. */
    val burnPasses: Double = Double.NaN,
    /** Seconds until the planned burn starts, negative once it has. NaN for none. */
    val burnIn: Double = Double.NaN,
    /** What's left of it, in m/s. NaN for none. */
    val burnLeft: Double = Double.NaN,
    /** Legs and gear out. */
    val gear: Boolean = false,
    /** In the Vehicle Assembly instead of flying, and what's been built. */
    val builder: BuilderView? = null,
) {
    /** Stopped on the ground or the water. */
    val resting: Boolean get() = (grounded || afloat) && surfaceSpeed < 1.0

    /** Whether the target is a craft. */
    val targetCraft: Boolean get() = targetName != null && targetBody.isEmpty()

    companion object {
        /** The craft being flown, from [hud] and [session]. */
        fun of(hud: com.rm.apogee.game.HudState, session: com.rm.apogee.game.GameSession): TutorialView {
            val t = hud.telemetry
            val lean = t.prograde?.let { p ->
                val c = (p dot t.up) / (p.length * t.up.length).coerceAtLeast(1e-9)
                com.rm.apogee.core.math.Math.toDegrees(kotlin.math.acos(c.coerceIn(-1.0, 1.0)))
            } ?: 0.0
            return TutorialView(
                agl = t.heightAboveGround,
                altitude = t.altitude,
                surfaceSpeed = t.surfaceSpeed,
                verticalSpeed = t.verticalSpeed,
                apoapsis = t.apoapsisAltitude,
                periapsis = t.periapsisAltitude,
                inOrbit = t.inOrbit,
                inAir = t.inAir,
                stage = t.stage,
                throttle = hud.throttle.toDouble(),
                sasEnabled = hud.sasEnabled,
                sasMode = t.sasMode,
                heading = t.heading,
                lean = lean,
                mapMode = hud.mapMode,
                burnPlanned = hud.burn != null,
                chute = hud.chute,
                brakes = hud.brakes,
                rcsArmed = hud.rcsArmed,
                stageFuel = hud.stages.firstOrNull { it.current }?.fuelFraction?.toDouble() ?: 1.0,
                afloat = hud.afloat,
                grounded = session.controlledGrounded,
                anchored = session.controlledAnchored,
                isSuit = hud.isSuit,
                docked = hud.joints.isNotEmpty(),
                onApproach = hud.approach != null,
                targetName = t.targetName,
                targetDistance = t.targetDistance,
                closingSpeed = t.closingSpeed,
                relativeSpeed = t.relativeSpeed,
                navTarget = t.frame == com.rm.apogee.core.world.NavFrame.TARGET,
                passes = session.passesTarget,
                passesIn = session.passesTargetIn,
                body = session.controlledBody,
                targetBody = session.controlledTargetBody,
                reaches = session.pathReaches,
                burnReaches = session.burnReaches,
                burnPasses = hud.burn?.meetsAt ?: Double.NaN,
                burnIn = hud.burn?.startsIn ?: Double.NaN,
                burnLeft = hud.burn?.left ?: Double.NaN,
                gear = hud.power?.gear == true,
            )
        }
    }
}

/** What's been built in a tutorial's Vehicle Assembly, and whether the stages were opened. */
data class BuilderView(
    val hasPod: Boolean = false,
    val hasTank: Boolean = false,
    val hasEngine: Boolean = false,
    val hasChute: Boolean = false,
    val stagingSeen: Boolean = false,
) {
    companion object {
        fun of(design: com.rm.apogee.core.craft.CraftDesign, catalog: com.rm.apogee.core.part.PartCatalog, stagingSeen: Boolean): BuilderView {
            val defs = design.parts.mapNotNull { catalog[it.partId] }
            // Parts of their own, so a pod's own small tank or chute doesn't count.
            val others = defs.filter { !it.hasModule<com.rm.apogee.core.part.Command>() }
            return BuilderView(
                hasPod = defs.any { it.hasModule<com.rm.apogee.core.part.Command>() },
                hasTank = others.any { it.hasModule<com.rm.apogee.core.part.Tank>() },
                hasEngine = others.any { it.hasModule<com.rm.apogee.core.part.Engine>() },
                hasChute = others.any { it.hasModule<com.rm.apogee.core.part.Parachute>() },
                stagingSeen = stagingSeen,
            )
        }
    }
}
