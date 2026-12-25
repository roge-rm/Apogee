package com.rm.apogee

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.foundation.layout.fillMaxSize
import com.rm.apogee.audio.MusicKeeper
import com.rm.apogee.audio.MusicScene
import com.rm.apogee.core.craft.CraftDesign
import com.rm.apogee.core.craft.CraftStore
import com.rm.apogee.core.part.StockParts
import com.rm.apogee.core.world.World
import com.rm.apogee.core.world.WorldStore
import com.rm.apogee.game.BuilderSession
import com.rm.apogee.game.DiscoveredServer
import com.rm.apogee.game.GameSession
import com.rm.apogee.game.HudState
import com.rm.apogee.game.ServerBrowser
import com.rm.apogee.net.ServerAddress
import com.rm.apogee.platform.Log
import com.rm.apogee.platform.PerfHints
import com.rm.apogee.platform.System
import com.rm.apogee.platform.format
import com.rm.apogee.render.FrameBus
import com.rm.apogee.render.GlRenderer
import com.rm.apogee.render.QualityTier
import com.rm.apogee.settings.GameSettings
import com.rm.apogee.ui.BackHandler
import com.rm.apogee.ui.screens.AboutScreen
import com.rm.apogee.ui.screens.AppScreen
import com.rm.apogee.ui.screens.BuilderScreen
import com.rm.apogee.ui.screens.FlightScreen
import com.rm.apogee.ui.screens.HostGameScreen
import com.rm.apogee.ui.screens.JoinGameScreen
import com.rm.apogee.ui.screens.MainMenuScreen
import com.rm.apogee.ui.screens.PlayScreen
import com.rm.apogee.ui.screens.SettingsScreen
import com.rm.apogee.ui.theme.ApogeeTheme
import com.rm.apogee.platform.synchronized
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

/**
 * The whole app, on a phone or in a browser: which screen is up, the worlds and craft on this
 * device, flights and the assembly building, controls, save points and the HUD each frame.
 * Platform work goes through [host]. The simulation is in :core, sessions in [GameSession],
 * drawing in [GlRenderer] and UI state in [HudState]; this only connects them.
 */
class ApogeeApp(private val host: AppHost) {

    private val settings: GameSettings get() = host.settings
    private val scope: CoroutineScope get() = host.scope
    private var lastBusGains = FloatArray(0)
    val hudState = HudState().also { it.keyboardFirst = host.keyboardFirst }
    private val frameBus = FrameBus()

    /** Saved designs for free play and for a career. A career gets no stock ones. */
    private val sandboxCraft = CraftStore(host.folder("craft"))
    private val careerCraft = CraftStore(host.folder("craft-career"))
    private val craftStore: CraftStore get() = if (careerMode) careerCraft else sandboxCraft
    /** The two worlds on this device: the sandbox and the career. */
    private val worldFolder = host.folder("world")
    /** Whether the first-start welcome has been seen, and the name typed into it. */
    private var welcomed by mutableStateOf(true)
    private var welcomeName by mutableStateOf("")

    private val sandboxSlots = com.rm.apogee.core.world.WorldSlots(worldFolder, "solo")
    private val careerSlots = com.rm.apogee.core.world.WorldSlots(worldFolder, "career")
    private val worldSlots get() = if (careerMode) careerSlots else sandboxSlots

    /** The world being played, of the kind chosen. */
    private val currentSlot: com.rm.apogee.core.world.WorldSlots.Slot
        get() = worldSlots.find(if (careerMode) settings.careerWorld else settings.sandboxWorld)
    private val soloWorldStore: WorldStore get() = worldSlots.store(currentSlot)

    /** Whether the Play screen is on the career world, as the player last chose. */
    private var careerMode by mutableStateOf(false)

    /** The player's career, for the Play and Program screens. Null in the sandbox. */
    private var careerState by mutableStateOf<com.rm.apogee.core.career.CareerState?>(null)
    /** The feat pinned in the chosen career, for the same screens. */
    private var careerGoal by mutableStateOf<com.rm.apogee.core.career.Feat?>(null)
    /** An unlock the program opens at, by id. */
    private var programAt: String? = null
    private var worldFirsts by mutableStateOf(emptyList<com.rm.apogee.core.career.WorldFirst>())
    /** The player's logbook in the chosen world and the places they've found there, for the same screens. */
    private var logbook by mutableStateOf<com.rm.apogee.core.career.Logbook?>(null)
    private var placesFound by mutableStateOf(emptySet<String>())

    /**
     * The single-player world, held across flights. Null until something needs it, loaded once
     * and written back when the player leaves.
     */
    private var soloWorld: World? = null

    /**
     * Why [soloWorld] can't be played, or null if it can. Set for a universe from a newer version
     * or one that can't be opened: the world is an empty stand-in, and is never saved.
     */
    private var soloRefusal: UniverseNotice? = null

    /** Something to tell the player about a universe as it opened. */
    private data class UniverseNotice(val title: String, val text: String)
    private var universeNotice by mutableStateOf<UniverseNotice?>(null)

    /** A universe as read, and why it can't be played if it can't. */
    private class OpenedUniverse(val world: World, val refusal: UniverseNotice?)

    private fun setSoloWorld(opened: OpenedUniverse?) {
        soloWorld = opened?.world
        soloRefusal = opened?.refusal
        savePointSlot = null
    }

    private var renderer: GlRenderer? = null
    var session: GameSession? = null
        private set
    var builderSession: BuilderSession? = null
        private set

    /** Part pictures, drawn once by the renderer and kept. */
    private val partThumbnails by lazy { com.rm.apogee.render.PartThumbnails(host.pictures) }

    /** Set by the builder's Launch button, used up when flight starts. */
    private var pendingLaunchDesign: CraftDesign? = null
    private var pendingLaunchSite: String? = null

    /** A launch that clears away the craft flown last time (Quick Launch). */
    private var pendingFresh = false

    /** The saved craft for Quick Launch, read when it opens. Empty until then. */
    private var quickEntries: List<com.rm.apogee.game.CraftShelf.Entry> by mutableStateOf(emptyList())
    private var quickCraft: String? by mutableStateOf(null)
    private var quickSite: String? by mutableStateOf(null)
    private var quickBases by mutableStateOf(emptyList<com.rm.apogee.core.world.LaunchSite>())
    private var quickLoad: kotlinx.coroutines.Job? = null
    private var quickPrepared = false
    private var pendingResume: Long? = null

    /**
     * A save point: the whole world, the craft being flown, and the clock time it was taken. One
     * per world, kept on disk beside it.
     */
    private class SavePoint(val save: com.rm.apogee.core.world.WorldSave, val vessel: Long?, val at: String)
    /** Each world's save point, by its slot id, once read. */
    private val savePoints = HashMap<String, SavePoint?>()
    /** The slot id of the world being played, once looked up. Null again when that world changes. */
    private var savePointSlot: String? = null

    /** The world just before this launch, and what launched from where. Null if not a solo launch. */
    private class LaunchPoint(val save: com.rm.apogee.core.world.WorldSave, val design: CraftDesign?, val site: String?)
    private var launchPoint: LaunchPoint? = null

    /** Whether the flight is solo in this device's world, and whether a rewind is starting it. */
    private var flyingSolo = false
    private var rewinding = false
    private var resumeCraft by mutableStateOf(emptyList<com.rm.apogee.ui.screens.CraftSummary>())
    private var crewList by mutableStateOf(emptyList<com.rm.apogee.ui.screens.CrewSummary>())

    /** The solo world's crew for the Crew screen: the living in joining order, then the lost. */
    private fun refreshCrew() {
        val world = openSoloWorld()
        val me = settings.clientId
        crewList = world.crew.values.filter { it.owner == me || it.owner.isEmpty() }.map { member ->
            val status = when (member.status) {
                com.rm.apogee.core.crew.CrewStatus.AVAILABLE -> "At home, ready to go"
                com.rm.apogee.core.crew.CrewStatus.ABOARD -> {
                    val craft = world.vessel(com.rm.apogee.core.craft.VesselId(member.vessel))
                    val where = craft?.let { world.attractorFor(it).displayName }.orEmpty()
                    if (craft != null && craft.design.parts.singleOrNull()?.partId == com.rm.apogee.core.world.World.SUIT_PART) "On EVA on $where"
                    else "Aboard ${craft?.name ?: "a craft"}" + if (where.isNotEmpty()) " · $where" else ""
                }
                com.rm.apogee.core.crew.CrewStatus.LOST ->
                    member.lostHow.replaceFirstChar { it.uppercase() } + if (member.lostWhere.isNotEmpty()) " · ${member.lostWhere}" else ""
            }
            com.rm.apogee.ui.screens.CrewSummary(
                member.id, member.name, status, member.status == com.rm.apogee.core.crew.CrewStatus.LOST,
                visor = com.rm.apogee.core.crew.Crew.visorOf(member),
            )
        }.sortedBy { it.lost }
    }
    private var perfHints: PerfHints? = null
    private var rendererTerrainSource: com.rm.apogee.render.TerrainSource? = null

    // Pitch/yaw and roll come from different controls but go out as one command.
    private var commandedPitch = 0f
    private var commandedYaw = 0f
    private var commandedRoll = 0f

    private val serverBrowser: ServerBrowser get() = host.serverBrowser

    /** How the next flight should be started. */
    private var pendingMode: SessionMode = SessionMode.Solo

    /** The tutorial being flown, or null. */
    private var tutorialRun: com.rm.apogee.game.tutorial.TutorialRun? = null

    /** The tutorial last started, to start over. Kept after it's finished and flown on from. */
    private var flownTutorial: com.rm.apogee.game.tutorial.Tutorial? = null

    /** Whether the flight is in a tutorial's world, which is never saved. */
    private var tutorialFlight = false

    /** Whether the Vehicle Assembly is the Building tutorial's, with its own empty shelf. */
    private var tutorialBuild = false

    /** The Building tutorial's step, while in the Vehicle Assembly. */
    private var builderTutorialLine: com.rm.apogee.game.tutorial.TutorialLine? by mutableStateOf(null)
    private var joinError by mutableStateOf<String?>(null)
    private var connectingTo by mutableStateOf<String?>(null)

    /** The join screen's address box. It starts with the last address that worked. */
    private var manualAddress by mutableStateOf("")
    private var serverName by mutableStateOf("")

    /** What joining a game hosted here asks for, or blank for anyone. */
    private var hostPassword by mutableStateOf("")

    private var flightSettingsOpen by mutableStateOf(false)
    private var flightControllerOpen by mutableStateOf(false)
    val worldInputEnabled: Boolean get() = !flightSettingsOpen
    private var pendingAssembly: com.rm.apogee.core.craft.CraftDesign? = null
    private var appScreen by mutableStateOf(AppScreen.MENU)
    private var detectedTier by mutableStateOf<QualityTier?>(null)

    /** Any touch, anywhere, wakes the flight controls. */
    fun touched() {
        hudState.touched()
        // A touch brings the touch stick back.
        hudState.padActive = false
        hudState.mapTool.leave(mapToolTarget)
    }

    // --- a controller ----------------------------------------------------------

    /** The controller's name, for the settings. Null with none connected. */
    var controllerName: String? by mutableStateOf(null)

    private var padConfigText: String? = null
    private var padConfig = com.rm.apogee.input.PadConfig()

    /** The controller, fed by the host and run each frame. See [com.rm.apogee.input.PadInput]. */
    val pad = com.rm.apogee.input.PadInput({ padMode() }) {
        val text = settings.padBindings
        if (text != padConfigText) {
            padConfigText = text
            padConfig = padConfig.copy(bindings = com.rm.apogee.input.PadBindings.parse(text))
        }
        padConfig.copy(
            deadZone = settings.padDeadZone,
            lookSpeed = settings.padLookSpeed,
            invertLook = settings.padInvertLook,
            holdToStage = settings.padHoldToStage,
        )
    }

    /**
     * Where the controller goes: the craft, the Vehicle Assembly's camera, or the menus. A panel
     * open over the flight, the chat, or a card like the crash card counts as menus, so the D-pad
     * and A work it.
     */
    fun padMode(): com.rm.apogee.input.PadMode = when {
        appScreen == AppScreen.FLIGHT && !flightSettingsOpen && session != null && !hudState.panelOpen && hudState.surfaceReady &&
            !hudState.chatOpen && hudState.connectionError == null && !hudState.cardUp ->
            com.rm.apogee.input.PadMode.FLIGHT
        appScreen == AppScreen.BUILDER && builderSession != null -> com.rm.apogee.input.PadMode.BUILDER
        else -> com.rm.apogee.input.PadMode.MENU
    }

    private val padTarget = object : com.rm.apogee.input.PadTarget {
        override fun steer(pitch: Float, yaw: Float) = onAttitude(pitch, yaw)
        override fun roll(roll: Float) = onRoll(roll)
        override fun look(yaw: Double, pitch: Double) {
            val camera = if (appScreen == AppScreen.BUILDER) builderSession?.camera else activeCamera()
            camera?.orbitBy(deltaYaw = yaw, deltaPitch = pitch)
        }
        override fun zoom(factor: Float) = gestures.zoom(factor)
        override val throttle: Float get() = hudState.throttle
        override fun setThrottle(value: Float) = onThrottleChange(value)
        override fun act(action: com.rm.apogee.input.PadAction) = padAction(action)
        override fun stageHold(fraction: Float) { hudState.stageHold = fraction }
        override fun used() {
            hudState.padActive = true
            hudState.mapBurnButton = mapButton(com.rm.apogee.input.PadAction.MAP_BURN)
            hudState.mapPickButton = mapButton(com.rm.apogee.input.PadAction.MAP_PICK)
        }
    }

    private fun mapButton(action: com.rm.apogee.input.PadAction): String? =
        padConfig.bindings.buttonFor(com.rm.apogee.input.PadLayer.MAP, action)?.label?.substringBefore(" (")

    /** What the map's burn tool works. */
    private val mapToolTarget = object : com.rm.apogee.game.MapToolTarget {
        override val selection get() = session?.mapSelection ?: com.rm.apogee.game.MapSelection()
        override val hasBurn get() = session?.hasBurn == true
        override val canWarp get() = session?.burnReadout?.canWarp == true
        override val canAuto get() = session?.burnReadout?.canAuto == true
        override fun placeMarker() = session?.placeMapMarker() == true
        override fun slideMarker(share: Double) { session?.slideMapMarker(share) }
        override fun step(by: Int) { session?.stepMapSelection(by) }
        override fun choose(key: String) { session?.selectMapObject(key) }
        override fun act(action: com.rm.apogee.game.MapAction) = ask { it.actOnMapSelection(action) }
        override fun dismiss() { session?.dismissMapSelection() }
        override fun nudge(row: com.rm.apogee.game.BurnRow, metresPerSecond: Double) = ask {
            when (row) {
                com.rm.apogee.game.BurnRow.PRO -> it.nudgeBurn(metresPerSecond, 0.0, 0.0)
                com.rm.apogee.game.BurnRow.NRM -> it.nudgeBurn(0.0, metresPerSecond, 0.0)
                com.rm.apogee.game.BurnRow.RAD -> it.nudgeBurn(0.0, 0.0, metresPerSecond)
                else -> Unit
            }
        }
        override fun shift(seconds: Double) = ask { it.shiftBurn(seconds) }
        override fun edited() = ask { it.burnEdited() }
        override fun deleteBurn() = ask { it.deleteBurn() }
        override fun warpToBurn() = ask { it.warpToBurn() }
        override fun toggleAuto() = ask { it.setAutopilot(!it.localAutoBurn, it.localAutoLand) }
        private fun ask(what: suspend (GameSession) -> Unit) { session?.let { s -> scope.launch { what(s) } } }
    }

    /** The controller's way into the map's burn tool. */
    private val padPanel = object : com.rm.apogee.input.PadPanel {
        override val open get() = hudState.mapMode && hudState.mapTool.isOpen
        override fun press(key: com.rm.apogee.game.MapKey) = hudState.mapTool.press(key, mapToolTarget, keys = false)
        override fun release(key: com.rm.apogee.game.MapKey) = hudState.mapTool.release(key)
        override fun tick(dt: Double, x: Float, y: Float) { stickX = x; stickY = y }
    }
    private var stickX = 0f
    private var stickY = 0f
    private var mapToolAt = 0L

    /** Runs the map's burn tool once a frame, with its card and panel kept up with it. */
    private fun mapToolTick(now: Long) {
        val tool = hudState.mapTool
        val dt = ((now - mapToolAt) / 1e9).coerceIn(0.0, 0.1)
        mapToolAt = now
        val x = stickX; val y = stickY
        stickX = 0f; stickY = 0f
        if (!tool.isOpen) return
        val current = session
        // The crash card has the controller and Esc.
        if (current == null || !hudState.mapMode || hudState.telemetry.destroyed != null) { tool.close(mapToolTarget); return }
        if (padMode() != com.rm.apogee.input.PadMode.FLIGHT) { tool.letGo(); return }
        tool.tick(dt, x, y, mapToolTarget)
        hudState.mapSelection = current.mapSelection
        hudState.burn = current.burnReadout
    }

    /** What a controller's button or a key opens on the map: the burn tool, or the card of what's in the middle. */
    private fun openMapTool(pick: Boolean, keys: Boolean) {
        val current = session?.takeIf { hudState.mapMode } ?: return
        val tool = hudState.mapTool
        if (pick) {
            current.mapPickCentre(gestures.width, gestures.height)
            tool.card(mapToolTarget, keys)
        } else tool.toggle(mapToolTarget, keys)
        if (tool.isOpen && keysDown.isNotEmpty()) leaveKeys()
    }

    /** What a controller button or a key does once, as it goes down. */
    private fun padAction(action: com.rm.apogee.input.PadAction, keys: Boolean = false) {
        val current = session ?: return
        val power = hudState.power
        when (action) {
            com.rm.apogee.input.PadAction.STAGE -> if (!hudState.isSuit) onStage()
            com.rm.apogee.input.PadAction.THROTTLE_FULL -> onThrottleChange(1f)
            com.rm.apogee.input.PadAction.THROTTLE_CUT -> onThrottleChange(0f)
            com.rm.apogee.input.PadAction.SAS -> onToggleSas()
            com.rm.apogee.input.PadAction.SAS_LIST -> if (!hudState.panelOpen && hudState.telemetry.destroyed == null) hudState.sasPickerOpen = true
            com.rm.apogee.input.PadAction.RCS -> onToggleRcs()
            com.rm.apogee.input.PadAction.STICK_MODE -> if (hudState.rcsArmed) onStickMode(!hudState.rcsSlide)
            com.rm.apogee.input.PadAction.STEERING -> onSteering(!hudState.steerByScreen)
            com.rm.apogee.input.PadAction.CRUISE -> if (hudState.canCruise) onCruise(power?.cruising != true)
            com.rm.apogee.input.PadAction.KEEPER -> if (power != null) onStationKeep()
            com.rm.apogee.input.PadAction.AUTO_LAND ->
                if (hudState.canLand || hudState.autoLanding || hudState.landing?.canAuto == true) {
                    scope.launch { current.setAutopilot(current.localAutoBurn, !current.localAutoLand) }
                }
            com.rm.apogee.input.PadAction.BRAKES -> onToggleBrakes()
            com.rm.apogee.input.PadAction.DEPLOY -> onToggleGear()
            com.rm.apogee.input.PadAction.FLAPS -> if (hudState.hasFlaps) onToggleFlaps()
            com.rm.apogee.input.PadAction.REVERSE -> onToggleReverse()
            com.rm.apogee.input.PadAction.GROUP_1 -> scope.launch { current.toggleGroup(1) }
            com.rm.apogee.input.PadAction.GROUP_2 -> scope.launch { current.toggleGroup(2) }
            com.rm.apogee.input.PadAction.GROUP_3 -> scope.launch { current.toggleGroup(3) }
            com.rm.apogee.input.PadAction.LIGHTS -> scope.launch { current.toggleLights() }
            com.rm.apogee.input.PadAction.HOOK -> when {
                power == null || !power.hasWinch -> Unit
                power.hooked -> scope.launch { current.releaseLine() }
                power.canHook.isNotEmpty() -> scope.launch { current.hook() }
            }
            com.rm.apogee.input.PadAction.WINCH -> if (power?.hooked == true) onWinch()
            com.rm.apogee.input.PadAction.DOCK -> if (hudState.canJoin) onJoin()
            com.rm.apogee.input.PadAction.RIGHT -> if (power?.canRight == true) scope.launch { current.rightCraft() }
            com.rm.apogee.input.PadAction.MAP -> onToggleMap()
            com.rm.apogee.input.PadAction.MAP_FOCUS -> onMapFocus()
            com.rm.apogee.input.PadAction.MAP_PICK -> openMapTool(pick = true, keys)
            com.rm.apogee.input.PadAction.MAP_BURN -> openMapTool(pick = false, keys)
            com.rm.apogee.input.PadAction.NAV_FRAME -> scope.launch { current.cycleNavFrame() }
            com.rm.apogee.input.PadAction.CAMERA_MODE -> if (!hudState.mapMode) onCameraMode()
            com.rm.apogee.input.PadAction.WARP_FASTER, com.rm.apogee.input.PadAction.WARP_SLOWER, com.rm.apogee.input.PadAction.WARP_NORMAL -> {
                val next = com.rm.apogee.input.FlightKeys.warpRate(
                    action, hudState.warpRequested, hudState.warpAllowed, hudState.canPause, WARP_STEPS,
                ) ?: return
                scope.launch { current.setWarp(next) }
            }
            com.rm.apogee.input.PadAction.FLIGHT_MENU -> hudState.exitMenuOpen = true
            com.rm.apogee.input.PadAction.JUMP -> if (hudState.isSuit) scope.launch { current.jump() }
            com.rm.apogee.input.PadAction.GRAB -> when {
                !hudState.isSuit || power == null -> Unit
                power.onLadder -> scope.launch { current.grab(false) }
                power.canGrab -> scope.launch { current.grab(true) }
            }
            // With no seat in reach, the same button climbs out onto a deck.
            com.rm.apogee.input.PadAction.BOARD -> when {
                !hudState.isSuit || power == null -> Unit
                power.boardable.isNotEmpty() -> scope.launch { current.board() }
                power.climbOnto.isNotEmpty() -> scope.launch { current.climbOut() }
            }
            com.rm.apogee.input.PadAction.SWIM_DOWN -> if (hudState.isSuit && power?.ballast?.let { it >= 0f } == true) onBallast(1)
            com.rm.apogee.input.PadAction.SWIM_UP -> if (hudState.isSuit && power?.ballast?.let { it >= 0f } == true) onBallast(-1)
            com.rm.apogee.input.PadAction.FLAG -> if (hudState.isSuit) scope.launch { current.plantFlag() }
            else -> Unit
        }
    }

    /** Back in flight closes what's open over it, or brings up the flight menu. */
    private fun flightBack() {
        if (flightControllerOpen) { flightControllerOpen = false; return }
        if (flightSettingsOpen) { flightSettingsOpen = false; return }
        if (!hudState.panelOpen && hudState.mapTool.isOpen) { hudState.mapTool.close(mapToolTarget); return }
        if (!hudState.closePanel()) hudState.exitMenuOpen = true
    }

    init {
        careerMode = settings.careerMode
        // Stock designs in free play only, so there's something to fly before building anything.
        sandboxCraft.seedStockDesigns(StockParts.catalog)
        serverName = "${settings.playerName}'s Game"
        detectedTier = settings.lastDetectedTier
        // Someone who has played already has seen enough not to be welcomed.
        if (!settings.welcomed && (sandboxSlots.list().any { it.lastSaved != 0L } || careerSlots.list().any { it.lastSaved != 0L } || settings.isTutorialDone("first-flight"))) {
            settings.welcomed = true
        }
        welcomed = settings.welcomed
        welcomeName = settings.playerName.takeIf { it != "Pilot" } ?: ""

        // As many sound voices as the device's tier can carry.
        com.rm.apogee.audio.AudioEngine.start(
            when (settings.effectiveTier) {
                com.rm.apogee.render.QualityTier.LOW -> 16
                com.rm.apogee.render.QualityTier.HIGH -> 48
                else -> 32
            },
        )
        com.rm.apogee.audio.AudioEngine.busGains(settings.busGains())
        scope.launch { playMusic() }
    }

    /** The app's in the background, where nothing's heard. */
    private var inBackground = false

    /** Keeps the music to what's going on, a few times a second for as long as the app runs. */
    private suspend fun playMusic() {
        val music = MusicKeeper()
        var last = System.nanoTime()
        while (true) {
            kotlinx.coroutines.delay(MUSIC_EVERY_MILLIS)
            val now = System.nanoTime()
            // Time away in the background isn't counted.
            val dt = ((now - last) / 1e9).coerceIn(0.0, 1.0)
            last = now
            if (inBackground) continue
            val flight = session.takeIf { appScreen == AppScreen.FLIGHT }
            val cue = music.next(
                com.rm.apogee.audio.AudioEngine.sounding,
                MusicScene.Now(
                    volume = (settings.masterVolume * settings.musicVolume).toDouble(),
                    flying = appScreen == AppScreen.FLIGHT,
                    paused = flight != null && flight.connected && flight.viewWarp <= 0.0,
                    // A tutorial's step with a control to press isn't a calm one.
                    calm = flight != null && flight.musicCalm && tutorialRun?.line?.point == null,
                    sudden = flight?.musicSudden ?: false,
                    nearHome = flight?.musicNearHome ?: true,
                ),
                dt,
            )
            if (cue != null) com.rm.apogee.audio.AudioEngine.music(cue)
            mixFromSettings()
        }
    }

    /** The mix follows the settings as they're moved. */
    private fun mixFromSettings() {
        val gains = settings.busGains()
        if (gains.contentEquals(lastBusGains)) return
        lastBusGains = gains
        com.rm.apogee.audio.AudioEngine.busGains(gains)
    }

    /** Every screen, one at a time, over the world's surface when there is one. */
    @Composable
    fun Content() {
            LaunchedEffect(Unit) {
                if (host.fullscreenMenus) host.fullscreen(true)
                if (!careerMode && appScreen in quickMenus) refreshQuickLaunch()
            }
            com.rm.apogee.ui.theme.ApogeeColors.colourBlind = settings.colourBlind
            ApogeeTheme(textScale = settings.textScale) {
              androidx.compose.runtime.CompositionLocalProvider(
                  com.rm.apogee.ui.LocalSavesToFiles provides host.savesToFiles,
                  com.rm.apogee.ui.LocalWeatherSetting provides { session?.weatherSetting ?: settings.weatherIntensity },
              ) {
                // Back follows AppScreen.parent. Flight has no parent, so a stray gesture can't
                // throw away a flight.
                BackHandler(enabled = appScreen.parent != null) {
                    navigateTo(appScreen.parent ?: AppScreen.MENU)
                }
                // In flight, Back closes what's open, or brings up the flight menu.
                BackHandler(enabled = appScreen == AppScreen.FLIGHT) { if (session != null) flightBack() }
                // The HUD's values each display frame, while there's a world. withFrameNanos needs
                // the frame clock LaunchedEffect carries. Screen-space values (labels, markers,
                // the map cursor) update here so they don't trail the camera.
                if (appScreen.needsWorldSurface) {
                    LaunchedEffect(Unit) {
                        while (true) {
                            withFrameNanos { }
                            frameTick()
                        }
                    }
                }
                androidx.compose.foundation.layout.Box(androidx.compose.ui.Modifier.fillMaxSize()) {
                if (appScreen.needsWorldSurface && host.worldInputInCompose && worldInputEnabled) WorldInputLayer(gestures)

                when (appScreen) {
                    AppScreen.MENU -> {
                        MainMenuScreen(::navigateTo, onQuit = if (host.canQuit) host::quit else null)
                        if (!welcomed) com.rm.apogee.ui.screens.WelcomeDialog(
                            name = welcomeName,
                            onName = { welcomeName = it },
                            onFirstFlight = {
                                endWelcome()
                                if (careerMode) switchMode(false)
                                com.rm.apogee.game.tutorial.Tutorials.all.first().let(::startTutorial)
                            },
                            onSandbox = { endWelcome(); switchMode(false); navigateTo(AppScreen.PLAY) },
                            onCareer = { endWelcome(); switchMode(true); navigateTo(AppScreen.PLAY) },
                        )
                    }
                    AppScreen.PLAY -> PlayScreen(
                        ::navigateTo, settings.launchTime, { settings.launchTime = it },
                        career = careerMode,
                        onCareer = ::switchMode,
                        program = careerState,
                        pinned = careerGoal,
                        onUnlock = { programAt = it; navigateTo(AppScreen.PROGRAM) },
                        networked = host.networked,
                        worldName = worldsShown.firstOrNull { it.id == currentSlot.id }?.name ?: currentSlot.name,
                        onBack = ::goBack,
                    )
                    AppScreen.WORLDS -> com.rm.apogee.ui.screens.WorldsScreen(
                        worlds = worldsShown,
                        current = currentSlot.id,
                        career = careerMode,
                        actions = com.rm.apogee.ui.screens.WorldActions(
                            onPlay = ::playWorld,
                            onNew = ::newWorld,
                            onRename = ::renameWorld,
                            onDelete = ::deleteWorld,
                            onExport = ::exportWorld,
                            onImport = { host.pickSharedCraft() },
                        ),
                        whenSaved = { host.dateTime(it) },
                        onBack = ::goBack,
                    )
                    AppScreen.PROGRAM -> careerState?.let { state ->
                        com.rm.apogee.ui.screens.ProgramScreen(
                            state = state,
                            firsts = worldFirsts,
                            me = settings.clientId,
                            onUnlock = { id ->
                                val refused = openSoloWorld().unlock(settings.clientId, id)
                                saveSoloWorld()
                                refreshProgram()
                                refused
                            },
                            pinned = careerGoal,
                            onPin = { feat -> pin(currentSlot.id, feat); careerGoal = pinnedIn(currentSlot.id, state) },
                            logbook = logbook,
                            onTour = { navigateTo(AppScreen.GRAND_TOUR) },
                            onClose = ::goBack,
                            startAt = programAt,
                        )
                    }
                    AppScreen.GRAND_TOUR -> careerState?.let { state ->
                        state.grandTour?.let { com.rm.apogee.ui.screens.GrandTourScreen(it, state, logbook, craftPictures, onClose = ::goBack) }
                    }
                    AppScreen.LOGBOOK -> logbook?.let { com.rm.apogee.ui.screens.LogbookScreen(it, placesFound, onClose = ::goBack) }
                    AppScreen.RESUME_FLIGHT -> com.rm.apogee.ui.screens.ResumeFlightScreen(
                        craft = resumeCraft,
                        onFly = { id ->
                            // Claimed, in case an older save had it under another owner.
                            val world = openSoloWorld()
                            world.vessel(com.rm.apogee.core.craft.VesselId(id))?.let {
                                world.claim(it, settings.clientId)
                                it.ownerName = settings.playerName
                            }
                            pendingResume = id
                            pendingMode = SessionMode.Solo
                            navigateTo(AppScreen.FLIGHT)
                        },
                        onReset = { id ->
                            openSoloWorld().resetToSite(com.rm.apogee.core.craft.VesselId(id))
                            saveSoloWorld()
                            refreshResumeCraft()
                        },
                        onRemove = { id ->
                            openSoloWorld().destroy(com.rm.apogee.core.craft.VesselId(id), com.rm.apogee.core.world.World.REMOVED_REASON)
                            saveSoloWorld()
                            refreshResumeCraft()
                        },
                        onBack = ::goBack,
                        pictures = partThumbnails.pictures,
                        onShow = { id ->
                            openSoloWorld().vessel(com.rm.apogee.core.craft.VesselId(id))?.let { partThumbnails.requestLargeCraft(it.design, StockParts.catalog) }
                        },
                    )
                    AppScreen.QUICK_LAUNCH -> com.rm.apogee.ui.screens.QuickLaunchScreen(
                        entries = quickEntries,
                        pictures = partThumbnails.pictures,
                        chosen = quickCraft,
                        onChoose = { quickCraft = it; settings.quickCraft = it },
                        site = quickSite,
                        automatic = quickEntries.firstOrNull { it.saved.fileName == quickCraft }
                            ?.let { World.launchSiteFor(it.design, StockParts.catalog).displayName } ?: "the pad",
                        bases = quickBases,
                        onSite = { quickSite = it; settings.quickSite = it ?: "" },
                        onLaunch = ::quickLaunch,
                        onBack = ::goBack,
                        onShow = { file -> quickEntries.firstOrNull { it.saved.fileName == file }?.let { partThumbnails.requestLargeCraft(it.design, StockParts.catalog) } },
                    )
                    AppScreen.TUTORIALS -> com.rm.apogee.ui.screens.TutorialsScreen(
                        tutorials = com.rm.apogee.game.tutorial.Tutorials.all,
                        isDone = { settings.isTutorialDone(it) },
                        onStart = ::startTutorial,
                        onBack = ::goBack,
                    )
                    AppScreen.CREW -> com.rm.apogee.ui.screens.CrewScreen(
                        crewList,
                        onVisor = { id, visor ->
                            openSoloWorld().setVisor(id, visor)
                            saveSoloWorld()
                            refreshCrew()
                        },
                        onBack = ::goBack,
                    )
                    AppScreen.SETTINGS -> SettingsScreen(
                        settings, detectedTier, onBack = ::goBack,
                        canScaleRender = host.canScaleRender,
                        controllerName = controllerName,
                        onController = { navigateTo(AppScreen.CONTROLLER) },
                        fullScreen = if (host.canFullScreen) host.isFullScreen else null,
                        autoInterfaceScale = host.autoInterfaceScale,
                        onFullScreen = host::setFullScreen,
                    )
                    AppScreen.CONTROLLER -> com.rm.apogee.ui.screens.ControllerScreen(
                        settings, pad, controllerName, onBack = ::goBack,
                    )
                    AppScreen.ABOUT -> AboutScreen(onBack = ::goBack)
                    AppScreen.FLIGHT -> {
                    if (flightSettingsOpen) {
                        if (flightControllerOpen) com.rm.apogee.ui.screens.ControllerScreen(
                            settings, pad, controllerName, onBack = { flightControllerOpen = false },
                        ) else SettingsScreen(
                            settings, detectedTier, onBack = { flightSettingsOpen = false },
                            canScaleRender = host.canScaleRender,
                            controllerName = controllerName,
                            onController = { flightControllerOpen = true },
                            fullScreen = if (host.canFullScreen) host.isFullScreen else null,
                            autoInterfaceScale = host.autoInterfaceScale,
                            onFullScreen = host::setFullScreen,
                            inGame = true,
                        )
                    } else {
                    FlightScreen(
                        hud = hudState,
                        controlOpacity = settings.controlOpacity,
                        showDebugOverlay = settings.showDebugOverlay,
                        leftHandMode = settings.leftHandMode,
                        fadeWhenIdle = settings.fadeWhenIdle,
                        hideTouchStick = settings.padHideTouch && hudState.padActive,
                        onThrottleChange = ::onThrottleChange,
                        onAttitude = ::onAttitude,
                        onRoll = ::onRoll,
                        onStage = ::onStage,
                        onToggleSas = ::onToggleSas,
                        onSasMode = { mode ->
                            hudState.sasEnabled = true
                            session?.let { s -> scope.launch { s.setSasMode(mode) } }
                        },
                        onCycleFrame = {
                            session?.let { s -> scope.launch { s.cycleNavFrame() } }
                        },
                        targetChoices = { session?.targetChoices() ?: emptyList() },
                        mapLabels = { w, h, density -> session?.mapLabels(w, h, density) ?: emptyList() },
                        onMapSelect = { key -> session?.selectMapObject(key) },
                        onWarpAnswer = { id, allow -> session?.let { s -> scope.launch { s.answerWarp(id, allow) } } },
                        onTarget = { id -> session?.let { s -> scope.launch { s.setTarget(id) } } },
                        onToggleBrakes = ::onToggleBrakes,
                        onToggleRcs = ::onToggleRcs,
                        onToggleReverse = ::onToggleReverse,
                        onToggleDeploy = ::onToggleDeploy,
                        onToggleGear = ::onToggleGear,
                        onUndock = { part -> session?.let { s -> scope.launch { s.undock(part) } } },
                        onFound = { founded -> session?.let { s -> scope.launch { s.found(founded) } } },
                        onRefuel = { on -> session?.let { s -> scope.launch { s.refuel(on) } } },
                        onUnload = { on -> session?.let { s -> scope.launch { s.unload(on) } } },
                        onRefine = { base, on -> session?.let { s -> scope.launch { s.refine(base, on) } } },
                        onToggleDrill = ::onToggleDrill,
                        onToggleRefine = ::onToggleRefine,
                        onDive = { onBallast(1) },
                        onRise = { onBallast(-1) },
                        onHoldDepth = ::onToggleHoldDepth,
                        onToggleFlaps = ::onToggleFlaps,
                        onGroup = { group -> session?.let { s -> scope.launch { s.toggleGroup(group) } } },
                        onWinch = ::onWinch,
                        onStationKeep = ::onStationKeep,
                        onLights = { session?.let { s -> scope.launch { s.toggleLights() } } },
                        onLightMode = { mode -> session?.let { s -> scope.launch { s.setLights(mode) } } },
                        onHook = { session?.let { s -> scope.launch { s.hook() } } },
                        onReleaseLine = { session?.let { s -> scope.launch { s.releaseLine() } } },
                        onRightCraft = { session?.let { s -> scope.launch { s.rightCraft() } } },
                        onCruise = ::onCruise,
                        onDockPilot = { who ->
                            session?.let { s ->
                                val shared = s.sharedWith ?: return@let
                                val pilot = when (who) { "me" -> s.myId; "them" -> shared.otherId; else -> "" }
                                scope.launch { s.setDockPilot(pilot) }
                            }
                        },
                        onWeatherWarning = ::onWeatherWarning,
                        onStickMode = ::onStickMode,
                        onSteering = ::onSteering,
                        onCameraMode = ::onCameraMode,
                        onToggleMap = ::onToggleMap,
                        onMapFocus = ::onMapFocus,
                        onJoin = ::onJoin,
                        onExit = { navigateTo(if (tutorialFlight) AppScreen.TUTORIALS else AppScreen.PLAY) },
                        onAssembly = if (session?.assemblyDesign != null) ::returnToAssembly else null,
                        onSettings = { releaseKeys(); gestures.cancel(); flightSettingsOpen = true },
                        craftPictures = craftPictures,
                        controlHint = ::controlHint,
                        onTutorialKeep = { tutorialRun = null; hudState.tutorial = null },
                        onTutorials = { navigateTo(AppScreen.TUTORIALS) },
                        rewind = com.rm.apogee.ui.screens.RewindActions(
                            onSavePoint = ::takeSavePoint,
                            onLoadSavePoint = ::loadSavePoint,
                            onRevert = ::revertToLaunch,
                            onRestart = { flownTutorial?.let(::startTutorial) },
                        ),
                        onWarp = { rate -> session?.let { s -> scope.launch { s.setWarp(rate) } } },
                        me = settings.clientId,
                        onUnlock = { id ->
                            // Checked here for an instant answer, then asked of the server.
                            val state = hudState.career
                            val node = com.rm.apogee.core.career.TechTree.stock.node(id)
                            val why = when {
                                state == null -> "Not a career"
                                node == null -> "No such node"
                                else -> state.blocker(com.rm.apogee.core.career.TechTree.stock, node)
                            }
                            if (why == null) session?.let { s -> scope.launch { s.unlock(id) } }
                            why
                        },
                        onPin = { feat ->
                            flownCareer?.let { pin(it, feat) }
                            hudState.goal = goalInFlight(hudState.career)
                        },
                        crewActions = com.rm.apogee.ui.components.CrewActions(
                            onEva = { id -> session?.let { s -> scope.launch { s.eva(id) } }; hudState.statusOpen = null },
                            onMove = { id -> session?.let { s -> scope.launch { s.moveCrew(id) } } },
                            onBoard = { session?.let { s -> scope.launch { s.board() } } },
                            onJump = { session?.let { s -> scope.launch { s.jump() } } },
                            onGrab = { on -> session?.let { s -> scope.launch { s.grab(on) } } },
                            onFlag = { session?.let { s -> scope.launch { s.plantFlag() } } },
                            onClimbOut = { session?.let { s -> scope.launch { s.climbOut() } } },
                        ),
                        burnActions = com.rm.apogee.ui.components.BurnActions(
                            onNudge = { p, n, r -> session?.let { s -> scope.launch { s.nudgeBurn(p, n, r) } } },
                            onShift = { dt -> session?.let { s -> scope.launch { s.shiftBurn(dt) } } },
                            onEdited = { session?.let { s -> scope.launch { s.burnEdited() } } },
                            onDelete = { session?.let { s -> scope.launch { s.deleteBurn() } } },
                            onWarpTo = { session?.let { s -> scope.launch { s.warpToBurn() } } },
                            onMapSelect = { key -> session?.selectMapObject(key) },
                            onMapDismiss = { session?.dismissMapSelection() },
                            onMapAction = { action -> session?.let { s -> scope.launch { s.actOnMapSelection(action) } } },
                            onAutoBurn = { on -> session?.let { s -> scope.launch { s.setAutopilot(on, s.localAutoLand) } } },
                            onAutoLand = { on -> session?.let { s -> scope.launch { s.setAutopilot(s.localAutoBurn, on) } } },
                        ),
                        craftChoices = { session?.myCraft() ?: emptyList() },
                        currentCraft = { session?.controlledCraft },
                        onFlyCraft = { id -> session?.let { s -> scope.launch { s.flyCraft(id) } } },
                        onRemoveCraft = { id -> session?.let { s -> scope.launch { s.removeCraft(id) } } },
                        onRetire = ::onRetire,
                        onSendChat = { text -> session?.let { s -> scope.launch { s.sendChat(text) } } },
                        onKick = { id -> session?.let { s -> scope.launch { s.kick(id) } } },
                        onJoinWithPassword = ::joinWithPassword,
                    )
                    // Joined someone's game: what to fly, over the flight as it loads.
                    // hudState's flags are state, so this shows once the welcome lands.
                    session?.takeIf { it.choosingCraft && !hudState.connecting && hudState.connectionError == null }?.let { joined -> JoinCraft(joined) }
                    }
                    }
                    AppScreen.BUILDER -> builderSession?.let { builder ->
                        // The Building tutorial looks at what's built a few times a second.
                        val run = tutorialRun
                        if (run != null && tutorialBuild) {
                            androidx.compose.runtime.LaunchedEffect(builder, run) {
                                var staged = false
                                while (true) {
                                    staged = staged || builder.stagingMode
                                    val view = com.rm.apogee.game.tutorial.TutorialView(
                                        builder = com.rm.apogee.game.tutorial.BuilderView.of(builder.builder.design, StockParts.catalog, staged),
                                    )
                                    run.tick(view, System.nanoTime() / 1e9)
                                    builderTutorialLine = run.line
                                    kotlinx.coroutines.delay(200)
                                }
                            }
                        }
                        BuilderScreen(
                            session = builder,
                            catalog = StockParts.catalog,
                            settings = settings,
                            pictures = partThumbnails.pictures,
                            onExit = { navigateTo(if (tutorialBuild) AppScreen.TUTORIALS else AppScreen.PLAY) },
                            tutorialLine = if (tutorialBuild) builderTutorialLine else null,
                            onLaunch = ::launchFromBuilder,
                            onShare = ::shareCraft,
                            onOpenShared = { host.pickSharedCraft() },
                        )
                    }
                    AppScreen.HOST_GAME -> HostGameScreen(
                        playerName = settings.playerName,
                        onPlayerNameChange = { name ->
                            // The game's name follows until it's been given one of its own.
                            if (serverName == "${settings.playerName}'s Game") serverName = "${name.take(32)}'s Game"
                            settings.playerName = name.take(32)
                        },
                        serverName = serverName,
                        onServerNameChange = { serverName = it },
                        password = hostPassword,
                        onPasswordChange = { hostPassword = it.take(32) },
                        career = careerMode,
                        onCareer = ::switchMode,
                        site = settings.hostSite.ifBlank { null },
                        onSite = { settings.hostSite = it ?: "" },
                        launchTime = settings.launchTime,
                        onLaunchTime = { settings.launchTime = it },
                        warp = settings.hostWarp,
                        onWarp = { settings.hostWarp = it },
                        onStartHosting = {
                            // For the notice that it's still going while the app's out of sight.
                            host.askForNotices()
                            hostingSince = System.nanoTime()
                            pendingMode = SessionMode.Host(serverName.ifBlank { "Apogee Game" })
                            // A career has no stock rocket to start on.
                            pendingLaunchSite = if (careerMode) null else settings.hostSite.ifBlank { null }
                            navigateTo(AppScreen.FLIGHT)
                        },
                        onBack = ::goBack,
                    )

                    AppScreen.JOIN_GAME -> JoinGameScreen(
                        browser = serverBrowser,
                        connectingTo = connectingTo,
                        error = joinError,
                        manualAddress = manualAddress,
                        onManualAddressChange = { manualAddress = it },
                        defaultPort = GameSession.DEFAULT_PORT,
                        onJoin = ::joinServer,
                        onJoinAddress = ::joinAddress,
                        playerName = settings.playerName,
                        onPlayerNameChange = { settings.playerName = it.take(32) },
                        onBack = ::goBack,
                    )
                }
                universeNotice?.let { notice ->
                    androidx.compose.material3.AlertDialog(
                        onDismissRequest = { universeNotice = null },
                        title = { androidx.compose.material3.Text(notice.title) },
                        text = { androidx.compose.material3.Text(notice.text) },
                        confirmButton = {
                            androidx.compose.material3.TextButton(onClick = { universeNotice = null }) { androidx.compose.material3.Text("OK") }
                        },
                    )
                }
                }
              }
            }
    }

    /**
     * An empty renderer under Quick Launch's list, only there to draw the craft pictures, since
     * the menus don't otherwise run GL. The menu covers it.
     */
    private var pictureRenderer: GlRenderer? = null

    private fun showPictureSurface() {
        if (pictureRenderer != null || renderer != null) return
        val drawer = GlRenderer({ host.detectTier() }, FrameBus()) { tier -> settings.lastDetectedTier = tier }
        drawer.thumbnails = partThumbnails
        pictureRenderer = drawer
        host.showSurface(drawer, gestures)
    }

    private fun hidePictureSurface() {
        if (pictureRenderer == null) return
        host.hideSurface()
        pictureRenderer = null
    }

    /** Back a screen, from a Back button or the system's back. */
    private fun goBack() = navigateTo(appScreen.parent ?: AppScreen.MENU)

    fun navigateTo(target: AppScreen) {
        if (target == appScreen) return
        if (appScreen == AppScreen.BUILDER && builderSession?.saveWorking() == false) {
            host.toast("Couldn't save assembly. Your edits are still open.")
            return
        }
        if (refuses(target)) return
        val wasInWorld = appScreen.needsWorldSurface
        val wasBrowsing = appScreen == AppScreen.JOIN_GAME
        if (target !in quickMenus || careerMode) cancelQuickPreparation()
        if (target != AppScreen.PROGRAM) programAt = null
        appScreen = target
        if (target == AppScreen.QUICK_LAUNCH || target == AppScreen.RESUME_FLIGHT || target == AppScreen.GRAND_TOUR) showPictureSurface() else hidePictureSurface()
        if (target == AppScreen.RESUME_FLIGHT) refreshResumeCraft()
        if (target == AppScreen.CREW) refreshCrew()
        if (target == AppScreen.PLAY || target == AppScreen.PROGRAM) refreshProgram()
        if (target == AppScreen.PROGRAM || target == AppScreen.LOGBOOK) refreshLogbook()
        if (target == AppScreen.PLAY || target == AppScreen.WORLDS) refreshWorlds()

        // Discovery holds a multicast lock and a socket, so it only runs while the browser is up.
        if (target == AppScreen.JOIN_GAME) {
            joinError = null
            if (manualAddress.isEmpty()) manualAddress = settings.lastServerAddress
            serverBrowser.start(scope)
        } else if (wasBrowsing) {
            serverBrowser.stop()
        }

        when {
            // Builder and flight use different sessions, so moving between them tears one down
            // and builds the other.
            target.needsWorldSurface && wasInWorld -> {
                leaveWorld()
                enterWorld(target)
            }
            target.needsWorldSurface -> enterWorld(target)
            wasInWorld -> leaveWorld()
        }
        if (!careerMode && target in quickMenus) refreshQuickLaunch()
        if (!target.needsWorldSurface) {
            tutorialRun = null
            tutorialFlight = false
            tutorialBuild = false
            builderTutorialLine = null
        }
    }

    /** Whether [target] needs a universe that can't be played. Says why, and drops what was to be flown. */
    private fun refuses(target: AppScreen): Boolean {
        when (target) {
            AppScreen.RESUME_FLIGHT, AppScreen.CREW, AppScreen.PROGRAM, AppScreen.GRAND_TOUR, AppScreen.LOGBOOK -> openSoloWorld()
            // Straight from a flight the craft is already off the world, so let it in: the launch asks again.
            AppScreen.BUILDER -> if (tutorialBuild || session != null) return false else openSoloWorld()
            AppScreen.FLIGHT -> if (pendingMode is SessionMode.Solo || pendingMode is SessionMode.Host) openSoloWorld() else return false
            // Read off the main thread, and refused when that's done. See refreshQuickLaunch.
            AppScreen.QUICK_LAUNCH -> Unit
            else -> return false
        }
        val refusal = soloRefusal ?: return false
        universeNotice = refusal
        pendingLaunchDesign = null
        pendingLaunchSite = null
        pendingFresh = false
        pendingResume = null
        pendingShared = null
        pendingMode = SessionMode.Solo
        return true
    }

    /** Starts [tutorial] in a world of its own, or over again from its own flight. */
    private fun startTutorial(tutorial: com.rm.apogee.game.tutorial.Tutorial) {
        flownTutorial = tutorial
        val catalog = StockParts.catalog
        when (val start = tutorial.start) {
            is com.rm.apogee.game.tutorial.TutorialStart.OnSite -> {
                pendingLaunchDesign = start.craft(catalog)
                pendingLaunchSite = start.siteId
                pendingMode = SessionMode.Tutorial(com.rm.apogee.game.tutorial.TutorialWorld.fresh(catalog), null)
            }
            is com.rm.apogee.game.tutorial.TutorialStart.InOrbit -> {
                val (world, craft) = com.rm.apogee.game.tutorial.TutorialWorld.inOrbit(start, catalog, settings.clientId)
                pendingMode = SessionMode.Tutorial(world, craft)
            }
            com.rm.apogee.game.tutorial.TutorialStart.Builder -> {
                tutorialRun = com.rm.apogee.game.tutorial.TutorialRun(tutorial)
                tutorialBuild = true
                navigateTo(AppScreen.BUILDER)
                return
            }
        }
        tutorialRun = com.rm.apogee.game.tutorial.TutorialRun(tutorial)
        if (appScreen == AppScreen.FLIGHT) {
            leaveWorld()
            enterWorld(AppScreen.FLIGHT)
        } else {
            navigateTo(AppScreen.FLIGHT)
        }
    }

    // --- sharing craft ------------------------------------------------------------

    /** A shared craft opened from outside, to put on the floor when the builder comes up. */
    private var pendingShared: CraftDesign? = null

    /** The craft on the floor, as a file, out through the share sheet (or a download). */
    private fun shareCraft() {
        val builder = builderSession ?: return
        val design = builder.builder.design
        if (design.parts.isEmpty()) return
        runCatching { host.shareCraft(design.name, craftStore.encode(design)) }
            .onFailure { builder.statusMessage = "Couldn't share it: ${it.message}" }
    }

    /**
     * Opens a shared craft file ([text], or null if it couldn't be read): checked, saved under a
     * free name and opened in the builder. Unknown parts get it refused, with why.
     */
    private fun endWelcome() {
        settings.playerName = welcomeName.trim().ifBlank { "Pilot" }
        serverName = "${settings.playerName}'s Game"
        settings.welcomed = true
        welcomed = true
    }

    /** The worlds of the kind being played, for the Play and Worlds screens. */
    private var worldsShown by mutableStateOf(emptyList<com.rm.apogee.core.world.WorldSlots.Slot>())

    private fun refreshWorlds() {
        worldsShown = worldSlots.list()
    }

    /**
     * Runs [change] to the worlds kept, or says [failed] if it can't be done. Throwable, since a
     * full browser storage throws one that isn't an Exception.
     */
    private fun changeWorlds(failed: String, change: () -> Unit): Boolean = try {
        change()
        true
    } catch (e: Throwable) {
        Log.w(TAG, "$failed: ${e.message}")
        host.toast(failed)
        false
    }

    /** Runs [set] on a setting. With no room to keep it, it only lasts until the app closes. */
    private fun rememberSetting(set: () -> Unit) {
        runCatching(set).onFailure { Log.w(TAG, "Couldn't keep a setting: ${it.message}") }
    }

    private fun newWorld(name: String) {
        var made: com.rm.apogee.core.world.WorldSlots.Slot? = null
        changeWorlds("Couldn't make that universe") { made = worldSlots.create(name) }
        made?.let(::playWorld) ?: refreshWorlds()
    }

    private fun renameWorld(slot: com.rm.apogee.core.world.WorldSlots.Slot, name: String) {
        changeWorlds("Couldn't rename ${slot.name}") { worldSlots.rename(slot, name) }
        refreshWorlds()
    }

    /** Plays [slot] from now on: the world being played is saved and let go. */
    private fun playWorld(slot: com.rm.apogee.core.world.WorldSlots.Slot) {
        if (session != null) return
        cancelQuickPreparation()
        saveSoloWorld()
        setSoloWorld(null)
        rememberSetting { if (careerMode) settings.careerWorld = slot.id else settings.sandboxWorld = slot.id }
        refreshProgram()
        refreshWorlds()
    }

    private fun deleteWorld(slot: com.rm.apogee.core.world.WorldSlots.Slot) {
        if (session != null) return
        val playing = slot.id == currentSlot.id
        if (playing) setSoloWorld(null)
        val gone = changeWorlds("Couldn't delete ${slot.name}") {
            saver.delete(savePointKey(slot.id)) { saver.delete(slot.id) { worldSlots.delete(slot) } }
        }
        savePoints.remove(slot.id)
        if (gone) {
            pin(slot.id, null)
            rememberToursShown(com.rm.apogee.core.career.ToursShown.parse(settings.toursShown).within(slot.id, null))
        }
        // Gone, so back to the first, which a delete only empties.
        if (playing && gone) playWorld(worldSlots.list().first())
        else {
            // Still there, and read again as it is now.
            if (playing) refreshProgram()
            refreshWorlds()
        }
    }

    /** Sends [slot]'s save, the world being played saved first. */
    private fun exportWorld(slot: com.rm.apogee.core.world.WorldSlots.Slot) {
        if (slot.id == currentSlot.id) saveSoloWorld()
        val text = worldFolder.read(slot.file) ?: return host.toast("Nothing saved in ${slot.name} yet")
        host.shareWorld(slot.name, text)
    }

    /**
     * A file sent or opened from outside: a world's save becomes a new world of its kind, played
     * from then on, and anything else is read as a craft.
     */
    /** A file opened from outside the app, a world or a craft. [fileName] names a world after it. */
    fun importFile(text: String?, fileName: String? = null) {
        if (text != null && text.contains("\"universeTime\"")) importWorld(text, fileName) else importCraft(text)
    }

    private fun importWorld(text: String, fileName: String?) {
        if (session != null) return host.toast("Go back to the menu to open a universe")
        val save = runCatching { com.rm.apogee.core.world.WorldStore.decode(text) }.getOrElse {
            return host.toast(
                if (it is com.rm.apogee.core.world.NewerSaveException) "That universe is from a newer version" else "That isn't a universe Apogee can read",
            )
        }
        val career = save.mode == com.rm.apogee.core.world.WorldSave.MODE_CAREER
        val slots = if (career) careerSlots else sandboxSlots
        val base = worldNameFrom(fileName) ?: if (career) "Opened career" else "Opened universe"
        val taken = slots.list().map { it.name }.toSet()
        val name = generateSequence(2) { it + 1 }.map { "$base ($it)" }.let { more -> if (base in taken) more.first { it !in taken } else base }
        var made: com.rm.apogee.core.world.WorldSlots.Slot? = null
        changeWorlds("Couldn't keep that universe") { made = slots.create(name, save) }
        val slot = made ?: return
        savePoints.remove(slot.id)
        if (career != careerMode) switchMode(career)
        playWorld(slot)
        navigateTo(AppScreen.WORLDS)
        host.toast("Opened as ${slot.name}")
    }

    /** "Universe-1.apogee-world.json" as "Universe 1", the way it was saved. */
    private fun worldNameFrom(fileName: String?): String? =
        fileName?.substringAfterLast('/')
            ?.removeSuffix(".json")?.removeSuffix(".apogee-world")
            ?.replace('-', ' ')?.replace('_', ' ')?.trim()
            ?.take(32)?.takeIf { it.isNotBlank() }

    fun importCraft(text: String?) {
        // Not mid-flight.
        if (session != null) {
            host.toast("Go back to the menu to open a craft")
            return
        }
        val result = if (text == null) Result.failure(IllegalArgumentException("Couldn't read that file")) else craftStore.decode(text, StockParts.catalog)
        result.onFailure {
            host.toast(it.message ?: "That isn't a craft file")
        }.onSuccess { shared ->
            val design = shared.copy(name = craftStore.freeName(shared.name))
            craftStore.save(design)
            val builder = builderSession
            if (builder != null) builder.openShared(design)
            else {
                pendingShared = design
                navigateTo(AppScreen.BUILDER)
            }
        }
    }

    private val quickMenus = setOf(AppScreen.MENU, AppScreen.PLAY, AppScreen.QUICK_LAUNCH)

    private fun cancelQuickPreparation() {
        quickLoad?.cancel()
        quickLoad = null
        quickPrepared = false
        quickEntries = emptyList()
        quickBases = emptyList()
    }

    /** Prepares Quick Launch while the player is in the menus and keeps it ready to open. */
    private fun refreshQuickLaunch() {
        if (quickPrepared || quickLoad?.isActive == true) return
        quickSite = settings.quickSite.ifBlank { null }
        quickEntries = emptyList()
        quickBases = emptyList()
        val store = craftStore
        val slot = currentSlot
        val worldStore = soloWorldStore
        val career = careerMode
        val openWorld = soloWorld?.let { OpenedUniverse(it, soloRefusal) }
        val thumbnails = partThumbnails
        quickLoad = scope.launch {
            try {
                val (entries, loadedWorld) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                    val world = openWorld ?: readSoloWorld(slot, worldStore, career)
                    val entries = com.rm.apogee.game.CraftShelf.read(store.list(), store, StockParts.catalog, thumbnails)
                    entries to world
                }
                // Only these menus share a load; entering another screen cancels it.
                setSoloWorld(loadedWorld)
                quickBases = loadedWorld.world.baseSites(settings.clientId)
                quickEntries = entries
                quickCraft = settings.quickCraft.takeIf { name -> entries.any { it.saved.fileName == name } }
                    ?: entries.firstOrNull { it.saved.name == "Starter I" }?.saved?.fileName
                    ?: entries.firstOrNull()?.saved?.fileName
                quickPrepared = true
                if (loadedWorld.refusal != null && appScreen == AppScreen.QUICK_LAUNCH) navigateTo(AppScreen.PLAY)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (error: Throwable) {
                Log.w(TAG, "Quick Launch: ${error.message}")
                if (appScreen == AppScreen.QUICK_LAUNCH) {
                    host.toast("Couldn't prepare Quick Launch: ${error.message}")
                    navigateTo(AppScreen.PLAY)
                }
            }
        }
    }

    /** The chosen craft onto the chosen site, in place of the one flown last. */
    private fun quickLaunch() {
        val entry = quickEntries.firstOrNull { it.saved.fileName == quickCraft } ?: return
        pendingLaunchDesign = entry.design.preparedForLaunch(StockParts.catalog)
        pendingLaunchSite = quickSite
        pendingFresh = true
        navigateTo(AppScreen.FLIGHT)
    }

    private fun launchFromBuilder() {
        pendingLaunchDesign = builderSession?.designForLaunch() ?: return
        pendingLaunchSite = builderSession?.launchSiteId
        pendingMode = SessionMode.Solo
        if (tutorialBuild) {
            // On into the tutorial's own flight, from the Cape.
            tutorialBuild = false
            builderTutorialLine = null
            pendingLaunchSite = "cape"
            pendingMode = SessionMode.Tutorial(com.rm.apogee.game.tutorial.TutorialWorld.fresh(StockParts.catalog), null)
        }
        navigateTo(AppScreen.FLIGHT)
    }

    /**
     * Connects to a discovered host, then goes into flight. It connects first, so a host that's
     * gone shows an error on the list.
     */
    private fun joinServer(server: DiscoveredServer) =
        connectTo(server.beacon.serverName, server.beacon.address, server.beacon.port)

    /** Connects to a typed address. It's only remembered once it works, so a typo isn't kept. */
    private fun joinAddress(address: ServerAddress) {
        connectTo(address.label(GameSession.DEFAULT_PORT), address.host, address.port, onConnected = {
            settings.lastServerAddress = manualAddress.trim()
        })
    }

    /** The game last joined, to join again with a password or after the link drops. */
    private class Joining(val label: String, val host: String, val port: Int, val password: String)
    private var lastJoin: Joining? = null

    private fun connectTo(
        label: String,
        host: String,
        port: Int,
        onConnected: () -> Unit = {},
        password: String = "",
    ) {
        if (connectingTo != null) return
        connectingTo = label
        joinError = null
        lastJoin = Joining(label, host, port, password)

        scope.launch {
            val result = GameSession.join(
                frameBus = frameBus,
                perfHints = null,
                playerName = settings.playerName,
                clientId = settings.clientId,
                stripe = settings.suitStripe,
                host = host,
                port = port,
                password = password,
            )
            connectingTo = null
            result
                .onSuccess { joined ->
                    onConnected()
                    pendingMode = SessionMode.Joined(joined)
                    navigateTo(AppScreen.FLIGHT)
                }
                .onFailure {
                    joinError = "Couldn't reach $label: ${it.message ?: "host unreachable"}"
                }
        }
    }

    /** Joins the last game again with [password], from its "needs a password" box. */
    private fun joinWithPassword(password: String) {
        val last = lastJoin ?: return
        navigateTo(AppScreen.JOIN_GAME)
        connectTo(last.label, last.host, last.port, password = password)
    }

    private var rejoining: kotlinx.coroutines.Job? = null

    /**
     * The link to a joined game has gone: tries every few seconds to get back in, to the craft
     * this player was flying, and gives up after [REJOIN_MILLIS].
     */
    private fun rejoin() {
        val last = lastJoin ?: return
        if (rejoining?.isActive == true) return
        rejoining = scope.launch {
            val started = System.nanoTime()
            while ((System.nanoTime() - started) / 1_000_000L < REJOIN_MILLIS) {
                kotlinx.coroutines.delay(REJOIN_EVERY_MILLIS)
                if ((System.nanoTime() - started) / 1_000_000L > HOST_MAYBE_GONE_MILLIS) hudState.hostMaybeGone = true
                if (appScreen != AppScreen.FLIGHT) return@launch
                val back = GameSession.join(
                    frameBus = frameBus, perfHints = null, playerName = settings.playerName,
                    clientId = settings.clientId, stripe = settings.suitStripe,
                    host = last.host, port = last.port, password = last.password, choosing = false,
                ).getOrNull() ?: continue
                leaveWorld()
                pendingMode = SessionMode.Joined(back)
                enterWorld(AppScreen.FLIGHT)
                return@launch
            }
            hudState.linkGone = true
        }
    }

    /** When the hosted game began, by [System.nanoTime]. */
    private var hostingSince = 0L
    private var backgroundHost: kotlinx.coroutines.Job? = null

    /**
     * Out of sight, a hosted game keeps going with a notice of who's in and for how long. With
     * nobody else in it closes after [ALONE_MILLIS], time enough to tell someone it's up.
     */
    private fun hostInBackground(running: GameSession) {
        backgroundHost?.cancel()
        backgroundHost = scope.launch {
            var aloneSince = 0L
            while (true) {
                val others = running.othersIn
                val now = System.nanoTime()
                if (others > 0) aloneSince = 0L else if (aloneSince == 0L) aloneSince = now
                val name = serverName.ifBlank { "Apogee Game" }
                val minutes = ((now - hostingSince) / 60_000_000_000L).coerceAtLeast(0L)
                if (others > 0) {
                    host.hostingInBackground("Hosting $name", "${if (others == 1) "1 player" else "$others players"} in · $minutes min")
                } else {
                    val left = ALONE_MILLIS - (now - aloneSince) / 1_000_000L
                    if (left <= 0L) {
                        // Nobody came: the game ends, saved, and the app's back at the menu.
                        host.hostingInBackground(null)
                        backgroundHost = null
                        navigateTo(AppScreen.PLAY)
                        return@launch
                    }
                    host.hostingInBackground("Hosting $name", "Nobody in · closes in ${(left + 59_999L) / 60_000L} min")
                }
                kotlinx.coroutines.delay(BACKGROUND_REFRESH_MILLIS)
            }
        }
    }

    private fun stopHostingInBackground() {
        backgroundHost?.cancel()
        backgroundHost = null
        host.hostingInBackground(null)
    }

    /** The player's own craft and the host's others, for [JoinCraft]. */
    private var joinEntries by mutableStateOf(emptyList<com.rm.apogee.game.CraftShelf.Entry>())
    private var joinChosen by mutableStateOf<String?>(null)
    private var joinLoading by mutableStateOf(true)
    private var joinCraftHere by mutableStateOf<String?>(null)

    /**
     * Picking what to fly in a joined game: the player's own craft, then those of the host's they
     * don't have, which keep arriving for a moment after the welcome.
     */
    @Composable
    private fun JoinCraft(joined: GameSession) {
        LaunchedEffect(joined) {
            joinEntries = emptyList()
            joinLoading = true
            val pickingSince = System.nanoTime()
            val store = craftStore
            val own = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                com.rm.apogee.game.CraftShelf.read(store.list(), store, StockParts.catalog, partThumbnails)
            }
            val theirs = ArrayList<com.rm.apogee.game.CraftShelf.Entry>()
            var seen = 0
            joinCraftHere = joined.craftHereName
            while (joined.choosingCraft) {
                val offered = joined.offeredCraft
                if (offered.size > seen) {
                    val names = own.map { it.saved.name }.toSet()
                    val fresh = offered.subList(seen, offered.size).withIndex().filter { it.value.name !in names }
                    val start = seen
                    theirs += kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                        fresh.map { (i, design) ->
                            val saved = com.rm.apogee.core.craft.SavedCraft(design.name, "host-${start + i}", design.parts.size, 0L)
                            com.rm.apogee.game.CraftShelf.entryOf(saved, design, StockParts.catalog, partThumbnails)
                        }
                    }
                    seen = offered.size
                }
                if (joinEntries.size != own.size + theirs.size) {
                    joinEntries = own + theirs
                    if (joinChosen == null || joinEntries.none { it.saved.fileName == joinChosen }) {
                        joinChosen = joinEntries.firstOrNull { it.saved.fileName == settings.quickCraft }?.saved?.fileName
                            ?: joinEntries.firstOrNull()?.saved?.fileName
                    }
                }
                // All of the host's craft may be ones this player has, adding nothing, so this is
                // state of its own.
                // Nothing offered at all (a career) sends no count, so a few seconds is enough.
                joinLoading = (joined.offeredCount < 0 && System.nanoTime() - pickingSince < OFFER_WAIT_NANOS) ||
                    (joined.offeredCount >= 0 && joined.offeredCraft.size < joined.offeredCount)
                // Its name comes with its design, which may follow the first snapshot.
                joinCraftHere = joined.craftHereName
                kotlinx.coroutines.delay(250)
            }
        }
        com.rm.apogee.ui.screens.JoinCraftScreen(
            entries = joinEntries,
            pictures = partThumbnails.pictures,
            chosen = joinChosen,
            onChoose = { joinChosen = it },
            craftHere = joinCraftHere,
            loading = joinLoading,
            onFly = { entry -> scope.launch { joined.chooseCraft(entry.design) } },
            onKeep = joined::keepCraft,
            onLeave = { navigateTo(AppScreen.PLAY) },
            onShow = { key -> joinEntries.firstOrNull { it.saved.fileName == key }?.let { partThumbnails.requestLargeCraft(it.design, StockParts.catalog) } },
        )
    }

    // --- flight controls -----------------------------------------------------

    private fun onThrottleChange(value: Float) {
        hudState.throttle = value
        val current = session ?: return
        scope.launch { current.setThrottle(value.toDouble()) }
    }

    /**
     * Attitude input. Pitch and yaw come from the stick, roll from its buttons, but all three go
     * as one command, or a stick update could cancel a held roll.
     */
    private fun onAttitude(pitch: Float, yaw: Float) {
        if (sliding()) {
            // Sliding on thrusters: up is away from the camera, right is its right.
            slideRight = yaw; slideAway = pitch
            sendSlide()
            return
        }
        commandedPitch = pitch
        commandedYaw = yaw
        sendAttitude()
    }

    private fun onRoll(roll: Float) {
        if (sliding()) {
            // The roll buttons become down (left) and up (right), gently, since a button has no
            // halfway.
            slideLift = roll * LIFT_BUTTON
            sendSlide()
            return
        }
        commandedRoll = roll
        sendAttitude()
    }

    // The thumbs' slide while the stick is sliding: right, away and up, -1..1.
    private var slideRight = 0f
    private var slideAway = 0f
    private var slideLift = 0f

    private fun sliding(): Boolean = hudState.rcsArmed && hudState.rcsSlide

    private fun sendSlide() {
        session?.setSlide(slideRight.toDouble(), slideAway.toDouble(), slideLift.toDouble())
    }

    /** Lets go of everything the stick and roll buttons were holding, in either mode. */
    private fun releaseStick() {
        commandedPitch = 0f; commandedYaw = 0f; commandedRoll = 0f
        slideRight = 0f; slideAway = 0f; slideLift = 0f
        sendAttitude()
        sendSlide()
    }

    private fun onToggleRcs() {
        val armed = !hudState.rcsArmed
        hudState.rcsArmed = armed
        if (!armed) hudState.rcsSlide = false
        releaseStick()
        session?.setRcs(armed)
    }

    /** The stick turns the craft, or with [slide] slides it on the thrusters. */
    private fun onStickMode(slide: Boolean) {
        if (hudState.rcsSlide == slide) return
        releaseStick()
        hudState.rcsSlide = slide
    }

    private fun sendAttitude() {
        val current = session ?: return
        if (current.steerByScreen) {
            // By the screen: up is up the screen. Only a nose pointed into the screen keeps the
            // pitch style.
            val reversed = !current.screenTilts && settings.pitchStyle.reverses(current.controlledOrientation)
            val pitch = commandedPitch.toDouble() * if (reversed) -1.0 else 1.0
            val yaw = commandedYaw.toDouble()
            val roll = commandedRoll.toDouble()
            scope.launch { current.setAttitude(pitch, yaw, roll) }
            return
        }
        // Read per command, so a craft switch or setting change applies at once.
        val reversed = settings.pitchStyle.reverses(current.controlledOrientation)
        val pitch = commandedPitch.toDouble() * if (reversed) -1.0 else 1.0
        // On a craft built lying down, positive yaw (about the design's +Z, the sky) turns left,
        // so it's flipped to make stick left turn left.
        val flat = current.controlledOrientation == com.rm.apogee.core.craft.CraftOrientation.HORIZONTAL
        val yaw = commandedYaw.toDouble() * if (flat) -1.0 else 1.0
        val roll = commandedRoll.toDouble()
        scope.launch { current.setAttitude(pitch, yaw, roll) }
    }

    /** The button or key that works [control] with what's in hand, or null for touch only. */
    private fun controlHint(control: com.rm.apogee.game.tutorial.Control): String? {
        val action = control.action ?: return null
        if (hudState.padActive) {
            if (action == com.rm.apogee.input.PadAction.MAP_BURN || action == com.rm.apogee.input.PadAction.MAP_PICK) return mapButton(action)
            // What a button does held has no button of its own.
            val bindings = padConfig.bindings
            val button = bindings.buttonFor(com.rm.apogee.input.PadLayer.FLYING, action)
                ?: com.rm.apogee.input.PadButton.entries.firstOrNull { com.rm.apogee.input.PadInput.heldFor(bindings.action(com.rm.apogee.input.PadLayer.FLYING, it)) == action }
            return button?.label?.substringBefore(" (")
        }
        return if (hudState.keyboardFirst) com.rm.apogee.input.FlightKeys.label(action) else null
    }

    // --- a keyboard ------------------------------------------------------------

    private val keysDown = HashSet<String>()

    /** Keys pressed or held while a panel had the keyboard. They do nothing until they're let go, since a held key repeats. */
    private val panelKeys = HashSet<String>()
    /** Keys held that went to the map's burn tool. */
    private val toolKeys = HashSet<String>()
    private var throttleKeysAt = 0L

    /** The SAS key, which toggles on a tap and opens the list held. */
    private val sasKey = com.rm.apogee.input.HeldKey()

    /**
     * A key [down] or up, by code ("KeyW", "Space", "ShiftLeft"). In flight: W/S pitch, A/D yaw,
     * Q/E roll, Shift/Ctrl throttle up and down, and the rest are in [com.rm.apogee.input.FlightKeys].
     * Where the controller works the menus (see [padMode]), the keys leave the craft alone too.
     * True if it was used.
     */
    fun key(code: String, down: Boolean): Boolean {
        if (buildingKeys) return buildingKey(code, down)
        if (appScreen != AppScreen.FLIGHT || session == null) {
            keysDown.clear()
            panelKeys.clear()
            toolKeys.clear()
            return false
        }
        // Typing isn't flying, nor is working a panel.
        if (keysElsewhere) {
            leaveKeys()
            if (down) panelKeys.add(code) else panelKeys.remove(code)
            return false
        }
        val stale = code in panelKeys
        if (!down) panelKeys.remove(code)
        if (stale) return true
        val sasCode = com.rm.apogee.input.FlightKeys.action(code, hudState.isSuit) == com.rm.apogee.input.PadAction.SAS
        // The list has the keyboard while it's open. SAS again closes it.
        if (hudState.sasPickerOpen) {
            letGoKeys()
            if (!down) toolKeys.remove(code)
            if (sasCode && (if (down) sasKey.press(System.nanoTime()) else { sasKey.release(); false })) {
                sasKey.used()
                hudState.sasPickerOpen = false
            }
            return sasCode
        }
        if (sasCode) {
            if (down) sasKey.press(System.nanoTime())
            else if (sasKey.release()) padAction(com.rm.apogee.input.PadAction.SAS)
            return true
        }
        // The map's burn tool has these while it's open. One held as it closes does nothing till it's let go.
        val tool = hudState.mapTool
        val mapKey = com.rm.apogee.input.FlightKeys.mapKey(code)
        if (mapKey != null && (tool.isOpen || code in toolKeys)) {
            if (!down) { toolKeys.remove(code); tool.release(mapKey) }
            else if (toolKeys.add(code)) tool.press(mapKey, mapToolTarget, keys = true)
            return true
        }
        if (hudState.mapMode && mapKey == com.rm.apogee.game.MapKey.DO) {
            if (down && toolKeys.add(code)) padAction(com.rm.apogee.input.PadAction.MAP_PICK, keys = true)
            return true
        }
        val was = code in keysDown
        if (down) keysDown.add(code) else keysDown.remove(code)
        val pressed = down && !was
        when (code) {
            "KeyW", "KeyS", "KeyA", "KeyD", "ArrowUp", "ArrowDown", "ArrowLeft", "ArrowRight" -> {
                val pitch = axis("KeyW", "ArrowUp", "KeyS", "ArrowDown")
                val yaw = axis("KeyD", "ArrowRight", "KeyA", "ArrowLeft")
                onAttitude(pitch, yaw)
            }
            "KeyQ", "KeyE" -> onRoll(axis("KeyE", "KeyE", "KeyQ", "KeyQ"))
            "ShiftLeft", "ShiftRight", "ControlLeft", "ControlRight" -> throttleKeysAt = 0L
            else -> {
                val action = com.rm.apogee.input.FlightKeys.action(code, hudState.isSuit) ?: return false
                if (pressed) padAction(action, keys = true)
            }
        }
        return true
    }

    /** Whether keys go to the assembly building. */
    val buildingKeys: Boolean get() = appScreen == AppScreen.BUILDER && builderSession != null && session == null

    /** A key in the assembly building: Ctrl+Z and the like, see [BuilderKeys]. */
    private fun buildingKey(code: String, down: Boolean): Boolean {
        // Dialogs and text fields own the keyboard.
        if (com.rm.apogee.ui.components.Typing.active || builderSession?.keysBlocked == true) {
            keysDown.clear()
            return false
        }
        if (down) keysDown.add(code) else keysDown.remove(code)
        if (!down) return false
        val ctrl = "ControlLeft" in keysDown || "ControlRight" in keysDown
        val shift = "ShiftLeft" in keysDown || "ShiftRight" in keysDown
        val key = com.rm.apogee.game.BuilderKeys.map(code, ctrl, shift) ?: return false
        return builderSession?.applyKey(key) == true
    }

    /** Whether a panel or the chat has the keyboard, or there's nothing to fly. The SAS list doesn't count, having keys of its own. */
    private val keysElsewhere: Boolean
        get() = hudState.chatOpen || com.rm.apogee.ui.components.Typing.active ||
            !hudState.sasPickerOpen && padMode() != com.rm.apogee.input.PadMode.FLIGHT

    /** Lets go of the craft and the map's burn tool, and of the keys down until they're pressed again. */
    private fun leaveKeys() {
        panelKeys.addAll(keysDown)
        panelKeys.addAll(toolKeys)
        if (toolKeys.isNotEmpty()) hudState.mapTool.letGo()
        toolKeys.clear()
        sasKey.clear()
        letGoKeys()
    }

    /** Lets go of every key, when the window loses the keyboard and key-ups won't come. */
    fun releaseKeys() {
        panelKeys.clear()
        toolKeys.clear()
        hudState.mapTool.letGo()
        sasKey.clear()
        letGoKeys()
    }

    /** Stops flying by the keys that are down. */
    private fun letGoKeys() {
        if (keysDown.isEmpty()) return
        keysDown.clear()
        if (session != null) {
            onAttitude(0f, 0f)
            onRoll(0f)
        }
        throttleKeysAt = 0L
    }

    /** +1, -1 or 0, from which keys are down. */
    private fun axis(plus: String, plus2: String, minus: String, minus2: String): Float =
        (if (plus in keysDown || plus2 in keysDown) 1f else 0f) - (if (minus in keysDown || minus2 in keysDown) 1f else 0f)

    /** Shift and Ctrl held move the throttle, end to end in [THROTTLE_KEY_SECONDS]. */
    private fun throttleKeys(nowNanos: Long) {
        val up = "ShiftLeft" in keysDown || "ShiftRight" in keysDown
        val down = "ControlLeft" in keysDown || "ControlRight" in keysDown
        if (up == down) { throttleKeysAt = 0L; return }
        if (throttleKeysAt != 0L) {
            val step = ((nowNanos - throttleKeysAt) / 1e9f / THROTTLE_KEY_SECONDS) * if (up) 1f else -1f
            val next = (hudState.throttle + step).coerceIn(0f, 1f)
            if (next != hudState.throttle) onThrottleChange(next)
        }
        throttleKeysAt = nowNanos
    }

    /** The next camera mode, kept for the next flight too. */
    private fun onCameraMode() {
        val current = session ?: return
        val next = current.camera.mode.next()
        current.camera.mode = next
        settings.cameraMode = next
        hudState.cameraMode = next
    }

    /** Reads the stick by the screen, or by the craft's nose, for this flight. */
    private fun onSteering(byScreen: Boolean) {
        val current = session ?: return
        if (hudState.rcsSlide) onStickMode(false)
        current.chooseSteering(byScreen)
        hudState.steerByScreen = byScreen
    }

    private fun onMapFocus() {
        val current = session ?: return
        if (!current.mapMode) return
        current.cycleMapFocus()
        hudState.mapFocus = current.mapFocusName
    }

    private fun onWeatherWarning(warning: com.rm.apogee.game.WeatherWarnings.Warning) {
        val current = session ?: return
        current.mapLookAt(warning)
        if (!hudState.mapMode) onToggleMap()
        hudState.mapFocus = current.mapFocusName
    }

    private fun onToggleMap() {
        val current = session ?: return
        val enabled = !hudState.mapMode
        if (!enabled) hudState.mapTool.close(mapToolTarget)
        hudState.mapMode = enabled
        current.mapMode = enabled
        if (enabled) hudState.mapFocus = current.mapFocusName
    }

    private fun onStage() {
        val current = session ?: return
        scope.launch { current.stage() }
    }

    private fun onJoin() {
        val current = session ?: return
        scope.launch { current.join() }
    }

    /** Removes the flown craft before saving the world and opening its design. */
    private fun returnToAssembly() {
        val current = session ?: return
        scope.launch {
            val design = current.takeToAssembly()
            if (session !== current) return@launch
            if (design == null) {
                host.toast("Couldn't remove the vehicle. Try again.")
                return@launch
            }
            pendingAssembly = design
            tutorialBuild = false
            tutorialRun = null
            navigateTo(AppScreen.BUILDER)
        }
    }

    private fun onRetire() {
        val current = session ?: return
        scope.launch {
            current.retire()
            navigateTo(AppScreen.PLAY)
        }
    }

    private fun onToggleDrill() {
        val power = hudState.power ?: return
        hudState.power = power.copy(drilling = !power.drilling)
        val current = session ?: return
        scope.launch { current.setIndustry(!power.drilling, power.refining) }
    }

    private fun onToggleRefine() {
        val power = hudState.power ?: return
        hudState.power = power.copy(refining = !power.refining)
        val current = session ?: return
        scope.launch { current.setIndustry(power.drilling, !power.refining) }
    }

    /** Floods the tanks ([mode] 1) or blows them (-1); tapped again, it stops. */
    private fun onBallast(mode: Int) {
        val power = hudState.power ?: return
        val next = if (power.ballastMode == mode) 0 else mode
        hudState.power = power.copy(ballastMode = next, holdingDepth = -1f)
        val current = session ?: return
        scope.launch { current.setBallast(next) }
    }

    private fun onToggleHoldDepth() {
        val power = hudState.power ?: return
        val on = power.holdingDepth < 0f
        hudState.power = power.copy(ballastMode = 0, holdingDepth = if (on) hudState.telemetry.depth.toFloat().coerceAtLeast(0f) else -1f)
        val current = session ?: return
        scope.launch { current.holdDepth(on) }
    }

    private fun onToggleFlaps() {
        val down = !hudState.flaps
        hudState.flaps = down
        val current = session ?: return
        scope.launch { current.setFlaps(down) }
    }

    /** Toggles the winch between holding and winding in. */
    private fun onWinch() {
        val power = hudState.power ?: return
        val mode = if (power.reel > 0) 0 else 1
        hudState.power = power.copy(reel = mode)
        val current = session ?: return
        scope.launch { current.reel(mode) }
    }

    /** Toggles the keeper core holding station. */
    private fun onStationKeep() {
        val power = hudState.power ?: return
        val on = !power.keeping
        hudState.power = power.copy(keeping = on)
        if (on) hudState.sasEnabled = true
        val current = session ?: return
        scope.launch { current.setStationKeep(on) }
    }

    private fun onCruise(on: Boolean) {
        if (on) hudState.sasEnabled = true
        val current = session ?: return
        scope.launch { current.setCruise(on) }
    }

    private fun onToggleGear() {
        val power = hudState.power ?: return
        if (!power.gearFolds) return
        hudState.power = power.copy(gear = !power.gear)
        val current = session ?: return
        scope.launch { current.setGear(!power.gear) }
    }

    private fun onToggleDeploy() {
        val deployed = !(hudState.power?.deployed ?: false)
        hudState.power = hudState.power?.copy(deployed = deployed)
        val current = session ?: return
        scope.launch { current.setDeployed(deployed) }
    }

    private fun onToggleReverse() {
        val engaged = !hudState.reverse
        hudState.reverse = engaged
        val current = session ?: return
        scope.launch { current.setReverse(engaged) }
    }

    private fun onToggleBrakes() {
        val engaged = !hudState.brakes
        hudState.brakes = engaged
        val current = session ?: return
        scope.launch { current.setBrakes(engaged) }
    }

    private fun onToggleSas() {
        val enabled = !hudState.sasEnabled
        hudState.sasEnabled = enabled
        val current = session ?: return
        scope.launch { current.setSas(enabled) }
    }

    // --- the 3D world's lifecycle -------------------------------------------

    private fun enterWorld(screen: AppScreen) {
        host.fullscreen(true)
        hudState.reset()
        commandedPitch = 0f; commandedYaw = 0f; commandedRoll = 0f
        slideRight = 0f; slideAway = 0f; slideLift = 0f

        val glRenderer = GlRenderer({ host.detectTier() }, frameBus) { tier ->
            // On the GL thread. The terrain needs the tier to know how finely to sample.
            settings.lastDetectedTier = tier
            host.runOnMain {
                detectedTier = tier
                session?.attachTerrain(rendererTerrainSource!!, settings.qualityOverride ?: tier)
            }
        }
        rendererTerrainSource = glRenderer.terrainSource
        glRenderer.thumbnails = partThumbnails
        renderer = glRenderer
        perfHints = host.perfHints()

        if (screen == AppScreen.BUILDER) {
            // The Building tutorial keeps what it makes apart from your own craft.
            val builder = BuilderSession(
                frameBus, StockParts.catalog,
                if (tutorialBuild) CraftStore(host.folder("tutorial-craft")) else craftStore,
                com.rm.apogee.core.craft.AssemblyStore(host.folder(if (tutorialBuild) "tutorial-assemblies" else if (careerMode) "assemblies-career" else "assemblies")),
            )
            if (!tutorialBuild) {
                // The player's bases to launch from, as well as the Cape.
                builder.baseSites = runCatching { openSoloWorld().baseSites(settings.clientId) }.getOrDefault(emptyList())
                // In a career, only unlocked parts, and no more than the pad can take.
                builder.career = openSoloWorld().program?.careerOf(settings.clientId)
            }
            partThumbnails.request(StockParts.catalog)
            builder.thumbnails = partThumbnails
            builder.start(scope)
            builderSession = builder
            if (tutorialBuild) builder.clear()
            else {
                pendingShared?.let { builder.openShared(it) }
                pendingAssembly?.let { builder.edit(it); builder.saveWorking() }
            }
            pendingAssembly = null
            pendingShared = null
        } else {
            flyingSolo = pendingMode is SessionMode.Solo
            tutorialFlight = pendingMode is SessionMode.Tutorial
            tourSeenIn = null
            tourDue = false
            flownCareer = when (pendingMode) {
                is SessionMode.Tutorial -> null
                is SessionMode.Joined -> lastJoin?.let { "${it.host}:${it.port}" }
                else -> currentSlot.id
            }
            // Flown in this device's own world, so it's the one to save.
            val keepsWorld = flyingSolo || pendingMode is SessionMode.Host
            if (flyingSolo && !rewinding) {
                // A launch can be reverted, so keep the world as it is now. Nothing's running yet,
                // so it's safe to take here.
                launchPoint = if (pendingResume == null) LaunchPoint(openSoloWorld().save(), pendingLaunchDesign, pendingLaunchSite) else null
            }
            if (!flyingSolo) launchPoint = null
            rewinding = false
            val newSession = when (val mode = pendingMode) {
                is SessionMode.Solo -> GameSession.hostLocal(
                    frameBus = frameBus,
                    perfHints = perfHints,
                    playerName = settings.playerName,
                    clientId = settings.clientId,
                    stripe = settings.suitStripe,
                    design = pendingLaunchDesign,
                    scope = scope,
                    world = openSoloWorld(),
                    siteId = pendingLaunchSite,
                    // Quick Launch clears away the craft flown last time. A builder launch adds
                    // its craft, and Out There names the one to fly.
                    freshFlight = (pendingLaunchDesign == null || pendingFresh) && pendingResume == null,
                    resumeVessel = pendingResume,
                    weather = settings.weatherIntensity,
                    clouds = settings.cloudCover,
                    launchTime = settings.launchTime,
                )

                is SessionMode.Host -> GameSession.hostLan(
                    frameBus = frameBus,
                    perfHints = perfHints,
                    playerName = settings.playerName,
                    clientId = settings.clientId,
                    stripe = settings.suitStripe,
                    serverName = mode.name,
                    design = pendingLaunchDesign,
                    scope = scope,
                    weather = settings.weatherIntensity,
                    clouds = settings.cloudCover,
                    // The chosen solo world. The others join it.
                    world = openSoloWorld(),
                    siteId = pendingLaunchSite,
                    launchTime = settings.launchTime,
                    warp = settings.hostWarp,
                    password = hostPassword.trim(),
                    // The host's craft, for those joining to pick from. Read once, when the first joins.
                    offeredCraft = run {
                        val store = craftStore
                        val offer by lazy { store.list().mapNotNull { store.load(it.fileName).getOrNull()?.withoutEmptyStages() } }
                        val pick: (com.rm.apogee.core.part.PartCatalog) -> List<com.rm.apogee.core.craft.CraftDesign> = { offer }
                        pick
                    },
                )

                // Already connected, so a failure showed on the browser.
                is SessionMode.Joined -> mode.session

                is SessionMode.Tutorial -> GameSession.hostLocal(
                    frameBus = frameBus,
                    perfHints = perfHints,
                    playerName = settings.playerName,
                    clientId = settings.clientId,
                    stripe = settings.suitStripe,
                    design = pendingLaunchDesign,
                    scope = scope,
                    world = mode.world,
                    siteId = pendingLaunchSite,
                    freshFlight = mode.vessel == null,
                    resumeVessel = mode.vessel,
                    weather = com.rm.apogee.core.weather.WeatherIntensity.CALM,
                    clouds = com.rm.apogee.core.weather.CloudCover.LIGHT,
                    launchTime = tutorialRun?.tutorial?.launchTime ?: settings.launchTime,
                )
            }
            pendingLaunchDesign = null
            pendingLaunchSite = null
            pendingFresh = false
            pendingResume = null
            pendingMode = SessionMode.Solo
            rendererTerrainSource?.let { source ->
                newSession.attachTerrain(source, settings.qualityOverride ?: detectedTier
                    ?: QualityTier.MEDIUM)
            }
            newSession.start(scope)
            newSession.camera.mode = settings.cameraMode
            hudState.cameraMode = settings.cameraMode
            session = newSession
            if (keepsWorld) startAutosave(newSession)
        }

        // The builder works in pixels, so the gestures need the surface's size from the start.
        host.showSurface(glRenderer, gestures)
    }

    /** The touches on the world's surface. */
    val gestures = WorldGestures(this)

    /** Whichever camera the current view is looking through. */
    fun activeCamera(): com.rm.apogee.game.OrbitControls? {
        session?.let { return if (it.mapMode) it.mapCamera else it.camera }
        return builderSession?.camera
    }

    /**
     * The single-player world, loaded from disk the first time and kept in memory. A save from a
     * different part catalogue still loads; craft that don't work are logged, not the world lost.
     */
    private fun openSoloWorld(): World {
        soloWorld?.let { return it }
        return readSoloWorld(currentSlot, soloWorldStore, careerMode).also(::setSoloWorld).world
    }

    /** Builds a detached world; the caller publishes it on the main thread once it is ready. */
    private fun readSoloWorld(slot: com.rm.apogee.core.world.WorldSlots.Slot, store: WorldStore, career: Boolean): OpenedUniverse {
        fun fresh() = World.default(StockParts.catalog)
        var world = fresh()
        var refusal: UniverseNotice? = null
        var notice: UniverseNotice? = null
        // Not while it's being written, and not by two readers at once, since opening can rename files.
        when (val opened = saver.read { store.open() }) {
            WorldStore.Opened.Nothing -> Unit
            WorldStore.Opened.SetAside ->
                notice = UniverseNotice("Couldn't open ${slot.name}", "A new one was started. The old files are kept.")
            is WorldStore.Opened.Newer ->
                refusal = UniverseNotice("Couldn't open ${slot.name}", "It's from a newer version. Update Apogee to play it.")
            WorldStore.Opened.Stuck -> refusal = cannotOpen(slot.name)
            is WorldStore.Opened.Loaded -> try {
                val problems = world.restore(opened.save)
                for (problem in problems) Log.w(TAG, "World save: $problem")
                opened.warning?.let {
                    Log.w(TAG, "World save: $it")
                    notice = UniverseNotice("Couldn't open the last save", "${slot.name} is back to the save before it.")
                }
                // Craft with parts this version doesn't have are left out, so keep the save that has them.
                val missing = opened.save.vessels.size - world.vessels.size
                if (missing > 0) {
                    if (saver.read { store.keepCopy() }) {
                        notice = UniverseNotice(
                            "${if (missing == 1) "1 craft" else "$missing craft"} couldn't be opened",
                            "A copy of ${slot.name} with ${if (missing == 1) "it" else "them"} is kept.",
                        )
                    } else refusal = cannotOpen(slot.name)
                }
            } catch (e: Throwable) {
                Log.e(TAG, "World save: ${e.message}")
                world = fresh()
                refusal = cannotOpen(slot.name)
            }
        }
        (refusal ?: notice)?.let { told -> host.runOnMain { universeNotice = told } }
        if (career && world.program == null) world.program = com.rm.apogee.core.career.Program()
        world.ensureStructures()
        return OpenedUniverse(world, refusal)
    }

    private fun cannotOpen(name: String) = UniverseNotice("Couldn't open $name", "Nothing in it was changed.")

    /** The player's craft in the solo world, for Out There. */
    private fun refreshResumeCraft() {
        val world = openSoloWorld()
        val me = settings.clientId
        // The solo world is only played from this install, so every crewed craft in it is the
        // player's, whatever an older save says. Spent stages have no crew, so they're left out.
        resumeCraft = world.vessels.filter { vessel ->
            vessel.owner != com.rm.apogee.core.world.World.WORLD_OWNER &&
                (vessel.owner == me || vessel.defs.any { it.hasModule<com.rm.apogee.core.part.Command>() }) ||
                // Flags are listed, whoever's they are, so they can be taken down.
                vessel.design.parts.singleOrNull()?.partId == com.rm.apogee.core.world.World.FLAG_PART
        }.sortedWith(compareBy({ !it.anchored }, { it.name })).map { vessel ->
            val body = world.attractorFor(vessel)
            val bodyFixed = body.toBodyFixed(vessel.body.position, body.rotationAt(world.time))
            // From its lowest point, since a rocket's centre can be metres up.
            val above = (body.heightAboveTerrain(vessel.body.position, bodyFixed) - vessel.contactRadius)
                .coerceAtLeast(0.0)
            val orbit = com.rm.apogee.core.orbit.Orbit(
                position = vessel.body.position, velocity = vessel.body.linearVelocity,
                mu = body.gravitationalParameter,
            )
            val floor = body.radius + body.atmosphereHeight + (body.terrain?.maxElevation ?: 0.0)
            val only = vessel.design.parts.singleOrNull()?.partId
            val suit = only == com.rm.apogee.core.world.World.SUIT_PART
            val flag = only == com.rm.apogee.core.world.World.FLAG_PART
            val depth = world.depthOf(vessel)
            val deck = if (flag || vessel.anchored) null else world.deckUnder(vessel)
            // At sea is measured from the local waves, not sea level, so a crest isn't "Flying".
            val atSea = body.terrain?.isOcean(bodyFixed) == true && depth > -(vessel.contactRadius + AT_SEA_CLEARANCE)
            val swimming = suit && deck == null && atSea
            val situation = when {
                // Parked or standing on another craft's deck.
                deck != null -> "On ${deck.name}'s deck"
                swimming -> "Swimming off ${body.displayName}"
                suit -> "On EVA on ${body.displayName}"
                flag -> "Planted on ${body.displayName}"
                // A base: where it is, its power and its pads.
                vessel.anchored -> {
                    world.settlePower(vessel)
                    val pads = vessel.defs.count { it.hasModule<com.rm.apogee.core.part.LaunchPad>() }
                    (if (depth > com.rm.apogee.game.GameSession.UNDER_SEA) "Base under the sea off ${body.displayName}" else "Base on ${body.displayName}") +
                        (if (!vessel.powered) " · dark" else "") +
                        (if (pads > 0) " · $pads pad${if (pads > 1) "s" else ""}" else "")
                }
                depth > com.rm.apogee.game.GameSession.UNDER_SEA -> "Under the sea off ${body.displayName}"
                atSea -> "Afloat on ${body.displayName}"
                above < 2.0 -> "Landed on ${body.displayName}"
                orbit.isBound && orbit.periapsis > floor -> "In orbit of ${body.displayName}"
                else -> "${com.rm.apogee.game.Going.aloft(vessel.design, StockParts.catalog)} over ${body.displayName}"
            }
            val height = if (deck != null) "on ${body.displayName}"
                else if (depth > com.rm.apogee.game.GameSession.UNDER_SEA) "%.0f m down".format(depth)
                else if (above < 2.0 || atSea) "on the surface"
                else if (above < 10_000.0) "%.0f m up".format(above) else "%.1f km up".format(above / 1000.0)
            val aboard = vessel.crewAboard
            val crewNote = when {
                aboard == 0 -> ""
                world.recoverable(vessel) -> "Its crew of $aboard come${if (aboard == 1) "s" else ""} home."
                else -> "Its crew of $aboard ${if (aboard == 1) "is" else "are"} lost with it."
            }
            partThumbnails.requestCraft(vessel.design, StockParts.catalog)
            com.rm.apogee.ui.screens.CraftSummary(
                vessel.id.raw, vessel.name, situation, height, crewNote,
                canReset = !suit && !flag, canFly = !flag,
                going = com.rm.apogee.game.Going.of(vessel.design, StockParts.catalog, vessel.anchored, swimming),
                kind = com.rm.apogee.core.craft.CraftKind.of(vessel.design, StockParts.catalog),
                picture = partThumbnails.craftKey(vessel.design),
            )
        }
    }

    /**
     * Switches the Play and Host screens between career and sandbox. Saves the open world first
     * (never mid-flight); the other opens when next asked for.
     */
    private fun switchMode(career: Boolean) {
        if (career == careerMode || session != null) return
        cancelQuickPreparation()
        saveSoloWorld()
        setSoloWorld(null)
        careerMode = career
        rememberSetting { settings.careerMode = career }
        refreshProgram()
        refreshWorlds()
        if (!career && appScreen in quickMenus) refreshQuickLaunch()
    }

    /** The player's logbook in the open world. */
    private fun refreshLogbook() {
        val world = openSoloWorld()
        logbook = world.logbooks.of(settings.clientId)
        placesFound = world.wondersFoundBy(settings.clientId)
    }

    /** The player's career in the open world, for the Play and Program screens. */
    private fun refreshProgram() {
        val program = if (careerMode) openSoloWorld().program else null
        careerState = program?.careerOf(settings.clientId)
        careerGoal = careerState?.let { pinnedIn(currentSlot.id, it) }
        worldFirsts = program?.firsts?.toList() ?: emptyList()
    }

    /**
     * What the career being flown keeps its pinned feat by: its universe here, or a joined game's
     * address. Null in a tutorial.
     */
    private var flownCareer: String? = null

    private fun pinnedIn(career: String, state: com.rm.apogee.core.career.CareerState) =
        com.rm.apogee.core.career.CareerPins.parse(settings.careerPins).pinned(career, state)

    private fun goalInFlight(state: com.rm.apogee.core.career.CareerState?) =
        flownCareer?.let { career -> state?.let { pinnedIn(career, it) } }

    /** Pins [feat] in [career], or nothing with null. */
    private fun pin(career: String, feat: com.rm.apogee.core.career.Feat?) {
        val pins = com.rm.apogee.core.career.CareerPins.parse(settings.careerPins).with(career, feat).toString()
        if (pins != settings.careerPins) rememberSetting { settings.careerPins = pins }
    }

    private val tourPage = com.rm.apogee.game.TourPage()

    /** The career [tourDue] was last worked out for, and whether its Grand Tour's page is still to be shown. */
    private var tourSeenIn: com.rm.apogee.core.career.CareerState? = null
    private var tourDue = false

    private fun rememberToursShown(shown: com.rm.apogee.core.career.ToursShown) {
        if (shown.toString() != settings.toursShown) rememberSetting { settings.toursShown = shown.toString() }
    }

    /** Opens the Grand Tour's page in [current] when there's a medal it hasn't shown and nothing's in the way. */
    private fun offerTour(current: GameSession) {
        val career = flownCareer ?: return
        val state = current.career ?: return
        if (state !== tourSeenIn) {
            tourSeenIn = state
            val shown = com.rm.apogee.core.career.ToursShown.parse(settings.toursShown).within(career, state.grandTour)
            rememberToursShown(shown)
            tourDue = shown.due(career, state.grandTour)
            // Taken back while it was open.
            if (state.grandTour == null) hudState.tourOpen = false
        }
        val tour = state.grandTour
        if (!tourDue || tour == null) return
        val elsewhere = appScreen != AppScreen.FLIGHT || flightSettingsOpen || flightControllerOpen || current.choosingCraft
        if (elsewhere || !tourPage.opens(hudState, current.controlledGrounded, hudState.afloat, current.controlledParked, System.nanoTime() / 1e9)) return
        tourDue = false
        rememberToursShown(com.rm.apogee.core.career.ToursShown.parse(settings.toursShown).with(career, tour))
        hudState.tourOpen = true
    }

    private val craftPictures = com.rm.apogee.ui.screens.CraftPictures(
        of = { partThumbnails.pictures[partThumbnails.largeCraftKey(it)] },
        request = { partThumbnails.requestLargeCraft(it, StockParts.catalog) },
    )

    /** Writes the solo world now, on this thread. With a flight still going, see [saveFlight]. */
    private fun saveSoloWorld() = saveSoloWorld { it.save() }

    /**
     * Writes the solo world before this returns, taken between [running]'s ticks, for when the
     * flight is ending or the app may be closed right after.
     */
    private fun saveFlight(running: GameSession) = saveSoloWorld { world ->
        // On one thread it's never in the middle of a tick.
        if (host.oneThread) world.save() else running.takeBetweenTicks(TICK_WAIT_MILLIS) { world.save() }
    }

    private fun saveSoloWorld(take: (World) -> com.rm.apogee.core.world.WorldSave) {
        val world = soloWorld ?: return
        if (soloRefusal != null) return
        val store = soloWorldStore
        val slot = currentSlot.id
        val ticket = saver.ticket()
        val taken = runCatching { take(world) }
        tellOutcome(saver.write(slot, ticket) { store.save(taken.getOrThrow()).getOrThrow() })
    }

    /**
     * Saves the solo world while [running] steps it: taken between ticks and written off the game's
     * thread. [done] is called on the main thread.
     */
    private fun saveBetweenTicks(running: GameSession, world: World, done: () -> Unit = {}) {
        val slot = currentSlot.id
        val store = soloWorldStore
        // Before it's taken, so a save asked for later wins even if this one's taken after it.
        val ticket = saver.ticket()
        val taking = running.betweenTicks {
            val save = runCatching { world.save() }
            scope.launch(kotlinx.coroutines.Dispatchers.Default) {
                var handedOver = false
                try {
                    val outcome = saver.write(slot, ticket) { store.save(save.getOrThrow()).getOrThrow() }
                    host.runOnMain { try { tellOutcome(outcome) } finally { done() } }
                    handedOver = true
                } finally {
                    if (!handedOver) host.runOnMain(done)
                }
            }
        }
        // No server to take it from.
        if (!taking) done()
    }

    /** Says a save failed, once until one works again. On the main thread. */
    private fun tellOutcome(outcome: com.rm.apogee.game.UniverseSaver.Outcome) {
        if (outcome !is com.rm.apogee.game.UniverseSaver.Outcome.Failed) return
        Log.w(TAG, "Could not save the universe: ${outcome.cause.message}")
        if (outcome.first) tellNotSaved("Couldn't save the universe")
    }

    /** In flight it's a banner, else a toast, since the banner only shows with a craft to fly. */
    private fun tellNotSaved(what: String) {
        if (session != null && !leaving && hudState.telemetry.destroyed == null) {
            hudState.banner = HudState.Banner("NOT SAVED", what, good = false, id = System.nanoTime())
        } else {
            host.toast(what)
        }
    }

    private val saver = com.rm.apogee.game.UniverseSaver()

    private var autosave: kotlinx.coroutines.Job? = null

    /** The world being left, so its banner is about to go. */
    private var leaving = false

    /** Saves the world [running] steps every so often until it's left. */
    private fun startAutosave(running: GameSession) {
        val world = soloWorld ?: return
        autosave?.cancel()
        autosave = scope.launch {
            var busy = false
            while (true) {
                kotlinx.coroutines.delay(host.autosaveMillis)
                // Out of sight it was saved on the way, and only a hosted game goes on.
                if (busy || session !== running || (running.hiddenFromView && !running.hostingOthers)) continue
                busy = true
                saveBetweenTicks(running, world) { busy = false }
            }
        }
    }

    /** This world's save point file, and the note with its craft and time. */
    private fun savePointStore(): WorldStore = worldSlots.savePointStore(currentSlot)
    private fun savePointNote(): String = worldSlots.savePointNote(currentSlot)

    /** What [saver] knows a world's save point by. */
    private fun savePointKey(slot: String) = "$slot-savepoint"

    /** This world's save point, read from disk the first time it's asked for. Asked for every frame. */
    private fun currentSavePoint(): SavePoint? {
        val slot = savePointSlot ?: currentSlot.id.also { savePointSlot = it }
        if (savePoints.containsKey(slot)) return savePoints[slot]
        val point = runCatching {
            val save = savePointStore().load().getOrThrow()
            val note = (worldFolder.read(savePointNote()) ?: "").lines()
            SavePoint(save, note.getOrNull(0)?.toLongOrNull(), note.getOrNull(1) ?: "")
        }.getOrNull()
        savePoints[slot] = point
        return point
    }

    /** Takes a save point of the world as it is now, between the server's ticks. */
    private fun takeSavePoint() {
        val running = session ?: return
        val world = soloWorld ?: return
        val vessel = running.controlledId
        val slot = currentSlot.id
        val store = savePointStore()
        val note = savePointNote()
        val ticket = saver.ticket()
        running.betweenTicks {
            val taken = runCatching { world.save() }
            val at = host.timeNow()
            scope.launch(kotlinx.coroutines.Dispatchers.Default) {
                val outcome = saver.write(savePointKey(slot), ticket) {
                    store.save(taken.getOrThrow()).getOrThrow()
                    runCatching { worldFolder.write(note, "${vessel ?: ""}\n$at\n") }
                }
                host.runOnMain {
                    when (outcome) {
                        com.rm.apogee.game.UniverseSaver.Outcome.Saved -> {
                            savePoints[slot] = SavePoint(taken.getOrThrow(), vessel, at)
                            if (session === running) hudState.banner = HudState.Banner("SAVE POINT", "Taken at $at", good = true, id = System.nanoTime())
                        }
                        is com.rm.apogee.game.UniverseSaver.Outcome.Failed -> {
                            Log.w(TAG, "Could not keep the save point: ${outcome.cause.message}")
                            tellNotSaved("Couldn't keep the save point")
                        }
                        com.rm.apogee.game.UniverseSaver.Outcome.Stale -> Unit
                    }
                }
            }
        }
    }

    /**
     * Restores [save] and flies again: [resume] if it names a craft, else [design] from [site], or
     * a fresh craft on the pad.
     */
    private fun rewindTo(save: com.rm.apogee.core.world.WorldSave, resume: Long?, design: CraftDesign?, site: String?) {
        leaveWorld()
        val world = World.default(StockParts.catalog)
        for (problem in world.restore(save)) Log.w(TAG, "Rewind: $problem")
        if (careerMode && world.program == null) world.program = com.rm.apogee.core.career.Program()
        world.ensureStructures()
        setSoloWorld(OpenedUniverse(world, null))
        saveSoloWorld()
        pendingResume = resume?.takeIf { id -> world.vessel(com.rm.apogee.core.craft.VesselId(id)) != null }
        pendingLaunchDesign = if (pendingResume == null) design else null
        pendingLaunchSite = site
        pendingMode = SessionMode.Solo
        rewinding = true
        enterWorld(AppScreen.FLIGHT)
    }

    private fun loadSavePoint() {
        val point = currentSavePoint() ?: return
        rewindTo(point.save, point.vessel, null, null)
    }

    private fun revertToLaunch() {
        val point = launchPoint ?: return
        rewindTo(point.save, null, point.design, point.site)
    }

    private fun leaveWorld() {
        autosave?.cancel(); autosave = null
        // Before tearing the session down. A tutorial's world isn't kept.
        leaving = true
        try {
            val running = session
            if (running != null && !tutorialFlight) {
                try {
                    saveFlight(running)
                } catch (e: Throwable) {
                    // Leaving goes on whatever the save does.
                    Log.w(TAG, "Could not save the universe: ${e.message}")
                    host.toast("Couldn't save the universe")
                }
            }

            flightSettingsOpen = false
            flightControllerOpen = false
            session?.stop(); session = null
            stopHostingInBackground()
            builderSession?.stop(); builderSession = null
            perfHints?.close(); perfHints = null

            host.hideSurface()
            renderer = null
            rendererTerrainSource = null

            frameBus.clear()
            hudState.reset()
        } finally {
            leaving = false
        }
        if (!host.fullscreenMenus) host.fullscreen(false)
    }

    /**
     * Debug switches, as files in the app's storage so adb can flip them mid-flight. `debug-no-sea`
     * hides the sea, `debug-perf` logs frame rate and build times every five seconds under
     * "ApogeePerf", and `debug-sound` logs sounds every two seconds under "ApogeeSound".
     */
    private fun debugPerformance(glRenderer: com.rm.apogee.render.GlRenderer, current: GameSession) {
        val now = System.nanoTime()
        if (now - perfLookedNanos > 1_000_000_000L) {
            perfLookedNanos = now
            current.debugHideSea = host.debugSwitch("debug-no-sea")
            current.debugHideEventItems = host.debugSwitch("debug-no-event-items")
            current.debugHideCloudItems = host.debugSwitch("debug-no-cloud-items")
            current.debugNoFarFlood = host.debugSwitch("debug-no-far-flood")
            glRenderer.debugNoAshVeil = host.debugSwitch("debug-no-ash-veil")
            current.debugNoTsunamiField = host.debugSwitch("debug-no-tsunami-field")
            current.debugFreezeTsunamiField = host.debugSwitch("debug-freeze-tsunami-field")
            glRenderer.debugNoTsunamiTerrain = host.debugSwitch("debug-no-tsunami-terrain")
            glRenderer.debugLegacyTerrainCulling = host.debugSwitch("debug-legacy-terrain-culling")
            current.debugHideSolidSmoke = host.debugSwitch("debug-no-solid-smoke")
            current.debugHideStaticScenery = host.debugSwitch("debug-no-static-scenery")
            current.debugNoCraftCulling = host.debugSwitch("debug-no-craft-culling")
            glRenderer.debugNoCloudCulling = host.debugSwitch("debug-no-cloud-culling")
            glRenderer.debugLegacyTsunamiTerrain = host.debugSwitch("debug-legacy-tsunami-terrain")
            com.rm.apogee.render.Mesh.debugLegacyInstancing = host.debugSwitch("debug-legacy-instancing")
            perfLogging = host.debugSwitch("debug-perf")
            glRenderer.debugCpuTiming = perfLogging
            glRenderer.timePasses = host.debugSwitch("debug-perf-passes")
            glRenderer.debugFreeRun = host.debugSwitch("debug-free-run")
            current.timeBuild = host.debugSwitch("debug-perf-build")
            com.rm.apogee.audio.AudioEngine.logging = host.debugSwitch("debug-sound")
        }
        if (!perfLogging) { perfSince = 0L; return }
        com.rm.apogee.platform.AllocProbe.note("main")
        // A new renderer counts its frames from nothing, so the window starts again with it.
        if (perfSince == 0L || perfRenderer !== glRenderer) {
            perfRenderer = glRenderer
            perfSince = now; perfFrames = glRenderer.framesDrawn.get(); perfBuild = 0.0; perfSea = 0.0; perfSamples = 0
            return
        }
        perfBuild += current.lastFrameBuildNanos.get() / 1e6
        perfSea += current.seaBuildMillis
        perfSamples++
        if (now - perfSince >= 5_000_000_000L) {
            val frames = glRenderer.framesDrawn.get() - perfFrames
            val seconds = (now - perfSince) / 1e9
            Log.i(
                "ApogeePerf",
                "fps %.1f draw %.1f ms build %.1f ms sea-build %.1f ms clouds-list %.0f ms tsunami-field %.0f ms warn %.1f ms sea %s tier %s scale %.2f particles %d/%d".format(
                    frames / seconds, 1000.0 * seconds / frames.coerceAtLeast(1), perfBuild / perfSamples,
                    perfSea / perfSamples, current.cloudListMillis, current.tsunamiFieldMillis, current.warningMillis, if (current.debugHideSea) "off" else "on", glRenderer.qualityTier, renderScale, current.effectParticles, current.drawnParticles,
                ),
            )
            glRenderer.frameTimes.take()?.let { Log.i("ApogeePerf", "frames $it") }
            current.takeChunkReport()?.let { Log.i("ApogeePerf", "chunks $it") }
            glRenderer.takePassReport()?.let { Log.i("ApogeePerf", "passes $it") }
            current.takeBuildReport()?.let { Log.i("ApogeePerf", "build $it") }
            allocReport(seconds)?.let { Log.i("ApogeePerf", it) }
            glRenderer.takePassAllocReport()?.let { Log.i("ApogeePerf", "pass-alloc $it") }
            perfSince = now; perfFrames = glRenderer.framesDrawn.get(); perfBuild = 0.0; perfSea = 0.0; perfSamples = 0
        }
    }

    /** [debugPerformance] for the builder, which only has frames to time. */
    private fun debugBuilder(glRenderer: com.rm.apogee.render.GlRenderer) {
        val now = System.nanoTime()
        if (now - perfLookedNanos > 1_000_000_000L) {
            perfLookedNanos = now
            perfLogging = host.debugSwitch("debug-perf")
            glRenderer.debugCpuTiming = perfLogging
            glRenderer.debugFreeRun = host.debugSwitch("debug-free-run")
        }
        if (!perfLogging || now - perfSince < 5_000_000_000L) return
        perfSince = now
        glRenderer.frameTimes.take()?.let { Log.i("ApogeePerf", "builder scale %.2f frames %s".format(renderScale, it)) }
    }

    private var allocThreads: Map<String, Long> = emptyMap()
    private var allocProcess = -1L

    /** Allocation rates over the last [seconds], whole process and by noted thread, in MB/s, or null with the probe off. */
    private fun allocReport(seconds: Double): String? {
        if (com.rm.apogee.platform.AllocProbe.threadBytes == null) return null
        val threads = com.rm.apogee.platform.AllocProbe.totals()
        val process = com.rm.apogee.platform.AllocProbe.processBytes?.invoke() ?: -1L
        // Each thread's growth, summed by name over a pool's threads; new threads count from the next report.
        val rates = LinkedHashMap<String, Long>()
        for ((key, bytes) in threads) {
            val before = allocThreads[key] ?: continue
            val name = key.substringBefore('#')
            rates[name] = (rates[name] ?: 0L) + bytes - before
        }
        val line = "alloc process %s MB/s, threads %s".format(
            if (allocProcess >= 0 && process >= 0) "%.2f".format((process - allocProcess) / 1e6 / seconds) else "?",
            rates.entries.sortedByDescending { it.value }.joinToString(" ") { (name, bytes) -> "%s %.2f".format(name, bytes / 1e6 / seconds) },
        )
        allocThreads = threads; allocProcess = process
        return line
    }

    private var perfLookedNanos = 0L
    private var perfLogging = false
    private var perfSince = 0L
    private var perfFrames = 0L
    private var perfRenderer: com.rm.apogee.render.GlRenderer? = null
    private var perfBuild = 0.0
    private var perfSea = 0.0
    private var perfSamples = 0

    private var chatSeen = 0L
    private var chatFor: GameSession? = null

    /** New chat lines into the HUD: the window's list, a moment under the buttons, and unread. */
    private fun showChat(current: GameSession) {
        if (chatFor !== current) {
            chatFor = current; chatSeen = 0L
            hudState.chatLines = emptyList(); hudState.chatToasts = emptyList(); hudState.chatUnread = 0
        }
        val count = current.chatCount
        if (count == chatSeen) return
        val lines = current.chatLines()
        val fresh = lines.filter { it.id > chatSeen }
        chatSeen = count
        hudState.chatLines = lines
        val now = System.nanoTime()
        hudState.chatToasts = (hudState.chatToasts + fresh.map { com.rm.apogee.game.ChatToast(it, now) }).takeLast(com.rm.apogee.game.ChatToast.MOST)
        if (!hudState.chatOpen) hudState.chatUnread += fresh.size
    }

    private var telemetryShownNanos = 0L
    private var readoutsShownNanos = 0L

    private fun readoutsDueAt(now: Long): Boolean {
        if (now - readoutsShownNanos < TELEMETRY_EVERY_NANOS) return false
        readoutsShownNanos = now
        return true
    }

    /** Telemetry for the navball each frame, and readouts at their pace ([HudState.telemetry]). */
    private fun showTelemetry(latest: com.rm.apogee.game.FlightTelemetry) {
        hudState.liveTelemetry = latest
        val shown = hudState.telemetry
        val now = System.nanoTime()
        val changed = latest.craftName != shown.craftName || latest.destroyed != shown.destroyed ||
            latest.stage != shown.stage || latest.sasMode != shown.sasMode || latest.targetName != shown.targetName ||
            latest.frameChosen != shown.frameChosen || latest.frame != shown.frame || latest.lost != shown.lost
        if (changed || now - telemetryShownNanos >= TELEMETRY_EVERY_NANOS) {
            hudState.telemetry = latest
            telemetryShownNanos = now
        }
    }

    private val autoResolution = com.rm.apogee.render.AutoResolution(settings.autoResolutionStep)
    private var renderScale = 1.0
    private var resolutionFor: GameSession? = null

    /**
     * Sets the 3D view's resolution from Settings. Automatic keeps a flight's frame rate up, and
     * is full resolution outside a flight.
     */
    private fun applyResolution(glRenderer: com.rm.apogee.render.GlRenderer, current: GameSession?) {
        if (!host.canScaleRender) return
        val now = System.nanoTime()
        if (resolutionFor !== current) { resolutionFor = current; autoResolution.reset(now) }
        val choice = settings.resolution
        val wanted = when {
            choice != com.rm.apogee.render.Resolution.AUTO -> choice.scale
            current == null -> 1.0
            else -> {
                if (current.surfaceReady && autoResolution.update(now, glRenderer.framesDrawn.get())) {
                    settings.autoResolutionStep = autoResolution.step
                }
                autoResolution.scale
            }
        }
        if (wanted == renderScale) return
        renderScale = wanted
        host.runOnMain { host.renderAt(wanted) }
    }

    /** The keys held, the controller and the map's burn tool, once a frame. */
    private fun controlsTick(now: Long) {
        if (keysDown.isNotEmpty() || toolKeys.isNotEmpty()) { if (keysElsewhere) leaveKeys() else throttleKeys(now) }
        if (sasKey.held(now)) padAction(com.rm.apogee.input.PadAction.SAS_LIST)
        pad.tick(
            now, padMode(),
            when {
                hudState.mapMode -> com.rm.apogee.input.PadLayer.MAP
                hudState.isSuit -> com.rm.apogee.input.PadLayer.ON_FOOT
                else -> com.rm.apogee.input.PadLayer.FLYING
            },
            padTarget, padPanel,
        )
        mapToolTick(now)
    }

    /** The HUD's values brought up to date, once each frame the display shows. */
    private fun frameTick() {
                val glRenderer = renderer ?: return
                glRenderer.shadowChoice = settings.shadowQuality
                applyResolution(glRenderer, session)
                hudState.frameTimeMillis = glRenderer.lastFrameTimeNanos.get() / 1_000_000f

                controlsTick(System.nanoTime())
                if (session == null) debugBuilder(glRenderer)
                session?.let { current ->
                    val quality = settings.qualityOverride ?: detectedTier
                    if (quality != null) {
                        glRenderer.qualityChoice = settings.qualityOverride
                        current.requestQuality(quality)
                    }
                    current.steeringStyle = settings.steeringStyle
                    hudState.steerByScreen = current.steerByScreen
                    debugPerformance(glRenderer, current)
                    hudState.frameBuildMillis = current.lastFrameBuildNanos.get() / 1_000_000f
                    showTelemetry(current.telemetry)
                    // Readouts built afresh each frame go at the readouts' pace, since each new one
                    // recomposes whatever shows it.
                    val readoutsDue = readoutsDueAt(System.nanoTime())
                    hudState.going = current.controlledGoing
                    tutorialRun?.let { run ->
                        if (readoutsDue) {
                            run.tick(com.rm.apogee.game.tutorial.TutorialView.of(hudState, current), System.nanoTime() / 1e9)
                            hudState.tutorial = run.line
                            if (run.finished) settings.markTutorialDone(run.tutorial.id)
                        }
                    }
                    // Only when it changes, or the stack recomposes every frame.
                    if (hudState.stages !== current.stageCards) hudState.stages = current.stageCards
                    hudState.connecting = !current.connected && current.rejectionReason == null
                    hudState.multiplayer = current.multiplayer
                    hudState.hosting = current.hostingOthers
                    hudState.isHost = current.isHost || current.hostingOthers
                    current.players.let { if (it != hudState.players) hudState.players = it }
                    hudState.needsPassword = current.needsPassword
                    hudState.sentOut = current.sentOut
                    if (current.lost && !hudState.linkLost) { hudState.linkLost = true; rejoin() }
                    showChat(current)
                    hudState.surfaceReady = current.surfaceReady
                    hudState.connectionError = current.rejectionReason
                    hudState.canJoin = current.joinable
                    // Only when changed; new messages come each second, not each frame.
                    current.baseService.let { if (it != hudState.baseService) hudState.baseService = it }
                    current.nearestBase.let { if (it != hudState.nearBase) hudState.nearBase = it }
                    current.weatherWarning.let { if (it != hudState.weatherWarning) hudState.weatherWarning = it }
                    if (current.struck != hudState.struck) hudState.struck = current.struck
                    // The focus button follows the map when it falls back to the craft by itself.
                    if (hudState.mapMode && readoutsDue) current.mapFocusName.let { if (it != hudState.mapFocus) hudState.mapFocus = it }
                    if (readoutsDue) hudState.chute = current.chuteState
                    if (readoutsDue) hudState.burn = current.burnReadout
                    if (readoutsDue) hudState.mapSelection = current.mapSelection
                    // When the autopilot or keeper core has the throttle, show where it is.
                    if (current.localAutoBurn || current.localAutoLand || hudState.power?.keeping == true) {
                        // To the half percent, so it only changes when the display would.
                        val shown = kotlin.math.round(current.telemetry.throttle * 200.0).toFloat() / 200f
                        if (shown != hudState.throttle) hudState.throttle = shown
                    }
                    if (readoutsDue) hudState.landing = current.landingReadout
                    if (hudState.mapPlannable != current.mapPlannable) hudState.mapPlannable = current.mapPlannable
                    if (hudState.mapDotted != current.mapDotted) hudState.mapDotted = current.mapDotted
                    current.hearSuccess(tutorial = tutorialRun != null)
                    // The career's news, one at a time, each for a few seconds.
                    if (hudState.banner == null) {
                        current.nextFeat()?.let { feat ->
                            if (feat.quiet) {
                                hudState.banner = HudState.Banner(feat.title, feat.grade, good = true, id = System.nanoTime(), quiet = true)
                                return@let
                            }
                            val detail = listOf(feat.grade.uppercase(), if (feat.insight > 0) "+${feat.insight} insight" else "").filter { it.isNotEmpty() }.joinToString(" · ")
                            hudState.banner = HudState.Banner(feat.title.uppercase(), detail, good = true, id = System.nanoTime())
                        } ?: current.nextRefusal()?.let { reason ->
                            hudState.banner = HudState.Banner("NOT ALLOWED", reason, good = false, id = System.nanoTime())
                        }
                    }
                    if (readoutsDue) hudState.window = current.windowReadout
                    hudState.autopilotNote = current.autopilotNote
                    if (readoutsDue) hudState.dock = current.dockReadout
                    if (readoutsDue) hudState.joints = current.joints
                    val shared = current.sharedWith
                    if (shared == null) {
                        hudState.sharedWith = null
                    } else {
                        // Newly shared, so open the card for them to choose a pilot.
                        if (hudState.sharedWith == null) hudState.statusOpen = HudState.STATUS_SHARED
                        hudState.sharedWith = shared.other
                        hudState.sharedPilot = when (shared.pilot) {
                            "" -> "both"
                            current.myId -> "me"
                            else -> "them"
                        }
                    }
                    hudState.ownedCraft = current.ownedCraftCount
                    current.career.let {
                        if (it != hudState.career) {
                            hudState.career = it
                            hudState.goal = goalInFlight(it)
                            // Earned while it was open, so nothing's left to close it.
                            if (hudState.goal == null && hudState.statusOpen == HudState.STATUS_GOAL) hudState.statusOpen = null
                        }
                    }
                    offerTour(current)
                    current.worldFirsts.let { if (it != hudState.worldFirsts) hudState.worldFirsts = it }
                    current.logbook.let { if (it !== hudState.logbook) hudState.logbook = it }
                    current.placesFound.let { if (it !== hudState.placesFound) hudState.placesFound = it }
                    hudState.hasWheels = current.controlledHasWheels
                    hudState.hasRcs = current.controlledHasRcs
                    hudState.hasFoldouts = current.controlledHasFoldouts
                    hudState.hasDrill = current.controlledHasDrill
                    hudState.isSuit = current.controlledIsSuit
                    hudState.crewLost = current.crewLostWith
                    if (readoutsDue) hudState.crew = current.crewCard
                    if (readoutsDue) hudState.crewSeats = current.controlledSeats
                    hudState.surveyedHere = current.surveyedHere
                    hudState.currentsHere = current.currentsHere
                    current.mapCurrents = hudState.mapResource == "CURRENTS"
                    current.mapResource = when (hudState.mapResource) {
                        "ORE" -> com.rm.apogee.core.part.ResourceType.ORE
                        "H2O" -> com.rm.apogee.core.part.ResourceType.WATER
                        else -> null
                    }
                    hudState.hasConverter = current.controlledHasConverter
                    hudState.hasFlaps = current.controlledHasFlaps
                    hudState.hasSails = current.controlledHasSails
                    current.controlledAfloat.let { if (it != hudState.afloat) hudState.afloat = it }
                    (current.controlledKind == com.rm.apogee.core.craft.CraftKind.ROVER).let { if (it != hudState.driving) hudState.driving = it }
                    hudState.canCruise = current.controlledCanCruise
                    hudState.canLand = current.controlledCanLand
                    hudState.autoLanding = current.localAutoLand
                    current.controlledGroups.let { if (it != hudState.groupsUsed) hudState.groupsUsed = it }
                    if (readoutsDue) hudState.approach = current.approachReadout
                    if (readoutsDue) current.currentReadout.let {
                        hudState.currentSpeed = it?.first ?: 0f
                        hudState.currentBearing = it?.second ?: 0f
                    }
                    if (readoutsDue) hudState.power = current.powerReadout
                    // The session decides, since switching craft stands the thrusters down.
                    hudState.rcsArmed = current.rcsArmed
                    if (!hudState.rcsArmed) hudState.rcsSlide = false
                    if (readoutsDue) hudState.rcsLeft = if (hudState.hasRcs) current.rcsLeft else null
                    if (settings.showDebugOverlay) hudState.voices = com.rm.apogee.audio.AudioEngine.activeVoices
                    mixFromSettings()
                    current.clock?.let { clock ->
                        // In a bubble of their own, it's the bubble's warp they see and set.
                        val bubble = current.bubbleRate
                        hudState.warp = if (bubble != null) current.viewWarp else clock.warp
                        hudState.warpRequested = bubble ?: clock.warpRequested
                        current.viewLead.let { if (kotlin.math.abs(it - hudState.aheadBy) > 0.5 || (it == 0.0) != (hudState.aheadBy == 0.0)) hudState.aheadBy = it }
                        // With others in and the host's say over warp, only the host has the button.
                        hudState.warpAllowed = clock.warpAllowed && (!clock.shared || !clock.warpHostOnly || current.isHost)
                        hudState.warpShared = clock.shared
                        hudState.canPause = clock.warpAllowed && (!clock.shared || current.isHost)
                        if (hudState.warpVote != clock.vote) hudState.warpVote = clock.vote
                        hudState.warpHeldBy = clock.heldBy
                        hudState.clientId = current.clientId
                    }
                    // To a tenth, so it doesn't flicker.
                    current.worldRateNow.let { r ->
                        val shown = if (r.isNaN()) Double.NaN else kotlin.math.round(r * 10.0) / 10.0
                        if (!(shown == hudState.warpActual || (shown.isNaN() && hudState.warpActual.isNaN()))) hudState.warpActual = shown
                    }
                    // Rewinding is only for your own world with nobody else in it, like warp.
                    hudState.canRewind = flyingSolo && hudState.warpAllowed && !hudState.warpShared
                    hudState.savePoint = currentSavePoint()?.at
                    hudState.canRevert = launchPoint != null
                    hudState.canRestart = tutorialFlight && flownTutorial != null
                }

                frameBus.latest()?.latest?.let { frame ->
                    hudState.simTick = frame.simTick
                    hudState.drawnItems = frame.items.size
                }
    }

    // --- lifecycle -----------------------------------------------------------

    /** The app's gone to the background. */
    fun pause() {
        inBackground = true
        com.rm.apogee.audio.AudioEngine.pause(true)
    }

    /**
     * Saves the solo world whenever the app goes out of sight, since Android can kill a
     * backgrounded app and a closed tab is gone. It's written before this returns.
     */
    fun hidden() {
        builderSession?.saveWorking()
        session?.let { running ->
            running.hiddenFromView = true
            if (running.hostingOthers) hostInBackground(running)
        }
        if (tutorialFlight && session != null) return
        val running = session
        if (running != null) saveFlight(running) else saveSoloWorld()
    }

    /** Back from the background. */
    fun resume() {
        inBackground = false
        stopHostingInBackground()
        session?.hiddenFromView = false
        com.rm.apogee.audio.AudioEngine.pause(false)
        // On a phone, full screen everywhere, menus too. The system bars come back with a swipe.
        if (host.fullscreenMenus || appScreen.needsWorldSurface) host.fullscreen(true)
    }

    /** A browser took its graphics away: the world's saved, then stopped until [graphicsBack]. */
    fun graphicsLost() {
        hidden()
        pause()
        session?.let { running -> scope.launch { running.holdWarp() } }
    }

    /** They're back, and the world goes on in real time, out of sight if the page still is. */
    fun graphicsBack(inSight: Boolean) {
        if (inSight) resume()
        session?.let { running -> scope.launch { running.releaseWarp() } }
    }

    /** Whether a flight's loading screen is up, waiting for its first ground. */
    val waitingForGround: Boolean get() = session?.surfaceReady == false

    fun destroy() {
        stopHostingInBackground()
        serverBrowser.stop()
        leaveWorld()
        com.rm.apogee.audio.AudioEngine.stop()
    }

    /** How the next flight should be started. */
    private sealed interface SessionMode {
        data object Solo : SessionMode
        /** A tutorial's own world, flying [vessel] in it, or a fresh craft when null. */
        class Tutorial(val world: World, val vessel: Long?) : SessionMode
        data class Host(val name: String) : SessionMode
        data class Joined(val session: GameSession) : SessionMode
    }

    private companion object {
        /** How long a save waits for a gap between ticks before taking the world as it is, in ms. */
        const val TICK_WAIT_MILLIS = 2_000L
        /** Between looks at what the music should be. */
        const val MUSIC_EVERY_MILLIS = 250L

        /** How long a hosted game out of sight waits with nobody in before it closes, and how often its notice changes, in ms. */
        const val ALONE_MILLIS = 5L * 60_000L
        const val BACKGROUND_REFRESH_MILLIS = 10_000L

        /** How long to keep trying to get back into a game after the link drops, and how often, in ms. */
        const val REJOIN_MILLIS = 600_000L

        /** After this long trying to get back in, it says the host may have left, in ms. */
        const val HOST_MAYBE_GONE_MILLIS = 30_000L

        /** How long the craft picker waits for the host's craft before it stops saying so. */
        const val OFFER_WAIT_NANOS = 5_000_000_000L
        const val REJOIN_EVERY_MILLIS = 3_000L

        /** How often the HUD's readouts change: ten times a second. */
        const val TELEMETRY_EVERY_NANOS = 100_000_000L

        /** How far a craft's lowest point can ride above the waves and still be afloat, in metres. */
        const val AT_SEA_CLEARANCE = 1.0
        /** The up/down buttons' slide, before the stick's cubed response: about 0.35 m/s² on a tug. */
        const val LIFT_BUTTON = 0.35f

        /** How long Shift or Ctrl takes to move the throttle from off to full, in seconds. */
        const val THROTTLE_KEY_SECONDS = 1.5f

        /** The warps a controller steps through, matching the warp picker. */
        val WARP_STEPS: List<Double> = listOf(0.0, 1.0, 2.0, 4.0) + World.WARP_RATES.filter { it > World.PHYSICS_WARP }

        const val TAG = "Apogee"
    }
}
