package com.rm.apogee.game

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.rm.apogee.platform.System
import kotlin.concurrent.Volatile

/**
 * Everything the in-world overlay shows, as one observable holder. A plain class so the frame loop,
 * game session and touch handlers (all non-composable) can write straight into it while Compose
 * watches.
 */
class HudState {
    // --- diagnostics --------------------------------------------------------
    var frameTimeMillis: Float by mutableFloatStateOf(0f)
    var frameBuildMillis: Float by mutableFloatStateOf(0f)
    var simTick: Long by mutableLongStateOf(0L)
    var drawnItems: Int by mutableIntStateOf(0)

    // --- flight -------------------------------------------------------------
    /**
     * The readouts, updated ten times a second (as fast as anyone reads a number) and at once when
     * something they show changes outright. Every frame would recompose the whole flight screen at
     * 60 Hz, which ate most of a phone's main thread.
     */
    var telemetry: FlightTelemetry by mutableStateOf(FlightTelemetry.EMPTY)

    /** The same, every frame, for what has to move smoothly: the navball. */
    var liveTelemetry: FlightTelemetry by mutableStateOf(FlightTelemetry.EMPTY)

    /** How the craft being flown gets about, for the words about it: "Keep sailing". */
    var going: Going by mutableStateOf(Going.FLY)

    /**
     * Which status chip's detail is open ([STATUS_PARTS], [STATUS_CREW], [STATUS_DOCK],
     * [STATUS_BASE], [STATUS_SHARED] or [STATUS_GOAL]), or null for none. Only one at a time.
     */
    var statusOpen: String? by mutableStateOf(null)

    /**
     * A feat just earned (good) or a launch the career refused, shown for a few seconds in the
     * prompt slot.
     */
    data class Banner(
        val title: String, val detail: String, val good: Boolean, val id: Long,
        /** From the logbook: one small line. */
        val quiet: Boolean = false,
    )
    var banner: Banner? by mutableStateOf(null)

    /**
     * This player's career in the world being flown (as its server keeps it, the host's when
     * joined), and that world's firsts. Null in a sandbox. Also whether the program is open over
     * the flight.
     */
    var career: com.rm.apogee.core.career.CareerState? by mutableStateOf(null)
    var worldFirsts: List<com.rm.apogee.core.career.WorldFirst> by mutableStateOf(emptyList())
    var programOpen: Boolean by mutableStateOf(false)

    /** This player's logbook, or null if none is kept here, and the places they've found. */
    var logbook: com.rm.apogee.core.career.Logbook? by mutableStateOf(null)
    var placesFound: Set<String> by mutableStateOf(emptySet())
    var logbookOpen: Boolean by mutableStateOf(false)

    /** Whether the Grand Tour's page is open, over the flight or over the program. */
    var tourOpen: Boolean by mutableStateOf(false)

    /** The feat this player has pinned in that career, or null for none. */
    var goal: com.rm.apogee.core.career.Feat? by mutableStateOf(null)

    /** Whether the flight strip is opened out into the whole panel. */
    var stripOpen: Boolean by mutableStateOf(false)

    /** The idle clock the controls fade by. See [HudFade]. */
    val fade = HudFade()

    /** A touch anywhere, on the view or a control, brings the controls back. */
    fun touched() = fade.wake(System.nanoTime())
    var connecting: Boolean by mutableStateOf(true)
    var connectionError: String? by mutableStateOf(null)

    var mapSelection by mutableStateOf(MapSelection())
    /** Whether the map's burn panel is open, or folded to its first line. */
    var burnUnfolded: Boolean by mutableStateOf(true)

    /**
     * Whether there's ground under the craft yet. Separate from [connecting]: one waits on the
     * server, the other on this device.
     */
    var surfaceReady: Boolean by mutableStateOf(false)

    /** Mirrors the control the player is holding, so the UI can show it. */
    var throttle: Float by mutableFloatStateOf(0f)
    var sasEnabled: Boolean by mutableStateOf(false)
    var brakes: Boolean by mutableStateOf(false)
    var reverse: Boolean by mutableStateOf(false)

    /** Whether the craft has wheels, so the brake control can hide itself. */
    var hasWheels: Boolean by mutableStateOf(false)

    /**
     * Thrusters: whether it has any (else the RCS control hides), whether they're armed, whether
     * the stick slides instead of turns, and monopropellant left (0..1, or null).
     */
    var hasRcs: Boolean by mutableStateOf(false)
    var rcsArmed: Boolean by mutableStateOf(false)
    var rcsSlide: Boolean by mutableStateOf(false)
    var rcsLeft: Float? by mutableStateOf(null)

    /** Whether the stick is read by the screen, or by the craft's nose. See [com.rm.apogee.settings.SteeringStyle]. */
    var steerByScreen: Boolean by mutableStateOf(false)

    /** How the camera follows the craft. */
    var cameraMode: CameraMode by mutableStateOf(CameraMode.FREE)

    /** Docking: lining up, what the flown craft is joined by, and who it's shared with. */
    var dock: com.rm.apogee.game.GameSession.DockReadout? by mutableStateOf(null)
    var joints: List<com.rm.apogee.game.GameSession.Joint> by mutableStateOf(emptyList())
    /**
     * Shared with [sharedWith] (their name): who flies it ("me", "them" or "both"), or null when
     * not shared.
     */
    var sharedWith: String? by mutableStateOf(null)
    var sharedPilot: String by mutableStateOf("both")
    var mapMode: Boolean by mutableStateOf(false)
    /** What the map turns round, in words. */
    var mapFocus: String by mutableStateOf("")

    /** The next planned burn, and coming down. See [com.rm.apogee.ui.components.BurnPanel]. */
    var burn: com.rm.apogee.game.GameSession.BurnReadout? by mutableStateOf(null)
    var landing: com.rm.apogee.game.GameSession.LandingReadout? by mutableStateOf(null)

    /**
     * On the map, whether the path shown can take planned burns, or is a course over the ground.
     */
    var mapPlannable: Boolean by mutableStateOf(true)

    /** Whether that course has dots along it. */
    var mapDotted: Boolean by mutableStateOf(false)
    var window: com.rm.apogee.game.GameSession.WindowReadout? by mutableStateOf(null)
    var autopilotNote: String by mutableStateOf("")

    /**
     * Whether another craft is close and still enough to weld to. Decided here from known craft so
     * the button shows exactly when it would work; the server checks again before acting.
     */
    var canJoin: Boolean by mutableStateOf(false)

    /** What the flown craft can do with a base: found, let go, or refuel. */
    var baseService: com.rm.apogee.core.world.ServerMessage.Service? by mutableStateOf(null)

    /** The founded base nearby, or the one being flown, for its card. */
    var nearBase: com.rm.apogee.core.world.ServerMessage.BaseStatus? by mutableStateOf(null)

    /** The flown craft's power and link home, or null before the server has said. */
    var power: PowerReadout? by mutableStateOf(null)

    /** The hurricane, tornado or tsunami most worth a warning at the craft, or null. */
    var weatherWarning: WeatherWarnings.Warning? by mutableStateOf(null)

    /** How many times lightning has hit the flown craft; each one flashes the screen. */
    var struck: Int by mutableIntStateOf(0)

    /** Whether the flown craft has sun wings or dishes to fold out, so the DEPLOY control can hide itself. */
    var hasFoldouts: Boolean by mutableStateOf(false)

    /**
     * Whether the body flown around is surveyed, and what the map shows of it: "ORE", "H2O" or
     * "OFF".
     */
    var surveyedHere: Boolean by mutableStateOf(false)
    var mapResource: String by mutableStateOf("ORE")

    /** Whether the world here has sea currents, for the map's CURRENTS layer. */
    var currentsHere: Boolean by mutableStateOf(false)

    /** The player's crew lost with the craft just lost, by name. */
    var crewLost: List<String> by mutableStateOf(emptyList())

    /** Whether the craft being flown is someone out on EVA. */
    var isSuit: Boolean by mutableStateOf(false)

    /** Who's aboard the craft being flown, and how many it seats. */
    var crew: List<CrewSeat> by mutableStateOf(emptyList())
    var crewSeats: Int by mutableIntStateOf(0)

    /**
     * Someone aboard: [name], where they sit, whether they're the player's, and whether there's
     * another free seat.
     */
    data class CrewSeat(val id: Long, val name: String, val where: String, val mine: Boolean, val canMove: Boolean)

    /** Whether it has drills and converters, so their controls can hide themselves. */
    var hasDrill: Boolean by mutableStateOf(false)
    var hasConverter: Boolean by mutableStateOf(false)

    /** Whether it has wings with flaps, and whether they're down. */
    var hasFlaps: Boolean by mutableStateOf(false)
    var flaps: Boolean by mutableStateOf(false)

    /** Whether it has a sail, so the strip always shows the wind. */
    var hasSails: Boolean by mutableStateOf(false)

    /** Whether it's riding on the water, so the readouts are a boat's. */
    var afloat: Boolean by mutableStateOf(false)

    /** Whether it's a rover, so on the ground the readouts are a car's. */
    var driving: Boolean by mutableStateOf(false)

    /** Whether the list of the player's craft is open. */
    var craftListOpen: Boolean by mutableStateOf(false)

    /** Whether others can be in this game, so there's chat, and whether it's this one's to end. */
    var multiplayer: Boolean by mutableStateOf(false)
    var hosting: Boolean by mutableStateOf(false)

    /** Every chat line so far, oldest first, and whether the chat window is open. */
    var chatLines: List<com.rm.apogee.net.ChatLine> by mutableStateOf(emptyList())
    var chatOpen: Boolean by mutableStateOf(false)

    /** Whether typing is on a real keyboard, so the chat box takes it when it opens. */
    var keyboardFirst = false

    /** Lines that came in lately, shown for a moment under the top left buttons. */
    var chatToasts: List<ChatToast> by mutableStateOf(emptyList())

    /** Lines that came in while the chat window was shut. */
    var chatUnread: Int by mutableStateOf(0)

    /** Whether it's a plane in the air, which can hold its height and heading. */
    var canCruise: Boolean by mutableStateOf(false)

    /** Whether the auto-land can take a plane, rotorcraft or airship down here, and whether it is. */
    var canLand: Boolean by mutableStateOf(false)
    var autoLanding: Boolean by mutableStateOf(false)

    /** The action groups its parts are in, 1 to 3, so the rail shows a switch for each. */
    var groupsUsed: List<Int> by mutableStateOf(emptyList())

    /**
     * Whether this flight can be rewound (save point taken or loaded, or reverted to launch): only
     * in your own world with nobody else on it. Also when the save point was taken, in words (null
     * for none), and whether there's a launch to revert to.
     */
    var canRewind: Boolean by mutableStateOf(false)
    var savePoint: String? by mutableStateOf(null)
    var canRevert: Boolean by mutableStateOf(false)
    val revertReady: Boolean get() = canRewind && canRevert
    val loadReady: Boolean get() = canRewind && savePoint != null

    /** Whether it's a tutorial's flight, which can be started over. */
    var canRestart: Boolean by mutableStateOf(false)

    /** The runway approach cue, while coming in to land on it, or null. */
    var approach: com.rm.apogee.core.world.Approach.Cue? by mutableStateOf(null)

    /**
     * The current the craft floats in, over the ground: speed in m/s and heading in compass
     * degrees.
     */
    var currentSpeed: Float by mutableStateOf(0f)
    var currentBearing: Float by mutableStateOf(0f)

    /**
     * A craft's power and link home, for the HUD: charge and capacity, net rate per second, whether
     * it's powered, whether it needs a signal (a probe) and which it has, through how many relays,
     * whether it can be flown now, and whether its fold-outs are told to come out.
     */
    data class PowerReadout(
        val charge: Float,
        val capacity: Float,
        val net: Float,
        val powered: Boolean,
        val needsSignal: Boolean,
        val signal: com.rm.apogee.core.world.Signal,
        val relays: Int,
        val controllable: Boolean,
        val deployed: Boolean,
        /** The gear switch, and whether it has gear that folds. */
        val gear: Boolean = true,
        val gearFolds: Boolean = false,
        /** Drills and converters switched on, and what the drills are doing. */
        val drilling: Boolean = false,
        val refining: Boolean = false,
        val drillState: com.rm.apogee.core.world.DrillState = com.rm.apogee.core.world.DrillState.OFF,
        /** The survey of the body it orbits, 0..1, or below 0 with no scanner. */
        val survey: Float = -1f,
        /** The ground below, from its scanner: 0..1, or below 0 for no reading. */
        val ore: Float = -1f,
        val water: Float = -1f,
        /** What it holds of ore and of water, and has room for: four numbers, or null for none known. */
        val held: List<Float>? = null,
        /** Why it can't be flown, or blank. */
        val blocked: String = "",
        /** Seconds left before lightning's outage of its probe cores, assist and wheels ends, or 0. */
        val stunned: Float = 0f,
        /** On EVA: a craft with a free seat in reach, a ladder in reach, and holding one. */
        val boardable: String = "",
        val canGrab: Boolean = false,
        val onLadder: Boolean = false,
        /** In the water: a craft they could climb onto (or empty), swimming, and how cold, 0..1. */
        val climbOnto: String = "",
        val swimming: Boolean = false,
        val chill: Float = 0f,
        /** Why nobody can go outside now, or empty. */
        val evaBlocked: String = "",
        /** Aboard someone else's craft. */
        val passenger: Boolean = false,
        /**
         * Ballast 0..1 full, or below 0 with no tanks. Mode: flooding 1, blowing -1, else 0. Depth
         * held in metres, or below 0.
         */
        val ballast: Float = -1f,
        val ballastMode: Int = 0,
        val holdingDepth: Float = -1f,
        /** How close the sea is to crushing it. 1 is its limit. */
        val crush: Float = 0f,
        /**
         * From its sonar: the floor below in metres, and the nearest unfound thing's bearing and
         * range. Below 0 for none.
         */
        val seabed: Float = -1f,
        val findBearing: Float = 0f,
        val findRange: Float = -1f,
        /** Holding height and heading: the height, or below 0 when not, and whether it can. */
        val cruiseHeight: Float = -1f,
        val mayCruise: Boolean = true,
        /** Its action groups' states, by group number: 0 left alone, 1 on, -1 off. */
        val groups: List<Int> = emptyList(),
        /** Its light switch, and whether it has lamps to switch. */
        val lights: com.rm.apogee.core.part.LightMode = com.rm.apogee.core.part.LightMode.OFF,
        val lamps: Boolean = false,
        /**
         * Its winch: whether it has one, what it could hook now (blank for nothing), whether
         * hooked, winding (1 in, -1 out, 0 holding), and whether the line is pulling.
         */
        val hasWinch: Boolean = false,
        val canHook: String = "",
        val hooked: Boolean = false,
        val reel: Int = 0,
        val taut: Boolean = false,
        /** Whether it has a keeper core, and whether it's holding station with it. */
        val hasKeeper: Boolean = false,
        val keeping: Boolean = false,
        /** Its gas cells' lift as a share of its weight, or below 0 with none. */
        val lift: Float = -1f,
        /** Gone over, and small enough for its crew to roll it back upright. */
        val canRight: Boolean = false,
        /** A jet lit with the throttle up has all but stopped in volcanic ash. */
        val flameout: Boolean = false,
        /** A fuel rotor with the throttle up has lost much of its push in volcanic ash. */
        val rotorLow: Boolean = false,
    ) {
        /** Whether it's holding height and heading. */
        val cruising: Boolean get() = cruiseHeight >= 0f

        /** Action group [group]'s state: 0 left alone, 1 on, -1 off. */
        fun group(group: Int): Int = groups.getOrElse(group) { 0 }

        /** Close enough to its depth limit to warn, and past it. */
        val deepCaution: Boolean get() = crush > DEEP_CAUTION
        val deepDanger: Boolean get() = crush > 1f
        /** Cold enough in the water to warn, and near the end. */
        val coldCaution: Boolean get() = chill > COLD_CAUTION
        val coldDanger: Boolean get() = chill > COLD_DANGER
        /** Charge as a share of what it holds, 0..1. 1 with no battery. */
        val share: Float get() = if (capacity > 0f) charge / capacity else 1f
        /** Low enough to warn about. */
        val low: Boolean get() = capacity > 0f && share < com.rm.apogee.core.world.Power.LOW.toFloat()
        /** Out of touch (a probe with no link) or out of charge, so the controls do nothing. */
        val outOfTouch: String? get() = when {
            passenger -> "PASSENGER"
            controllable -> null
            blocked.isNotEmpty() -> blocked
            !powered -> "NO POWER"
            else -> "NO SIGNAL"
        }
    }

    /** The tutorial step on screen, or null outside a tutorial. */
    var tutorial: com.rm.apogee.game.tutorial.TutorialLine? by mutableStateOf(null)

    /** The flown craft's parachute: "ARMED", "OPEN", or null for none staged. */
    var chute: String? by mutableStateOf(null)

    /** How many craft the player owns, so the switch control can hide itself. */
    var ownedCraft: Int by mutableIntStateOf(0)

    /** The stage burning now and the ones still to fire, for the stage stack. */
    var stages: List<StageCard> by mutableStateOf(emptyList())

    /** Whether the stage stack is open to full detail. */
    var stagesExpanded: Boolean by mutableStateOf(false)

    /** Whether the SAS mode and target picker is open. */
    var sasPickerOpen: Boolean by mutableStateOf(false)

    /** Planning burns on the map from a controller or keyboard, and the buttons that open it and pick. */
    val mapTool = MapTool()
    var mapBurnButton: String? by mutableStateOf(null)
    var mapPickButton: String? by mutableStateOf(null)

    /**
     * Time: how fast it runs (0 is paused), what was asked for, and whether this player can change
     * it.
     */
    var warp: Double by mutableStateOf(1.0)
    var warpRequested: Double by mutableStateOf(1.0)

    /** How fast the world really goes under physics warp, or NaN when not measured. */
    var warpActual: Double by mutableStateOf(Double.NaN)
    var warpAllowed: Boolean by mutableStateOf(false)

    /** Others are in the game, so warp is asked for and pause is the host's. */
    var warpShared: Boolean by mutableStateOf(false)

    /** This player may pause: alone, or the host. */
    var canPause: Boolean by mutableStateOf(true)

    /** Someone's warp request, this player's client id to tell whose and who's waited on, and whose craft holds warp down. */
    var warpVote: com.rm.apogee.core.world.WarpVote? by mutableStateOf(null)
    var clientId: String by mutableStateOf("")
    var warpHeldBy: String by mutableStateOf("")

    /** Everyone in the game, and whether this player hosts it, so can send others out. */
    var players: List<com.rm.apogee.core.world.PlayerInfo> by mutableStateOf(emptyList())
    var isHost: Boolean by mutableStateOf(false)

    /** The link to the game has gone, and it's trying to get back; or it gave up. */
    var linkLost: Boolean by mutableStateOf(false)
    var linkGone: Boolean by mutableStateOf(false)

    /** Trying to get back in a while: the host may have closed the game. */
    var hostMaybeGone: Boolean by mutableStateOf(false)

    /** Turned away for a missing or wrong password, or sent out of the game after being in it. */
    var needsPassword: Boolean by mutableStateOf(false)
    var sentOut: Boolean by mutableStateOf(false)

    /** How far ahead of everyone this player is, warping in a bubble of their own, in seconds. */
    var aheadBy: Double by mutableStateOf(0.0)

    /** Sounds playing right now, for diagnostics. */
    var voices: Int by mutableIntStateOf(0)

    /** Whether the warp rates are showing. */
    var warpPickerOpen: Boolean by mutableStateOf(false)

    /** Whether the light switch's settings are up, and the question before a craft is retired. */
    var lightPickerOpen: Boolean by mutableStateOf(false)
    var retireAsked: Boolean by mutableStateOf(false)

    /** Whether the flight menu (save points, and leaving) is up. */
    var exitMenuOpen: Boolean by mutableStateOf(false)

    /**
     * Whether a controller's flying the craft, so the touch stick steps aside until a touch says
     * otherwise. And how far a held A has got toward staging, for the STAGE button's fill.
     */
    var padActive: Boolean by mutableStateOf(false)
    var stageHold: Float by mutableFloatStateOf(0f)

    /** Whether something is open over the flight that a controller and the keys should work instead of the craft. */
    val panelOpen: Boolean
        get() = exitMenuOpen || tourOpen || programOpen || logbookOpen || craftListOpen || sasPickerOpen || warpPickerOpen || statusOpen != null ||
            lightPickerOpen || retireAsked

    /** Whether the crash card or the lost game card is up, leaving nothing else for a controller to work. */
    val cardUp: Boolean get() = telemetry.destroyed != null || linkLost

    /** Whether a list that opens from the flight controls is up. */
    val flightListOpen: Boolean get() = sasPickerOpen || lightPickerOpen

    /**
     * Whether the player is just looking at their own craft, with nothing open, being shown or gone
     * wrong, so a page may open.
     */
    val nothingUp: Boolean
        get() = !panelOpen && !chatOpen && !mapMode && !connecting && surfaceReady && connectionError == null && !linkLost &&
            telemetry.destroyed == null && tutorial == null && banner == null && power?.passenger != true && warpRequested <= 1.0

    /** Closes the top thing open over the flight, if there is one. True if something closed. */
    fun closePanel(): Boolean {
        when {
            exitMenuOpen -> exitMenuOpen = false
            retireAsked -> retireAsked = false
            tourOpen -> tourOpen = false
            programOpen -> programOpen = false
            logbookOpen -> logbookOpen = false
            craftListOpen -> craftListOpen = false
            sasPickerOpen -> sasPickerOpen = false
            warpPickerOpen -> warpPickerOpen = false
            lightPickerOpen -> lightPickerOpen = false
            statusOpen != null -> statusOpen = null
            else -> return false
        }
        return true
    }

    /** Closes the lists opened from the flight's own controls. */
    fun closeFlightLists() {
        statusOpen = null
        sasPickerOpen = false
        warpPickerOpen = false
        lightPickerOpen = false
    }

    /** Clears passing state when leaving the world, so a new flight starts clean. */
    fun reset() {
        tutorial = null
        linkLost = false
        linkGone = false
        hostMaybeGone = false
        needsPassword = false
        sentOut = false
        players = emptyList()
        frameTimeMillis = 0f
        frameBuildMillis = 0f
        simTick = 0L
        drawnItems = 0
        telemetry = FlightTelemetry.EMPTY
        liveTelemetry = FlightTelemetry.EMPTY
        connecting = true
        connectionError = null
        surfaceReady = false
        throttle = 0f
        sasEnabled = false
        brakes = false
        reverse = false
        hasWheels = false
        hasRcs = false
        power = null
        hasFoldouts = false
        hasDrill = false
        hasConverter = false
        hasFlaps = false
        flaps = false
        groupsUsed = emptyList()
        canCruise = false
        canLand = false
        autoLanding = false
        hasSails = false
        afloat = false
        driving = false
        approach = null
        currentSpeed = 0f
        isSuit = false
        crewLost = emptyList()
        crew = emptyList()
        crewSeats = 0
        statusOpen = null
        stripOpen = false
        banner = null
        career = null
        goal = null
        worldFirsts = emptyList()
        programOpen = false
        logbook = null
        placesFound = emptySet()
        logbookOpen = false
        tourOpen = false
        rcsArmed = false
        rcsSlide = false
        rcsLeft = null
        dock = null
        joints = emptyList()
        sharedWith = null
        sharedPilot = "both"
        chute = null
        mapMode = false
        canJoin = false
        ownedCraft = 0
        stages = emptyList()
        stagesExpanded = false
        sasPickerOpen = false
        chatOpen = false
        craftListOpen = false
        mapTool.leave()
        warp = 1.0
        warpRequested = 1.0
        warpAllowed = false
        canRewind = false
        canRevert = false
        canRestart = false
        warpPickerOpen = false
        lightPickerOpen = false
        retireAsked = false
        exitMenuOpen = false
        stageHold = 0f
    }

    companion object {
        const val STATUS_PARTS = "parts"
        const val STATUS_CREW = "crew"
        const val STATUS_DOCK = "dock"
        const val STATUS_BASE = "base"
        const val STATUS_SHARED = "shared"
        const val STATUS_GOAL = "goal"

        /** The share of its depth limit where a diving craft gets warned. */
        const val DEEP_CAUTION = 0.8f

        /** How cold, as a share of what kills, to warn about someone in the water, and to warn hard. */
        const val COLD_CAUTION = 0.5f
        const val COLD_DANGER = 0.85f
    }
}

/** A chat line on screen for a moment, with when it came in, by [System.nanoTime]. */
class ChatToast(val line: com.rm.apogee.net.ChatLine, val shownAtNanos: Long) {
    companion object {
        /** How long a line stays up, the last of it fading, and the most up at once. */
        const val SHOW_NANOS = 6_000_000_000L
        const val FADE_NANOS = 1_000_000_000L
        const val MOST = 4
    }
}

/**
 * When the flight controls fade to let the view through: [IDLE_NANOS] after the last thing that
 * wanted them (a touch, a new warning or prompt, engines running), and back at once on the next.
 */
class HudFade {
    @Volatile private var lastWake = System.nanoTime()

    fun wake(now: Long) {
        lastWake = now
    }

    /** Whether, at [now], it has been idle long enough to fade. */
    fun idle(now: Long): Boolean = now - lastWake > IDLE_NANOS

    companion object {
        /** Five minutes. */
        const val IDLE_NANOS = 300_000_000_000L

        /** How much of the control opacity is left once faded. */
        const val FADED = 0.4f

        /** The least the fade leaves, so dimmed controls can still be found over snow. */
        private const val LEAST = 0.25f

        /** What controls set to [opacity] fade to. */
        fun faded(opacity: Float): Float = (opacity * FADED).coerceAtLeast(minOf(opacity, LEAST))
    }
}
