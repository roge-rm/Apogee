package com.rm.apogee.game.tutorial

import com.rm.apogee.core.craft.StockCraft
import com.rm.apogee.core.world.SasMode

/** Every tutorial, in the order the list shows them. */
object Tutorials {
    private val firstFlight = Tutorial(
        "first-flight", Topic.FIRST_FLIGHT, "First flight",
        TutorialStart.OnSite({ StockCraft.sounder(it) }, "cape"),
        listOf(
            // Before the engine's lit, so no fuel burns while you look for it.
            Step("Turn on SAS to fly straight", Control.SAS) { v, _ -> v.sasEnabled },
            Step("Push the throttle all the way up", Control.THROTTLE) { v, _ -> v.throttle >= 0.95 },
            Step("Tap Stage to light the engine", Control.STAGE) { v, r -> v.stage != r.first?.stage },
            Step("Climb past 1 km") { v, _ -> v.agl > 1_000.0 },
            Step("Wait for the top of the climb") { v, _ -> v.verticalSpeed < 0.0 && v.agl > 200.0 },
            Step("Stage until the chute is ready", Control.STAGE) { v, _ -> v.chute != null },
            Step("Float down and land", holdFor = 2.0) { v, _ -> v.resting },
        ),
    )

    private val rover = Tutorial(
        "rover", Topic.OTHER, "Rover",
        TutorialStart.OnSite({ StockCraft.rover(it) }, "cape"),
        listOf(
            Step("Push the throttle up to drive", Control.THROTTLE) { v, _ -> v.surfaceSpeed > 3.0 },
            Step("Steer round to face the other way") { v, r -> turned(v, r) > 90.0 },
            Step("Brake to a stop", point = { v -> Control.BRAKES.takeIf { !v.brakes } }) { v, _ -> v.brakes && v.surfaceSpeed < 0.5 },
        ),
    )

    private val boat = Tutorial(
        "boat", Topic.OTHER, "Boat",
        TutorialStart.OnSite({ StockCraft.jetBoat(it) }, "harbour"),
        listOf(
            Step("Push the throttle up", Control.THROTTLE) { v, _ -> v.throttle > 0.5 },
            Step("Get up past 10 m/s") { v, _ -> v.surfaceSpeed > 10.0 },
            Step("Turn round to face the other way") { v, r -> turned(v, r) > 90.0 },
            Step("Cut the throttle and slow down") { v, _ -> v.throttle < 0.05 && v.surfaceSpeed < 1.5 },
        ),
    )

    private val helicopter = Tutorial(
        "helicopter", Topic.OTHER, "Helicopter",
        TutorialStart.OnSite({ StockCraft.hummingbird(it) }, "airfield"),
        listOf(
            Step("Throttle up to lift off", Control.THROTTLE) { v, _ -> v.agl > 5.0 },
            Step("Hover near 20 m", holdFor = 3.0) { v, _ -> v.agl in 12.0..30.0 && kotlin.math.abs(v.verticalSpeed) < 1.0 },
            Step("Fly forward") { v, _ -> !v.grounded && v.surfaceSpeed > 5.0 },
            Step("Set it down") { v, _ -> v.grounded && v.surfaceSpeed < 0.5 },
        ),
    )

    private val eva = Tutorial(
        "eva", Topic.OTHER, "Walking",
        TutorialStart.OnSite({ StockCraft.rover(it) }, "cape"),
        listOf(
            Step("Open the crew card and step out", Control.CREW) { v, _ -> v.isSuit },
            Step("Walk around", holdFor = 2.0) { v, _ -> v.isSuit && v.surfaceSpeed > 0.5 },
            Step("Walk back and board") { v, _ -> !v.isSuit },
        ),
    )

    private val base = Tutorial(
        "base", Topic.OTHER, "Base",
        TutorialStart.OnSite({ StockCraft.baseCore(it) }, "cape"),
        listOf(
            Step("Tap Found Base") { v, _ -> v.anchored },
        ),
    )

    private val building = Tutorial(
        "building", Topic.BUILDING, "Build a rocket",
        TutorialStart.Builder,
        listOf(
            Step("Pick a pod from the parts and place it") { v, _ -> v.builder?.hasPod == true },
            Step("Add a fuel tank under the pod") { v, _ -> v.builder?.hasTank == true },
            Step("Add an engine under the tank") { v, _ -> v.builder?.hasEngine == true },
            Step("Put a chute on top of the pod") { v, _ -> v.builder?.hasChute == true },
            Step("Open the stages to check them") { v, _ -> v.builder?.stagingSeen == true },
            Step("Tap Launch") { v, _ -> v.builder == null },
            Step("Throttle up and stage", point = ::launching) { v, r -> v.stage != r.first?.stage && v.throttle > 0.5 },
            Step("Stage until the chute is ready", Control.STAGE) { v, _ -> v.chute != null },
            Step("Float down and land", holdFor = 2.0) { v, _ -> v.resting },
        ),
    )

    private val orbit = Tutorial(
        "orbit", Topic.ORBIT, "Into orbit",
        TutorialStart.OnSite({ StockCraft.starterRocket(it) }, "cape"),
        listOf(
            Step("Turn on SAS", Control.SAS) { v, _ -> v.sasEnabled },
            Step("Throttle up and stage", point = ::launching) { v, r -> v.stage != r.first?.stage && v.throttle > 0.9 },
            Step("Past 1 km, lean a little east") { v, _ -> v.agl > 1_000.0 && v.lean > 8.0 },
            Step("Keep leaning more as you climb") { v, _ -> v.altitude > 10_000.0 && v.lean > 40.0 },
            Step("Stage when the first stage runs dry", point = { v -> Control.STAGE.takeIf { v.stageFuel < 0.02 } }) { v, r -> v.stage != r.stepStart?.stage },
            Step("Cut the engine at an 80 km high point", point = { v -> Control.THROTTLE_DOWN.takeIf { v.apoapsis >= 80_000.0 } }) { v, _ -> v.apoapsis >= 80_000.0 && v.throttle < 0.05 },
            Step("Open the map", Control.MAP) { v, _ -> v.mapMode },
            Step("Plan a burn at the high point", padPoint = ::burnTool) { v, _ -> v.burnPlanned },
            Step("Do the burn to make an orbit") { v, _ -> v.inOrbit },
        ),
    )

    private val comingHome = Tutorial(
        "coming-home", Topic.ORBIT, "Coming home",
        TutorialStart.InOrbit({ StockCraft.starterRocket(it) }, altitude = 90_000.0, dropStages = 2),
        listOf(
            Step("Hold the SAS button and pick Retrograde", Control.SAS_LIST) { v, _ -> v.sasEnabled && v.sasMode == SasMode.RETROGRADE },
            Step("Burn until the low point is under 30 km") { v, _ -> v.periapsis < 30_000.0 },
            Step("Cut the engine and stage it off", point = { v -> if (v.throttle > 0.05) Control.THROTTLE_DOWN else Control.STAGE }) { v, r -> v.stage != r.stepStart?.stage },
            Step("Let the air slow you down") { v, _ -> v.inAir && v.surfaceSpeed < 300.0 },
            Step("Stage for the chute", Control.STAGE) { v, _ -> v.chute != null },
            Step("Float down and land", holdFor = 2.0) { v, _ -> v.resting },
        ),
    )

    /** From low orbit to standing on Luna. A step also counts once a later one's been done. */
    private val toLuna = Tutorial(
        "to-luna", Topic.ORBIT, "To Luna",
        TutorialStart.InOrbit(
            { StockCraft.moonshot(it) }, altitude = 100_000.0, dropStages = 3, highPoint = 140_000.0, legsUp = true,
            toward = TutorialStart.Toward("luna", burnIn = 480.0, late = 4_000.0),
        ),
        listOf(
            Step("Open the map", Control.MAP) { v, _ -> v.mapMode || v.burnPlanned || bound(v) },
            Step("Zoom out, tap Luna and pick Set target", pad = "Go to Luna with L1 or R1 and pick Set target", padPoint = ::burnTool) { v, _ -> v.targetBody == LUNA || bound(v) },
            Step("Tap PE on your path and pick Add burn", instead = ::startAgain, pad = "Go to PE and pick Add burn", padPoint = ::burnTool) { v, _ -> planned(v) || bound(v) },
            Step("Slide PRO to about 850 to meet Luna", holdFor = 1.0, back = ::unburned, backFor = LOST_FOR, instead = ::startAgain, pad = "Set PRO to about 850 to meet Luna", padPoint = ::burnTool) { v, _ -> planned(v) && v.burnReaches == LUNA && v.burnPasses > 0.0 || bound(v) },
            Step("Close the map, hold SAS and pick Prograde", point = ::sasList, back = ::unburned, backFor = LOST_FOR) { v, _ -> holding(v, SasMode.PROGRADE) || bound(v) },
            Step("Tap Warp to and wait for the burn", back = ::unburned, backFor = LOST_FOR, pad = "Pick Warp to on the map and wait for the burn", padPoint = ::burnTool) { v, _ -> v.burnIn < 30.0 || bound(v) },
            Step("Full throttle when it says Burn now", point = { v -> Control.THROTTLE.takeIf { v.burnIn <= 0.0 } }, back = ::unburned, backFor = LOST_FOR) { v, _ -> v.throttle > 0.5 && v.burnIn < 5.0 || bound(v) },
            Step("Cut the engine when the burn is done", point = { v -> cutting(v, v.reaches == LUNA) }, back = ::unburned, backFor = LOST_FOR) { v, _ -> bound(v) && v.throttle < 0.05 },
            Step("On the map, tap IN and pick Warp here", point = { v -> Control.MAP.takeIf { !v.mapMode } }, back = ::missed, backFor = LOST_FOR, pad = "On the map, go to IN and pick Warp here", padPoint = ::burnTool) { v, _ -> atLuna(v) },
            Step("Close the map, hold SAS and pick Retrograde", point = ::sasList, back = ::missed, backFor = LOST_FOR) { v, _ -> atLuna(v) && (holding(v, SasMode.RETROGRADE) || caught(v)) },
            Step("Warp to PE, then burn until you're in orbit", point = { v -> if (falling(v) && !caught(v)) Control.THROTTLE else cutting(v, caught(v)) }, back = ::missed, backFor = LOST_FOR) { v, _ -> caught(v) && v.throttle < 0.05 },
            Step("Burn till PE says suborbital, and 10 s more", point = { v -> cutting(v, steep(v)) }, back = ::missed, backFor = LOST_FOR) { v, r -> steep(v) && v.throttle < 0.05 || atLuna(v) && v.stage != r.first?.stage },
            Step("Stage to drop the big tank", point = { Control.STAGE }, back = ::missed, backFor = LOST_FOR) { v, r -> atLuna(v) && v.stage != r.first?.stage },
            Step("Put the legs out", point = { v -> Control.GEAR.takeIf { !v.gear } }, back = ::missed, backFor = LOST_FOR) { v, _ -> atLuna(v) && v.gear },
            Step("Fall, then burn when it says Brake now", back = ::missed, backFor = LOST_FOR) { v, _ -> atLuna(v) && (v.agl < 1_000.0 && v.surfaceSpeed < 40.0 || v.grounded) },
            Step("Touch down under 3 m/s and stand still", holdFor = 3.0, back = ::missed, backFor = LOST_FOR) { v, _ -> atLuna(v) && v.grounded && v.surfaceSpeed < 0.5 },
        ),
    )

    /** From one orbit to another craft on its own, stopped beside it. A step also counts once a later one's been done. */
    private val rendezvous = Tutorial(
        "rendezvous", Topic.ORBIT, "Rendezvous",
        TutorialStart.InOrbit(
            { StockCraft.moonshot(it) }, altitude = 100_000.0, dropStages = 4, highPoint = 110_000.0, legsUp = true,
            partner = { StockCraft.dockProbe(it) }, chase = TutorialStart.Chase(altitude = 140_000.0, burnIn = 900.0),
        ),
        listOf(
            Step("On the map, tap Dock Probe and pick Set target", point = { v -> Control.MAP.takeIf { !v.mapMode } }, pad = "On the map, R1 to Dock Probe and Set target", padPoint = ::burnTool) { v, _ -> v.targetCraft },
            Step("Tap PE on your path and pick Add burn", point = { v -> Control.MAP.takeIf { !v.mapMode } }, back = ::untargeted, pad = "Go to PE and pick Add burn", padPoint = ::burnTool) { v, _ -> v.targetCraft && planned(v) || meeting(v) },
            Step("Slide PRO to about 25 to pass under 3 km away", holdFor = 1.0, back = ::unplanned, pad = "Set PRO to about 25 to pass under 3 km away", padPoint = ::burnTool) { v, _ -> planned(v) && v.passes < 3_000.0 || meeting(v) },
            Step("Close the map, hold SAS and pick Prograde", point = ::sasList, back = ::unplanned) { v, _ -> holding(v, SasMode.PROGRADE) || meeting(v) },
            Step(
                "Tap Warp to, then burn until it's done", point = { v -> Control.THROTTLE.takeIf { v.burnIn <= 0.0 && v.throttle < 0.05 } }, back = ::unplanned,
                pad = "Pick Warp to on the map, then do the burn", padPoint = { v -> burnTool(v).takeIf { v.burnIn > 30.0 } },
            ) { v, _ -> meeting(v) && v.throttle < 0.05 },
            Step("On the map, tap NEAR and pick Warp here", point = { v -> Control.MAP.takeIf { !v.mapMode } }, back = ::unplanned, pad = "On the map, go to NEAR and pick Warp here", padPoint = ::burnTool) { v, _ -> close(v) && (v.passesIn < 90.0 || v.closingSpeed < 0.0) },
            Step(
                "Tap ORB by the navball until it says TGT", point = { v -> Control.MAP.takeIf { v.mapMode } }, back = ::unplanned,
                pad = "Hold the camera button until it says TGT", padPoint = { v -> if (v.mapMode) Control.MAP else Control.NAVBALL },
            ) { v, _ -> v.targetCraft && v.navTarget || beside(v) },
            Step("Hold SAS, pick Retrograde and burn to a stop", point = { v -> stopping(v, 5.0) }, back = ::unread) { v, _ -> close(v) && v.relativeSpeed < 1.5 },
            Step(
                "Hold SAS, pick Target, close in under 10 m/s",
                point = { v -> if (v.mapMode) Control.MAP else if (v.closingSpeed > 8.0) Control.THROTTLE_DOWN.takeIf { v.throttle > 0.05 } else if (v.sasMode != SasMode.TARGET) Control.SAS_LIST else null },
                back = { v -> unread(v) ?: STOP.takeIf { v.closingSpeed < -3.0 } },
            ) { v, _ -> beside(v) || v.targetCraft && v.closingSpeed > (v.targetDistance / 20.0).coerceIn(1.0, 5.0) },
            // Past it, or stopped short, it's round again: stop, point at it, close in.
            Step(
                "Near it, pick Retrograde and stop within 50 m", point = { v -> stopping(v, 1.0) },
                back = { v -> unread(v) ?: if (v.targetDistance < 50.0) null else if (v.relativeSpeed < 1.0) CLOSE_IN else STOP.takeIf { v.closingSpeed < 0.0 } },
            ) { v, _ -> beside(v) },
        ),
    )

    private val plane = Tutorial(
        "plane", Topic.ORBIT, "Plane",
        TutorialStart.OnSite({ StockCraft.sparrow(it) }, "airfield"),
        listOf(
            Step("Turn on SAS", Control.SAS) { v, _ -> v.sasEnabled },
            Step("Throttle up and roll down the runway", Control.THROTTLE) { v, _ -> v.surfaceSpeed > 20.0 },
            Step("Pull back gently to take off") { v, _ -> !v.grounded && v.agl > 30.0 },
            Step("Climb to 300 m") { v, _ -> v.agl > 300.0 },
            Step("Turn round and head for the runway") { v, r -> v.onApproach && turnedFrom(v, r.first) > 120.0 },
            Step("Ease off and touch down") { v, _ -> v.grounded },
            Step("Brake to a stop", point = { v -> Control.BRAKES.takeIf { !v.brakes } }) { v, _ -> v.brakes && v.surfaceSpeed < 1.0 },
        ),
    )

    private val docking = Tutorial(
        "docking", Topic.OTHER, "Docking",
        TutorialStart.InOrbit({ StockCraft.dockProbe(it) }, altitude = 100_000.0, partner = { StockCraft.dockProbe(it) }),
        listOf(
            Step("Hold SAS and pick the other probe", Control.SAS_LIST) { v, _ -> v.targetName != null },
            Step("Hold SAS again and pick Target", Control.SAS_LIST) { v, _ -> v.sasEnabled && v.sasMode == SasMode.TARGET },
            Step("Arm thrusters and close in slowly", point = { v -> Control.RCS.takeIf { !v.rcsArmed } }) { v, _ -> v.targetDistance < 10.0 && kotlin.math.abs(v.closingSpeed) < 1.0 },
            Step("Touch the rings together") { v, _ -> v.docked },
        ),
    )

    val all: List<Tutorial> = listOf(firstFlight, building, orbit, comingHome, toLuna, rendezvous, plane, rover, boat, helicopter, eva, docking, base)

    fun byId(id: String): Tutorial? = all.firstOrNull { it.id == id }

    private const val LUNA = "luna"
    private const val TERRA = "terra"
    private const val TOO_FAR = "Too far off now. Leave and start To Luna again"

    /** Steps of To Luna to go back to: adding the burn, and coasting there. */
    private const val LUNA_BURN = 2
    private const val LUNA_COAST = 8

    /** How long a burn or a path has to be gone, in seconds, since a new path takes a moment to work out. */
    private const val LOST_FOR = 3.0

    private fun atLuna(v: TutorialView): Boolean = v.body == LUNA

    /** On the way to Luna, or there. */
    private fun bound(v: TutorialView): Boolean = v.reaches == LUNA || atLuna(v)

    /** Back to adding the burn for Luna when it's gone, or its time went by, and the path doesn't get there. */
    private fun unburned(v: TutorialView): Int? = LUNA_BURN.takeIf { !planned(v) && !bound(v) && v.throttle < 0.05 }

    /** Back to coasting there when Luna's still ahead, or to another burn when it's gone by without catching the craft. */
    private fun missed(v: TutorialView): Int? = if (atLuna(v)) null else if (v.reaches == LUNA) LUNA_COAST else unburned(v)

    /** Flung onto another path by Luna, or out past it. Meeting it again there leaves too little in the tank to land. */
    private fun startAgain(v: TutorialView): String? = TOO_FAR.takeIf {
        !bound(v) && (v.body == TERRA && (v.apoapsis < 0.0 || v.apoapsis > 12_000_000.0 || v.apoapsis > 5_000_000.0 && v.periapsis !in 70_000.0..200_000.0) ||
            v.body != TERRA && v.body.isNotEmpty())
    }

    /** Coming down onto Luna if nothing's done. */
    private fun falling(v: TutorialView): Boolean = atLuna(v) && v.periapsis < 0.0

    /** Coming down steeply, with the big tank doing most of the slowing. */
    private fun steep(v: TutorialView): Boolean = atLuna(v) && v.periapsis < -100_000.0

    /** Slowed enough that Luna keeps it, in orbit or coming down. */
    private fun caught(v: TutorialView): Boolean = atLuna(v) && v.apoapsis > 0.0 && v.apoapsis < if (falling(v)) 3_000_000.0 else 1_500_000.0

    /** SAS on [mode], or the auto burn with it. */
    private fun holding(v: TutorialView, mode: SasMode): Boolean = v.sasEnabled && (v.sasMode == mode || v.sasMode == SasMode.BURN)

    /** Steps of Rendezvous to go back to: adding the burn, the navball, stopping, and closing in. */
    private const val ADD_BURN = 1
    private const val READ_TARGET = 6
    private const val STOP = 7
    private const val CLOSE_IN = 8

    /** Within reach of the craft targeted. */
    private fun close(v: TutorialView): Boolean = v.targetCraft && v.targetDistance < 15_000.0

    /** Coasting to a pass near it, or there. */
    private fun meeting(v: TutorialView): Boolean = close(v) || v.targetCraft && v.passes < 15_000.0 && (!planned(v) || v.burnLeft < 1.0)

    /** A burn still to do. One left unfinished a minute ago doesn't count, and the path no longer allows for it. */
    private fun planned(v: TutorialView): Boolean = v.burnPlanned && !(v.burnIn < -60.0)

    /** Stopped beside it, as the feat has it. */
    private fun beside(v: TutorialView): Boolean = v.targetCraft && v.targetDistance < 50.0 && v.relativeSpeed < 1.0

    private fun untargeted(v: TutorialView): Int? = 0.takeIf { !v.targetCraft }

    /** Back for a target, or for a burn when there's none and it isn't going to pass near. */
    private fun unplanned(v: TutorialView): Int? = untargeted(v) ?: ADD_BURN.takeIf { !planned(v) && !close(v) && v.passes > 15_000.0 }

    /** Back for a target, for the navball to read against it, or for another burn. */
    private fun unread(v: TutorialView): Int? = untargeted(v) ?: if (!v.navTarget) READ_TARGET else unplanned(v)

    /** What to stop with: the list of what SAS holds, or the throttle once it's under [slow] m/s. */
    private fun stopping(v: TutorialView, slow: Double): Control? = when {
        v.mapMode -> Control.MAP
        v.relativeSpeed < slow -> Control.THROTTLE_DOWN.takeIf { v.throttle > 0.05 }
        v.sasMode != SasMode.RETROGRADE -> Control.SAS_LIST
        else -> null
    }

    /** The map, then its burn tool, from a controller. */
    private fun burnTool(v: TutorialView): Control = if (v.mapMode) Control.MAP_BURN else Control.MAP

    /** Back to the flight view, then the list of what SAS holds. */
    private fun sasList(v: TutorialView): Control = if (v.mapMode) Control.MAP else Control.SAS_LIST

    /** The throttle, to cut it once the burn has [done] what it's for. */
    private fun cutting(v: TutorialView, done: Boolean): Control? = Control.THROTTLE_DOWN.takeIf { done && v.throttle > 0.05 }

    /** The throttle, then STAGE once it's up. */
    private fun launching(v: TutorialView): Control = if (v.throttle < 0.95) Control.THROTTLE else Control.STAGE

    /** How far the heading has swung since this step began, 0 to 180 degrees. */
    private fun turned(v: TutorialView, r: TutorialRun): Double = turnedFrom(v, r.stepStart)

    private fun turnedFrom(v: TutorialView, from: TutorialView?): Double {
        val heading = from?.heading ?: return 0.0
        return kotlin.math.abs(((v.heading - heading) % 360.0 + 540.0) % 360.0 - 180.0)
    }
}
