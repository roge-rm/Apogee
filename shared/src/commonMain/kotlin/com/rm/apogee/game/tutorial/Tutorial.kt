package com.rm.apogee.game.tutorial

import com.rm.apogee.core.craft.CraftDesign
import com.rm.apogee.core.part.PartCatalog
import com.rm.apogee.core.world.LaunchTime
import com.rm.apogee.input.PadAction

/** What a tutorial is about, for the headings on the list. */
enum class Topic(val title: String) {
    FIRST_FLIGHT("First flight"),
    BUILDING("Building"),
    ORBIT("Orbit and landing"),
    OTHER("Other craft"),
}

/** Where a tutorial starts you. */
sealed interface TutorialStart {
    /** [craft] on [siteId], ready to go. */
    class OnSite(val craft: (PartCatalog) -> CraftDesign, val siteId: String) : TutorialStart

    /**
     * [craft] in an orbit from [altitude] metres over Terra up to [highPoint], with its first
     * [dropStages] stages already gone and its legs folded with [legsUp]. [toward], if given, turns
     * the orbit to leave for another world. [partner], if given, floats [partnerGap] metres ahead to
     * dock with, or [chase] puts it on an orbit of its own.
     */
    class InOrbit(
        val craft: (PartCatalog) -> CraftDesign,
        val altitude: Double,
        val dropStages: Int = 0,
        val highPoint: Double = altitude,
        val legsUp: Boolean = false,
        val toward: Toward? = null,
        val partner: ((PartCatalog) -> CraftDesign)? = null,
        val partnerGap: Double = 40.0,
        val chase: Chase? = null,
    ) : TutorialStart

    /**
     * The partner goes round at [altitude] metres, higher up and ahead. The craft's low point is
     * [burnIn] seconds off, and a burn along the way there comes up beside it half way round.
     */
    class Chase(val altitude: Double, val burnIn: Double)

    /**
     * The orbit is in the plane of moon [bodyId]'s, with the low point [burnIn] seconds off. A burn
     * along the way there meets the moon half way round, [late] seconds behind it if it only just
     * reaches. That leaves room for a harder burn, or one an orbit later.
     */
    class Toward(val bodyId: String, val burnIn: Double, val late: Double = 0.0)

    /** An empty Vehicle Assembly, then a flight in whatever gets built. */
    data object Builder : TutorialStart
}

/**
 * A control on the flight screen a step can point at, and what works it from a controller or a
 * keyboard. [spot] is the control it's drawn on, for another use of the same one.
 */
enum class Control(val action: PadAction?) {
    THROTTLE(PadAction.THROTTLE_UP),
    THROTTLE_DOWN(PadAction.THROTTLE_DOWN),
    STAGE(PadAction.STAGE),
    SAS(PadAction.SAS),
    /** SAS held, for its list of what to hold. */
    SAS_LIST(PadAction.SAS),
    BRAKES(PadAction.BRAKES),
    RCS(PadAction.RCS),
    GEAR(PadAction.DEPLOY),
    MAP(PadAction.MAP),
    CREW(null),
    /** The map's burn tool, its pick, and what the navball goes by. Nothing on screen to light up for these. */
    MAP_BURN(PadAction.MAP_BURN),
    MAP_PICK(PadAction.MAP_PICK),
    NAVBALL(PadAction.NAV_FRAME),
    ;

    val spot: Control
        get() = when (this) {
            THROTTLE_DOWN -> THROTTLE
            SAS_LIST -> SAS
            else -> this
        }
}

/**
 * One thing to do: [text] on screen until [check] holds for [holdFor] seconds. [point] gives the
 * control to light up, or null for none just now. [back] gives the step to go back to, counted
 * from 0, when something this one needs has been lost for [backFor] seconds, or null to stay.
 * [instead] gives other words while things have gone another way, or null for [text]. [pad] is the
 * step for a controller, where it differs, and [padPoint] the control for that, if not [point]'s.
 */
class Step(
    val text: String,
    val holdFor: Double = 0.0,
    val point: (TutorialView) -> Control? = { null },
    val back: (TutorialView) -> Int? = { null },
    val backFor: Double = 0.0,
    val instead: (TutorialView) -> String? = { null },
    val pad: String? = null,
    val padPoint: (TutorialView) -> Control? = { null },
    val check: (TutorialView, TutorialRun) -> Boolean,
) {
    /** A step about one [control] all through. */
    constructor(text: String, control: Control, check: (TutorialView, TutorialRun) -> Boolean) :
        this(text, 0.0, { control }, { null }, 0.0, { null }, null, { null }, check)
}

/** A guided flight: where it starts and the steps through it. */
class Tutorial(
    val id: String,
    val topic: Topic,
    val title: String,
    val start: TutorialStart,
    val steps: List<Step>,
    val launchTime: LaunchTime = LaunchTime.NOON,
)
