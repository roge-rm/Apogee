package com.rm.apogee.game

import com.rm.apogee.core.craft.CraftDesign
import com.rm.apogee.core.craft.CraftOrientation
import com.rm.apogee.core.craft.StockCraft
import com.rm.apogee.core.math.Quat
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.orbit.CelestialBody
import com.rm.apogee.core.orbit.Orbit
import com.rm.apogee.core.orbit.SolarSystem
import com.rm.apogee.core.orbit.SystemData
import com.rm.apogee.core.part.PartCatalog
import com.rm.apogee.core.part.StockParts
import com.rm.apogee.core.world.Command
import com.rm.apogee.core.world.World
import com.rm.apogee.core.world.VesselKinematics
import com.rm.apogee.audio.AudioEngine
import com.rm.apogee.audio.MusicScene
import com.rm.apogee.audio.SoundScene
import com.rm.apogee.audio.Recipes
import com.rm.apogee.audio.Materials
import com.rm.apogee.audio.VoiceFlags
import com.rm.apogee.core.world.PartEventKind
import com.rm.apogee.core.world.ServerMessage
import kotlin.math.roundToInt
import com.rm.apogee.core.world.VesselCondition
import com.rm.apogee.core.world.VesselPose
import com.rm.apogee.net.ClientPrediction
import com.rm.apogee.net.ClientVessel
import com.rm.apogee.net.GameClient
import com.rm.apogee.core.world.Protocol
import com.rm.apogee.net.LoopbackTransportPair
import com.rm.apogee.net.Transport
import com.rm.apogee.platform.PerfHints
import com.rm.apogee.render.FrameBus
import com.rm.apogee.render.FrameSchedule
import com.rm.apogee.render.waitMillis
import com.rm.apogee.render.RenderFrame
import com.rm.apogee.render.PartAnim
import com.rm.apogee.render.PartModels
import com.rm.apogee.render.ConditionLook
import com.rm.apogee.render.RenderItem
import com.rm.apogee.render.StackCaps
import com.rm.apogee.render.QualityTier
import com.rm.apogee.render.RenderLine
import com.rm.apogee.render.WorldView
import com.rm.apogee.server.GameServer
import com.rm.apogee.server.ServerConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import com.rm.apogee.platform.AtomicLong
import com.rm.apogee.platform.System
import com.rm.apogee.platform.synchronized
import com.rm.apogee.platform.format
import com.rm.apogee.platform.Log
import com.rm.apogee.core.math.Math
import kotlin.concurrent.Volatile

/**
 * One play session: a server, a client, and the bridge to the renderer.
 *
 * Single player is a one-player server, reached over a [LoopbackTransportPair] through the same
 * [GameClient] and protocol as a networked client. Joining a remote host swaps in a socket.
 */
class GameSession private constructor(
    private val frameBus: FrameBus,
    private val perfHints: PerfHints?,
    private val catalog: PartCatalog,
    /** Null when joined to someone else's game. */
    private val hostedServer: GameServer?,
    private val client: GameClient,
    private val transport: Transport,
    /**
     * A craft to put on the pad once connected, or null to fly what's already there. Sent as a
     * command, since in a persistent world the player usually owns something already.
     */
    private val launchDesign: CraftDesign? = null,
    /** Where to put [launchDesign], or null to let the design decide. */
    private val launchSiteId: String? = null,
    /** Joined someone else's game and picks what to fly once in. See [chooseCraft]. */
    choosing: Boolean = false,
) {
    /** Still to pick what to fly, from the player's own craft and [offeredCraft]. */
    var choosingCraft by mutableStateOf(choosing)
        private set

    /** The craft the server offers, as they arrive. */
    val offeredCraft: List<CraftDesign> get() = client.offered

    /** How many craft the server is offering, or -1 before it says. */
    val offeredCount: Int get() = client.offeredCount

    /** The name of the craft the player already has in this world, or null if none. */
    val craftHereName: String? get() = client.controlledVessel?.let { id -> client.vessel(id)?.design?.name ?: "your craft" }

    /**
     * Flies [design], put down where the host starts if it suits the design: the host's site when
     * it's on another world or the same one the design would pick, else the design's own.
     */
    suspend fun chooseCraft(design: CraftDesign) {
        val own = World.launchSiteFor(design, catalog)
        val hosts = client.offeredSite?.let { id -> World.launchSites.firstOrNull { it.id == id } }
        val site = if (hosts != null && (hosts.bodyId != own.bodyId || hosts.id == own.id)) hosts.id else own.id
        client.send(Command.SpawnCraft(design.withoutEmptyStages(), site))
        choosingCraft = false
    }

    /** Goes on flying the craft the player already has here. */
    fun keepCraft() {
        choosingCraft = false
    }

    /** Whether others can be here: a game joined, or one open to the network. */
    val multiplayer: Boolean get() = hostedServer == null || network != null

    /** Whether this is the host of a game open to others, which ends when it leaves. */
    val hostingOthers: Boolean get() = hostedServer != null && network != null

    /** Turned away for a missing or wrong password, the link to the game gone, and who's in it. */
    val needsPassword: Boolean get() = client.needsPassword
    val sentOut: Boolean get() = client.sentOut
    val lost: Boolean get() = client.lost
    val players: List<com.rm.apogee.core.world.PlayerInfo> get() = client.players

    /** Sends player [clientId] out of the game. Only the host can. */
    suspend fun kick(clientId: String) {
        client.send(Command.Kick(clientId))
    }

    /** How many others are in this game this player hosts. */
    val othersIn: Int get() = ((hostedServer?.playerCount ?: 1) - 1).coerceAtLeast(0)

    /**
     * The app's out of sight: no frames are built until it's back (see [start]), and a game only
     * this player is in stands still.
     */
    @Volatile var hiddenFromView = false
        set(value) {
            field = value
            hostedServer?.held = value && network == null
        }

    /** Chat so far, oldest first, and how many lines have come in, to tell when there's more. */
    fun chatLines(): List<com.rm.apogee.net.ChatLine> = client.chatHistory()
    val chatCount: Long get() = client.chatCount

    /** Says [text] to everyone in the game. */
    suspend fun sendChat(text: String) {
        val line = text.trim()
        if (line.isNotEmpty()) client.send(Command.Chat(line))
    }

    val camera = CameraController()

    /**
     * A second camera for map view, with its own distance range. One zoom range from tens of metres
     * to thousands of kilometres would be useless at both ends.
     */
    val mapCamera = MapCamera(
        // Close enough to see a rover's course across a few kilometres of ground.
        minDistance = 2_000.0,
        // Out to the whole system: Ultima's orbit is five hundred million kilometres across.
        maxDistance = 3.0e13,
    )

    /** Whether the map view is showing. */
    @Volatile var mapMode: Boolean = false
        set(value) { field = value; if (!value) dismissMapSelection() }

    /**
     * Local physics for the flown craft, so the throttle responds on the same frame. The server
     * stays in charge: every snapshot resets it and it simulates forward again.
     */
    private val prediction = ClientPrediction(catalog)

    /** Copies of the player's controls, so prediction sees the same inputs. */
    private var localThrottle = 0.0
    private var localPitch = 0.0
    private var localYaw = 0.0
    private var localRoll = 0.0
    private var localSas = false
    private var localSasMode = com.rm.apogee.core.world.SasMode.HOLD
    private var localNavFrame = com.rm.apogee.core.world.NavFrame.AUTO
    private var localTarget = -1L
    private var localBrakes = false
    private var localFlaps = false
    private var localReverse = false
    /** Thrusters armed, and the slide asked for: the stick's right/away and the buttons' down/up. */
    private var localRcs = false
    @Volatile private var slideRight = 0.0
    @Volatile private var slideAway = 0.0
    @Volatile private var slideLift = 0.0
    /** The slide as the craft was last told it, in its own axes, and when. */
    private val localTranslate = Vec3()
    private var translateSentNanos = 0L
    private var rcsFor = -1L
    private var seenFelledRevision = -1

    /** The flown craft's observation last reconciled to, so each is used once. */
    private var lastReconciled: ClientVessel.Observation? = null

    /** The server's time, followed smoothly. See [ServerClock]. */
    private val serverClock = ServerClock()
    private var clockSampledTick = -1L
    private var lastAdvanceNanos = 0L
    /** The server's time as followed, when the replica was last moved on. NaN for none. */
    private var lastPresent = Double.NaN

    /** Published for the debug overlay. */
    val lastFrameBuildNanos = AtomicLong(0)

    /** Debug: the sea is neither built nor drawn, to measure what it costs. */
    @Volatile var debugHideSea = false
    /** Debug: leaves out the weather events' items (tornadoes, tsunamis, quake dust, dust, snow and ash). */
    @Volatile var debugHideEventItems = false
    @Volatile var debugHideCloudItems = false
    @Volatile var debugNoFarFlood = false
    @Volatile var debugNoTsunamiField = false
    @Volatile var debugFreezeTsunamiField = false
    @Volatile var debugHideSolidSmoke = false
    @Volatile var effectParticles = 0
        private set
    @Volatile var drawnParticles = 0
        private set

    /** How long the last sea build took, in ms, for the debug performance log. */
    val seaBuildMillis: Double get() = seaScene?.lastBuildMillis ?: 0.0

    /** How long the last cloud listing took, in ms, for the debug performance log. */
    val cloudListMillis: Double get() = cloudScene?.lastListMillis ?: 0.0

    /** How long the last tsunami field and weather warning listing took on their workers, in ms, for the perf log. */
    val tsunamiFieldMillis: Double get() = cloudScene?.tsunamis?.lastFieldMillis ?: 0.0
    val warningMillis: Double get() = cloudScene?.warnings?.lastMillis ?: 0.0
    val framesPublished = AtomicLong(0)

    /** Telemetry for the HUD, refreshed each published frame. */
    @Volatile var telemetry: FlightTelemetry = FlightTelemetry.EMPTY
        private set

    private var serverJob: Job? = null
    private var clientJob: Job? = null
    private var presentJob: Job? = null
    private var network: NetworkHost? = null

    /** The port this session is hosting on, or null when it isn't hosting. */
    var hostedPort: Int? = null
        private set

    /** Players connected to the game this session is hosting. */
    val hostedPlayerCount: Int get() = hostedServer?.playerCount ?: 0

    /**
     * Runs [task] on the hosted server's tick thread, between steps. Does nothing when joined to
     * someone else's game.
     */
    fun betweenTicks(task: () -> Unit): Boolean {
        val server = hostedServer ?: return false
        server.runBetweenTicks(task)
        return true
    }

    /**
     * What [take] gives between two ticks, waited for on this thread. Taken here straight away if
     * the server has stopped or there's none, and after [waitMillis] if it's stuck.
     */
    fun <T> takeBetweenTicks(waitMillis: Long, take: () -> T): T {
        val server = hostedServer ?: return take()
        val job = serverJob ?: return take()
        val taken = com.rm.apogee.platform.AtomicReference<Result<T>?>(null)
        val givenUp = com.rm.apogee.platform.AtomicInteger(0)
        val ready = com.rm.apogee.platform.Latch()
        server.runBetweenTicks {
            if (givenUp.get() == 0) taken.set(runCatching(take))
            ready.open()
        }
        // A stopped server never gets to it, and once its last tick is over the world is still.
        val watching = job.invokeOnCompletion { ready.open() }
        ready.await(waitMillis)
        givenUp.set(1)
        watching.dispose()
        return (taken.get() ?: runCatching(take)).getOrThrow()
    }

    private val cameraPosition = Vec3()
    private val cameraRotation = Quat.identity()
    /** The way the camera looks, body-fixed, for the effects, made once. */
    private val sandForward = Vec3()
    /** [cameraRotation] before any quake shake, for the controls that steer by the view. */
    private val controlRotation = Quat.identity()
    private var cameraShaken = false
    private val scratch = Vec3()
    private val predictedPosition = Vec3()
    private val predictedRotation = Quat.identity()
    private val bodyRotation = Quat.identity()
    private val scratchCameraBodyFixed = Vec3()
    private val scratchGroundVelocity = Vec3()
    private val scratchWheelSpin = Vec3()
    private val leaves = ArrayList<PartModels.Leaf>()

    private val bodyFixedCamera = Vec3()

    /**
     * Builds terrain geometry from the simulation's height field. Made once the quality tier is
     * known.
     */
    private var terrainBuilder: TerrainBuilder? = null
    private var drawFarSurface = true
    private var chunkRange = 0.0

    private var lastRenderTime = 0.0

    private val designRadii = DesignRadii(catalog)

    /** The pilot's part in [design]: its crewed command part, else a probe core. -1 for neither. */
    private fun seatOf(design: CraftDesign): Int = seats.getOrPut(design) {
        val commands = design.parts.indices.filter { catalog[design.parts[it].partId]?.module<com.rm.apogee.core.part.Command>() != null }
        commands.firstOrNull { (catalog[design.parts[it].partId]?.module<com.rm.apogee.core.part.Command>()?.crewCapacity ?: 0) > 0 }
            ?: commands.firstOrNull() ?: -1
    }
    private val seats = HashMap<CraftDesign, Int>()

    /** The flown craft's part the cockpit camera sits inside, left undrawn, or -1. */
    @Volatile private var cockpitPart = -1

    /** Smoke, dust, spray, flames, rain and lightning. */
    private var effects: Effects? = null
    private val frameEmitters = ArrayList<EngineEmitter>()

    /** Clouds and the camera's air, while the world has weather and the camera is in it. */
    private var cloudScene: CloudScene? = null
    /** Quakes and their warnings on an airless solid world, which has no [cloudScene]. */
    private var airlessQuakes: AirlessQuakes? = null
    private var seaScene: SeaScene? = null

    /** The quakes drawn and heard on [attractor], as last made. */
    private fun quakeSceneOn(attractor: CelestialBody): QuakeScene? =
        cloudScene?.takeIf { it.body === attractor }?.quakes ?: airlessQuakes?.takeIf { it.body === attractor }?.quakes

    // The sea at the camera this frame, for the ears.
    private var seaHeard = 0.0
    private var seaRough = 0.0
    private var seaStorm = 0.0

    /**
     * Each hull's bow height over the water last frame, by craft and part, to hear it slap a wave.
     */
    private val bowGaps = HashMap<Long, Double>()
    private val slapSample = com.rm.apogee.core.sea.SeaSample()

    private fun smoothstepD(a: Double, b: Double, x: Double): Double {
        val t = ((x - a) / (b - a)).coerceIn(0.0, 1.0)
        return t * t * (3.0 - 2.0 * t)
    }

    private val cloudCamera = Vec3()
    /** The flown craft, body-fixed, for weather warnings. */
    private val warnAt = Vec3()

    /** How many times lightning has hit the flown craft, for the screen's flash. */
    @Volatile var struck = 0
        private set

    /** The hurricane, tornado or tsunami most worth a warning at the flown craft, or null. */
    val weatherWarning: WeatherWarnings.Warning?
        get() = if (wreckedId != null) null else (cloudScene?.warnings ?: airlessQuakes?.warnings)?.current

    /** The solar system, built once. Nothing about it changes. */
    private val system = SolarSystem.defaultSystem()

    val connected: Boolean get() = client.connected
    val rejectionReason: String? get() = client.rejectionReason

    /** The scope for terrain builds, so they can outlive a single frame. */
    private lateinit var terrainScope: CoroutineScope

    /** Where the ground, sea and sky are built, until [stop]. */
    private lateinit var buildScope: CoroutineScope

    /**
     * Supplies the renderer's terrain hand-off and the device's quality tier. Set once the GL
     * thread has judged the device.
     */
    private var scatterStreamer: ScatterStreamer? = null
    private val stoneClearings = StoneClearings()

    private var terrainBuilderSource: com.rm.apogee.render.TerrainSource? = null

    /** Held while the terrain's builders are made or stopped, so a frame can't make more after [stop]. */
    private val terrainLock = Any()
    @Volatile private var stopped = false

    fun attachTerrain(source: com.rm.apogee.render.TerrainSource, quality: QualityTier) = synchronized(terrainLock) {
        if (!stopped) replaceTerrain(source, quality)
    }

    private fun replaceTerrain(source: com.rm.apogee.render.TerrainSource, quality: QualityTier) {
        terrainBuilderSource = source
        // Called again whenever the GL surface is recreated. The builder already rebuilds the
        // chunks the GPU lost, so keep it; a new one would leave the old workers publishing into
        // the same source.
        if (terrainBuilder != null && terrainQuality == quality) return
        terrainBuilder?.let {
            Log.i("ApogeeTerrain", "builder replaced: $terrainQuality -> $quality")
            it.stop()
            // Release what the old builder left in the source, or the new one waits on it forever
            // behind the loading screen.
            source.releaseAllChunks()
        }
        scatterStreamer?.stop()
        effects = null
        cloudScene = null
        airlessQuakes = null
        seaScene = null
        terrainQuality = quality
        terrainBuilder = TerrainBuilder(source, quality)
        scatterStreamer = ScatterStreamer(source.scatter, quality)
    }

    private var terrainQuality: QualityTier? = null
    @Volatile private var requestedQuality: QualityTier? = null

    fun requestQuality(quality: QualityTier) { requestedQuality = quality }

    /**
     * Whether the craft has ground under it yet. False until the first terrain patch is built, so
     * the flight view waits for it.
     */
    val surfaceReady: Boolean
        get() = terrainBuilder?.patchReady ?: false

    fun start(scope: CoroutineScope) {
        terrainScope = scope
        buildScope = CoroutineScope(scope.coroutineContext + SupervisorJob(scope.coroutineContext[Job]))
        serverJob = hostedServer?.start(scope, SERVER_THREAD)
        clientJob = client.connect(scope)
        // Once the handshake lands, put the launched craft on the pad. The server refuses anything
        // before the handshake.
        scope.launch(Dispatchers.Default) {
            while (isActive && !client.connected && client.rejectionReason == null) {
                delay(16)
            }
            if (client.connected) launchPendingDesign()
        }
        presentJob = scope.launch(FRAME_THREAD) {
            val schedule = FrameSchedule()
            while (isActive) {
                // Out of sight nothing's drawn, so no frames and no ground to build for them. The
                // server goes on.
                if (hiddenFromView) { delay(HIDDEN_POLL_MILLIS); continue }
                val started = System.nanoTime()
                buildFrame(started)
                refreshScreenAttitude()
                val ended = System.nanoTime()
                lastFrameBuildNanos.set(ended - started)
                com.rm.apogee.platform.AllocProbe.note("frame-build")
                perfHints?.reportActualWorkDuration(lastFrameBuildNanos.get())
                delay(waitMillis(schedule.next(started, ended, frameBus.drawInterval)))
            }
        }
    }

    fun stop() {
        presentJob?.cancel(); presentJob = null
        // Everything held lets go for good. Cancelling doesn't wait for a frame already being
        // built, so stop sound here or a late frame puts its scene back.
        synchronized(soundLock) {
            soundStopped = true
            AudioEngine.scene(0, IntArray(0), IntArray(0), IntArray(0), FloatArray(0))
        }
        clientJob?.cancel(); clientJob = null
        serverJob?.cancel(); serverJob = null
        network?.stop?.invoke(); network = null
        hostedPort = null
        client.close()
        transport.close()
        prediction.reset()
        synchronized(terrainLock) {
            stopped = true
            terrainBuilder?.stop()
            scatterStreamer?.stop()
            terrainBuilder = null
        }
        if (::buildScope.isInitialized) buildScope.cancel()
        frameBus.clear()
    }

    /**
     * Opens this session's server to the network and announces it. The host's own client stays on
     * the loopback, so it can play with no network.
     */
    private fun openToLan(server: GameServer, scope: CoroutineScope, serverName: String, locked: Boolean) {
        val opened = openToNetwork(server, scope, serverName, catalog.contentHash, locked) ?: return
        network = opened
        hostedPort = opened.port
    }

    // --- commands ------------------------------------------------------------

    private suspend fun withControlledVessel(block: suspend (Long) -> Unit) {
        client.controlledVessel?.let { block(it) }
    }

    /** How the world's clock is running, as the last snapshot said. */
    val clock: com.rm.apogee.core.world.Snapshot? get() = client.latestSnapshot

    /** Asks for the world to run at [rate] times real time. 0 pauses it. */
    suspend fun setWarp(rate: Double) {
        warpHold.asked(rate)
        client.send(Command.SetWarp(rate))
    }

    private val warpHold = WarpHold()

    /** Pauses the world while it can't be seen, unless it already is. */
    suspend fun holdWarp() {
        if (warpHold.hold()) client.send(Command.SetWarp(0.0))
    }

    /** Goes on in real time, if [holdWarp] paused it and the player hasn't said otherwise since. */
    suspend fun releaseWarp() {
        if (warpHold.release()) client.send(Command.SetWarp(1.0))
    }

    /** Takes craft [id] out of the world for good. */
    suspend fun removeCraft(id: Long) {
        client.send(Command.RemoveVessel(id))
    }

    suspend fun setThrottle(value: Double) {
        localThrottle = value
        pushControlsToPrediction()
        withControlledVessel { client.send(Command.SetThrottle(it, value)) }
    }

    suspend fun setAttitude(pitch: Double, yaw: Double, roll: Double) {
        stickUp = pitch; stickRight = yaw; stickRoll = roll
        // Someone on foot: up walks forward, and right turns them about their own height (their
        // roll).
        if (controlledIsSuit) {
            sendAttitude(pitch, 0.0, yaw + roll)
            return
        }
        if (steerByScreen) {
            val (p, y, r) = screenCommand(pitch, yaw, roll) ?: Triple(pitch, yaw, roll)
            sendAttitude(p, y, r)
        } else {
            sendAttitude(pitch, yaw, roll)
        }
    }

    /** How Settings says to read the stick, for craft the chip hasn't been touched for. */
    @Volatile var steeringStyle: com.rm.apogee.settings.SteeringStyle = com.rm.apogee.settings.SteeringStyle.ROTORCRAFT_AND_ROCKETS

    // This flight's choice from the chip, until another craft is taken in hand.
    @Volatile private var steeringChoice: Boolean? = null
    @Volatile private var steeringFor: Long? = null

    /** Whether the stick is read by the screen for the craft being flown, or by its nose. */
    val steerByScreen: Boolean
        get() {
            val id = client.controlledVessel
            if (id != steeringFor) { steeringFor = id; steeringChoice = null }
            return steeringChoice ?: steeringStyle.byScreen(controlledKind, controlledOrientation)
        }

    /** Reads the stick by the screen, or by the nose, for this flight. */
    fun chooseSteering(byScreen: Boolean) {
        steeringFor = client.controlledVessel
        steeringChoice = byScreen
        val up = stickUp; val right = stickRight; val roll = stickRoll
        terrainScope.launch { setAttitude(up, right, roll) }
    }

    /**
     * Whether reading by the screen tips the craft toward the stick (anything that flies level, and
     * all rotorcraft) instead of pointing its nose there (a craft built standing up).
     */
    val screenTilts: Boolean
        get() = controlledOrientation != CraftOrientation.VERTICAL || controlledKind == com.rm.apogee.core.craft.CraftKind.ROTORCRAFT

    /** What kind of craft is being flown. */
    val controlledKind: com.rm.apogee.core.craft.CraftKind?
        get() {
            val id = client.controlledVessel ?: return null
            val design = client.vessels.firstOrNull { it.id == id }?.design ?: return null
            if (design !== kindDesign) {
                kindDesign = design
                kind = com.rm.apogee.core.craft.CraftKind.of(design, catalog)
            }
            return kind
        }
    @Volatile private var kindDesign: com.rm.apogee.core.craft.CraftDesign? = null
    @Volatile private var kind: com.rm.apogee.core.craft.CraftKind? = null

    /**
     * The stick read by the screen, as pitch, yaw and roll. A craft that tips leans toward it, with
     * roll turning it about its up; one built standing up points its nose there. Null before
     * there's a view or a craft.
     */
    private fun screenCommand(up: Double, right: Double, roll: Double): Triple<Double, Double, Double>? {
        if (!screenTilts) {
            val (p, y) = screenAttitude(up, right) ?: return null
            return Triple(p, y, roll)
        }
        val replica = prediction.replica ?: return null
        val craft = replica.body.orientation
        val worldUp = replica.body.position.normalized()
        val turn = ScreenStick.tilt(controlRotation, craft, worldUp, replica.design.orientation.up, up, right, roll, Vec3())
        // x is pitch, y roll and z yaw, in the craft's own axes.
        return Triple(turn.x, turn.z, turn.y)
    }

    private suspend fun sendAttitude(pitch: Double, yaw: Double, roll: Double) {
        localPitch = pitch; localYaw = yaw; localRoll = roll
        lastAttitudeNanos = System.nanoTime()
        pushControlsToPrediction()
        withControlledVessel { client.send(Command.SetAttitude(it, pitch, yaw, roll)) }
    }

    // The stick as the thumb holds it, before it's turned into the craft's axes.
    @Volatile private var stickUp = 0.0
    @Volatile private var stickRight = 0.0
    @Volatile private var stickRoll = 0.0
    @Volatile private var lastAttitudeNanos = 0L

    /**
     * The stick read by the screen, as pitch and yaw: right tips the nose to the screen's right and
     * up tips it away from the camera, as if your thumb held the craft. Null before there's a view
     * or a craft.
     */
    private fun screenAttitude(up: Double, right: Double): Pair<Double, Double>? {
        val craft = prediction.replica?.body?.orientation ?: return null
        return ScreenStick.attitude(controlRotation, craft, up, right)
    }

    /**
     * Keeps a held stick meaning the same thing on screen as the craft and camera turn. Resent when
     * it has drifted.
     */
    private fun refreshScreenAttitude() {
        if (stickUp == 0.0 && stickRight == 0.0 && stickRoll == 0.0) return
        if (controlledIsSuit || !steerByScreen) return
        if (System.nanoTime() - lastAttitudeNanos < ATTITUDE_REFRESH_NANOS) return
        val (pitch, yaw, roll) = screenCommand(stickUp, stickRight, stickRoll) ?: return
        if (kotlin.math.abs(pitch - localPitch) < 0.03 && kotlin.math.abs(yaw - localYaw) < 0.03 &&
            kotlin.math.abs(roll - localRoll) < 0.03) return
        lastAttitudeNanos = System.nanoTime()
        terrainScope.launch { sendAttitude(pitch, yaw, roll) }
    }

    /** How the craft being flown was built, or null with none in hand yet. */
    val controlledOrientation: CraftOrientation?
        get() {
            val id = client.controlledVessel ?: return null
            return client.vessels.firstOrNull { it.id == id }?.design?.orientation
        }

    suspend fun setReverse(engaged: Boolean) {
        localReverse = engaged
        pushControlsToPrediction()
        withControlledVessel { client.send(Command.SetReverse(it, engaged)) }
    }

    suspend fun setBrakes(engaged: Boolean) {
        localBrakes = engaged
        pushControlsToPrediction()
        withControlledVessel { client.send(Command.SetBrakes(it, engaged)) }
    }

    /**
     * Arms the thrusters, or stands them down and stops any slide. Takes effect here at once and is
     * sent on.
     */
    fun setRcs(armed: Boolean) {
        localRcs = armed
        if (!armed) { slideRight = 0.0; slideAway = 0.0; slideLift = 0.0; localTranslate.setZero() }
        pushControlsToPrediction()
        terrainScope.launch {
            withControlledVessel {
                client.send(Command.SetRcs(it, armed))
                if (!armed) client.send(Command.SetTranslation(it, 0.0, 0.0, 0.0))
            }
        }
    }

    /**
     * What the thumbs ask the thrusters to slide, each -1..1: [right] and [away] from the camera,
     * [lift] up from the planet. Turned into craft axes every frame.
     */
    fun setSlide(right: Double, away: Double, lift: Double) {
        slideRight = right; slideAway = away; slideLift = lift
    }

    /** Whether the thrusters of the craft being flown are armed. */
    val rcsArmed: Boolean get() = localRcs

    /** Whether the craft being flown has thruster blocks. */
    val controlledHasRcs: Boolean
        get() {
            val id = client.controlledVessel ?: return false
            val design = client.vessels.firstOrNull { it.id == id }?.design ?: return false
            return design.parts.any { catalog[it.partId]?.hasModule<com.rm.apogee.core.part.Rcs>() == true }
        }

    /** Monopropellant left in the craft being flown, 0..1, or null for none carried. */
    val rcsLeft: Float?
        get() {
            val vessel = prediction.replica ?: return null
            val capacity = vessel.capacityOf(com.rm.apogee.core.part.ResourceType.MONOPROPELLANT)
            if (capacity <= 0.0) return null
            return (vessel.amountOf(com.rm.apogee.core.part.ResourceType.MONOPROPELLANT) / capacity).toFloat().coerceIn(0f, 1f)
        }

    /**
     * Keeps the thrusters' slide where the thumbs mean as camera and craft turn. Sent when it moves
     * enough, at most ten times a second, and at once when it stops.
     */
    private fun updateSlide(focusId: Long, craftRotation: Quat, focusPosition: Vec3) {
        if (rcsFor != focusId) {
            // Another craft in hand: its thrusters start stood down, on the server too.
            rcsFor = focusId
            localRcs = false
            slideRight = 0.0; slideAway = 0.0; slideLift = 0.0
            localTranslate.setZero()
            terrainScope.launch {
                client.send(Command.SetRcs(focusId, false))
                client.send(Command.SetTranslation(focusId, 0.0, 0.0, 0.0))
            }
            return
        }
        if (!localRcs) return
        val up = focusPosition.normalized()
        // Cubed, for fine control near the middle. The thrusters are sized to walk a landed module,
        // so linear is far too strong for docking.
        fun fine(x: Double) = x * x * x
        val grounded = telemetry.heightAboveGround < SLIDE_GROUNDED_BELOW
        val wanted = SlideControl.command(controlRotation, craftRotation, up, fine(slideRight), fine(slideAway), fine(slideLift), Vec3(), grounded)
        // Lining up to dock, hands off: the thrusters take out drift across the line to the other
        // port and leave the closing speed alone.
        val readout = dockReadout
        if (!grounded && wanted.lengthSq < 1e-12 && readout != null && readout.line.lengthSq > 0.5) {
            val across = Vec3().setTo(readout.relative).addScaledInPlace(readout.line, -(readout.relative dot readout.line))
            if (across.length > DRIFT_DEADBAND) {
                craftRotation.inverseRotate(across.mulInPlace(-DRIFT_GAIN), wanted)
                if (wanted.length > DRIFT_MOST) wanted.mulInPlace(DRIFT_MOST / wanted.length)
            }
        }
        val now = System.nanoTime()
        val stopping = wanted.lengthSq < 1e-12 && localTranslate.lengthSq > 0.0
        val moved = wanted.distanceTo(localTranslate) > SLIDE_RESEND
        if (!stopping && !(moved && now - translateSentNanos > SLIDE_RESEND_NANOS)) return
        localTranslate.setTo(wanted)
        translateSentNanos = now
        pushControlsToPrediction()
        val x = wanted.x; val y = wanted.y; val z = wanted.z
        terrainScope.launch { client.send(Command.SetTranslation(focusId, x, y, z)) }
    }

    /** The HUD's stage cards, refreshed a few times a second from the replica. */
    @Volatile var stageCards: List<StageCard> = emptyList()
        private set
    private var stageCardsNanos = 0L

    private fun refreshStageCards() {
        val now = System.nanoTime()
        if (now - stageCardsNanos < STAGE_CARD_INTERVAL_NANOS) return
        stageCardsNanos = now
        val vessel = prediction.replica ?: return
        stageCards = StageCard.from(vessel, com.rm.apogee.core.craft.CraftStats.analyzeLive(vessel), localThrottle)
    }

    /** Whether the craft being flown has sun wings or dishes that fold out. */
    val controlledHasFoldouts: Boolean
        get() {
            val id = client.controlledVessel ?: return false
            val design = client.vessels.firstOrNull { it.id == id }?.design ?: return false
            return design.parts.any { placed ->
                val def = catalog[placed.partId] ?: return@any false
                def.module<com.rm.apogee.core.part.SolarPanel>()?.deployable == true ||
                    def.module<com.rm.apogee.core.part.Antenna>()?.deployable == true
            }
        }

    private val controlledClient: ClientVessel?
        get() = client.controlledVessel?.let { id -> client.vessels.firstOrNull { it.id == id } }

    /** How the craft being flown gets about, worked out again only when it changes. */
    val controlledGoing: Going
        get() {
            val vessel = controlledClient ?: return Going.FLY
            if (vessel.design !== goingDesign || vessel.anchored != goingAnchored) {
                goingDesign = vessel.design; goingAnchored = vessel.anchored
                going = Going.of(vessel.design, catalog, vessel.anchored)
            }
            return going
        }
    private var goingDesign: com.rm.apogee.core.craft.CraftDesign? = null
    private var goingAnchored = false
    private var going = Going.FLY

    /** Whether the craft being flown is someone out on EVA, in their suit. */
    val controlledIsSuit: Boolean
        get() = controlledClient?.design?.parts?.singleOrNull()?.partId == com.rm.apogee.core.world.World.SUIT_PART

    /** How many the craft being flown seats. */
    val controlledSeats: Int
        get() = controlledClient?.design?.parts?.sumOf { catalog[it.partId]?.let { d -> com.rm.apogee.core.crew.Crew.seatsIn(d) } ?: 0 } ?: 0

    /** Who's aboard the craft being flown, for the crew card. */
    val crewCard: List<HudState.CrewSeat>
        get() {
            val craft = controlledClient ?: return emptyList()
            val roster = client.roster.associateBy { it.id }
            val free = craft.design.parts.indices.filter { i ->
                (catalog[craft.design.parts[i].partId]?.let { com.rm.apogee.core.crew.Crew.seatsIn(it) } ?: 0) > (craft.crew.getOrNull(i)?.size ?: 0)
            }
            return craft.crew.flatMapIndexed { part, seat ->
                seat.map { id ->
                    val member = roster[id]
                    HudState.CrewSeat(
                        id = id,
                        name = member?.name ?: "Crew",
                        where = catalog[craft.design.parts[part].partId]?.title ?: "",
                        mine = member != null,
                        canMove = free.any { it != part },
                    )
                }
            }
        }

    /** Crew member [crewId] goes out on EVA. */
    suspend fun eva(crewId: Long) = withControlledVessel { client.send(Command.Eva(it, crewId)) }

    /** Crew member [crewId] moves to the next free seat after theirs in the craft being flown. */
    suspend fun moveCrew(crewId: Long) {
        val craft = controlledClient ?: return
        val at = craft.crew.indexOfFirst { crewId in it }
        val parts = craft.design.parts.indices
        val next = (1 until parts.count()).map { (at + it) % parts.count() }.firstOrNull { i ->
            (catalog[craft.design.parts[i].partId]?.let { com.rm.apogee.core.crew.Crew.seatsIn(it) } ?: 0) > (craft.crew.getOrNull(i)?.size ?: 0)
        } ?: return
        client.send(Command.TransferCrew(craft.id, crewId, next))
    }

    suspend fun board() = withControlledVessel { client.send(Command.Board(it)) }
    suspend fun jump() = withControlledVessel { client.send(Command.Jump(it)) }
    suspend fun grab(on: Boolean) = withControlledVessel { client.send(Command.Grab(it, on)) }
    suspend fun plantFlag() = withControlledVessel { client.send(Command.PlantFlag(it)) }
    suspend fun climbOut() = withControlledVessel { client.send(Command.ClimbOut(it)) }

    /** Whether the craft being flown has drills, and converters. */
    val controlledHasDrill: Boolean get() = controlledHas { it.hasModule<com.rm.apogee.core.part.Drill>() }
    val controlledHasConverter: Boolean get() = controlledHas { it.hasModule<com.rm.apogee.core.part.Converter>() }

    private inline fun controlledHas(test: (com.rm.apogee.core.part.PartDef) -> Boolean): Boolean {
        val id = client.controlledVessel ?: return false
        val design = client.vessels.firstOrNull { it.id == id }?.design ?: return false
        return design.parts.any { placed -> catalog[placed.partId]?.let(test) == true }
    }

    private fun flamedOut(craft: com.rm.apogee.core.craft.Vessel): Boolean = flamedOut(craft, dragForces)
    private fun rotorLow(craft: com.rm.apogee.core.craft.Vessel): Boolean = rotorLow(craft, dragForces)

    /** The flown craft's power and link home, as the server last said. Null until it has. */
    val powerReadout: HudState.PowerReadout?
        get() {
            val id = client.controlledVessel ?: return null
            val systems = client.systems?.takeIf { it.vessel == id } ?: return null
            return HudState.PowerReadout(
                charge = systems.charge,
                capacity = systems.capacity,
                net = systems.net,
                powered = systems.powered,
                needsSignal = systems.needsSignal,
                signal = systems.signal,
                relays = systems.relays.size,
                controllable = systems.controllable,
                deployed = systems.deployed,
                gear = systems.gear,
                gearFolds = systems.gearFolds,
                drilling = systems.drilling,
                refining = systems.refining,
                drillState = systems.drillState,
                survey = systems.survey,
                ore = systems.ore,
                water = systems.water,
                blocked = systems.blocked,
                stunned = if (prediction.replica?.id?.raw == id) prediction.stunnedLeft else systems.stunned,
                boardable = systems.boardable,
                canGrab = systems.canGrab,
                onLadder = systems.onLadder,
                climbOnto = systems.climbOnto,
                swimming = systems.swimming,
                chill = systems.chill,
                evaBlocked = systems.evaBlocked,
                passenger = systems.passenger,
                ballast = systems.ballast,
                ballastMode = systems.ballastMode,
                holdingDepth = systems.holdingDepth,
                crush = systems.crush,
                seabed = systems.seabed,
                findBearing = systems.findBearing,
                findRange = systems.findRange,
                cruiseHeight = systems.cruiseHeight,
                mayCruise = systems.mayCruise,
                groups = systems.groups,
                lights = systems.lights,
                lamps = systems.lamps,
                hasWinch = systems.hasWinch,
                canHook = systems.canHook,
                hooked = systems.hooked,
                reel = systems.reel,
                taut = systems.taut,
                hasKeeper = systems.hasKeeper,
                keeping = systems.keeping,
                lift = systems.lift,
                canRight = systems.canRight,
                flameout = prediction.replica?.takeIf { it.id.raw == id }?.let { flamedOut(it) } ?: false,
                rotorLow = prediction.replica?.takeIf { it.id.raw == id }?.let { rotorLow(it) } ?: false,
                held = prediction.replica?.let { local ->
                    val ore = com.rm.apogee.core.part.ResourceType.ORE
                    val water = com.rm.apogee.core.part.ResourceType.WATER
                    // A list compares by contents, so the same amounts aren't a change.
                    listOf(
                        local.amountOf(ore).toFloat(), local.capacityOf(ore).toFloat(),
                        local.amountOf(water).toFloat(), local.capacityOf(water).toFloat(),
                    )
                },
            )
        }

    /** Floods the flown craft's ballast tanks ([mode] 1), blows them (-1), or leaves them (0). */
    suspend fun setBallast(mode: Int) {
        withControlledVessel { client.send(Command.SetBallast(it, mode)) }
    }

    /** Holds the flown craft at the depth it's at now, or lets it go. */
    suspend fun holdDepth(on: Boolean) {
        withControlledVessel { client.send(Command.HoldDepth(it, on)) }
    }

    /** Whether the craft being flown has sails, and wings with flaps. */
    val controlledHasSails: Boolean get() = controlledHas { it.hasModule<com.rm.apogee.core.part.Sail>() }

    val controlledHasFlaps: Boolean get() = controlledHas { (it.module<com.rm.apogee.core.part.AeroSurface>()?.flapLift ?: 0.0) > 0.0 }

    /** The craft being flown, or null. */
    val controlledId: Long? get() = client.controlledVessel

    /** Whether the craft being flown is a plane in the air, which can hold height and heading. */
    val controlledCanCruise: Boolean
        get() {
            val replica = prediction.replica ?: return false
            return !replica.touchingGround && replica.defs.any { it.hasModule<com.rm.apogee.core.part.AeroSurface>() }
        }

    /**
     * Whether the flown craft is riding the water, so its readouts are a boat's. Holds a moment
     * after the water last held it up, so a boat thrown off a crest doesn't flick to a plane's.
     */
    val controlledAfloat: Boolean
        get() {
            val replica = prediction.replica ?: return false
            val now = kotlin.time.TimeSource.Monotonic.markNow()
            if (replica.buoyed && !replica.submerged && !replica.touchingGround) afloatAt = now
            if (replica.submerged || replica.touchingGround) afloatAt = null
            val at = afloatAt ?: return false
            return (now - at).inWholeMilliseconds < AFLOAT_HOLD_MS
        }

    private var afloatAt: kotlin.time.TimeSource.Monotonic.ValueTimeMark? = null

    /** Whether the flown craft is resting on the ground. */
    val controlledGrounded: Boolean get() = prediction.replica?.touchingGround == true

    /** Whether it's asleep on the server. It isn't stepped here then, so nothing says it's on the ground. */
    val controlledParked: Boolean get() = prediction.parked

    /** The world the flown craft is round and the one it targets, by id, or blank. */
    val controlledBody: String get() = prediction.replica?.referenceBodyId ?: ""
    val controlledTargetBody: String get() = localTargetBody

    /** The moon the flown craft's path meets next, by id or blank: as it coasts, and after its planned burn. */
    @Volatile var pathReaches: String = ""
        private set
    @Volatile var burnReaches: String = ""
        private set

    /** How near the path (after the planned burn, if there is one) passes the craft targeted, in metres, and when. NaN for none. */
    @Volatile var passesTarget: Double = Double.NaN
        private set
    @Volatile var passesTargetAt: Double = Double.NaN
        private set

    /** Seconds until [passesTargetAt], or NaN. */
    val passesTargetIn: Double get() = passesTargetAt - lastRenderTime

    /** Whether the flown craft is a founded base. */
    val controlledAnchored: Boolean get() = client.controlledVessel?.let { client.vessel(it) }?.anchored == true

    /**
     * Whether the flown craft can hand itself to auto land as it flies: a plane, rotorcraft or
     * airship in air. A rocket gets it from the impact readout.
     */
    val controlledCanLand: Boolean
        get() {
            val replica = prediction.replica ?: return false
            if (!autopilotAllowed || replica.touchingGround || replica.buoyed) return false
            if (system.bodies[replica.referenceBodyId]?.atmosphere == null) return false
            return when (com.rm.apogee.core.craft.CraftKind.of(replica.design, catalog)) {
                com.rm.apogee.core.craft.CraftKind.PLANE, com.rm.apogee.core.craft.CraftKind.ROTORCRAFT,
                com.rm.apogee.core.craft.CraftKind.AIRSHIP -> true
                else -> false
            }
        }

    /** The action groups the craft being flown's parts are in, in order. */
    val controlledGroups: List<Int>
        get() {
            val id = client.controlledVessel ?: return emptyList()
            val design = client.vessels.firstOrNull { it.id == id }?.design ?: return emptyList()
            return design.parts.map { it.group }.filter { it > 0 }.distinct().sorted()
        }

    /** Flaps down or up, here straight away and on the server. */
    suspend fun setFlaps(down: Boolean) {
        localFlaps = down
        pushControlsToPrediction()
        withControlledVessel { client.send(Command.SetFlaps(it, down)) }
    }

    /** Holds the craft still where it is with its keeper core, or stops. */
    suspend fun setStationKeep(on: Boolean) = withControlledVessel { client.send(Command.SetStationKeep(it, on)) }

    /** Holds the flown craft's height and heading as they are now, or lets go. */
    suspend fun setCruise(on: Boolean) {
        withControlledVessel { client.send(Command.SetCruise(it, on)) }
    }

    /** Sets the flown craft's light switch. */
    suspend fun setLights(mode: com.rm.apogee.core.part.LightMode) {
        withControlledVessel { client.send(Command.SetLights(it, mode)) }
    }

    /** Lights on, or off if they're on. Auto counts as off, since it may be dark either way. */
    suspend fun toggleLights() {
        val now = powerReadout?.lights ?: com.rm.apogee.core.part.LightMode.OFF
        setLights(if (now == com.rm.apogee.core.part.LightMode.ON) com.rm.apogee.core.part.LightMode.OFF else com.rm.apogee.core.part.LightMode.ON)
    }

    /** Switches action group [group] on, or off if it's on. */
    suspend fun toggleGroup(group: Int) {
        withControlledVessel { client.send(Command.ToggleGroup(it, group)) }
    }

    /** The winch: hook on, wind in (1), let out (-1) or hold (0), or let go. */
    suspend fun hook() = withControlledVessel { client.send(Command.Hook(it)) }
    suspend fun reel(mode: Int) = withControlledVessel { client.send(Command.Reel(it, mode)) }
    suspend fun releaseLine() = withControlledVessel { client.send(Command.ReleaseLine(it)) }

    /** Rolls the flown craft back upright, when it's gone over. */
    suspend fun rightCraft() = withControlledVessel { client.send(Command.RightCraft(it)) }

    /** Folds the flown craft's sun wings and dishes out, or away. */
    suspend fun setDeployed(deployed: Boolean) {
        withControlledVessel { client.send(Command.Deploy(it, deployed)) }
    }

    /** Puts the gear down, or folds it up. */
    suspend fun setGear(down: Boolean) {
        withControlledVessel { client.send(Command.SetGear(it, down)) }
    }

    /** Whether the craft being flown has any wheels to brake. */
    val controlledHasWheels: Boolean
        get() {
            val id = client.controlledVessel ?: return false
            val design = client.vessels.firstOrNull { it.id == id }?.design ?: return false
            return design.parts.any {
                catalog[it.partId]?.hasModule<com.rm.apogee.core.part.Wheel>() == true
            }
        }

    suspend fun setSas(enabled: Boolean) {
        localSas = enabled
        pushControlsToPrediction()
        withControlledVessel { client.send(Command.SetSas(it, enabled)) }
    }

    /** Hold a navball marker, and turn SAS on to do it. */
    suspend fun setSasMode(mode: com.rm.apogee.core.world.SasMode) {
        localSasMode = mode
        localSas = true
        pushControlsToPrediction()
        withControlledVessel {
            client.send(Command.SetSasMode(it, mode))
            client.send(Command.SetSas(it, true))
        }
    }

    /** The navball's next frame: automatic, surface, orbit, and target when there is one. */
    suspend fun cycleNavFrame() {
        val order = buildList {
            add(com.rm.apogee.core.world.NavFrame.AUTO)
            add(com.rm.apogee.core.world.NavFrame.SURFACE)
            add(com.rm.apogee.core.world.NavFrame.ORBIT)
            if ((localTarget >= 0 && client.vessel(localTarget) != null) || localTargetBody.isNotEmpty()) add(com.rm.apogee.core.world.NavFrame.TARGET)
        }
        val next = order[(order.indexOf(localNavFrame) + 1).mod(order.size)]
        setNavFrame(next)
    }

    suspend fun setNavFrame(frame: com.rm.apogee.core.world.NavFrame) {
        localNavFrame = frame
        pushControlsToPrediction()
        withControlledVessel { client.send(Command.SetNavFrame(it, frame)) }
    }

    /** Steer by [target], or by nothing for -1. */
    suspend fun setTarget(target: Long) {
        val body = bodyOfTarget(target)
        localTarget = if (body != null) -1L else target
        localTargetBody = body ?: ""
        pushControlsToPrediction()
        withControlledVessel { client.send(Command.SetTarget(it, localTarget, localTargetBody)) }
    }

    /** Steer by the named place [id], or by nothing if it's the target already. */
    suspend fun setPlaceTarget(id: String) {
        val wanted = com.rm.apogee.core.world.Wonders.TARGET_PREFIX + id
        localTarget = -1L
        localTargetBody = if (localTargetBody == wanted) "" else wanted
        pushControlsToPrediction()
        withControlledVessel { client.send(Command.SetTarget(it, localTarget, localTargetBody)) }
    }

    /** The body a target id stands for (see [BODY_TARGET]), or null for a craft, or none. */
    private fun bodyOfTarget(target: Long): String? {
        if (target > BODY_TARGET) return null
        return targetBodies.getOrNull((BODY_TARGET - target).toInt())?.id
    }

    /** Bodies that can be targeted, in a fixed order: every one except the star. */
    private val targetBodies = system.bodies.values.filter { it.parentId != null }

    // --- planned burns and the autopilots -------------------------------------------

    /**
     * The flown craft's burns as edited here, ahead of the server, so the path redraws under your
     * finger. Null to follow the server's.
     */
    @Volatile private var editedBurns: List<com.rm.apogee.core.world.PlannedBurn>? = null
    @Volatile private var editedNanos = 0L
    private var burnsSentNanos = 0L

    /** The burns the flown craft has, as far as this client knows: edited, or the server's. */
    fun burnsOf(focus: ClientVessel): List<com.rm.apogee.core.world.PlannedBurn> = editedBurns ?: focus.burns

    /** Whether the flown craft has a burn planned. */
    val hasBurn: Boolean get() = client.controlledVessel?.let { client.vessel(it) }?.let { burnsOf(it).isNotEmpty() } == true

    /** Autopilots, as asked for here. See [setAutopilot]. */
    @Volatile var localAutoBurn = false
        private set
    @Volatile var localAutoLand = false
        private set
    private var pushedAutoBurn = false
    private var pushedAutoLand = false

    private fun editBurns(burns: List<com.rm.apogee.core.world.PlannedBurn>) {
        editedBurns = burns
        editedNanos = System.nanoTime()
    }

    /** Sends the edited burns, at most every [BURN_SEND_NANOS] unless [now]. */
    private suspend fun sendBurns(now: Boolean = false) {
        val burns = editedBurns ?: return
        val t = System.nanoTime()
        if (!now && t - burnsSentNanos < BURN_SEND_NANOS) return
        burnsSentNanos = t
        withControlledVessel { client.send(Command.PlanBurns(it, burns)) }
    }

    /** A burn of nothing yet at universe time [time], to be shaped in the burn panel. */
    suspend fun planBurnAt(time: Double) {
        val focus = client.controlledVessel?.let { client.vessel(it) } ?: return
        editBurns(listOf(com.rm.apogee.core.world.PlannedBurn(time)) + burnsOf(focus).drop(1).filter { it.time > time })
        sendBurns(now = true)
    }

    /** The next burn changed by this much along each axis, in m/s. */
    suspend fun nudgeBurn(prograde: Double, normal: Double, radial: Double) {
        val focus = client.controlledVessel?.let { client.vessel(it) } ?: return
        val burns = burnsOf(focus)
        val burn = burns.firstOrNull() ?: return
        editBurns(listOf(burn.copy(prograde = burn.prograde + prograde, normal = burn.normal + normal, radial = burn.radial + radial)) + burns.drop(1))
        sendBurns()
    }

    /** The next burn moved to universe time [time]. */
    suspend fun moveBurn(time: Double, final: Boolean = false) {
        val focus = client.controlledVessel?.let { client.vessel(it) } ?: return
        val burns = burnsOf(focus)
        val burn = burns.firstOrNull() ?: return
        val now = lastRenderTime
        editBurns(listOf(burn.copy(time = time.coerceAtLeast(now + 1.0))) + burns.drop(1))
        sendBurns(now = final)
    }

    /** The next burn [seconds] later, or earlier if negative. */
    suspend fun shiftBurn(seconds: Double) {
        val focus = client.controlledVessel?.let { client.vessel(it) } ?: return
        val burn = burnsOf(focus).firstOrNull() ?: return
        moveBurn(burn.time + seconds)
    }

    /** Sends what's being edited now, because a finger lifted. */
    suspend fun burnEdited() = sendBurns(now = true)

    /** The next burn is gone. */
    suspend fun deleteBurn() {
        val focus = client.controlledVessel?.let { client.vessel(it) } ?: return
        editBurns(burnsOf(focus).drop(1))
        sendBurns(now = true)
        if (localAutoBurn) setAutopilot(autoBurn = false, autoLand = localAutoLand)
    }

    /** Warps to a little before the next burn starts, with time to turn onto it. */
    suspend fun warpToBurn() {
        val focus = client.controlledVessel?.let { client.vessel(it) } ?: return
        val burn = burnsOf(focus).firstOrNull() ?: return
        val duration = prediction.replica?.let { com.rm.apogee.core.world.Burns.duration(it, burn.deltaV) } ?: 0.0
        warpTo(com.rm.apogee.core.world.Burns.startOf(burn, duration), "the burn", burnReadout?.lead ?: com.rm.apogee.core.world.Burns.WINDOW)
    }

    /** Warps to [lead] seconds before universe time [time], if that's far enough off. [label] says what's then, for the others. */
    suspend fun warpTo(time: Double, label: String = "", lead: Double = WARP_LEAD) {
        val until = time - lead
        if (until > lastRenderTime + 5.0) client.send(Command.WarpTo(until, label))
    }

    /** Allows or refuses someone's warp request. */
    suspend fun answerWarp(request: Int, allow: Boolean) {
        client.send(Command.AnswerWarp(request, allow))
    }

    /** How far ahead of everyone the flown craft is, in a warp bubble of its own, and its bubble's rate, or null outside one. */
    val viewLead: Double get() = client.viewLead
    val viewWarp: Double get() = client.viewWarp
    val bubbleRate: Double? get() = client.controlledVessel?.let { client.vessel(it)?.latest }
        ?.takeIf { it.lead > 0.0 || it.leadRate != 1.0 }?.leadRate

    /** Whether this player hosts the game, and who they are to it. */
    val isHost: Boolean get() = client.isHost
    val clientId: String get() = client.clientId

    /** Turns the autopilots on or off. */
    suspend fun setAutopilot(autoBurn: Boolean, autoLand: Boolean) {
        localAutoBurn = autoBurn
        localAutoLand = autoLand
        withControlledVessel { client.send(Command.SetAutopilot(it, autoBurn, autoLand)) }
    }

    /**
     * Puts the plan onto the replica: burns, target body and autopilots. Read back unless changed
     * here, so one that finishes by itself shows as off.
     */
    private fun syncPlan(focus: ClientVessel) {
        val replica = prediction.replica ?: return
        // Follow the server again once it has taken the edit, or the edit is old.
        editedBurns?.let { edited -> if (edited == focus.burns || System.nanoTime() - editedNanos > BURN_EDIT_HOLD_NANOS) editedBurns = null }
        val autoBurn = if (localAutoBurn != pushedAutoBurn) localAutoBurn else replica.control.autoBurn
        val autoLand = if (localAutoLand != pushedAutoLand) localAutoLand else replica.control.autoLand
        prediction.syncPlan(burnsOf(focus), autoBurn, autoLand, localTargetBody)
        pushedAutoBurn = autoBurn; pushedAutoLand = autoLand
        localAutoBurn = autoBurn; localAutoLand = autoLand
    }

    /** The next planned burn, for the HUD and the burn panel. */
    data class BurnReadout(
        /** Seconds until it should start. Negative once it has. */
        val startsIn: Double,
        val burn: com.rm.apogee.core.world.PlannedBurn,
        /** What's left of it, in m/s. */
        val left: Double,
        /** At full throttle, in seconds. */
        val duration: Double,
        /** After it: high and low points above the ground, in metres (+inf when escaping). */
        val apoapsis: Double,
        val periapsis: Double,
        /**
         * A moon it meets afterwards and how low it passes, in metres above the ground. Null for
         * none.
         */
        val meets: String?,
        val meetsAt: Double,
        /** What it passes, that moon or else the craft targeted, and how near in metres. */
        val passes: String? = meets,
        val passesAt: Double = meetsAt,
        /** The auto-burn has it. */
        val auto: Boolean,
        /** Whether there's an autopilot to hand it to. A career has to unlock one. */
        val canAuto: Boolean = true,
        /** How long before it starts a warp to it stops, in seconds, to turn onto it. */
        val lead: Double = com.rm.apogee.core.world.Burns.WINDOW,
    ) {
        /** Far enough off to warp to. */
        val canWarp: Boolean get() = startsIn > lead + 5.0
    }

    @Volatile var burnReadout: BurnReadout? = null
        private set

    /** Coming down: when, how fast, and when to start braking, for the HUD. */
    data class LandingReadout(val impactIn: Double, val impactSpeed: Double, val brakeIn: Double, val auto: Boolean, val canAuto: Boolean = true) {
        /** Close enough to show in flight, within ten minutes. */
        val soon: Boolean get() = impactIn in 0.0..600.0
    }

    /** A planet targeted from another: when to leave, and what it costs. Angles are in degrees. */
    data class WindowReadout(
        val target: String,
        val waitFor: Double,
        val phase: Double,
        val needed: Double,
        val flight: Double,
        val departure: Double,
        val arrival: Double,
    )

    @Volatile var windowReadout: WindowReadout? = null

    /** The weather setting of the world being flown in, or null before it has come. */
    val weatherSetting: com.rm.apogee.core.weather.WeatherIntensity? get() = client.weather?.intensity

    /**
     * The next feat or visit the career credited, or a career refusal, to show once. Null for none.
     */
    fun nextFeat(): com.rm.apogee.core.world.ServerMessage.Feat? = news.removeFirstOrNull()

    /** The career's news taken in, in order, for [nextFeat] to give out one at a time. */
    private val news = ArrayDeque<com.rm.apogee.core.world.ServerMessage.Feat>()
    private val successes = com.rm.apogee.audio.Successes()

    /**
     * Plays what the player has just earned and the flown craft's safe landings. The logbook's quiet
     * lines have no sound, and in a [tutorial] only a landing has. Once a frame, on the main thread.
     */
    fun hearSuccess(tutorial: Boolean) {
        val now = System.nanoTime() / 1e9
        while (true) {
            val feat = client.feats.poll() ?: break
            news.addLast(feat)
            if (!feat.quiet && !tutorial) successes.earned(com.rm.apogee.audio.Success.feat(feat.grade), now)
        }
        while (client.safeLandings.poll() != null) successes.earned(com.rm.apogee.audio.Success.LANDING, now)
        successes.next(now)?.let { com.rm.apogee.audio.Sounds.success(it) }
    }

    fun nextRefusal(): String? = client.refusals.poll()

    /**
     * This player's career in this world, as its server keeps it, and the world's firsts. Null in a
     * sandbox.
     */
    val career: com.rm.apogee.core.career.CareerState? get() = client.career
    val worldFirsts: List<com.rm.apogee.core.career.WorldFirst> get() = client.firsts

    /** This player's logbook in this world, or null if none is kept, and the places they've found by id. */
    val logbook: com.rm.apogee.core.career.Logbook? get() = client.logbook
    val placesFound: Set<String> get() = client.wondersFound

    /**
     * Spends insight on a node in this world's career (the host's, when joined). Null if asked for,
     * or the reason it can't be yet.
     */
    suspend fun unlock(nodeId: String): String? {
        val state = client.career ?: return "Not a career"
        val node = com.rm.apogee.core.career.TechTree.stock.node(nodeId) ?: return "No such node"
        state.blocker(com.rm.apogee.core.career.TechTree.stock, node)?.let { return it }
        client.send(Command.Unlock(nodeId))
        return null
    }

    /** Whether this is a career world, as the server said. */
    val careerWorld: Boolean get() = client.mode == com.rm.apogee.core.world.WorldSave.MODE_CAREER

    /**
     * Whether there's an autopilot for burns and landings. In a career, only once the Flight
     * Computer is unlocked.
     */
    val autopilotAllowed: Boolean get() = !careerWorld ||
        client.career?.ability(com.rm.apogee.core.career.TechTree.stock, com.rm.apogee.core.career.TechTree.AUTOPILOT) == true

    @Volatile var landingReadout: LandingReadout? = null
        private set

    /** Why the autopilot last gave up, or blank. */
    @Volatile var autopilotNote: String = ""
        private set

    /** The runway approach cue, while a plane is coming in to the Cape's runway, or null. */
    @Volatile var approachReadout: com.rm.apogee.core.world.Approach.Cue? = null
        private set

    /**
     * The current the flown craft floats in: speed in m/s and the bearing it runs toward. Null for
     * none.
     */
    @Volatile var currentReadout: Pair<Float, Float>? = null
        private set

    /** The runway's height above the datum, in metres, looked up once. */
    private val runwayHeight: Double by lazy {
        system.body("terra").terrain?.elevation(com.rm.apogee.core.orbit.SolarSystem.capeDirection(1_500.0, com.rm.apogee.core.terrain.TerrainField.RUNWAY_NORTH)) ?: 0.0
    }

    /** The cue for [replica] coming in to land on the runway, or null when it isn't. */
    private fun approachFor(replica: com.rm.apogee.core.craft.Vessel, attractor: CelestialBody, time: Double): com.rm.apogee.core.world.Approach.Cue? {
        if (attractor.id != "terra" || replica.touchingGround || replica.dormant) return null
        if (replica.defs.none { it.hasModule<com.rm.apogee.core.part.Wheel>() } || replica.defs.none { it.hasModule<com.rm.apogee.core.part.AeroSurface>() }) return null
        val height = attractor.altitudeOf(replica.body.position) - runwayHeight
        if (height > APPROACH_HIGHEST) return null
        val rotation = attractor.rotationAt(time)
        val position = attractor.toBodyFixed(replica.body.position, rotation)
        val velocity = Vec3().setTo(replica.body.linearVelocity).subInPlace(attractor.surfaceVelocityAt(replica.body.position, Vec3()))
        rotation.inverseRotate(velocity, velocity)
        val cue = com.rm.apogee.core.world.Approach.Cue()
        return if (com.rm.apogee.core.world.Approach.cue(position, velocity, height, attractor.radius, cue)) cue else null
    }

    /** The current [replica] is floating in, or null for none worth showing. */
    private fun currentFor(replica: com.rm.apogee.core.craft.Vessel, attractor: CelestialBody): Pair<Float, Float>? {
        if (attractor.ocean == null) return null
        val altitude = attractor.altitudeOf(replica.body.position)
        if (altitude > CURRENT_ABOVE) return null
        val current = prediction.currentAt() ?: return null
        if (current.length < CURRENT_SHOWN) return null
        return current.length.toFloat() to com.rm.apogee.core.world.Navigation.heading(replica.body.position, current).toFloat()
    }

    private fun updateReadouts(focus: ClientVessel, attractor: CelestialBody, time: Double) {
        val replica = prediction.replica
        autopilotNote = replica?.control?.autopilotNote ?: ""
        val plan = planner.plan?.takeIf { it.bodyId == attractor.id }
        val burn = burnsOf(focus).firstOrNull()
        pathReaches = plan?.current?.moonMet(system)?.bodyId ?: ""
        val approach = plan?.approach?.takeIf { plan.targetOrbit != null }
        passesTarget = approach?.distance ?: Double.NaN
        passesTargetAt = approach?.time ?: Double.NaN
        burnReaches = if (burn == null) "" else plan?.planned?.moonMet(system)?.bodyId ?: ""
        burnReadout = if (burn == null) null else {
            val duration = replica?.let { com.rm.apogee.core.world.Burns.duration(it, burn.deltaV) } ?: Double.NaN
            val left = replica?.let { r -> (r.burnVector.takeIf { !it.x.isNaN() }?.let { Vec3().setTo(it).subInPlace(r.burnApplied).length }) } ?: burn.deltaV
            val after = plan?.planned?.segments?.firstOrNull()
            val met = plan?.planned?.moonMet(system)
            val meets = met?.let { system.body(it.bodyId).displayName }
            val meetsAt = met?.let { it.orbit.periapsis - system.body(it.bodyId).radius } ?: Double.NaN
            val near = plan?.approach?.takeIf { met == null && plan.targetOrbit != null }
            BurnReadout(
                startsIn = com.rm.apogee.core.world.Burns.startOf(burn, duration) - time,
                burn = burn,
                left = left,
                duration = duration,
                lead = prediction.burnLead(burn).takeIf { !it.isNaN() } ?: com.rm.apogee.core.world.Burns.WINDOW,
                apoapsis = after?.orbit?.let { if (it.isBound) it.apoapsis - attractor.radius else Double.POSITIVE_INFINITY } ?: Double.NaN,
                periapsis = after?.orbit?.let { it.periapsis - attractor.radius } ?: Double.NaN,
                meets = meets,
                meetsAt = meetsAt,
                passes = meets ?: near?.let { client.vessel(localTarget)?.name?.ifBlank { "Debris" } },
                passesAt = near?.distance ?: meetsAt,
                auto = localAutoBurn,
                canAuto = autopilotAllowed && (replica == null || World.solidNote(replica) == null),
            )
        }
        windowReadout = windowFor(attractor, replica?.body?.position ?: focus.latest?.position, time)
        approachReadout = replica?.let { approachFor(it, attractor, time) }
        currentReadout = replica?.let { currentFor(it, attractor) }
        val impact = plan?.impact
        // Not for anything the water holds up, nor for a plane, rotorcraft or airship in air, since
        // the impact assumes a free fall. They have LAND.
        val flies = replica != null && attractor.atmosphere != null && when (controlledKind) {
            com.rm.apogee.core.craft.CraftKind.PLANE, com.rm.apogee.core.craft.CraftKind.ROTORCRAFT,
            com.rm.apogee.core.craft.CraftKind.AIRSHIP -> true
            else -> false
        }
        landingReadout = if (impact == null || replica == null || flies || replica.touchingGround || replica.dormant || replica.buoyed) null else run {
            val up = replica.body.position.normalized()
            val surface = attractor.surfaceVelocityAt(replica.body.position, Vec3())
            val velocity = Vec3().setTo(replica.body.linearVelocity).subInPlace(surface)
            // Coming down, not standing or climbing.
            if ((velocity dot up) > -LANDING_FALLING) return@run null
            val g = attractor.gravityAt(replica.body.position, Vec3()).length
            val thrust = replicaThrust(replica, attractor)
            val most = thrust / replica.body.mass
            val speed = velocity.length
            // Stopping on most of the engine from here takes this much height, so start that far
            // above the ground.
            val stopping = if (most * 0.9 > g) speed * speed / (2.0 * (most * 0.9 - g)) else Double.POSITIVE_INFINITY
            val falling = -(velocity dot up)
            val height = (impact.time - time) * falling.coerceAtLeast(1.0)
            return@run LandingReadout(
                impactIn = impact.time - time,
                impactSpeed = impact.speed,
                brakeIn = if (stopping.isFinite()) (height - stopping) / falling.coerceAtLeast(1.0) else Double.NaN,
                auto = localAutoLand,
                // Only when the lit engines can hold the craft up, so not under chutes alone, and
                // with no solid motor lit or next.
                canAuto = autopilotAllowed && World.solidNote(replica) == null && (most > g || localAutoLand),
            )
        }
    }

    /** Along what's left of the flown craft's next burn, in world axes, unit. Null for none. */
    private fun burnDirection(focus: ClientVessel, attractor: CelestialBody): Vec3? {
        val burn = burnsOf(focus).firstOrNull() ?: return null
        val replica = prediction.replica ?: return null
        val left = if (!replica.burnVector.x.isNaN()) Vec3().setTo(replica.burnVector).subInPlace(replica.burnApplied)
            else com.rm.apogee.core.world.Burns.vectorOf(
                burn, com.rm.apogee.core.orbit.Orbit(replica.body.position.copy(), replica.body.linearVelocity.copy(), attractor.gravitationalParameter, prediction.renderTime() ?: lastRenderTime),
            )
        return if (left.length < com.rm.apogee.core.world.Burns.DONE) null else left.normalizeInPlace()
    }

    /** What the replica's lit engines give in the air it's in, in N. */
    private fun replicaThrust(replica: com.rm.apogee.core.craft.Vessel, attractor: CelestialBody): Double {
        val pressure = attractor.atmosphere?.pressureRatioAt(attractor.altitudeOf(replica.body.position))?.coerceIn(0.0, 1.0) ?: 0.0
        var total = 0.0
        for (i in replica.activeEngines()) {
            val engine = replica.defs[i].module<com.rm.apogee.core.part.Engine>() ?: continue
            if (engine.solid || replica.isBroken(i) || replica.amountInGroupOf(i, engine.propellant) <= 0.0) continue
            total += engine.thrustVacuum + (engine.thrustSeaLevel - engine.thrustVacuum) * pressure
        }
        return total
    }

    /** The winch lines to draw this frame, and where their parts were drawn, by [lineKey]. */
    private var frameLines: List<com.rm.apogee.core.world.SavedLine> = emptyList()
    private val lineEnds = HashMap<Long, Pair<Vec3, Quat>>()

    private fun lineKey(vessel: Long, part: Int): Long = vessel * 65_536L + part

    /**
     * The winch lines: a thin dark cable from each drum to its hook, straight when pulling and
     * sagging when slack, in a few pieces.
     */
    private fun appendLines(out: MutableList<RenderItem>, attractor: CelestialBody) {
        for ((k, line) in frameLines.withIndex()) {
            if (line.bodyId != attractor.id && line.vesselB < 0) continue
            val (drum, drumTurn) = lineEnds[lineKey(line.vesselA, line.partA)] ?: continue
            val winch = catalog[client.vessels.firstOrNull { it.id == line.vesselA }?.design?.parts?.getOrNull(line.partA)?.partId ?: continue]
                ?.module<com.rm.apogee.core.part.Winch>() ?: continue
            val from = drumTurn.rotate(Vec3(0.0, winch.faceOffset, 0.0)).addInPlace(drum)
            val to = if (line.vesselB >= 0) {
                val (part, turn) = lineEnds[lineKey(line.vesselB, line.partB)] ?: continue
                turn.rotate(line.hook).addInPlace(part)
            } else {
                bodyRotation.rotate(line.ground, Vec3())
            }
            val span = to.distanceTo(from)
            if (span < 0.05) continue
            // Slack sags in the middle about as far as a rope that long between those ends.
            val slack = (line.length - span).coerceAtLeast(0.0)
            val sag = if (line.taut) 0.0 else kotlin.math.sqrt(slack * (line.length + span)) / 2.0
            val down = Vec3().setTo(from).addInPlace(to).mulInPlace(0.5).normalizeInPlace().negateInPlace()
            val previous = Vec3().setTo(from)
            for (piece in 1..LINE_PIECES) {
                val t = piece.toDouble() / LINE_PIECES
                val point = Vec3().setTo(from).addScaledInPlace(Vec3().setTo(to).subInPlace(from), t)
                    .addScaledInPlace(down, 4.0 * sag * t * (1.0 - t))
                val along = Vec3().setTo(point).subInPlace(previous)
                val length = along.length
                if (length > 1e-6) {
                    out.add(
                        RenderItem(
                            WINCH_LINE, Vec3().setTo(previous).addScaledInPlace(along, 0.5),
                            com.rm.apogee.core.math.quatFromTo(Vec3.unitY(), along.mulInPlace(1.0 / length)), WINCH_LINE_COLOUR,
                            caps = 0, scale = Vec3(1.0, length, 1.0), ambient = 0.3f, wrap = false,
                            key = RenderItem.effectKey(LINE_KEY + k, piece),
                        ),
                    )
                }
                previous.setTo(point)
            }
        }
    }

    /** A craft that can be picked as a target, nearest first. */
    class TargetChoice(val id: Long, val name: String, val distance: Double)

    /**
     * Other craft around the same body, nearest first, then the other worlds, for the target
     * picker.
     */
    fun targetChoices(): List<TargetChoice> = craftChoices() + bodyChoices()

    /** The worlds except the one the craft is in, nearest first. */
    private fun bodyChoices(): List<TargetChoice> {
        val focusId = client.controlledVessel ?: return emptyList()
        val state = client.vessel(focusId)?.latest ?: return emptyList()
        val t = lastRenderTime
        val here = system.positionOf(state.referenceBodyId, t).addInPlace(state.position)
        return targetBodies.withIndex().filter { it.value.id != state.referenceBodyId }.map { (k, body) ->
            TargetChoice(BODY_TARGET - k, body.displayName, system.positionOf(body.id, t).distanceTo(here) - body.radius)
        }.sortedBy { it.distance }
    }

    private fun craftChoices(): List<TargetChoice> {
        val focusId = client.controlledVessel ?: return emptyList()
        val focus = client.vessel(focusId)?.latest ?: return emptyList()
        return client.vessels.mapNotNull { v ->
            if (v.id == focusId) return@mapNotNull null
            val state = v.latest ?: return@mapNotNull null
            if (state.referenceBodyId != focus.referenceBodyId) return@mapNotNull null
            TargetChoice(v.id, v.name.ifBlank { "Debris" } + if (v.anchored) " (base)" else "", state.position.distanceTo(focus.position))
        }.sortedBy { it.distance }.take(MAX_TARGET_CHOICES)
    }

    /**
     * Every craft of the player's for the craft list: where each is, in words, and how high. The
     * one being flown comes first.
     */
    fun myCraft(): List<com.rm.apogee.ui.screens.CraftSummary> {
        val current = client.controlledVessel
        return client.vessels
            .filter { it.owner == client.clientId }
            .sortedWith(compareBy({ it.id != current }, { it.name }))
            .mapNotNull { vessel ->
                val state = vessel.latest ?: return@mapNotNull null
                val body = system.bodies[state.referenceBodyId] ?: return@mapNotNull null
                val bodyFixed = body.toBodyFixed(state.position, body.rotationAt(client.viewTime))
                val up = state.position.normalized()
                val above = (body.heightAboveTerrain(state.position, bodyFixed) +
                    lowestPointOffset(vessel.design, state.rotation, up, liveCentreOfMass(vessel.id, vessel.design, state))).coerceAtLeast(0.0)
                val orbit = com.rm.apogee.core.orbit.Orbit(state.position, state.velocity, body.gravitationalParameter)
                val floor = body.radius + body.atmosphereHeight + (body.terrain?.maxElevation ?: 0.0)
                val only = vessel.design.parts.singleOrNull()?.partId
                val flag = only == com.rm.apogee.core.world.World.FLAG_PART
                // Under the sea, so below its datum, near enough (the tide is only a metre or two).
                val depth = if (body.terrain?.isOcean(bodyFixed) == true) -body.altitudeOf(state.position) else 0.0
                val situation = when {
                    flag -> "Planted on ${body.displayName}"
                    depth > UNDER_SEA -> "Under the sea off ${body.displayName}"
                    above < 2.0 && body.terrain?.isOcean(bodyFixed) == true -> "Afloat on ${body.displayName}"
                    above < 2.0 -> "Landed on ${body.displayName}"
                    orbit.isBound && orbit.periapsis > floor -> "In orbit of ${body.displayName}"
                    else -> "${Going.aloft(vessel.design, catalog)} over ${body.displayName}"
                }
                val height = if (depth > UNDER_SEA) "%.0f m down".format(depth)
                    else if (above < 2.0) "on the surface"
                    else if (above < 10_000.0) "%.0f m up".format(above) else "%.1f km up".format(above / 1000.0)
                com.rm.apogee.ui.screens.CraftSummary(
                    vessel.id, vessel.name, situation, height, canReset = false, canFly = !flag,
                    going = Going.of(vessel.design, catalog, vessel.anchored),
                )
            }
    }

    /** The craft being flown, if there is one. */
    val controlledCraft: Long? get() = client.controlledVessel

    @Volatile private var launchedCraftId: Long? = null

    /** The launch design stays intact when returning after staging. */
    val assemblyDesign: CraftDesign?
        get() = launchDesign?.takeIf { launchedCraftId != null && launchedCraftId == client.controlledVessel }
            ?: client.controlledVessel?.let(client::vessel)?.design

    /** Removes the craft being flown and waits up to a second for the server to say it's gone. */
    suspend fun retire() {
        val id = client.controlledVessel ?: return
        client.send(Command.RemoveVessel(id))
        kotlinx.coroutines.withTimeoutOrNull(1_000) {
            while (client.vessel(id) != null) kotlinx.coroutines.delay(20)
        }
    }

    /** Wait for removal before the app saves the world and opens the editor. */
    suspend fun takeToAssembly(): CraftDesign? {
        val id = client.controlledVessel ?: return null
        val design = assemblyDesign ?: return null
        client.send(Command.RemoveVessel(id))
        val removed = kotlinx.coroutines.withTimeoutOrNull(5_000) {
            while (client.vessel(id) != null) kotlinx.coroutines.delay(20)
            true
        } ?: false
        return design.takeIf { removed }
    }

    /** Takes the controls of craft [id]. */
    suspend fun flyCraft(id: Long) {
        client.send(Command.SwitchVessel(id))
    }

    /** How many craft the player has, for whether there's a list of them to choose from. */
    val ownedCraftCount: Int
        get() = client.vessels.count { it.owner == client.clientId }

    /** Puts [launchDesign] on the pad once the handshake is done. */
    private suspend fun launchPendingDesign() {
        val design = launchDesign ?: return
        val previous = client.controlledVessel
        client.send(Command.SpawnCraft(design, launchSiteId ?: World.launchSiteFor(design, catalog).id))
        kotlinx.coroutines.withTimeoutOrNull(5_000) {
            while (true) {
                val id = client.controlledVessel
                if (id != null && id != previous && client.vessel(id) != null) {
                    launchedCraftId = id
                    break
                }
                kotlinx.coroutines.delay(20)
            }
        }
    }

    /**
     * Welds the controlled craft to whatever it's resting against. Not predicted locally, since a
     * merge rewrites both craft and destroys one.
     */
    suspend fun join() {
        withControlledVessel { client.send(Command.Join(it)) }
    }

    suspend fun stage() {
        // Staged locally too, so the button responds at once; the server's staging overwrites it.
        // Done on the frame thread, since splitting the replica mid-step crashes.
        pendingLocalStages.incrementAndGet()
        withControlledVessel { client.send(Command.Stage(it)) }
    }

    /**
     * Craft close enough to touch the flown one soon (a dropped stage, a docking ring), so the
     * replica meets them as the server does.
     */
    private fun neighboursOf(focus: ClientVessel, state: com.rm.apogee.core.world.VesselKinematics, time: Double): List<ClientPrediction.Neighbour> {
        val reach = designReach(focus.design)
        val out = ArrayList<ClientPrediction.Neighbour>()
        for (other in client.vessels) {
            if (other.id == focus.id) continue
            val seen = other.observed ?: continue
            if (seen.kinematics.referenceBodyId != state.referenceBodyId) continue
            // Measured at the same moment. A snapshot apart is tens of metres in orbit.
            val there = if (seen.kinematics.asleep && stillOnGround(seen.kinematics, system.body(seen.kinematics.referenceBodyId))) {
                // Asleep, maybe last heard of a while ago, so turned with its world from then.
                val body = system.body(seen.kinematics.referenceBodyId)
                body.rotationAt(time).rotate(body.toBodyFixed(seen.kinematics.position, body.rotationAt(seen.time), Vec3()), Vec3())
            } else Vec3().setTo(seen.kinematics.position).addScaledInPlace(seen.kinematics.velocity, time - seen.time)
            if (there.distanceTo(state.position) > reach + designReach(other.design) + NEIGHBOUR_MARGIN) continue
            out.add(ClientPrediction.Neighbour(other.id, other.design, seen.kinematics, seen.time, other.currentStage, other.activatedParts, other.anchored))
            if (out.size >= MAX_NEIGHBOURS) break
        }
        return out
    }

    /** Stage presses waiting for the frame thread to apply them to the replica. */
    private val pendingLocalStages = com.rm.apogee.platform.AtomicInteger()

    private fun pushControlsToPrediction() {
        prediction.applyControl(
            localThrottle, localPitch, localYaw, localRoll, localSas, localBrakes,
            localRcs, localReverse, localTranslate.x, localTranslate.y, localTranslate.z, localFlaps,
        )
        prediction.replica?.control?.let {
            it.sasMode = localSasMode
            it.navFrame = localNavFrame
            it.target = localTarget
        }
    }

    // --- presentation --------------------------------------------------------

    /**
     * Debug: time each part of building a frame, as [BUILD_PARTS] says. Read by [takeBuildReport]
     * for the "debug-perf-build" switch.
     */
    @Volatile var timeBuild = false
    /** Perf-build comparison switch; ordinary games keep the scenery cache enabled. */
    @Volatile var debugHideStaticScenery = false
    private val buildNanos = LongArray(BUILD_PARTS.size)
    private var buildFrames = 0
    private var buildMark = 0L

    /** Debug: bytes allocated in each part of building a frame, while [AllocProbe] is on. */
    private val buildBytes = LongArray(BUILD_PARTS.size)
    private var buildBytesMark = 0L

    private fun lap(part: Int) {
        if (!timeBuild) return
        val now = System.nanoTime()
        val bytes = com.rm.apogee.platform.AllocProbe.threadBytes?.invoke() ?: 0L
        synchronized(buildNanos) {
            buildNanos[part] += now - buildMark
            buildBytes[part] += bytes - buildBytesMark
            if (part == 12) buildFrames++
        }
        buildMark = now
        buildBytesMark = bytes
    }

    /** Debug: bytes and items per craft drawn, by name, while [AllocProbe] is on. */
    private val vesselAlloc = HashMap<String, LongArray>()

    private fun noteVessel(name: String, bytes: Long, items: Int) = synchronized(buildNanos) {
        val counts = vesselAlloc.getOrPut(name) { LongArray(3) }
        counts[0] += bytes; counts[1] += items.toLong(); counts[2]++
    }

    /** Debug: the calling thread's allocation count now, or 0 with [AllocProbe] off. */
    private fun allocNow(): Long = if (timeBuild) com.rm.apogee.platform.AllocProbe.threadBytes?.invoke() ?: 0L else 0L

    /** Adds [nanos] to part [part] of the build timing, for something timed inside another part. */
    private fun addBuildTime(part: Int, nanos: Long, bytes: Long = 0L) {
        if (timeBuild) synchronized(buildNanos) { buildNanos[part] += nanos; buildBytes[part] += bytes }
    }

    /** Debug: how long chunks took to build since the last call, as a line, or null. */
    fun takeChunkReport(): String? {
        val builder = terrainBuilder ?: return null
        val finest = builder.finestTimes.take()
        val rest = builder.otherTimes.take()
        return if (finest == null && rest == null) null else "finest ${finest ?: "none"} | others ${rest ?: "none"}"
    }

    /** Each part of building a frame, averaged since the last call, as a line, or null. */
    fun takeBuildReport(): String? = synchronized(buildNanos) {
        if (buildFrames == 0) return null
        var line = BUILD_PARTS.indices.joinToString(" ") { "%s %.1f".format(BUILD_PARTS[it], buildNanos[it] / 1e6 / buildFrames) } + " ms"
        if (com.rm.apogee.platform.AllocProbe.threadBytes != null) {
            line += " | alloc " + BUILD_PARTS.indices.joinToString(" ") { "%s %d".format(BUILD_PARTS[it], buildBytes[it] / buildFrames) } +
                " B/frame over %d frames".format(buildFrames)
            line += " | by craft " + vesselAlloc.entries.sortedByDescending { it.value[0] }.take(40)
                .joinToString(" ") { (name, c) -> "'%s' %d B %d items".format(name, c[0] / buildFrames, c[1] / c[2].coerceAtLeast(1)) }
            vesselAlloc.clear()
        }
        buildNanos.fill(0); buildBytes.fill(0); buildFrames = 0
        line
    }

    /**
     * Builds one render frame from the client's view of the world, as it is at [timestampNanos].
     * The renderer blends between the last two (see [com.rm.apogee.render.FramePlayback]).
     */
    private fun buildFrame(timestampNanos: Long) {
        requestedQuality?.let { quality ->
            terrainBuilderSource?.let { attachTerrain(it, quality) }
        }
        if (timeBuild) { buildMark = System.nanoTime(); buildBytesMark = allocNow() }
        itemPool.begin()
        val focusId = client.controlledVessel ?: return
        // Smashed or burnt up whole. The view stays on a stand-in with no parts where it went, so
        // the wreck, fire and smoke are still there to see.
        val live = client.vessel(focusId)?.takeIf { it.latest != null }
        val wrecked = live == null
        wreckedId = if (wrecked) focusId else null
        val focus = live ?: wreckStandIn(focusId) ?: return
        val focusState = focus.latest ?: return

        val attractor = system.bodies[focusState.referenceBodyId] ?: return

        soundCrafts.clear()
        val lines = ArrayList<RenderLine>(4)
        val items = itemPool.list()
        val farItems = ArrayList<RenderItem>()
        frameEmitters.clear()
        lampCount = 0

        // The one time this frame is drawn at: snapshot time plus its age, or the craft's own time
        // when predicted. Everything must share it; at the equator a few ms of difference is a
        // visible slide.
        // Ahead by the flown craft's lead when it's warping in a bubble of its own.
        val snapshotTime = client.viewTime
        val snapshotAge = if (client.latestSnapshotNanos == 0L) 0.0
            else (System.nanoTime() - client.latestSnapshotNanos) / 1e9
        // The world's clock runs at the warp rate, and not at all while paused.
        val warp = client.viewWarp
        val warping = warp != 1.0
        // Warped, snapshot time is too jumpy to draw by, so our own clock runs at the warp rate and
        // eases toward it. Under physics warp it runs at the rate the world really manages, or it
        // runs past the newest snapshot.
        val rate = if (warping && warp <= World.PHYSICS_WARP) worldRate(snapshotTime, warp) else warp
        var renderTime = if (warping) warpClock(snapshotTime + snapshotAge * rate, rate, snapshotTime, warp)
            else { warpClockTime = Double.NaN; rateSince = Double.NaN; snapshotTime + snapshotAge }
        lastRenderTime = renderTime
        val animationNow = System.nanoTime()
        animationDt = if (lastAnimationNanos == 0L || warp == 0.0) 0.0 else ((animationNow - lastAnimationNanos) / 1e9).coerceAtMost(0.1)
        lastAnimationNanos = animationNow
        // Where the focused craft is drawn this frame, from the prediction. The ground's detail
        // follows it.
        lap(0)
        var focusDrawn: Vec3 = focusState.position

        if (mapMode) {
            val orbit = Orbit(
                position = focusState.position,
                velocity = focusState.velocity,
                mu = attractor.gravitationalParameter,
            )
            // A hop with no burn planned that comes down before it gets anywhere goes by the fall
            // over the real ground. The planner cuts its path at the datum, which in a basin
            // (Luna's mare) is too soon.
            val highest = attractor.radius + maxOf(attractor.terrain?.maxElevation ?: 0.0, 0.0)
            val plan = planner.plan?.takeIf { it.bodyId == attractor.id && (it.burn != null || orbit.periapsis > highest) }
            // Where it's going: falling free, the predicted path (with planned burns) or its orbit;
            // driving, sailing or flying in air, its course over the ground.
            val free = fallingFree(attractor, focusState, renderTime, rocket = focus.design.let { d ->
                if (d !== mapKindDesign) { mapKindDesign = d; mapRocket = com.rm.apogee.core.craft.CraftKind.of(d, catalog) == com.rm.apogee.core.craft.CraftKind.ROCKET }
                mapRocket
            })
            mapPlannable = free
            val drawn = if (plan != null && free) planLines(plan, attractor.id) else emptyList()
            val course = if (!free) courseLine(attractor, focusState, renderTime) else null
            mapDotted = course?.second?.isNotEmpty() == true
            val fall = if (plan == null && free) fallLine(attractor, orbit, renderTime) else null
            val craft = focusState.position
            if (mapFramedFor != focusId) {
                // Opens looking straight down on the craft with where it's going in view, north up the
                // screen. After that the view is the player's.
                mapFramedFor = focusId
                mapFocus = mapOpenFocus ?: MapFocus.CRAFT
                mapOpenFocus = null
                var span = 0.0
                for (line in drawn + listOfNotNull(course?.first, fall?.first)) for (p in line.points) span = maxOf(span, p.distanceTo(craft))
                mapCraftSpan = if (!free) maxOf(span, MAP_LOCAL) else span
                mapCamera.setNorth(northOf(attractor, renderTime))
                // In orbit, from over the orbit's plane and a little to the craft's side, so the path
                // shows as a ring; on or near the ground, straight down on the craft.
                val from = if (free) Vec3().setTo(orbit.angularMomentum).normalizeInPlace().mulInPlace(0.85).addScaledInPlace(craft.normalized(), 0.5)
                    else craft.normalized()
                mapCamera.lookFrom(from, northOf(attractor, renderTime))
                mapCamera.frame(mapCraftSpan * 2.4, now = true)
                mapCamera.settle()
                mapLastPivot = null
            }
            // The world it's at changed under the view: the last pivot, said from the new world, so
            // the view carries on from where it was.
            mapLastAttractor?.takeIf { it != attractor.id }?.let { old ->
                mapLastPivot?.addInPlace(system.positionOf(old, renderTime))?.subInPlace(system.positionOf(attractor.id, renderTime))
            }
            mapLastAttractor = attractor.id
            val focusNow = mapFocus.takeIf { valid(it, attractor) } ?: MapFocus.CRAFT.also { mapFocus = it }
            val pivot = pivotOf(focusNow, attractor, craft, renderTime)
            if (focusNow != mapFramedFocus) {
                // A new thing to look at: eased to from where the view was, framed to its size.
                mapFramedFocus = focusNow
                mapLastPivot?.let { mapCamera.moveFocus(it, pivot) }
                mapCamera.frame(framingOf(focusNow, attractor))
            }
            mapLastPivot = pivot.copy()
            mapCamera.setNorth(focusNorth(focusNow, attractor, renderTime))
            mapCamera.solve(pivot, cameraPosition, cameraRotation)
            // How much the view takes in. The markers are sized to it.
            val reach = mapCamera.distance / 2.4

            var marks: List<PathMark> = emptyList()
            when {
                !free -> if (course != null) {
                    lines.addAll(thick(course.first, reach * COURSE_WIDTH))
                    // No bigger than a third of the gap to the next, so they never run together.
                    val ticks = course.second
                    val gap = if (ticks.size > 1) ticks[0].distanceTo(ticks[1]) else Double.MAX_VALUE
                    for (tick in ticks) lines.add(dot(tick, minOf(reach * TICK_FRACTION, gap / 3.0), COURSE_COLOR))
                }
                plan != null -> {
                    lines.addAll(drawn)
                    planMoons(plan, attractor.id, lines)
                    marks = pathMarks.of(plan, attractor.id)
                }
                fall != null -> {
                    lines.addAll(thick(fall.first, reach * COURSE_WIDTH))
                    val landing = planner.plan?.takeIf { it.bodyId == attractor.id }?.impact
                    marks = pathMarks.ofOrbit(orbit, attractor.id, renderTime, fall.second, fall.third, landing)
                }
            }
            // Icons, drawn flat on the screen at one size whatever the distance. See MapIcon.
            val icons = ArrayList<MapIcon>()
            for (m in marks) m.ghost?.let { icons += MapIcon(IconKind.GHOST, it, NEAR_COLOR) }
            moonLines(attractor, renderTime, lines)
            // Every world in view, since past the giants a planet is far less than a pixel.
            val here = system.positionOf(attractor.id, renderTime)
            for (b in targetBodies) {
                if (b.id == attractor.id) continue
                val at = system.positionOf(b.id, renderTime).subInPlace(here)
                if (at.distanceTo(pivot) < reach * MAP_LABEL_REACH) icons += MapIcon(IconKind.WORLD, at, BODY_MARKER_COLOR)
            }
            otherCraft(focusId, attractor, renderTime, lines, icons)
            systemOrbits(attractor, renderTime, pivot, reach, lines, icons)
            icons += MapIcon(IconKind.CRAFT, focusState.position.copy(), CRAFT_COLOR, vesselId = focusId, heading = Vec3().setTo(focusState.velocity).subInPlace(attractor.surfaceVelocityAt(focusState.position, Vec3()).takeIf { !free } ?: Vec3()))
            signalLines(focusId, focusState.position, attractor, renderTime, reach, lines, icons)
            richnessDots(attractor, renderTime, lines)
            if (mapCurrents) currentArrows(attractor, renderTime, cameraPosition, lines)
            // Founded bases on this world, where they stand: the player's own and the Cape's, and
            // other players' in their colour, with their name.
            for (other in client.vessels) {
                if (!other.anchored || other.id == focusId) continue
                val seen = other.latest ?: continue
                if (seen.referenceBodyId != focusState.referenceBodyId) continue
                val theirs = theirs(other)
                icons += MapIcon(IconKind.BASE, seen.position.copy(), if (theirs) ownerColour(other) else BASE_COLOR, label = if (theirs) other.ownerName else "", vesselId = other.id)
            }
            // Hurricanes on this world, as last listed.
            cloudScene?.takeIf { it.body === attractor }?.let { hurricaneIcons(it.hurricanes, attractor.rotationAt(renderTime, Quat()), attractor.radius, icons) }
            // Tornadoes and waterspouts on this world, as last listed.
            cloudScene?.takeIf { it.body === attractor }?.let {
                tornadoIcons(it.tornadoes.forMap(cloudCamera, renderTime), attractor.rotationAt(renderTime, Quat()), attractor.radius, icons)
            }
            // Tsunamis on this world, where each began and its front over the sea.
            cloudScene?.takeIf { it.body === attractor }?.let {
                tsunamiMarks(it.tsunamis.forMap(cloudCamera, renderTime), attractor.rotationAt(renderTime, Quat()), attractor.radius, icons, lines)
            }
            // Quakes of the last hour on this world, where each struck, how far it's felt and its waves going out.
            quakeSceneOn(attractor)?.let {
                keptQuakeMarks(it.forMap(renderTime), attractor.rotationAt(renderTime, quakeMarksScratch), attractor.radius, icons, lines)
            }
            // Haboobs where their fronts are, going their way, and a world-wide dust storm with how far it's spread.
            cloudScene?.takeIf { it.body === attractor && it.dust.active }?.let {
                keptDustMarks(it.dust.forMap(cloudCamera, renderTime), attractor.rotationAt(renderTime, dustMarksScratch), attractor.radius, icons, lines)
            }
            // Blizzards where they are, going their way, with the oval they cover.
            cloudScene?.takeIf { it.body === attractor && it.snow.active }?.let {
                keptBlizzardMarks(it.snow.forMap(cloudCamera, renderTime), attractor.rotationAt(renderTime, blizzardMarksScratch), attractor.radius, icons, lines)
            }
            // Erupting volcanoes at their vents, with the outline of the ash cloud they drift.
            cloudScene?.takeIf { it.body === attractor && it.ash.active }?.let {
                keptAshMarks(it.ash.forMap(cloudCamera, renderTime), attractor.rotationAt(renderTime, ashMarksScratch), attractor.radius, icons, lines)
            }
            // Flags planted on this world, anyone's.
            for (other in client.vessels) {
                if (other.design.parts.singleOrNull()?.partId != com.rm.apogee.core.world.World.FLAG_PART) continue
                val seen = other.latest ?: continue
                if (seen.referenceBodyId != focusState.referenceBodyId) continue
                icons += MapIcon(IconKind.FLAG, seen.position.copy(), FLAG_COLOR, vesselId = other.id)
            }
            keepMapView(plan?.takeIf { free }, attractor, renderTime, cameraPosition, cameraRotation, reach, if (free) marks else emptyList(), pivot, craft, icons)
        } else {
            // Next time the map opens, it opens over the craft again.
            mapFramedFor = Long.MIN_VALUE
            mapFocus = MapFocus.CRAFT
            mapFramedFocus = null
            // Much smaller than it was, with the rest smashed or torn away, so come in to see
            // what's left.
            if (!wrecked && focus.design.parts.size < framedParts && framedFor == focusId) {
                camera.frameShrunk(designRadii.of(focus.design))
            }
            // Taken up afresh, stand back far enough to see all of it (a Flat Top is 160 m long).
            // For a person, come in.
            if (!wrecked && framedFor != focusId) {
                val radius = designRadii.of(focus.design)
                if (focus.design.parts.singleOrNull()?.partId == World.SUIT_PART) camera.frameFor(radius) else camera.frameAtLeast(radius)
            }
            if (!wrecked) { framedParts = focus.design.parts.size; framedFor = focusId }
            // Lost, so stand back far enough to take in the wreckage, rather than sitting where the
            // craft was.
            if (wrecked && framedFor != -focusId) { camera.frameAtLeast(WRECK_VIEW); framedFor = -focusId }
            // Warped, the replica can't keep up. It isn't stepped or drawn, only kept in step with
            // staging and fuel for the gauges, and adopted afresh back at real time.
            if (warping) {
                if (prediction.needsAdopting(focus.design)) focus.observed?.let { prediction.adopt(focus.design, it.kinematics, it.time, client.weather) }
                prediction.sync(focus.currentStage, focus.activatedParts, focus.fuel)
                refreshStageCards()
                lastAdvanceNanos = 0L; lastPresent = Double.NaN
                wasWarping = true
            } else if (wasWarping) {
                prediction.reset()
                serverClock.reset()
                wasWarping = false
            }
            val focusPosition = when {
                wrecked -> focusState.position
                warping -> if (sampled(focus, renderTime, attractor, warp, predictedPosition, predictedRotation)) predictedPosition
                    else focusState.position
                else -> updatePrediction(focus, focusState)
            }
            focusDrawn = focusPosition
            if (prediction.isReady && !wrecked && !warping) prediction.renderTime()?.let { renderTime = it }
            val focusRotation = if (!wrecked && (warping || prediction.isReady)) predictedRotation else focusState.rotation
            val seat = seatOf(focus.design).takeIf { it >= 0 && !wrecked }?.let { i ->
                val design = focus.design
                val local = Vec3().setTo(design.parts[i].position).subInPlace(liveCentreOfMass(focus.id, design, focus.latest))
                    .addScaledInPlace(design.orientation.up, SEAT_RISE)
                focusRotation.rotate(local).addInPlace(focusPosition)
            }
            cockpitPart = if (camera.mode == CameraMode.COCKPIT && seat != null) seatOf(focus.design) else -1
            camera.solve(focusPosition, focusRotation, focus.design.orientation.forward, focus.design.orientation.up, seat, cameraPosition, cameraRotation)
            if (camera.mode != CameraMode.COCKPIT) keepCameraAboveGround(attractor, focusPosition, renderTime)
            // Shaking ground shakes the camera, as of the last frame's look at it. Controls keep the still view.
            controlRotation.setTo(cameraRotation)
            cameraShaken = true
            quakeSceneOn(attractor)?.shakeCamera(cameraPosition, cameraRotation, renderTime)
            if (!wrecked) updateSlide(focusId, prediction.replica?.body?.orientation ?: focusState.rotation, focusPosition)
            // Turn the planet to the frame's time before laying out the craft, since their lamps,
            // dust and flames are placed in its frame.
            attractor.rotationAt(renderTime, bodyRotation)
            // The parts winch lines run between, so the craft loop can say where they're drawn.
            lineEnds.clear()
            frameLines = if (mapMode) emptyList() else client.latestSnapshot?.lines ?: emptyList()
            lap(13)
            for (vessel in client.vessels) {
                val vesselBytes0 = allocNow()
                val vesselItems0 = items.size
                try {
                if (vessel.id == focusId && !warping) {
                    // Staged here and not heard back yet, so draw the replica's shape and what it
                    // let go of, or the old stack is drawn a stage length out until the server
                    // catches up.
                    val replica = prediction.replica?.takeIf { prediction.isReady && it.defs.size != vessel.design.parts.size }
                    if (replica != null) {
                        val shape = ClientVessel(vessel.id, replica.design, vessel.name, replica.currentStage)
                        appendVessel(shape, items, attractor, predictedPosition, predictedRotation, stateOverride = vessel.latest, predicted = true)
                        droppedNanos = System.nanoTime()
                        dropped.clear()
                        prediction.droppedPieces().forEachIndexed { k, (piece, at) ->
                            dropped += DroppedPiece(piece.design.parts.firstOrNull()?.partId ?: "", at.copy(), piece.body.orientation.copy())
                            val id = -1L - k
                            val kinematics = VesselKinematics(
                                vessel = id, referenceBodyId = piece.referenceBodyId,
                                position = at, rotation = piece.body.orientation.copy(),
                                velocity = piece.body.linearVelocity.copy(), angularVelocity = piece.body.angularVelocity.copy(),
                                pose = VesselPose.encode(piece),
                                centreOfMass = piece.centerOfMass(),
                            )
                            appendVessel(
                                ClientVessel(id, piece.design, piece.name), items, attractor, at,
                                piece.body.orientation, stateOverride = kinematics,
                            )
                        }
                    } else {
                        appendVessel(vessel, items, attractor, predictedPosition, predictedRotation, predicted = prediction.isReady)
                    }
                } else if (warping) {
                    // Between its last two snapshots, at the frame's time.
                    val position = Vec3()
                    val rotation = Quat()
                    val own = vessel.observed?.kinematics?.referenceBodyId?.let { system.bodies[it] } ?: attractor
                    if (!sampled(vessel, renderTime, own, warp, position, rotation)) continue
                    // In another body's pull, so from that body, then from this one.
                    if (own !== attractor) system.rebase(position, Vec3(), own.id, attractor.id, renderTime)
                    appendVessel(vessel, items, attractor, position, rotation, stateOverride = vessel.observed?.kinematics)
                } else {
                    // Carried from its own snapshot to the frame's time, and eased where a new
                    // snapshot disagrees with the last.
                    val observed = vessel.observed ?: continue
                    val own = system.bodies[observed.kinematics.referenceBodyId] ?: attractor
                    val position = carried(observed, renderTime, own, warp) ?: continue
                    if (own !== attractor) system.rebase(position, Vec3(), own.id, attractor.id, renderTime)
                    val rotation = spunOn(observed, renderTime)
                    smoothed(vessel.id, observed.time, renderTime, position, rotation, observed.kinematics.velocity, vessel.design.parts.firstOrNull()?.partId)
                    appendVessel(vessel, items, attractor, position, rotation, stateOverride = observed.kinematics)
                }
                } finally {
                    if (vesselBytes0 != 0L) noteVessel(vessel.name, allocNow() - vesselBytes0, items.size - vesselItems0)
                }
            }
            if (drawn.size > client.vessels.size) {
                val alive = client.vessels.mapTo(HashSet()) { it.id }
                drawn.keys.retainAll(alive)
            }
            lap(14)
            if (!mapMode) appendPanels(items, attractor)
            lap(15)
            appendPaving(items, attractor, renderTime, cameraPosition)
            lap(16)
            appendLines(items, attractor)
            lap(17)
            appendApproachLights(items, attractor, renderTime, cameraPosition)
            lap(18)
        }
        if (!cameraShaken) controlRotation.setTo(cameraRotation)
        cameraShaken = false

        // Terrain turns with the planet, so the patch follows the craft's body-fixed position at
        // the frame's time.
        lap(1)
        attractor.rotationAt(renderTime, bodyRotation)
        // Toward the star, this frame: seasons at the Cape, and faint light among the giants.
        system.sunDirection(attractor.id, focusDrawn, renderTime, frameSun)
        // How big and bright the star looks from here: a disc at home, a spark past the giants.
        frameSunStrength = system.sunStrength(attractor.id, focusDrawn, renderTime)
        frameSunSize = system.bodies[SolarSystem.STAR_ID]?.let { sol ->
            val d = SystemData.AU / kotlin.math.sqrt(frameSunStrength)
            kotlin.math.asin((sol.radius / d).coerceIn(0.0, 1.0))
        } ?: 0.0
        // The drawn position at the frame's time. Mixing the snapshot's position with this frame's
        // rotation wobbles by metres and flips chunks at their split distance.
        attractor.toBodyFixed(focusDrawn, bodyRotation, bodyFixedCamera)
        terrainBuilder?.let { builder ->
            // The patch first, then the globe. They share a dispatcher, and the much bigger globe
            // would hold up the ground under the craft.
            builder.collect()
            if (client.felledRevision != seenFelledRevision) {
                seenFelledRevision = client.felledRevision
                prediction.felled(client.felledScatter)
            }
            if (mapMode) {
                // On the map, the ground's detail follows the map's camera, as it would for a craft
                // that high.
                attractor.toBodyFixed(cameraPosition, bodyRotation, mapTerrainCamera)
                builder.followCraft(attractor, mapTerrainCamera, attractor.heightAboveTerrain(cameraPosition, mapTerrainCamera), buildScope)
            } else builder.followCraft(
                attractor,
                bodyFixedCamera,
                attractor.heightAboveTerrain(focusState.position, bodyFixedCamera),
                buildScope,
                cloudScene?.takeIf { it.body === attractor && !debugNoFarFlood }?.tsunamis?.field?.flood,
            )
            builder.requestGlobe(attractor, buildScope)
            drawFarSurface = builder.farSurfaceNeeded
            chunkRange = builder.chunkRange
            scatterStreamer?.follow(
                attractor,
                bodyFixedCamera,
                attractor.heightAboveTerrain(focusState.position, bodyFixedCamera),
                client.felledScatter,
                client.felledRevision,
                buildScope,
            ) { stoneClearings.around(attractor, bodyFixedCamera, client.vessels) { designRadii.of(it.design) } }
        }

        lap(2)
        joinable = !wrecked && neighbourInWeldingRange(focus, focus.observed?.kinematics ?: focusState)
        if (!wrecked) updateDocking(focus, focus.observed?.kinematics ?: focusState) else { dockReadout = null; joints = emptyList() }
        // Where to stay, in case it's lost.
        lastSeen = LastSeen(focusId, attractor.id, bodyFixedCamera.copy(), focus.name)

        // The local vertical in world axes: the craft's own position direction.
        scratchUp.setTo(focusState.position).normalizeInPlace()
        if (!wrecked) peakParts[focusId] = maxOf(peakParts[focusId] ?: 0, focus.design.parts.size)
        // What it had when last seen whole, plus what it had lost by then. Stages dropped on the
        // way up aren't lost.
        if (!wrecked) lastParts[focusId] = focus.design.parts.size + (lostParts[focusId] ?: 0)
        // Never more than it ever had: a part torn off then smashed is one. Lost outright, every
        // part it had is gone.
        val lost = if (wrecked) lastParts[focusId] ?: (lostParts[focusId] ?: 0)
            else minOf(lostParts[focusId] ?: 0, peakParts[focusId] ?: Int.MAX_VALUE)
        telemetry = if (wrecked) FlightTelemetry.lost(focus.name, crashReport(focusId), lost) else FlightTelemetry.from(
            focus, attractor, focusState.throttle, bodyFixedCamera,
            lowestPointOffset = lowestPointOffset(focus.design, focusState.rotation, scratchUp, liveCentreOfMass(focus.id, focus.design, focusState)),
            seaHeight = attractor.ocean?.surfaceHeight(bodyFixedCamera, renderTime) ?: 0.0,
            air = prediction.replica?.air,
            bodyRotation = bodyRotation,
            forwardAxis = focus.design.orientation.forward,
            viewRotation = cameraRotation,
            navFrame = localNavFrame,
            target = client.vessel(localTarget)?.latest?.takeIf { it.referenceBodyId == focusState.referenceBodyId }
                ?: bodyTarget(attractor, renderTime),
            targetName = client.vessel(localTarget)?.name ?: system.bodies[localTargetBody]?.displayName ?: placeTargetName(),
            targetIsCraft = client.vessel(localTarget) != null,
            sasMode = if (localSas) localSasMode else null,
            condition = conditions[focus.id],
            defs = focus.design.parts.map { catalog[it.partId] },
            jointLoad = prediction.replica?.takeIf { !warping && it.design.parts.size == focus.design.parts.size }?.jointLoad,
            lost = lost,
            lunaWindow = if (focus.design.orientation == com.rm.apogee.core.craft.CraftOrientation.VERTICAL)
                moonWindowIn(attractor, focusState.position, bodyRotation, renderTime) else Double.NaN,
            moonName = system.bodies.values.firstOrNull { it.parentId == attractor.id }?.displayName ?: "",
        ).also { it.burn = if (wrecked) null else burnDirection(focus, attractor) }

        // The nearest thing in view, for the near plane: the closest part of any craft, allowing
        // for its size, and the ground under the camera.
        lap(3)
        var nearest = Double.MAX_VALUE
        for (item in items) {
            val d = item.position.distanceTo(cameraPosition) - PartModels.boundingRadius(item.shape)
            if (d < nearest) nearest = d
        }
        attractor.toBodyFixed(cameraPosition, bodyRotation, scratchCameraBodyFixed)
        val cameraAboveGround = attractor.heightAboveTerrain(cameraPosition, scratchCameraBodyFixed)
        if (cameraAboveGround < nearest) nearest = cameraAboveGround

        lap(4)
        // The weather: clouds to draw, and the air the camera is in. After the near-plane search,
        // so a big cloud doesn't pull the near plane in.
        val weatherConfig = client.weather
        val clouds = if (weatherConfig != null && attractor.atmosphere != null) {
            cloudScene?.takeIf { it.body === attractor && it.config == weatherConfig }
                ?: CloudScene(attractor, weatherConfig, terrainQuality ?: QualityTier.MEDIUM, buildScope) { t -> system.sunDirection(attractor.id, Vec3.zero(), t) }
                    .also { cloudScene = it }
        } else null
        if (clouds == null) cloudScene = null
        // No air, so no clouds, but solid ground can still quake.
        val airless = if (weatherConfig != null && attractor.atmosphere == null && attractor.terrain != null && weatherConfig.intensity.rare > 0.0) {
            airlessQuakes?.takeIf { it.body === attractor && it.config == weatherConfig }
                ?: AirlessQuakes(attractor, weatherConfig, terrainQuality ?: QualityTier.MEDIUM, buildScope).also { airlessQuakes = it }
        } else null
        if (airless == null) airlessQuakes = null
        if (airless != null) {
            attractor.toBodyFixed(cameraPosition, bodyRotation, cloudCamera)
            airless.quakes.update(cloudCamera, renderTime)
            airless.warnings.update(attractor.toBodyFixed(focusState.position, bodyRotation, warnAt), renderTime, focusId)
        }
        var mapCloud: com.rm.apogee.render.CloudShell? = null
        if (clouds != null) {
            attractor.toBodyFixed(cameraPosition, bodyRotation, cloudCamera)
            clouds.tsunamis.debugSkipField = debugNoTsunamiField
            clouds.tsunamis.debugFreezeField = debugFreezeTsunamiField
            clouds.update(cloudCamera, renderTime)
            clouds.warnings.update(attractor.toBodyFixed(focusState.position, bodyRotation, warnAt), renderTime, focusId)
            if (!mapMode) {
                if (!debugHideCloudItems) clouds.append(bodyRotation, renderTime, items, pool = itemPool)
                if (!debugHideEventItems) {
                    clouds.tornadoes.append(cloudCamera, bodyRotation, renderTime, items, itemPool)
                    clouds.tsunamis.append(cloudCamera, bodyRotation, renderTime, items, itemPool)
                    clouds.quakes.append(cloudCamera, bodyRotation, renderTime, items, itemPool)
                    clouds.dust.append(cloudCamera, bodyRotation, renderTime, items, itemPool)
                    clouds.snow.append(cloudCamera, bodyRotation, renderTime, items, itemPool)
                    clouds.ash.append(cloudCamera, bodyRotation, renderTime, items, itemPool, frameSun)
                }
                World.launchSites.firstOrNull { it.id == "cape" }?.let { cape ->
                    clouds.windsock(cape, cloudCamera, renderTime, bodyRotation, items)
                }
            } else {
                mapCloud = clouds.mapShell(renderTime)
            }
        }

        // The sea around the craft, from the same waves it floats on, out to the scene's reach. The
        // terrain draws flat water beyond.
        lap(5)
        val ocean = attractor.ocean
        val sea = if (ocean != null && !mapMode) {
            seaScene?.takeIf { it.body === attractor && it.config == weatherConfig }
                ?: SeaScene(
                    attractor, system.bodies.values.firstOrNull { it.parentId == attractor.id && it.orbit != null },
                    weatherConfig, terrainQuality ?: QualityTier.MEDIUM, buildScope,
                ).also { seaScene = it }
        } else null
        if (sea == null) seaScene = null
        var seaSurface: com.rm.apogee.render.SeaSurface? = null
        var seaReach = 0.0
        var tide = 0.0
        var tsunamiHere = 0.0
        var underwater = false
        var cameraDepth = 0.0
        seaHeard = 0.0; seaRough = 0.0; seaStorm = 0.0
        if (sea != null) {
            if (!debugHideSea && attractor.altitudeOf(cameraPosition) < sea.reach) {
                // Built less often while the world can't keep up, leaving more of the phone for the
                // server.
                sea.tsunamiField = cloudScene?.takeIf { it.body === attractor }?.tsunamis?.field
                sea.update(bodyFixedCamera, renderTime, rate, behind = warping && rate < warp * BEHIND_SHARE)
                seaSurface = sea.latest
                if (seaSurface != null) seaReach = sea.reach
            }
            val here = sea.sampleAt(scratchCameraBodyFixed, renderTime)
            tide = here.tide
            tsunamiHere = here.tsunami
            underwater = sea.isUnder(scratchCameraBodyFixed, here)
            cameraDepth = attractor.radius + here.height - scratchCameraBodyFixed.length
            // The open sea, heard near it, louder and rougher with its waves.
            if (here.depth > 2.0) {
                val above = scratchCameraBodyFixed.length - attractor.radius - here.height
                val near = 1.0 - smoothstepD(20.0, 250.0, above)
                seaRough = smoothstepD(0.3, 4.0, here.significantHeight)
                seaStorm = smoothstepD(2.0, 9.0, here.stormHeight)
                seaHeard = near * (0.35 + 0.65 * seaRough)
            }
        }

        // Flames, smoke and the rest, stepped by real frame time and drawn through the same weather
        // as the clouds.
        lap(6)
        val fx = effects ?: Effects(terrainQuality ?: QualityTier.MEDIUM).also { effects = it }
        fx.solidSmokeEnabled = !debugHideSolidSmoke
        fx.sea = seaScene?.let { scene -> { p: Vec3, t: Double, o: com.rm.apogee.core.sea.SeaSample -> scene.sampleInto(p, t, o) } }
        // Where the ears are, and what air there is to carry anything to them.
        val cameraAir = clouds?.air
        val ear = attractor.toBodyFixed(cameraPosition, bodyRotation, scratchEar)
        // A tornado's roar, from the side it's on.
        val roar = if (mapMode || clouds == null) null else clouds.tornadoes.also { it.heard(ear, renderTime) }
        // A tsunami's bore or flood coming in.
        val surge = if (mapMode || clouds == null) null else clouds.tsunamis.also { it.heard(ear, renderTime) }
        // Shaking ground under the camera.
        val rumble = if (mapMode) null else (clouds?.quakes ?: airless?.quakes)?.also { it.heard(renderTime) }
        // Blowing dust and sand round the camera.
        val hiss = if (mapMode || clouds == null || !clouds.dust.active) null else clouds.dust.also { it.heard(renderTime, clouds.air.wind.length) }
        // A blizzard's howl round the camera.
        val howl = if (mapMode || clouds == null || !clouds.snow.active) null else clouds.snow.also { it.heard(renderTime, clouds.air.wind.length) }
        // An eruption's rumble, from the side its vent is on, and ash grit round the camera.
        val eruption = if (mapMode || clouds == null || !clouds.ash.active) null else clouds.ash.also { it.heard(ear, renderTime) }
        val listenerRight = cameraRotation.rotate(Vec3.unitX(), Vec3())
        val listener = SoundScene.Listener(
            position = cameraPosition.copy(),
            right = listenerRight,
            density = if (mapMode) 0.0 else attractor.atmosphere?.densityAt(attractor.altitudeOf(cameraPosition)) ?: 0.0,
            wind = cameraAir?.wind?.length ?: 0.0,
            turbulence = cameraAir?.turbulence ?: 0.0,
            rain = cameraAir?.precipitation ?: 0.0,
            // The camera rides with the craft being flown.
            velocity = Vec3().setTo(focusState.velocity).subInPlace(attractor.surfaceVelocityAt(focusDrawn, Vec3())),
            shore = if (mapMode) 0.0 else shoreNear(attractor, cameraPosition, bodyRotation),
            sea = if (mapMode) 0.0 else seaHeard,
            seaRough = seaRough,
            seaStorm = seaStorm,
            complex = if (mapMode) 0.0 else nearCape(attractor, ear, CAPE_PADS),
            lampsLit = (scratchLamp.setTo(ear).normalizeInPlace() dot frameSun) < World.LAMP_DUSK,
            port = if (mapMode) 0.0 else nearCape(attractor, ear, CAPE_JETTY),
            tornado = roar?.loudness ?: 0.0,
            tornadoNear = roar?.closeness ?: 0.0,
            tornadoDebris = roar?.rattle ?: 0.0,
            tornadoPan = roar?.takeIf { it.loudness > 0.0 }?.let { (bodyRotation.rotate(it.heardFrom, Vec3()) dot listenerRight * 0.8).toFloat() } ?: 0f,
            tsunami = surge?.loudness ?: 0.0,
            tsunamiNear = surge?.closeness ?: 0.0,
            tsunamiPan = surge?.takeIf { it.loudness > 0.0 }?.let { (bodyRotation.rotate(it.heardFrom, Vec3()) dot listenerRight * 0.8).toFloat() } ?: 0f,
            quake = rumble?.loudness ?: 0.0,
            quakeNear = rumble?.closeness ?: 0.0,
            dust = hiss?.loudness ?: 0.0,
            dustNear = hiss?.closeness ?: 0.0,
            blizzard = howl?.loudness ?: 0.0,
            blizzardNear = howl?.closeness ?: 0.0,
            hail = if (mapMode) 0.0 else cameraAir?.hail ?: 0.0,
            eruption = eruption?.loudness ?: 0.0,
            eruptionPan = eruption?.takeIf { it.loudness > 0.0 }?.let { (bodyRotation.rotate(it.heardFrom, Vec3()) dot listenerRight * 0.8).toFloat() } ?: 0f,
            ash = eruption?.grit ?: 0.0,
        )
        lastListener = listener
        // Blows, breakages and blasts since the last frame, where they happened on the turning
        // ground.
        while (true) {
            val event = client.partEvents.poll() ?: break
            // Lost means destroyed. A part torn off isn't gone; it's counted if it's smashed later,
            // so it's never counted twice.
            if (event.kind == PartEventKind.DESTROYED) {
                lostParts[event.vessel] = (lostParts[event.vessel] ?: 0) + 1
            }
            if (event.kind == PartEventKind.DESTROYED || event.kind == PartEventKind.DETACHED) {
                if (event.cause.isNotEmpty()) lastCause[event.vessel] = event.cause
            }
            if (event.kind == PartEventKind.IMPACT && event.vessel !in firstBlow) firstBlow[event.vessel] = event
            if (event.bodyId != attractor.id || mapMode) continue
            val at = attractor.toBodyFixed(event.position, attractor.rotationAt(event.time), Vec3())
            if (event.kind == PartEventKind.DESTROYED) {
                wreckSite[event.vessel] = at
                wreckTime[event.vessel] = event.time
            }
            val colour = if (event.partId.isNotEmpty()) com.rm.apogee.render.PartModels.bodyColour(event.partId) else null
            fx.partEvent(event.kind, at, event.amount, colour, (event.vessel * 977 + event.time * 1000).toInt(), water = event.cause == "water")
            hear(listener, event, attractor, at, focusId)
        }
        lap(7)
        // Where the craft went in, what's left of it burns for a while.
        if (wrecked && !mapMode && attractor.atmosphere != null) {
            val site = wreckSite[focusId]
            val since = renderTime - (wreckTime[focusId] ?: renderTime)
            if (site != null && since < WRECK_BURN_SECONDS) {
                val fade = 1.0 - since / WRECK_BURN_SECONDS
                fx.burn(site, 1.0 + 3.0 * fade, animationDt * fade, (focusId * 7).toInt())
            }
        }
        // Lightning that hit the flown craft: its bolt drawn down to it, the flash and the crack.
        while (true) {
            val hit = client.lightningHits.poll() ?: break
            if (hit.vessel != focusId || mapMode) continue
            val top = attractor.toBodyFixed(focusDrawn, bodyRotation, Vec3())
            val up = Vec3().setTo(top).normalizeInPlace()
            top.addScaledInPlace(up, designRadii.of(focus.design).coerceAtMost(30.0))
            fx.struck(top, hit.strikeId, focusDrawn.distanceTo(cameraPosition), renderTime, own = true)
            struck++
        }
        attractor.toBodyFixed(cameraPosition, bodyRotation, cloudCamera)
        cameraRotation.rotate(VIEW_FORWARD, sandForward)
        attractor.toBodyFixed(sandForward, bodyRotation, sandForward)
        fx.step(animationDt, renderTime, attractor, bodyRotation, frameEmitters, clouds?.weather, cloudCamera, clouds?.air, sandForward)
        for (bolt in fx.thunder) {
            val closeness = kotlin.math.exp(-bolt[0] / 4_000.0)
            val delay = (bolt[0] / SoundScene.SPEED_OF_SOUND).coerceAtMost(SoundScene.MAX_DELAY * 2)
            val v = FloatArray(com.rm.apogee.audio.SharedParams.COUNT)
            v[0] = closeness.toFloat()
            v[com.rm.apogee.audio.SharedParams.GAIN] = (0.3 + 0.7 * closeness * bolt[1].coerceIn(0.3, 1.0)).toFloat()
            v[com.rm.apogee.audio.SharedParams.LOWPASS] = (18_000.0 / (1.0 + bolt[0] / 800.0)).coerceAtLeast(200.0).toFloat()
            AudioEngine.event(com.rm.apogee.audio.Recipes.THUNDER, 0, bolt[0].toInt(), delay.toFloat(), v)
        }
        fx.thunder.clear()
        lap(8)
        playScene(listener, focus, wrecked, attractor)
        lap(9)
        var particles: FloatArray? = null
        var particleShapes = 0
        val daylight = com.rm.apogee.render.NightLight.daylight(cameraPosition, attractor.radius, frameSun)
        if (!mapMode) {
            fx.flames(frameEmitters, attractor, renderTime, items)
            val (vertices, shapes) = fx.vertices(bodyRotation, cameraPosition, cameraRotation, clouds?.lightScale ?: 1f, renderTime, daylight, if (mapMode) 0f else fx.flash,
                clouds?.tornadoes?.debris)
            particles = vertices
            particleShapes = shapes
            effectParticles = fx.particleCount
            drawnParticles = shapes
        }
        lap(10)
        val flash = if (mapMode) 0f else fx.flash
        appendBodies(farItems, attractor, renderTime, cameraPosition)
        askPlan(focus, focusState, renderTime, warping)
        updateReadouts(focus, attractor, renderTime)
        lap(11)
        // A tsunami's sea round the camera, for the flat water past the waves.
        val tsunamiField = if (mapMode || attractor.ocean == null) null else cloudScene?.takeIf { it.body === attractor }?.tsunamis?.field
        // Shadows around the craft, out to three times its size, within reason.
        val shadowReach = (designRadii.of(focus.design) * 3.0).coerceIn(40.0, 300.0)

        // The game ended while this was being built.
        if (stopped) return
        frameBus.publish(
            RenderFrame(
                simTick = client.latestSnapshot?.tick ?: 0L,
                timestampNanos = timestampNanos,
                cameraPosition = cameraPosition.copy(),
                cameraRotation = cameraRotation.copy(),
                fovYRadians = FRAME_FOV_Y,
                items = items,
                lines = lines,
                occluders = if (mapMode) mapOccluders(attractor, renderTime) else DoubleArray(0),
                world = WorldView(
                    radius = attractor.radius,
                    atmosphereHeight = attractor.atmosphereHeight,
                    atmosphereScaleHeight = attractor.atmosphere?.scaleHeight ?: 1.0,
                    // Toward the star from here, as it really is.
                    sunDirection = frameSun.copy(),
                    homeDirection = HOME_DIRECTION,
                    cameraAltitude = attractor.altitudeOf(cameraPosition),
                    bodyRotation = bodyRotation.copy(),
                    maxElevation = attractor.terrain?.maxElevation ?: 1.0,
                    drawFarSurface = drawFarSurface,
                    chunkRange = chunkRange,
                    // Under water, a murk a few tens of metres deep, thicker in stormy shallows,
                    // darkening with depth.
                    fogDistance = if (underwater) underwaterFog(cameraDepth) else if (mapMode || clouds == null) WorldView.CLEAR_FOG else clouds.fogDistance,
                    fogColor = if (underwater) underwaterColour(attractor.id, cameraDepth, daylight, clouds?.lightScale ?: 1f) else clouds?.fogColor ?: floatArrayOf(0.75f, 0.77f, 0.8f),
                    skyFog = if (mapMode) 0f else if (underwater) 1f else clouds?.skyFog ?: 0f,
                    // Lightning is its own light, since the sun is nothing at night.
                    lightScale = if (mapMode) 1f else (clouds?.lightScale ?: 1f),
                    flash = flash,
                    cloudShadow = if (mapMode) null else clouds?.shadowGrid,
                    surfaceWind = clouds?.surfaceWind?.copy() ?: Vec3(),
                    time = renderTime,
                    warp = warp,
                    seaReach = seaReach,
                    // With a tsunami near, its part is drawn from the field and left out here.
                    tide = if (tsunamiField != null) tide - tsunamiHere else tide,
                    sea = seaSurface,
                    underwater = underwater,
                    cloudShell = mapCloud,
                    hurricaneVeil = clouds?.hurricaneVeil,
                    dustFog = if (underwater || mapMode || clouds == null) 0.0 else clouds.dustFog,
                    dustTop = clouds?.dustTop ?: 0.0,
                    dustVeil = clouds?.dust?.veil,
                    dustVeilAlpha = when {
                        clouds == null || clouds.dust.veil == null -> 0f
                        mapMode -> 1f
                        else -> clouds.dust.veilAlpha(clouds.dust.aboveGround)
                    },
                    snowVeil = clouds?.snow?.veil,
                    snowVeilAlpha = when {
                        clouds == null || clouds.snow.veil == null -> 0f
                        mapMode -> 1f
                        else -> clouds.snow.veilAlpha(clouds.snow.height)
                    },
                    ashVeil = clouds?.ash?.veil,
                    ashVeilAlpha = when {
                        clouds == null || clouds.ash.veil == null -> 0f
                        mapMode -> 1f
                        else -> clouds.ash.veilAlpha(attractor.altitudeOf(cameraPosition))
                    },
                    flatLight = if (underwater || mapMode || clouds == null) 0f else clouds.flatLight,
                    hurricaneVeilAlpha = when {
                        clouds == null -> 0f
                        mapMode -> 1f
                        else -> clouds.hurricaneVeilAlpha(attractor.altitudeOf(cameraPosition))
                    },
                    seaRadius = if (attractor.ocean != null && !mapMode) attractor.radius + (if (tsunamiField != null) tide - tsunamiHere + tsunamiField.shore else tide) else 0.0,
                    tsunami = tsunamiField,
                    water = waterOf(attractor.id),
                    lamps = nearestLamps(cloudCamera),
                    lampKeys = shownLampKeys,
                    sky = com.rm.apogee.render.SkyColours.of(attractor.id),
                    sunSize = frameSunSize,
                    sunStrength = frameSunStrength,
                ),
                nearestDistance = if (nearest == Double.MAX_VALUE) 0.0 else nearest.coerceAtLeast(0.0),
                particles = particles,
                particleShapes = particleShapes,
                farItems = farItems,
                farGlobes = farGlobes.toList(),
                // On the map, as far as the view reaches, up to the whole system.
                farReach = if (mapMode) maxOf(com.rm.apogee.render.RenderFrame.FAR_REACH, mapCamera.distance * 4.0, cameraPosition.length * 1.5) else com.rm.apogee.render.RenderFrame.FAR_REACH,
                shadowFocus = if (mapMode) null else focusDrawn.copy(),
                shadowRadius = shadowReach,
                blendRun = blendRun(
                    if (wrecked) -focusId else focusId,
                    (prediction.replica?.takeIf { prediction.isReady && !warping }?.design ?: focus.design).parts.size,
                    attractor, warping,
                ),
            )
        ).let(itemPool::published)
        framesPublished.incrementAndGet()
        lap(12)
    }

    /**
     * The number of the run of frames this one belongs to, for [RenderFrame.blendRun]. Another
     * craft, world or camera mode starts a new one, and so does going in or out of warp, or losing
     * or gaining parts, which moves the middle of the craft the camera follows. The map is drawn as
     * it's built, since its labels are placed by the newest frame.
     */
    private fun blendRun(craft: Long, parts: Int, world: CelestialBody, warping: Boolean): Long {
        if (mapMode) { runCraft = Long.MIN_VALUE; return 0L }
        if (craft != runCraft || parts != runParts || world !== runWorld || camera.mode != runCamera || warping != runWarping) {
            runCraft = craft; runParts = parts; runWorld = world; runCamera = camera.mode; runWarping = warping
            run = RUNS.incrementAndGet()
        }
        return run
    }
    private var run = 0L
    private var runCraft = Long.MIN_VALUE
    private var runParts = 0
    private var runWorld: CelestialBody? = null
    private var runCamera: CameraMode? = null
    private var runWarping = false

    /** The targeted place's name if found, or what the map marks it with if not. */
    private fun placeTargetName(): String? {
        val place = com.rm.apogee.core.world.Wonders.targeted(localTargetBody) ?: return null
        return if (place.id in client.wondersFound) place.name else UNFOUND_MARK
    }

    /** Where the flown craft is going. See [PathPlanner]. */
    private val planner = PathPlanner(system)
    private val pathMarks = PathMarks(system)

    /** The target body, as a craft to steer by, relative to [attractor] at [time]. Null for none. */
    private fun bodyTarget(attractor: CelestialBody, time: Double): VesselKinematics? {
        val id = localTargetBody
        com.rm.apogee.core.world.Wonders.targeted(id)?.let { place ->
            val position = Vec3(); val velocity = Vec3()
            if (!com.rm.apogee.core.world.Wonders.locate(place, system, attractor, time, position, velocity)) return null
            return VesselKinematics(vessel = -1L, referenceBodyId = attractor.id, position = position, rotation = Quat.identity(), velocity = velocity, angularVelocity = Vec3())
        }
        if (id.isEmpty() || id == attractor.id || id !in system.bodies) return null
        return VesselKinematics(
            vessel = -1L, referenceBodyId = attractor.id,
            position = system.positionOf(id, time).subInPlace(system.positionOf(attractor.id, time)),
            rotation = Quat.identity(),
            velocity = system.velocityOf(id, time).subInPlace(system.velocityOf(attractor.id, time)),
            angularVelocity = Vec3(),
        )
    }

    // --- touching the map -------------------------------------------------------------

    /** What the map last showed, for finding what a finger is on. See [keepMapView]. */
    private class MapView(
        val camera: Vec3,
        val rotation: Quat,
        /**
         * Along the path from now: times, and positions around the attractor, [MAP_SAMPLES] of
         * each.
         */
        val times: DoubleArray,
        val points: Array<Vec3>,
        val burn: Vec3?,
        /** Other worlds: id, where, and radius. */
        val bodies: List<Triple<String, Vec3, Double>>,
        /** How far out the map shows, in metres. */
        val reach: Double = 0.0,
        /** The named places on the world below the map shows: id, name and where. */
        val places: List<Triple<String, String, Vec3>> = emptyList(),
        /** The marks along the path, and the universe time they were worked out at. */
        val marks: List<PathMark> = emptyList(),
        val time: Double = 0.0,
        /** The radius of the world the map is drawn round, which hides what's behind it. */
        val radius: Double = 0.0,
        /** What the view turns round, and where the craft is. */
        val pivot: Vec3 = Vec3(),
        val craft: Vec3 = Vec3(),
        val icons: List<MapIcon> = emptyList(),
        val bodyId: String = "",
        val speeds: DoubleArray = doubleArrayOf(),
    )

    /** What a map icon stands for, which decides its shape. */
    enum class IconKind { CRAFT, WORLD, BASE, FLAG, STATION, GHOST, MARK, TARGET, OTHER, STAR, HURRICANE, TORNADO, TSUNAMI, QUAKE, DUST, BLIZZARD, ASH }

    /**
     * A thing shown on the map as an icon: what it is, where (around the attractor), its colour, and
     * for the craft, which way it's going. Drawn flat on the screen, one size at any distance.
     */
    // The quake marks as last laid out, kept while the listing and the planet's turn hold.
    private var quakeMarksFor: List<QuakeScene.MapEntry>? = null
    private val quakeMarksTurn = Quat()
    private val quakeMarksScratch = Quat()
    private var quakeMarksRadius = 0.0
    private val quakeIcons = ArrayList<MapIcon>()
    private val quakeLines = ArrayList<RenderLine>()

    /** [quakeMarks], laid out again only for a new listing or once the planet has turned past [QUAKE_MARKS_TURN]. */
    private fun keptQuakeMarks(quakes: List<QuakeScene.MapEntry>, rotation: Quat, radius: Double, icons: MutableList<MapIcon>, lines: MutableList<RenderLine>) {
        if (quakes !== quakeMarksFor || radius != quakeMarksRadius || kotlin.math.abs(rotation dot quakeMarksTurn) < QUAKE_MARKS_TURN) {
            quakeIcons.clear(); quakeLines.clear()
            quakeMarks(quakes, rotation, radius, quakeIcons, quakeLines)
            quakeMarksFor = quakes; quakeMarksTurn.setTo(rotation); quakeMarksRadius = radius
        }
        icons.addAll(quakeIcons); lines.addAll(quakeLines)
    }

    // The dust marks as last laid out, kept like the quakes'.
    private var dustMarksFor: List<com.rm.apogee.core.weather.LiveDust>? = null
    private val dustMarksTurn = Quat()
    private val dustMarksScratch = Quat()
    private var dustMarksRadius = 0.0
    private val dustIcons = ArrayList<MapIcon>()
    private val dustLines = ArrayList<RenderLine>()

    // The blizzard marks as last laid out, kept like the quakes'.
    private var blizzardMarksFor: List<com.rm.apogee.core.weather.LiveBlizzard>? = null
    private val blizzardMarksTurn = Quat()
    private val blizzardMarksScratch = Quat()
    private var blizzardMarksRadius = 0.0
    private val blizzardIcons = ArrayList<MapIcon>()
    private val blizzardLines = ArrayList<RenderLine>()

    // The ash marks as last laid out, kept like the quakes'.
    private var ashMarksFor: List<com.rm.apogee.core.weather.LiveEruption>? = null
    private val ashMarksTurn = Quat()
    private val ashMarksScratch = Quat()
    private var ashMarksRadius = 0.0
    private val ashIcons = ArrayList<MapIcon>()
    private val ashLines = ArrayList<RenderLine>()

    /** [ashMarks], laid out again only for a new listing or once the planet has turned past [QUAKE_MARKS_TURN]. */
    private fun keptAshMarks(eruptions: List<com.rm.apogee.core.weather.LiveEruption>, rotation: Quat, radius: Double, icons: MutableList<MapIcon>, lines: MutableList<RenderLine>) {
        if (eruptions !== ashMarksFor || radius != ashMarksRadius || kotlin.math.abs(rotation dot ashMarksTurn) < QUAKE_MARKS_TURN) {
            ashIcons.clear(); ashLines.clear()
            ashMarks(eruptions, rotation, radius, ashIcons, ashLines)
            ashMarksFor = eruptions; ashMarksTurn.setTo(rotation); ashMarksRadius = radius
        }
        icons.addAll(ashIcons); lines.addAll(ashLines)
    }

    /** [blizzardMarks], laid out again only for a new listing or once the planet has turned past [QUAKE_MARKS_TURN]. */
    private fun keptBlizzardMarks(blizzards: List<com.rm.apogee.core.weather.LiveBlizzard>, rotation: Quat, radius: Double, icons: MutableList<MapIcon>, lines: MutableList<RenderLine>) {
        if (blizzards !== blizzardMarksFor || radius != blizzardMarksRadius || kotlin.math.abs(rotation dot blizzardMarksTurn) < QUAKE_MARKS_TURN) {
            blizzardIcons.clear(); blizzardLines.clear()
            blizzardMarks(blizzards, rotation, radius, blizzardIcons, blizzardLines)
            blizzardMarksFor = blizzards; blizzardMarksTurn.setTo(rotation); blizzardMarksRadius = radius
        }
        icons.addAll(blizzardIcons); lines.addAll(blizzardLines)
    }

    /** [dustMarks], laid out again only for a new listing or once the planet has turned past [QUAKE_MARKS_TURN]. */
    private fun keptDustMarks(dust: List<com.rm.apogee.core.weather.LiveDust>, rotation: Quat, radius: Double, icons: MutableList<MapIcon>, lines: MutableList<RenderLine>) {
        if (dust !== dustMarksFor || radius != dustMarksRadius || kotlin.math.abs(rotation dot dustMarksTurn) < QUAKE_MARKS_TURN) {
            dustIcons.clear(); dustLines.clear()
            dustMarks(dust, rotation, radius, dustIcons, dustLines)
            dustMarksFor = dust; dustMarksTurn.setTo(rotation); dustMarksRadius = radius
        }
        icons.addAll(dustIcons); lines.addAll(dustLines)
    }

    class MapIcon(
        val kind: IconKind, val at: Vec3, val colour: FloatArray, val heading: Vec3? = null, val label: String = "",
        /** Drawn mirrored: a hurricane turning clockwise, in the south. */
        val mirrored: Boolean = false,
        val vesselId: Long = -1L,
    )

    /** Whether [vessel] belongs to another player, not this one, the world or nobody. */
    private fun theirs(vessel: com.rm.apogee.net.ClientVessel): Boolean =
        vessel.owner.isNotBlank() && vessel.owner != client.clientId && vessel.owner != World.WORLD_OWNER

    /** [vessel]'s owner's colour: their suit stripe. */
    private fun ownerColour(vessel: com.rm.apogee.net.ClientVessel): FloatArray =
        if (vessel.ownerStripe >= 0) com.rm.apogee.render.SuitColours.stripe(vessel.ownerStripe).let { floatArrayOf(it[0], it[1], it[2], 1f) }
        else OTHER_CRAFT_COLOR

    /**
     * A world's name on the map, placed on a [width] x [height] screen, or with [place], a named
     * place on the world below.
     */
    class MapLabel(
        val name: String, val x: Float, val y: Float, val place: Boolean = false,
        /** A mark on the path, and whether it's the one picked to show what it says. */
        val mark: PathMark? = null,
        val picked: Boolean = false,
        /** Seconds from now to [mark]. */
        val inSeconds: Double = Double.NaN,
        /** The name of the world [mark] is about. */
        val world: String = "",
        /** An icon to draw here, its colour, and the angle on screen it points, in degrees. */
        val icon: IconKind? = null,
        val colour: FloatArray? = null,
        val angle: Float = 0f,
        val mirrored: Boolean = false,
        val selectionKey: String = "",
        val selectionRadius: Float = 0f,
    )

    /** The names of the worlds the map shows, placed on a [width] x [height] screen. */
    fun mapLabels(width: Float, height: Float, density: Float = 1f): List<MapLabel> {
        mapDensity = density
        if (!mapMode) return emptyList()
        val view = mapView ?: return emptyList()
        val at = FloatArray(2)
        val names = (listOf(Triple(view.bodyId, Vec3(), view.radius)) + view.bodies).mapNotNull { (id, centre, _) ->
            if (centre.distanceTo(view.pivot) > view.reach * MAP_LABEL_REACH) return@mapNotNull null
            if (id != view.bodyId && hidden(view.camera, centre, view.radius)) return@mapNotNull null
            if (!onScreen(view, centre, width, height, at)) return@mapNotNull null
            if (at[0] < 0f || at[1] < 0f || at[0] > width || at[1] > height) return@mapNotNull null
            MapLabel(system.body(id).displayName, at[0], at[1], selectionKey = "world:$id")
        }
        val selected = mapSelection.selected
        val selection = selected?.let { pick ->
            val point = picker(view, width, height).project(pick.at)
            point?.let { listOf(MapLabel("", it.first, it.second, picked = true,
                selectionRadius = maxOf(18f * density, picker(view, width, height).radius(pick.at, pick.radius)))) }
        } ?: emptyList()
        return iconLabels(view, width, height) + names + placeLabels(view, width, height) + markLabels(view, width, height, names) + selection
    }

    /** The map's icons on screen, not behind the world, the craft's turned the way it's going. */
    private fun iconLabels(view: MapView, width: Float, height: Float): List<MapLabel> {
        val out = ArrayList<MapLabel>()
        val at = FloatArray(2)
        val ahead = FloatArray(2)
        for (icon in view.icons) {
            if (hidden(view.camera, icon.at, view.radius)) continue
            if (!onScreen(view, icon.at, width, height, at)) continue
            if (at[0] < -40f || at[1] < -40f || at[0] > width + 40f || at[1] > height + 40f) continue
            // Tornadoes under one storm sit close together; seen from afar, one icon for them.
            if (icon.kind == IconKind.TORNADO && out.any { it.icon == IconKind.TORNADO && kotlin.math.hypot(it.x - at[0], it.y - at[1]) < TORNADO_ICON_GAP }) continue
            if (icon.kind == IconKind.QUAKE && out.any { it.icon == IconKind.QUAKE && kotlin.math.hypot(it.x - at[0], it.y - at[1]) < TORNADO_ICON_GAP }) continue
            var angle = 0f
            icon.heading?.takeIf { it.length > 1e-3 }?.let { h ->
                // A little way along the heading, on screen, gives the way it points.
                val step = Vec3().setTo(h).normalizeInPlace().mulInPlace(view.reach * 0.05).addInPlace(icon.at)
                if (onScreen(view, step, width, height, ahead)) {
                    angle = (kotlin.math.atan2((ahead[1] - at[1]).toDouble(), (ahead[0] - at[0]).toDouble()) * 180.0 / kotlin.math.PI).toFloat()
                }
            }
            out += MapLabel(icon.label, at[0], at[1], icon = icon.kind, colour = icon.colour, angle = angle, mirrored = icon.mirrored, selectionKey = if (icon.vesselId >= 0) "craft:${icon.vesselId}" else "")
        }
        // Every mark gets its icon, even where its tag gives way to another's.
        for (m in view.marks) {
            if (hidden(view.camera, m.at, view.radius)) continue
            if (!onScreen(view, m.at, width, height, at)) continue
            out += MapLabel("", at[0], at[1], mark = m, icon = IconKind.MARK, colour = markColour(m.kind))
        }
        return out
    }

    /** The marks on the path, on screen and not behind the world, each clear of the ones before it. */
    private fun markLabels(view: MapView, width: Float, height: Float, names: List<MapLabel>): List<MapLabel> {
        val out = ArrayList<MapLabel>()
        val at = FloatArray(2)
        val radius = view.radius
        for (m in view.marks.sortedBy { if (selectedMapKey == "mark:${it.kind}:${it.bodyId}") -1 else it.kind.ordinal }) {
            if (hidden(view.camera, m.at, radius)) continue
            if (!onScreen(view, m.at, width, height, at)) continue
            if (at[0] < 0f || at[1] < 0f || at[0] > width || at[1] > height) continue
            if (out.any { kotlin.math.hypot(it.x - at[0], it.y - at[1]) < MAP_PLACE_GAP }) continue
            // Nor on a world's name. The name is drawn to the right of its mark.
            if (names.any { kotlin.math.abs(it.y - at[1]) < MAP_PLACE_GAP / 2 && at[0] - it.x in -MAP_PLACE_GAP / 2..MAP_NAME_WIDTH }) continue
            out += MapLabel(m.kind.tag, at[0], at[1], mark = m, selectionKey = "mark:${m.kind}:${m.bodyId}", inSeconds = m.time - lastRenderTime, world = system.bodies[m.bodyId]?.displayName ?: "")
        }
        return out
    }

    /** Whether the world of [radius] round the centre stands between [camera] and [point]. */
    private fun hidden(camera: Vec3, point: Vec3, radius: Double): Boolean {
        if (radius <= 0.0) return false
        val d = Vec3().setTo(point).subInPlace(camera)
        val length = d.length
        if (length < 1e-6) return false
        d.mulInPlace(1.0 / length)
        // Nearest the centre along the sight line, short of the point.
        val along = -(camera dot d)
        if (along <= 0.0 || along >= length) return false
        val near = Vec3().setTo(camera).addScaledInPlace(d, along)
        return near.length < radius * 0.999
    }

    /** The found places on the world below, on its near side, each clear of the ones before it. */
    private fun placeLabels(view: MapView, width: Float, height: Float): List<MapLabel> {
        val out = ArrayList<MapLabel>()
        val at = FloatArray(2)
        for ((id, name, where) in view.places) {
            // Only on the side turned to the camera.
            if ((view.camera - where) dot where <= 0.0) continue
            if (!onScreen(view, where, width, height, at)) continue
            if (at[0] < 0f || at[1] < 0f || at[0] > width || at[1] > height) continue
            if (out.any { kotlin.math.hypot(it.x - at[0], it.y - at[1]) < MAP_PLACE_GAP }) continue
            out += MapLabel(name, at[0], at[1], place = true, selectionKey = "place:$id")
        }
        return out
    }

    /**
     * The named places on [attractor] and where each is now: by name the ones this player has
     * found, and a mark at the rest on land once the world's been surveyed. Under the sea the rest
     * stay hidden, in free play too.
     */
    private fun foundPlaces(attractor: CelestialBody, time: Double): List<Triple<String, String, Vec3>> {
        val found = client.wondersFound
        val surveyed = attractor.id in client.surveyed
        val wonders = com.rm.apogee.core.world.Wonders.byBody[attractor.id]?.filter { it.id in found || (surveyed && it.onLand) }
        if (wonders.isNullOrEmpty()) return emptyList()
        val rotation = attractor.rotationAt(time, Quat())
        // Found ones first, so a mark never crowds out a name.
        return wonders.sortedBy { it.id !in found }.map {
            Triple(it.id, if (it.id in found) it.name else UNFOUND_MARK, rotation.rotate(Vec3().setTo(it.direction).mulInPlace(attractor.radius), Vec3()))
        }
    }

    @Volatile private var mapView: MapView? = null
    private var draggingBurn = false

    private fun keepMapView(
        plan: PathPlanner.Plan?, attractor: CelestialBody, time: Double, camera: Vec3, rotation: Quat, reach: Double,
        marks: List<PathMark>, pivot: Vec3, craft: Vec3, icons: List<MapIcon>,
    ) {
        // Burns go on a planned path's first leg only. Off it, the marks, the worlds and the places.
        val leg = plan?.current?.segments?.firstOrNull()
        val count = if (leg != null) MAP_SAMPLES else 0
        val times = DoubleArray(count)
        val speeds = DoubleArray(count)
        val points = Array(count) { k ->
            val t = leg!!.start + (leg.end - leg.start) * k / (MAP_SAMPLES - 1)
            times[k] = t
            val state = leg.stateAt(t)
            speeds[k] = state.velocity.length
            state.position
        }
        val here = system.positionOf(attractor.id, time)
        val bodies = (targetBodies + system.bodies.values.filter { it.parentId == null }).filter { it.id != attractor.id }.map { b ->
            Triple(b.id, system.positionOf(b.id, time).subInPlace(here), b.radius)
        }
        mapView = MapView(camera.copy(), rotation.copy(), times, points, plan?.burnPoint?.copy(), bodies, reach, foundPlaces(attractor, time), marks, time, attractor.radius, pivot.copy(), craft.copy(), icons, attractor.id, speeds)
    }

    private val mapTerrainCamera = Vec3()

    /** On the map, whether the path shown is one to plan burns on, or a course over the ground. */
    @Volatile var mapPlannable = true
        private set

    /** Whether the map's course over the ground has dots along it. A craft that's stopped has no course. */
    @Volatile var mapDotted = false
        private set

    /** On (or under) a sea, near enough its surface. Ground below the datum isn't sea. */
    private fun afloat(attractor: CelestialBody, position: Vec3): Boolean =
        attractor.ocean != null && attractor.altitudeOf(position) < AFLOAT

    /** Whether the craft the map was last drawn for is a rocket, worked out once per design. */
    private var mapKindDesign: com.rm.apogee.core.craft.CraftDesign? = null
    private var mapRocket = false

    /** Which craft the map view was last opened over, so it only frames itself once. */
    private var mapFramedFor = Long.MIN_VALUE

    /** What the map turns round: the craft, a world, or the target. */
    data class MapFocus(val kind: FocusKind, val bodyId: String = "", val id: Long = 0L) {
        companion object {
            val CRAFT = MapFocus(FocusKind.CRAFT)
            val TARGET = MapFocus(FocusKind.TARGET)
        }
    }

    enum class FocusKind { CRAFT, WORLD, TARGET, PLACE, VESSEL }

    @Volatile var mapFocus: MapFocus = MapFocus.CRAFT
        private set
    /** For [FocusKind.PLACE]: where on its world, unit, body-fixed, how much round it to show in metres, and its name. */
    @Volatile private var mapPlace = Vec3.unitY()
    @Volatile private var mapPlaceSpan = MAP_LOCAL
    @Volatile private var mapPlaceName = ""
    /** What the map turns round once it opens, instead of the craft. */
    @Volatile private var mapOpenFocus: MapFocus? = null

    /** Turns the map round [warning], on the world the craft is at, now or when it next opens. */
    fun mapLookAt(warning: WeatherWarnings.Warning) {
        val body = client.controlledVessel?.let { client.vessel(it) }?.latest?.referenceBodyId ?: return
        mapPlace = warning.point.copy()
        mapPlaceSpan = warning.span
        mapPlaceName = warning.kind.name.lowercase().replaceFirstChar { it.uppercase() }
        val focus = MapFocus(FocusKind.PLACE, body, warning.id)
        if (mapMode && mapFramedFor != Long.MIN_VALUE) mapFocus = focus else mapOpenFocus = focus
    }
    private var mapFramedFocus: MapFocus? = null
    private var mapLastPivot: Vec3? = null
    private var mapLastAttractor: String? = null
    /** How far round the craft its path reaches, for framing the craft. */
    private var mapCraftSpan = MAP_LOCAL

    /** The map's next focus: the craft, its world, the target, the world that's round, then the star. */
    fun cycleMapFocus() {
        val attractor = system.bodies[client.controlledVessel?.let { client.vessel(it) }?.latest?.referenceBodyId ?: return] ?: return
        val order = buildList {
            add(MapFocus.CRAFT)
            add(MapFocus(FocusKind.WORLD, attractor.id))
            if (hasTarget()) add(MapFocus.TARGET)
            var up = attractor.parentId
            while (up != null) { add(MapFocus(FocusKind.WORLD, up)); up = system.bodies[up]?.parentId }
        }
        val at = order.indexOf(mapFocus)
        mapFocus = order[(at + 1) % order.size]
    }

    /** What the map's turned round, in words, for the focus button. */
    val mapFocusName: String
        get() = when ((mapOpenFocus ?: mapFocus).kind) {
            FocusKind.CRAFT -> client.controlledVessel?.let { client.vessel(it) }?.name ?: "Craft"
            FocusKind.WORLD -> system.bodies[mapFocus.bodyId]?.displayName ?: mapFocus.bodyId
            FocusKind.TARGET -> client.vessel(localTarget)?.name ?: targetNameOf(localTargetBody)
            FocusKind.PLACE -> mapPlaceName
            FocusKind.VESSEL -> client.vessel(mapFocus.id)?.name ?: "Craft"
        }

    private fun targetNameOf(body: String): String =
        com.rm.apogee.core.world.Wonders.targeted(body)?.name ?: system.bodies[body]?.displayName ?: "Target"

    private fun hasTarget(): Boolean = localTarget >= 0 || localTargetBody.isNotEmpty()

    /** Whether [focus] can still be looked at round [attractor]: its world exists, its target is set. */
    private fun valid(focus: MapFocus, attractor: CelestialBody): Boolean = when (focus.kind) {
        FocusKind.CRAFT -> true
        FocusKind.VESSEL -> client.vessel(focus.id)?.latest?.referenceBodyId == attractor.id
        FocusKind.WORLD -> focus.bodyId in system.bodies
        FocusKind.TARGET -> hasTarget()
        FocusKind.PLACE -> focus.bodyId == attractor.id
    }

    /** Where [focus] is now, around [attractor]. */
    private fun pivotOf(focus: MapFocus, attractor: CelestialBody, craft: Vec3, time: Double): Vec3 = when (focus.kind) {
        FocusKind.CRAFT -> craft.copy()
        FocusKind.VESSEL -> client.vessel(focus.id)?.latest?.position?.copy() ?: craft.copy()
        FocusKind.PLACE -> attractor.rotationAt(time).rotate(Vec3().setTo(mapPlace).mulInPlace(attractor.radius))
        FocusKind.WORLD ->
            if (focus.bodyId == attractor.id) Vec3()
            else system.positionOf(focus.bodyId, time).subInPlace(system.positionOf(attractor.id, time))
        FocusKind.TARGET -> {
            val vessel = client.vessel(localTarget)?.latest
            when {
                vessel != null -> vessel.position.copy().also {
                    if (vessel.referenceBodyId != attractor.id) it.addInPlace(system.positionOf(vessel.referenceBodyId, time)).subInPlace(system.positionOf(attractor.id, time))
                }
                com.rm.apogee.core.world.Wonders.targeted(localTargetBody) != null -> {
                    val place = com.rm.apogee.core.world.Wonders.targeted(localTargetBody)!!
                    val body = system.body(place.bodyId)
                    body.rotationAt(time).rotate(Vec3().setTo(place.direction).mulInPlace(body.radius))
                        .addInPlace(system.positionOf(body.id, time)).subInPlace(system.positionOf(attractor.id, time))
                }
                localTargetBody in system.bodies -> system.positionOf(localTargetBody, time).subInPlace(system.positionOf(attractor.id, time))
                else -> craft.copy()
            }
        }
    }

    /** How far out to look at [focus] from, in metres. */
    private fun framingOf(focus: MapFocus, attractor: CelestialBody): Double = when (focus.kind) {
        FocusKind.CRAFT -> mapCraftSpan * 2.4
        FocusKind.VESSEL -> MAP_LOCAL * 2.4
        FocusKind.TARGET -> MAP_LOCAL * 2.4
        FocusKind.PLACE -> mapPlaceSpan * 2.4
        FocusKind.WORLD -> {
            val body = system.body(focus.bodyId)
            if (body.parentId == null) {
                // The star: the whole system.
                (system.bodies.values.maxOfOrNull { it.orbit?.semiMajorAxis?.takeIf { _ -> it.parentId == body.id } ?: 0.0 } ?: 1e11) * 2.6
            } else if (body.id == attractor.id) body.radius * 7.2
            else minOf(body.sphereOfInfluence, body.radius * MAP_LOOK_RADII) * 2.4
        }
    }

    /** Which way is north while looking at [focus]: its world's spin axis, the star's the system's. */
    private fun focusNorth(focus: MapFocus, attractor: CelestialBody, time: Double): Vec3 {
        val body = if (focus.kind == FocusKind.WORLD) system.body(focus.bodyId) else attractor
        if (body.parentId == null) return com.rm.apogee.core.orbit.SystemData.ECLIPTIC_NORTH.copy()
        return northOf(body, time)
    }

    private fun northOf(body: CelestialBody, time: Double): Vec3 = body.rotationAt(time).rotate(Vec3.unitY())

    /**
     * Whether [state] is falling freely, so its orbit is where it's going: off the ground and
     * water, and above the air (or there's none, or it's near orbital speed). Anything else gets a
     * course over the ground.
     */
    private fun fallingFree(attractor: CelestialBody, state: com.rm.apogee.core.world.VesselKinematics, time: Double, rocket: Boolean): Boolean {
        val position = state.position
        val fixed = attractor.toBodyFixed(position, attractor.rotationAt(time))
        if (attractor.heightAboveTerrain(position, fixed) < GROUNDED || afloat(attractor, position)) return false
        // A rocket off the ground is going up or down, and its path is what matters.
        if (rocket || attractor.atmosphere == null || attractor.altitudeOf(position) > attractor.atmosphereHeight) return true
        val over = attractor.surfaceVelocityAt(position, Vec3()).negateInPlace().addInPlace(state.velocity).length
        return over > kotlin.math.sqrt(attractor.gravitationalParameter / position.length) * NEAR_ORBITAL
    }

    /**
     * The course over the ground for the next [COURSE_SECONDS] at current speed, along a great
     * circle at ground level (or its height when flying), marked each minute. Null when hardly
     * moving.
     */
    private fun courseLine(attractor: CelestialBody, state: com.rm.apogee.core.world.VesselKinematics, time: Double): Pair<RenderLine, List<Vec3>>? {
        val position = state.position
        val up = position.normalized()
        val over = attractor.surfaceVelocityAt(position, Vec3()).negateInPlace().addInPlace(state.velocity)
        over.addScaledInPlace(up, -(over dot up))
        val speed = over.length
        if (speed < COURSE_SLOWEST) return null
        val along = over.mulInPlace(1.0 / speed)
        val rotation = attractor.rotationAt(time)
        val fixed = attractor.toBodyFixed(position, rotation)
        val flying = attractor.heightAboveTerrain(position, fixed) > GROUNDED && !afloat(attractor, position)
        val length = minOf(speed * COURSE_SECONDS, attractor.radius * COURSE_MOST)
        val sea = attractor.ocean != null
        fun at(distance: Double): Vec3 {
            val angle = distance / attractor.radius
            val d = Vec3().setTo(up).mulInPlace(kotlin.math.cos(angle)).addScaledInPlace(along, kotlin.math.sin(angle))
            val elevation = attractor.terrain?.elevation(rotation.inverseRotate(d, Vec3()))?.let { if (sea) maxOf(it, 0.0) else it } ?: 0.0
            val ground = attractor.radius + elevation
            return d.mulInPlace(if (flying) maxOf(position.length, ground) else ground)
        }
        val points = (0..COURSE_STEPS).map { at(length * it / COURSE_STEPS) }
        return RenderLine(points, COURSE_COLOR) to courseMarks(speed, length).map { at(it) }
    }

    /**
     * [line] drawn [width] wide as copies either side along the ground, since a single line is one
     * pixel and gets lost.
     */
    /** [line] as it's drawn: the renderer gives every path the same width now. */
    @Suppress("UNUSED_PARAMETER")
    private fun thick(line: RenderLine, width: Double): List<RenderLine> = listOf(line)

    /**
     * The worlds that hide paths behind them on the map: [attractor] at the centre, and every other
     * world near it, where it is at [time]. Centre x, y, z and radius, four to a world.
     */
    private fun mapOccluders(attractor: CelestialBody, time: Double): DoubleArray {
        val here = system.positionOf(attractor.id, time)
        val near = targetBodies.filter { it.id != attractor.id && (it.parentId == attractor.id || it.id == attractor.parentId) }
        val out = DoubleArray(4 * (1 + near.size))
        out[3] = attractor.radius
        near.forEachIndexed { k, b ->
            val at = system.positionOf(b.id, time).subInPlace(here)
            out[4 * k + 4] = at.x; out[4 * k + 5] = at.y; out[4 * k + 6] = at.z; out[4 * k + 7] = b.radius
        }
        return out
    }

    /**
     * The craft's path through space: the whole orbit, or if it comes down, the arc to the ground
     * and where it meets it.
     */
    private fun fallLine(attractor: CelestialBody, orbit: Orbit, time: Double): Triple<RenderLine, Vec3?, Double> {
        val highest = attractor.radius + maxOf(attractor.terrain?.maxElevation ?: 0.0, 0.0)
        if (orbit.periapsis > highest) return Triple(RenderLine(orbit.sample(192), ORBIT_COLOR), null, Double.NaN)
        val span = if (orbit.isBound) orbit.period else FALL_LONGEST
        val sea = attractor.ocean != null
        val points = ArrayList<Vec3>(FALL_STEPS + 1)
        points.add(orbit.position.copy())
        for (k in 1..FALL_STEPS) {
            val t = span * k / FALL_STEPS
            val p = orbit.propagate(t).position
            val fixed = attractor.rotationAt(time + t).inverseRotate(p.normalized(), Vec3())
            val elevation = attractor.terrain?.elevation(fixed)?.let { if (sea) maxOf(it, 0.0) else it } ?: 0.0
            if (p.length <= attractor.radius + elevation) {
                points.add(p)
                return Triple(RenderLine(points, ORBIT_COLOR), p, time + t)
            }
            points.add(p)
        }
        return Triple(RenderLine(points, ORBIT_COLOR), null, Double.NaN)
    }

    /**
     * Where [point] (around the attractor) is on a [width] x [height] screen, into [out]. False if
     * it's behind.
     */
    private fun onScreen(view: MapView, point: Vec3, width: Float, height: Float, out: FloatArray): Boolean {
        val d = view.rotation.inverseRotate(Vec3().setTo(point).subInPlace(view.camera))
        val depth = -d.z
        if (depth <= 1e-6) return false
        val f = (height / 2.0) / kotlin.math.tan(Math.toRadians(55.0) / 2.0)
        out[0] = (width / 2.0 + d.x / depth * f).toFloat()
        out[1] = (height / 2.0 - d.y / depth * f).toFloat()
        return true
    }

    private fun picker(view: MapView, width: Float, height: Float) = MapPicking(view.camera, view.rotation, width, height)

    /** The time on the visible path nearest the finger, between samples too. */
    private fun nearestOnPath(view: MapView, x: Float, y: Float, width: Float, height: Float): Pair<Double, Float>? =
        picker(view, width, height).path(x, y, view.points, view.times) { !hidden(view.camera, it, view.radius) }
            ?.let { it.time to it.distance }

    /** Double tap focuses the selected object; picking alone never changes the target. */
    fun mapDoubleTap(x: Float, y: Float, width: Float, height: Float) {
        mapTap(x, y, width, height)
        mapSelection.selected?.let { focusMapPick(it) }
    }

    /** A controller's pick: as a tap in the middle of a [width] x [height] screen. */
    fun mapPickCentre(width: Float, height: Float) {
        mapTap(width / 2f, height / 2f, width, height)
    }

    /** A finger down on the map. True if it took hold of the burn, to drag it along the path. */
    fun mapPress(x: Float, y: Float, width: Float, height: Float): Boolean {
        val view = mapView ?: return false
        val burn = view.burn ?: return false
        val at = FloatArray(2)
        if (hidden(view.camera, burn, view.radius) || !onScreen(view, burn, width, height, at)) return false
        draggingBurn = kotlin.math.hypot(at[0] - x, at[1] - y) < mapGrab
        if (draggingBurn) selectMapObject("mark:${MarkKind.BURN}:${view.bodyId}")
        return draggingBurn
    }

    /** The finger holding the burn moved, so move the burn to match on the path. */
    fun mapDrag(x: Float, y: Float, width: Float, height: Float) {
        if (!draggingBurn) return
        val view = mapView ?: return
        val (time, _) = nearestOnPath(view, x, y, width, height) ?: return
        terrainScope.launch { moveBurn(time) }
    }

    /** Let go of the burn. */
    fun mapRelease() {
        if (!draggingBurn) return
        draggingBurn = false
        terrainScope.launch { burnEdited() }
    }

    @Volatile private var mapChoices: List<MapPick> = emptyList()
    @Volatile private var selectedMapKey: String? = null
    @Volatile private var pathPick: MapPick? = null
    /** Picked without touching the map, so it stays picked out of sight. */
    @Volatile private var pickedUnseen = false
    @Volatile private var mapDensity = 1f
    private val mapGrab: Float get() = maxOf(MAP_GRAB_PIXELS, 24f * mapDensity)

    /** What can be picked: all that's in sight, or with [unseen] everything on the map. */
    private fun mapObjects(view: MapView, unseen: Boolean = false): List<MapPick> = buildList {
        add(MapPick("world:${view.bodyId}", system.body(view.bodyId).displayName, MapPickKind.WORLD, Vec3(), view.bodyId, radius = view.radius))
        for ((id, at, radius) in view.bodies) {
            if (unseen || at.distanceTo(view.pivot) <= view.reach * MAP_LABEL_REACH && !hidden(view.camera, at, view.radius))
                add(MapPick("world:$id", system.body(id).displayName, MapPickKind.WORLD, at, id, radius = radius))
        }
        for ((id, name, at) in view.places) {
            if (unseen || (view.camera - at) dot at > 0.0)
                add(MapPick("place:$id", if (name == UNFOUND_MARK) "Unexplored place" else name, MapPickKind.PLACE, at, view.bodyId, detail = id))
        }
        for (icon in view.icons) {
            val craft = client.vessel(icon.vesselId) ?: continue
            if (!unseen && hidden(view.camera, icon.at, view.radius)) continue
            add(MapPick("craft:${craft.id}", craft.name.ifBlank { "Debris" }, MapPickKind.CRAFT, icon.at, view.bodyId, craft.id))
        }
        for (mark in view.marks) {
            if (!unseen && hidden(view.camera, mark.at, view.radius)) continue
            val name = when (mark.kind) {
                MarkKind.AP -> "Apoapsis"; MarkKind.PE -> "Periapsis"; MarkKind.BURN -> "Planned burn"
                MarkKind.ENTER -> "Encounter: ${system.body(mark.bodyId).displayName}"
                MarkKind.LEAVE -> "Escape: ${system.body(mark.bodyId).displayName}"
                MarkKind.NEAR -> "Closest approach"; MarkKind.LAND -> "Landing"
                MarkKind.AIR -> "Atmosphere entry"; MarkKind.AN -> "Ascending node"; MarkKind.DN -> "Descending node"
            }
            add(MapPick("mark:${mark.kind}:${mark.bodyId}", name,
                if (mark.kind == MarkKind.BURN) MapPickKind.BURN else MapPickKind.EVENT,
                mark.at, mark.bodyId, time = mark.time, detail = mark.kind.tag,
                canPlan = view.times.isNotEmpty() && mark.time in view.times.first()..view.times.last(),
                altitude = mark.height,
                speed = if (mark.kind == MarkKind.LAND) mark.extra else Double.NaN,
                separation = if (mark.kind == MarkKind.NEAR) mark.extra else Double.NaN))
        }
    }.distinctBy { it.key }

    private fun resolvedMapPick(key: String): MapPick? {
        val view = mapView ?: return null
        if (key != "path") return mapObjects(view, pickedUnseen).firstOrNull { it.key == key }
        val pick = pathPick ?: return null
        if (pick.bodyId != view.bodyId || view.times.size < 2 || pick.time !in view.times.first()..view.times.last()) return null
        val next = view.times.indexOfFirst { it >= pick.time }.coerceAtLeast(1)
        val f = (pick.time - view.times[next - 1]) / (view.times[next] - view.times[next - 1])
        val at = view.points[next - 1].copy().addScaledInPlace(view.points[next] - view.points[next - 1], f)
        return pick.copy(at = at, altitude = at.length - view.radius,
            speed = view.speeds[next - 1] + f * (view.speeds[next] - view.speeds[next - 1]))
    }

    val mapSelection: MapSelection
        get() {
            if (!mapMode) return MapSelection()
            val view = mapView ?: return MapSelection()
            val selected = selectedMapKey?.let { resolvedMapPick(it) }
            val choices = if (selected == null) mapChoices.mapNotNull { resolvedMapPick(it.key) } else emptyList()
            if (selected == null) return MapSelection(choices)
            val future = selected.time - lastRenderTime
            val target = when (selected.kind) {
                MapPickKind.WORLD -> localTargetBody == selected.bodyId
                MapPickKind.PLACE -> localTargetBody == com.rm.apogee.core.world.Wonders.TARGET_PREFIX + selected.detail
                MapPickKind.CRAFT -> localTarget == selected.vesselId
                else -> false
            }
            val actions = buildList {
                if (selected.kind in listOf(MapPickKind.WORLD, MapPickKind.PLACE, MapPickKind.CRAFT)) add(MapAction.FOCUS)
                if ((selected.kind == MapPickKind.WORLD && selected.bodyId != view.bodyId && system.body(selected.bodyId).parentId != null) ||
                    selected.kind == MapPickKind.PLACE || (selected.kind == MapPickKind.CRAFT && selected.vesselId != client.controlledVessel))
                    add(if (target) MapAction.CLEAR_TARGET else MapAction.TARGET)
                if (selected.kind == MapPickKind.CRAFT && selected.vesselId != client.controlledVessel &&
                    client.vessel(selected.vesselId)?.let { it.owner == client.clientId && it.design.parts.singleOrNull()?.partId != World.FLAG_PART } == true) add(MapAction.FLY)
                if (selected.canPlan && future > 1.0 && selected.kind != MapPickKind.BURN)
                    add(if (burnReadout == null) MapAction.ADD_BURN else MapAction.MOVE_BURN)
                if (selected.kind == MapPickKind.BURN) { add(MapAction.EDIT_BURN); add(MapAction.DELETE_BURN) }
                val canWarp = if (selected.kind == MapPickKind.BURN) burnReadout?.canWarp == true else future > WARP_LEAD + 5.0
                if (canWarp) add(MapAction.WARP)
            }
            val distance = (selected.at.distanceTo(view.craft) - selected.radius).coerceAtLeast(0.0)
            return MapSelection(selected = selected, distance = distance, inSeconds = future, actions = actions)
        }

    fun dismissMapSelection() { selectedMapKey = null; mapChoices = emptyList(); pathPick = null; pickedUnseen = false }

    /** Puts a marker on the path to plan with: at the burn, or else the next mark. False with no path to plan on. */
    fun placeMapMarker(): Boolean {
        val view = mapView?.takeIf { mapMode && it.times.size > 1 } ?: return false
        val soonest = lastRenderTime + MARKER_AHEAD
        val marks = view.marks.filter { it.time in soonest..view.times.last() }
        val time = marks.firstOrNull { it.kind == MarkKind.BURN }?.time
            ?: marks.filter { it.kind == MarkKind.AP || it.kind == MarkKind.PE }.minOfOrNull { it.time }
            ?: (view.times.first() + (view.times.last() - view.times.first()) * 0.1)
        return markPath(view, time)
    }

    private fun markPath(view: MapView, time: Double): Boolean {
        val soonest = maxOf(view.times.first(), lastRenderTime + MARKER_AHEAD)
        if (soonest >= view.times.last()) return false
        pathPick = MapPick("path", "Orbit point", MapPickKind.PATH, Vec3(), view.bodyId, time = time.coerceIn(soonest, view.times.last()), canPlan = true)
        pickedUnseen = true
        mapChoices = emptyList()
        selectedMapKey = "path"
        return true
    }

    /** Moves the marker along the path by [share] of it, from the picked mark if it's on one of those. */
    fun slideMapMarker(share: Double) {
        val view = mapView?.takeIf { it.times.size > 1 } ?: return
        val from = selectedMapKey?.let { if (it == "path") pathPick?.time else resolvedMapPick(it)?.time }?.takeIf { it.isFinite() } ?: return
        markPath(view, from + (view.times.last() - view.times.first()) * share)
    }

    /** Picks the next thing on the map ([by] 1) or the last (-1): marks in the order they come, then craft and worlds, nearest first, then places. */
    fun stepMapSelection(by: Int) {
        val view = mapView ?: return
        val all = mapObjects(view, unseen = true).filter { it.vesselId < 0 || it.vesselId != client.controlledVessel }
        fun away(pick: MapPick) = pick.at.distanceTo(view.craft) - pick.radius
        val marks = all.filter { it.time > lastRenderTime }.sortedBy { it.time }
        val order = marks + listOf(MapPickKind.CRAFT, MapPickKind.WORLD, MapPickKind.PLACE).flatMap { kind -> all.filter { it.kind == kind }.sortedBy(::away) }
        if (order.isEmpty()) return
        val at = order.indexOfFirst { it.key == selectedMapKey }
        val next = when {
            at >= 0 -> at + by
            // From the marker, the marks either side of it.
            selectedMapKey == "path" -> marks.count { it.time <= (pathPick?.time ?: 0.0) } - (if (by < 0) 1 else 0)
            else -> if (by < 0) order.size - 1 else 0
        }
        pickedUnseen = true
        mapChoices = emptyList()
        selectedMapKey = order[next.mod(order.size)].key
    }

    fun selectMapObject(key: String) {
        if (resolvedMapPick(key) == null) return
        pickedUnseen = false
        selectedMapKey = key
        mapChoices = emptyList()
    }

    private fun focusMapPick(pick: MapPick) {
        when (pick.kind) {
            MapPickKind.WORLD -> mapFocus = MapFocus(FocusKind.WORLD, pick.bodyId)
            MapPickKind.CRAFT -> mapFocus = if (pick.vesselId == client.controlledVessel) MapFocus.CRAFT else MapFocus(FocusKind.VESSEL, id = pick.vesselId)
            MapPickKind.PLACE -> {
                mapPlace = system.body(pick.bodyId).rotationAt(lastRenderTime).inverseRotate(pick.at).normalizeInPlace()
                mapPlaceName = pick.name; mapPlaceSpan = MAP_LOCAL
                mapFocus = MapFocus(FocusKind.PLACE, pick.bodyId)
            }
            else -> Unit
        }
    }

    /** Actions are checked against the current view so stale cards cannot edit a vanished path. */
    suspend fun actOnMapSelection(action: MapAction) {
        val selection = mapSelection
        val pick = selection.selected ?: return
        if (action !in selection.actions) return
        when (action) {
            MapAction.FOCUS -> focusMapPick(pick)
            MapAction.TARGET, MapAction.CLEAR_TARGET -> when (pick.kind) {
                MapPickKind.WORLD -> setTarget(if (action == MapAction.CLEAR_TARGET) -1 else BODY_TARGET - targetBodies.indexOfFirst { it.id == pick.bodyId })
                MapPickKind.PLACE -> setPlaceTarget(pick.detail)
                MapPickKind.CRAFT -> setTarget(if (action == MapAction.CLEAR_TARGET) -1 else pick.vesselId)
                else -> Unit
            }
            MapAction.ADD_BURN -> { planBurnAt(pick.time); dismissMapSelection() }
            MapAction.MOVE_BURN -> { moveBurn(pick.time, final = true); dismissMapSelection() }
            MapAction.EDIT_BURN -> dismissMapSelection()
            MapAction.DELETE_BURN -> { deleteBurn(); dismissMapSelection() }
            MapAction.WARP -> { if (pick.kind == MapPickKind.BURN) warpToBurn() else warpTo(pick.time, pick.name); dismissMapSelection() }
            MapAction.FLY -> { flyCraft(pick.vesselId); dismissMapSelection() }
        }
    }

    /** Select markers first, then the visible orbit, then the disk of a world. */
    fun mapTap(x: Float, y: Float, width: Float, height: Float): Boolean {
        pickedUnseen = false
        val view = mapView ?: return false
        val picker = picker(view, width, height)
        val objects = mapObjects(view)
        val markers = objects.mapNotNull { pick ->
            // Large world disks are a fallback, so their centre cannot cover a nearby path.
            if (pick.kind == MapPickKind.WORLD && picker.radius(pick.at, pick.radius) > mapGrab) return@mapNotNull null
            val at = picker.project(pick.at) ?: return@mapNotNull null
            val distance = kotlin.math.hypot(at.first - x, at.second - y)
            if (distance <= mapGrab) pick to distance else null
        }.sortedBy { it.second }.map { it.first }
        val hits = if (markers.isNotEmpty()) markers else {
            val path = picker.path(x, y, view.points, view.times) { !hidden(view.camera, it, view.radius) }
            if (path != null && path.distance <= mapGrab) {
                val pick = MapPick("path", "Orbit point", MapPickKind.PATH, path.at, view.bodyId, time = path.time, canPlan = true)
                pathPick = pick
                listOf(pick)
            } else objects.filter { it.kind == MapPickKind.WORLD && picker.sphere(x, y, it.at, it.radius) }
                .sortedBy { it.at.distanceTo(view.camera) }.take(1)
        }
        selectedMapKey = hits.singleOrNull()?.key
        mapChoices = if (hits.size > 1) hits else emptyList()
        return hits.isNotEmpty()
    }

    /**
     * The window to the targeted planet from the one the craft is at (or whose moon it's at). Null
     * when the target isn't another planet.
     */
    private fun windowFor(attractor: CelestialBody, position: Vec3?, time: Double): WindowReadout? {
        val targetId = localTargetBody.takeIf { it.isNotEmpty() } ?: return null
        val target = system.bodies[targetId] ?: return null
        val star = target.parentId ?: return null
        val planet = when {
            attractor.parentId == star -> attractor
            attractor.parentId != null && system.body(attractor.parentId!!).parentId == star -> system.body(attractor.parentId!!)
            else -> return null
        }
        val parked = if (planet === attractor) position?.length ?: (attractor.radius * 1.1)
            else planet.radius * 1.2
        val w = com.rm.apogee.core.orbit.TransferWindow.between(system, planet.id, target.id, time, parked) ?: return null
        return WindowReadout(
            target.displayName, w.waitFor, Math.toDegrees(w.phase), Math.toDegrees(w.phaseNeeded),
            w.flight, w.departure, w.arrival,
        )
    }

    /** The planned body target, as the player last set it. Blank for none. */
    @Volatile var localTargetBody: String = ""
        private set

    /** Works out the path afresh from where the craft is, using the replica when it has one. */
    private fun askPlan(focus: ClientVessel, state: VesselKinematics, renderTime: Double, warping: Boolean) {
        val replica = prediction.replica?.takeIf { prediction.isReady && !warping }
        val bodyId = replica?.referenceBodyId ?: state.referenceBodyId
        val position = replica?.body?.position?.copy() ?: state.position.copy()
        val velocity = replica?.body?.linearVelocity?.copy() ?: state.velocity.copy()
        val time = if (replica != null) prediction.renderTime() ?: renderTime else client.viewTime
        val target = client.vessel(localTarget)?.latest?.takeIf { it.referenceBodyId == bodyId }
        planner.ask(
            buildScope,
            PathPlanner.Ask(
                bodyId, position, velocity, time, burnsOf(focus),
                mass = replica?.body?.mass ?: 0.0,
                dragArea = replica?.let { dragForces.dragArea(it) } ?: 0.0,
                targetBody = localTargetBody,
                targetPosition = target?.position?.copy(), targetVelocity = target?.velocity?.copy(),
            ),
        )
    }

    private val dragForces = com.rm.apogee.core.world.Forces()

    /**
     * [plan] as lines around body [aboutId], each leg in its body's colour, a moon's leg drawn
     * round the moon as it will be then. The coast stops at the planned burn; after it, the burn's
     * colour.
     */
    private fun planLines(plan: PathPlanner.Plan, aboutId: String): List<RenderLine> {
        val out = ArrayList<RenderLine>()
        val cut = plan.burn?.time ?: Double.MAX_VALUE
        fun legs(path: com.rm.apogee.core.orbit.Trajectory, until: Double, planned: Boolean) {
            for (segment in path.segments) {
                if (segment.start >= until) break
                val end = minOf(segment.end, until)
                val points = ArrayList<Vec3>(PLAN_POINTS)
                for (k in 0 until PLAN_POINTS) {
                    val t = segment.start + (end - segment.start) * k / (PLAN_POINTS - 1)
                    planner.drawnAbout(segment, segment.stateAt(t).position, aboutId, Vec3().also { points.add(it) })
                }
                val colour = if (planned) BURN_PATH_COLOR else if (segment.bodyId == aboutId) ORBIT_COLOR else MOON_PATH_COLOR
                out.add(RenderLine(points, colour))
            }
        }
        legs(plan.current, cut, planned = false)
        plan.planned?.let { legs(it, Double.MAX_VALUE, planned = true) }
        return out
    }

    /** The moons [plan] meets, where each will be then: its outline and its reach. Its marks come from [PathMarks]. */
    private fun planMoons(plan: PathPlanner.Plan, aboutId: String, lines: MutableList<RenderLine>) {
        val path = plan.planned ?: plan.current
        for (segment in path.segments.drop(1)) {
            val met = system.body(segment.bodyId)
            if (segment.bodyId != aboutId && met.parentId == aboutId) {
                val centre = system.positionOf(met.id, segment.start).subInPlace(system.positionOf(aboutId, segment.start))
                val normal = met.orbit?.angularMomentum?.normalized() ?: Vec3.unitY()
                lines.add(ring(centre, normal, met.radius, MOON_PATH_COLOR))
                lines.add(ring(centre, normal, met.sphereOfInfluence, REACH_COLOR))
            }
        }
    }

    /** A circle of [radius] around [centre], square to [normal]. */
    private fun ring(centre: Vec3, normal: Vec3, radius: Double, colour: FloatArray): RenderLine {
        val a = (if (kotlin.math.abs(normal.y) < 0.9) Vec3.unitY() else Vec3.unitX()).cross(normal).normalizeInPlace()
        val b = normal.cross(a)
        return RenderLine((0..96).map { k ->
            val angle = 2.0 * Math.PI * k / 96
            Vec3().setTo(centre).addScaledInPlace(a, radius * kotlin.math.cos(angle)).addScaledInPlace(b, radius * kotlin.math.sin(angle))
        }, colour)
    }

    /** Works out each craft's link home, for the map's signal lines. */
    private val comms = com.rm.apogee.core.world.Comms(system)

    /** What the map shows of a surveyed body's ground: ore, water, or nothing. */
    @Volatile var mapResource: com.rm.apogee.core.part.ResourceType? = com.rm.apogee.core.part.ResourceType.ORE

    /** Whether the map shows the sea's currents. */
    @Volatile var mapCurrents: Boolean = false

    /** Whether the body the flown craft is around has a sea with currents to show. */
    val currentsHere: Boolean
        get() {
            val id = client.controlledVessel ?: return false
            val body = client.vessels.firstOrNull { it.id == id }?.latest?.referenceBodyId?.let { system.bodies[it] } ?: return false
            return body.ocean != null && body.terrain != null
        }

    /** Whether the body the flown craft is around has been surveyed. */
    val surveyedHere: Boolean
        get() {
            val id = client.controlledVessel ?: return false
            val body = client.vessels.firstOrNull { it.id == id }?.latest?.referenceBodyId ?: return false
            return body in client.surveyed
        }

    /** A surveyed [attractor]'s ore or water, as dots on its ground. The richer, the brighter. */
    private fun richnessDots(attractor: CelestialBody, time: Double, lines: MutableList<RenderLine>) {
        val resource = mapResource ?: return
        if (attractor.id !in client.surveyed) return
        val points = RichnessGrid.points(attractor, resource) ?: return
        val rotation = attractor.rotationAt(time)
        val base = if (resource == com.rm.apogee.core.part.ResourceType.WATER) WATER_COLOR else ORE_COLOR
        val size = attractor.radius * DOT_FRACTION
        val lift = attractor.radius + (attractor.terrain?.maxElevation ?: 0.0)
        val d = Vec3()
        val data = points.data
        for (k in 0 until points.count) {
            d.setTo(data[4 * k].toDouble(), data[4 * k + 1].toDouble(), data[4 * k + 2].toDouble())
            val at = rotation.rotate(d, Vec3()).mulInPlace(lift)
            val r = data[4 * k + 3]
            val color = floatArrayOf(base[0], base[1], base[2], 0.25f + 0.75f * r)
            lines.add(dot(at, size, color))
        }
    }

    /**
     * [attractor]'s sea currents as arrows on the water, longer and brighter the faster. Only on
     * the side facing [camera], since lines aren't hidden by the globe.
     */
    private fun currentArrows(attractor: CelestialBody, time: Double, camera: Vec3, lines: MutableList<RenderLine>) {
        val points = CurrentGrid.points(attractor, null, client.weather?.seed ?: 0) ?: return
        val rotation = attractor.rotationAt(time)
        val gap = attractor.radius * Math.toRadians(CurrentGrid.STEP)
        val lift = attractor.radius * CURRENT_LIFT
        val data = points.data
        val d = Vec3(); val v = Vec3(); val side = Vec3()
        for (k in 0 until points.count) {
            d.setTo(data[6 * k].toDouble(), data[6 * k + 1].toDouble(), data[6 * k + 2].toDouble())
            v.setTo(data[6 * k + 3].toDouble(), data[6 * k + 4].toDouble(), data[6 * k + 5].toDouble())
            val speed = v.length
            rotation.rotate(d, d)
            if ((camera dot d) < attractor.radius) continue
            val fast = (speed / CURRENT_FAST).coerceAtMost(1.0)
            val length = gap * CURRENT_ARROW * (0.4 + 0.6 * fast)
            rotation.rotate(v, v).normalizeInPlace()
            val tail = Vec3().setTo(d).mulInPlace(lift).addScaledInPlace(v, -length / 2)
            val head = Vec3().setTo(tail).addScaledInPlace(v, length)
            side.setTo(d).crossInPlace(v)
            val colour = floatArrayOf(CURRENT_COLOR[0], CURRENT_COLOR[1], CURRENT_COLOR[2], (0.35 + 0.65 * fast).toFloat())
            val barb = length * 0.3
            lines.add(RenderLine(listOf(tail, head, head.copy().addScaledInPlace(v, -barb).addScaledInPlace(side, barb * 0.6)), colour))
            lines.add(RenderLine(listOf(head, head.copy().addScaledInPlace(v, -barb).addScaledInPlace(side, -barb * 0.6)), colour))
        }
    }

    /** A small diamond at [at], face-on to the planet. */
    private fun dot(at: Vec3, size: Double, color: FloatArray): RenderLine {
        val radial = at.normalized()
        val a = (if (kotlin.math.abs(radial.y) < 0.9) Vec3.unitY() else Vec3.unitX()).cross(radial).normalizeInPlace()
        val b = radial.cross(a).normalizeInPlace()
        return RenderLine(listOf(at + a * size, at + b * size, at - a * size, at - b * size, at + a * size), color)
    }

    /**
     * The ground stations, and a probe's link home from [craft] through its relays to the station
     * it reaches, in [attractor]'s frame.
     */
    private fun signalLines(focusId: Long, craft: Vec3, attractor: CelestialBody, time: Double, reach: Double, lines: MutableList<RenderLine>, icons: MutableList<MapIcon>) {
        val here = system.positionOf(attractor.id, time)
        for (station in comms.stationPositions(time)) icons += MapIcon(IconKind.STATION, station.subInPlace(here), STATION_COLOR)
        val systems = client.systems?.takeIf { it.vessel == focusId && it.needsSignal } ?: return
        if (systems.signal == com.rm.apogee.core.world.Signal.NONE) return
        val path = ArrayList<Vec3>()
        path.add(craft.copy())
        for (id in systems.relays) {
            val relay = client.vessels.firstOrNull { it.id == id }?.latest ?: return
            val body = system.bodies[relay.referenceBodyId] ?: return
            path.add(system.positionOf(body.id, time).subInPlace(here).addInPlace(relay.position))
        }
        val last = path.last().copy().addInPlace(here)
        val station = comms.stationInSight(last, time) ?: return
        path.add(station.subInPlace(here))
        lines.add(RenderLine(path, SIGNAL_COLOR))
    }

    /**
     * Other craft round [attractor] as small icons, and the target's orbit too, so a meeting can be
     * planned by eye.
     */
    private fun otherCraft(focusId: Long, attractor: CelestialBody, time: Double, lines: MutableList<RenderLine>, icons: MutableList<MapIcon>) {
        var shown = 0
        for (other in client.vessels) {
            if (other.id == focusId || other.anchored) continue
            if (other.design.parts.singleOrNull()?.partId == World.FLAG_PART) continue
            val seen = other.latest ?: continue
            if (seen.referenceBodyId != attractor.id) continue
            val target = other.id == localTarget
            if (!target && ++shown > MAP_OTHER_CRAFT) continue
            // Another player's in their colour, with their name, and how far off in time if they're
            // in a different one from this player.
            val theirs = theirs(other)
            val apart = seen.lead - client.viewLead
            val whenTag = if (kotlin.math.abs(apart) < MAP_TIME_APART) "" else (if (apart > 0) " +" else " -") + com.rm.apogee.core.world.WarpWords.span(kotlin.math.abs(apart))
            icons += MapIcon(
                if (target) IconKind.TARGET else IconKind.OTHER, seen.position.copy(),
                if (target) NEAR_COLOR else if (theirs) ownerColour(other) else OTHER_CRAFT_COLOR,
                heading = seen.velocity.copy(), label = if (theirs) other.ownerName + whenTag else whenTag.trim(), vesselId = other.id,
            )
            if (target) {
                val orbit = Orbit(seen.position.copy(), seen.velocity.copy(), attractor.gravitationalParameter, time)
                if (orbit.isBound && orbit.periapsis > attractor.radius) lines.add(RenderLine(orbit.sample(160), TARGET_ORBIT_COLOR))
            }
        }
    }

    /**
     * Zoomed out past the world's own neighbourhood, the planets' orbits round the star, faint, and
     * the star itself.
     */
    private fun systemOrbits(attractor: CelestialBody, time: Double, pivot: Vec3, reach: Double, lines: MutableList<RenderLine>, icons: MutableList<MapIcon>) {
        val star = system.bodies.values.firstOrNull { it.parentId == null } ?: return
        val here = system.positionOf(attractor.id, time)
        val starAt = system.positionOf(star.id, time).subInPlace(here)
        if (starAt.distanceTo(pivot) < reach * MAP_LABEL_REACH) icons += MapIcon(IconKind.STAR, starAt, STAR_COLOR)
        if (reach < MAP_SYSTEM_REACH) return
        for (planet in system.childrenOf(star.id)) {
            val orbit = planet.orbit ?: continue
            lines.add(RenderLine(orbit.sample(200).map { it.addInPlace(starAt) }, PLANET_ORBIT_COLOR))
        }
    }

    private fun moonLines(attractor: CelestialBody, time: Double, lines: MutableList<RenderLine>) {
        for (moon in system.childrenOf(attractor.id)) {
            val orbit = moon.orbit ?: continue
            lines.add(RenderLine(orbit.sample(160), MOON_ORBIT_COLOR))
            lines.add(ring(orbit.stateAt(time).position, orbit.angularMomentum.normalized(), moon.sphereOfInfluence, REACH_COLOR))
        }
    }

    /** Each dusty world's own weather, for how much a world-wide storm hides it from afar; null where it can't. */
    private val farDustWeather = HashMap<String, com.rm.apogee.core.weather.Weather?>()
    private var farDustConfig: com.rm.apogee.core.weather.WeatherConfig? = null

    /** How much of far [body] a world-wide dust storm hides at [time], 0..1. Hashes only. */
    private fun farDust(body: CelestialBody, time: Double): Float {
        val config = client.weather ?: return 0f
        if (config != farDustConfig) { farDustWeather.clear(); farDustConfig = config }
        val w = farDustWeather.getOrPut(body.id) {
            val climate = com.rm.apogee.core.weather.Climate.of(body.id)
            if (config.intensity.rare <= 0.0 || climate == null || climate.stormCloud != com.rm.apogee.core.weather.CloudType.DUST) null
            else com.rm.apogee.core.weather.Weather(body, config)
        } ?: return 0f
        return (0.85 * w.worldDustShare(time)).toFloat()
    }

    /**
     * The other worlds seen from around [attractor], in the sky and on the map, drawn where they
     * really are in the far pass, where the globe hides what's behind it.
     */
    private fun appendBodies(farItems: MutableList<RenderItem>, attractor: CelestialBody, time: Double, camera: Vec3) {
        val here = system.positionOf(attractor.id, time)
        // This world: a giant's rings, and the veil that hides a clouded world's ground from above.
        val turned = attractor.rotationAt(time)
        com.rm.apogee.render.GiantLook.rings(attractor, Vec3(), turned, { RenderItem.partKey(BODY_KEY - 1, 0, it) }, farItems)
        com.rm.apogee.core.weather.Climate.of(attractor.id)?.takeIf { it.veil > 0.0 }?.let { climate ->
            if (attractor.altitudeOf(camera) > climate.veil) {
                val tint = com.rm.apogee.render.SkyColours.of(attractor.id).cloud
                farItems.add(
                    RenderItem(
                        shape = com.rm.apogee.core.part.MeshSpec.Sphere(attractor.radius + climate.veil),
                        position = Vec3(), rotation = turned,
                        color = floatArrayOf(tint[0] * 0.92f, tint[1] * 0.92f, tint[2] * 0.92f, 1f),
                        key = RenderItem.partKey(BODY_KEY - 2, 0, 0), sky = true,
                    )
                )
            }
        }
        farGlobes.clear()
        for ((k, body) in system.bodies.values.withIndex()) {
            if (body.id == attractor.id || body.parentId == null) continue
            val at = system.positionOf(body.id, time).subInPlace(here)
            com.rm.apogee.render.GiantLook.rings(body, at, body.rotationAt(time), { RenderItem.partKey(BODY_KEY, k, 1 + it) }, farItems)
            // Big enough in the sky to be more than a dot: drawn as itself once its globe is built.
            if (body.radius / at.distanceTo(camera).coerceAtLeast(1.0) > FAR_GLOBE_FROM) {
                globeOf(body)?.let { globe ->
                    farGlobes.add(
                        com.rm.apogee.render.FarGlobe(
                            body.id, at, body.rotationAt(time), body.radius, body.atmosphere != null, globe,
                            rim = com.rm.apogee.render.SkyColours.of(body.id).rim,
                            dust = farDust(body, time),
                        ),
                    )
                    continue
                }
            }
            farItems.add(
                RenderItem(
                    shape = com.rm.apogee.core.part.MeshSpec.Sphere(body.radius),
                    position = system.positionOf(body.id, time).subInPlace(here),
                    rotation = body.rotationAt(time),
                    color = BODY_COLOURS[body.id] ?: BODY_COLOUR,
                    key = RenderItem.partKey(BODY_KEY, k, 0),
                    sky = true,
                )
            )
        }
    }

    private val panels = ArrayList<ShroudPanel>()

    /** Parts whose shed shell has already split, by craft and part, so it only happens once. */
    private val shedShells = HashSet<Long>()

    /**
     * When this session started drawing, in ns. A stage dropped before then is already in pieces,
     * so its shell doesn't split again on load.
     */
    private val shellsSince = System.nanoTime()

    /**
     * Splits the shell [shroud] that part [index] of craft [vesselId] shed into [SHROUD_PIECES]
     * curved panels, where it stood at [position] turned [rotation], thrown out from the stage's
     * [velocity].
     */
    private fun shedShroud(
        vesselId: Long, index: Int, def: com.rm.apogee.core.part.PartDef, shroud: com.rm.apogee.core.craft.Shroud,
        position: Vec3, rotation: Quat, velocity: Vec3, attractor: CelestialBody, referenceKey: Long,
    ) {
        if (!shedShells.add(vesselId * 4_096L + index)) return
        if (System.nanoTime() - shellsSince < SHELLS_SETTLE_NANOS) return
        val node = def.attachNodes.firstOrNull { it.id == shroud.node } ?: def.attachNodes.firstOrNull { it.direction.y > 0.5 } ?: return
        if (node.size <= 0) return
        val bottom = com.rm.apogee.core.craft.Shrouds.nodeRadius(node.size) + 0.012
        val top = shroud.radius
        // A shell with some thickness, so it shows from inside as it turns over.
        val profile = listOf(
            listOf(bottom, 0.0), listOf(top, shroud.height), listOf(top - SHROUD_THICKNESS, shroud.height),
            listOf(bottom - SHROUD_THICKNESS, 0.0), listOf(bottom, 0.0),
        )
        val frame = rotation * com.rm.apogee.core.math.quatFromTo(Vec3.unitY(), node.direction)
        val origin = rotation.rotate(node.position.copy()).addInPlace(position)
        val up = frame.rotate(Vec3.unitY())
        val sweep = 360.0 / SHROUD_PIECES
        for (k in 0 until SHROUD_PIECES) {
            val from = k * sweep
            val middle = Math.toRadians(from + sweep / 2)
            val outLocal = Vec3(kotlin.math.cos(middle), 0.0, kotlin.math.sin(middle))
            val out = frame.rotate(outLocal)
            val jitter = com.rm.apogee.core.terrain.Noise.hash(vesselId.toInt(), index, k, 0)
            val foot = Vec3().setTo(outLocal).mulInPlace(bottom)
            panels.add(
                ShroudPanel(
                    shape = com.rm.apogee.core.part.ModelSpec.Lathe(profile, segments = 6, sweep = sweep, from = from),
                    bodyId = attractor.id,
                    pivot = frame.rotate(foot.copy()).addInPlace(origin),
                    velocity = Vec3().setTo(velocity).addScaledInPlace(out, SHROUD_THROW * (0.7 + 0.6 * jitter)).addScaledInPlace(up, 1.0),
                    start = frame.copy(),
                    // Toppling outward: about the tangent at its foot.
                    axis = frame.rotate(Vec3(-kotlin.math.sin(middle), 0.0, kotlin.math.cos(middle))),
                    rate = SHROUD_TUMBLE * (0.6 + 0.8 * jitter),
                    foot = foot,
                    key = RenderItem.effectKey(-5_000L - vesselId * 64L - index, k),
                    referenceKey = referenceKey,
                ),
            )
        }
    }

    /** The falling shell pieces, moved on a frame and drawn, until they've gone. */
    private fun appendPanels(items: MutableList<RenderItem>, attractor: CelestialBody) {
        if (panels.isEmpty()) return
        val dt = animationDt
        val colour = com.rm.apogee.render.PartModels.colour(com.rm.apogee.core.part.Tint.STACK, floatArrayOf(1f, 1f, 1f, 1f))
        val iterator = panels.iterator()
        while (iterator.hasNext()) {
            val panel = iterator.next()
            if (panel.bodyId != attractor.id) { iterator.remove(); continue }
            val item = panel.advance(dt, attractor.surfaceGravity, colour)
            if (panel.age > SHROUD_FALL_SECONDS) { iterator.remove(); continue }
            items.add(item)
        }
    }

    /**
     * The other worlds' globes, each built once in the background the first time it's big enough in
     * the sky, then kept. A world under a cloud veil has none.
     */
    private val farGlobeCache = HashMap<String, com.rm.apogee.render.PlanetMesh.Data>()
    private val farGlobesBuilding = HashSet<String>()
    private val farGlobes = ArrayList<com.rm.apogee.render.FarGlobe>()

    private fun globeOf(body: CelestialBody): com.rm.apogee.render.PlanetMesh.Data? {
        if ((com.rm.apogee.core.weather.Climate.of(body.id)?.veil ?: 0.0) > 0.0) return null
        synchronized(farGlobeCache) {
            farGlobeCache[body.id]?.let { return it }
            if (!farGlobesBuilding.add(body.id)) return null
        }
        buildScope.launch(FAR_GLOBES) {
            val rings = if (com.rm.apogee.render.GiantLook.isGiant(body.id)) FAR_GIANT_RINGS else FAR_GLOBE_RINGS
            val slices = sliceQueue()
            val globe = if (slices == null) com.rm.apogee.render.PlanetMesh.buildGlobe(body.terrain, body.radius, rings, body.id, blend = true)
                else com.rm.apogee.render.PlanetMesh.buildGlobeInSlices(body.terrain, body.radius, rings, body.id, blend = true) { slices.pauseIfDue() }
            synchronized(farGlobeCache) {
                farGlobeCache[body.id] = globe
                farGlobesBuilding.remove(body.id)
            }
        }
        return null
    }

    /**
     * A small diamond around a point, for apsis and craft markers, sized as a fraction of the view
     * so it stays the same size on screen.
     */
    private fun marker(at: Vec3, viewScale: Double, color: FloatArray): RenderLine {
        val size = viewScale * MARKER_FRACTION
        // Any two axes square to the radius put the diamond face-on to the planet.
        val radial = at.normalized()
        val a = (if (kotlin.math.abs(radial.y) < 0.9) Vec3.unitY() else Vec3.unitX())
            .cross(radial).normalizeInPlace()
        val b = radial.cross(a).normalizeInPlace()
        return RenderLine(
            listOf(
                at + a * size,
                at + b * size,
                at - a * size,
                at - b * size,
                at + a * size,
            ),
            color,
        )
    }

    /**
     * Steps the local replica and reconciles it with the newest snapshot.
     *
     * @return where the controlled craft should be drawn.
     */
    /** The flown craft's lead when last predicted, to tell when it jumps. */
    private var lastViewLead = 0.0

    private fun updatePrediction(focus: ClientVessel, latest: VesselKinematics): Vec3 {
        val now = System.nanoTime()
        val snapshot = client.latestSnapshot
        // The craft's state and the time it describes, read as one. The client takes a new
        // snapshot's time before the craft's state, so one landing mid-frame would pair this state
        // with the next time: on the pad, 50 ms of the planet's turn, metres along the ground.
        val observed = focus.observed
        val state = observed?.kinematics ?: latest
        val stateTime = observed?.time ?: client.viewTime
        // How old the server's word is when we act on it, against the server's clock as followed
        // over many snapshots. One snapshot's jitter is metres at orbital speed.
        if (snapshot != null && snapshot.tick != clockSampledTick) {
            clockSampledTick = snapshot.tick
            serverClock.sample(client.viewTime, client.latestSnapshotNanos / 1e9)
        }
        val present = serverClock.now(now / 1e9)
        val age = present?.let { (it - (if (snapshot != null) stateTime else it)).coerceIn(0.0, MAX_SNAPSHOT_AGE) }
            ?: ((now - client.latestSnapshotNanos) / 1e9)
        // Rebuilt (staging, a part lost), so the replica starts again from the server. Where the
        // craft was drawn is carried over and eased away. Measured at the design's origin, not the
        // centre of mass, which jumps when a stage drops; eased, the pod was drawn inside the
        // stage it left and slid up out of it.
        val carryFrom = if (prediction.needsAdopting(focus.design) && prediction.isReady && lastAdvanceNanos != 0L)
            predictedPosition.copy().addScaledInPlace(prediction.velocity() ?: Vec3(), (now - lastAdvanceNanos) / 1e9)
                .subInPlace(predictedRotation.rotate(prediction.replica?.centerOfMass() ?: Vec3()))
        else null
        // In or out of a warp bubble the craft's clock jumps, so the replica starts again from it.
        val lead = observed?.kinematics?.lead ?: client.viewLead
        if (client.viewWarp == 1.0 && kotlin.math.abs(lead - lastViewLead) > 1.0) prediction.reset()
        lastViewLead = lead
        if (prediction.needsAdopting(focus.design)) {
            // On the server's clock. See ClientPrediction.adopt.
            prediction.adopt(focus.design, state, stateTime, client.weather)
            pushControlsToPrediction()
            lastReconciled = null
        }

        repeat(pendingLocalStages.getAndSet(0)) { prediction.stage() }

        // Move on first, then reconcile, so both measure to the same moment. Step by the server's
        // clock as followed, the present every other craft is drawn at; the local clock drifts a
        // metre of shake at orbital speed.
        if (lastAdvanceNanos != 0L) {
            val elapsed = if (present != null && !lastPresent.isNaN()) (present - lastPresent).coerceAtLeast(0.0)
                else (now - lastAdvanceNanos) / 1e9
            val t0 = System.nanoTime()
            val b0 = allocNow()
            prediction.advance(elapsed)
            addBuildTime(19, System.nanoTime() - t0, allocNow() - b0)
        }
        lastAdvanceNanos = now
        lastPresent = present ?: Double.NaN

        if (snapshot != null && observed !== lastReconciled) {
            lastReconciled = observed
            val t0 = System.nanoTime()
            val b0 = allocNow()
            prediction.reconcile(state, age, stateTime, neighboursOf(focus, state, stateTime), anchored = focus.anchored)
            addBuildTime(20, System.nanoTime() - t0, allocNow() - b0)
        }
        prediction.sync(focus.currentStage, focus.activatedParts, focus.fuel)
        client.systems?.takeIf { it.vessel == focus.id }?.let { prediction.syncSystems(it) }
        syncPlan(focus)
        refreshStageCards()

        prediction.renderPosition(predictedPosition, state.referenceBodyId)
        if (carryFrom != null && prediction.isReady) {
            val turned = prediction.renderRotation(Quat()) ?: predictedRotation
            val origin = predictedPosition.copy().subInPlace(turned.rotate(prediction.replica?.centerOfMass() ?: Vec3()))
            prediction.carryOffset(carryFrom.subInPlace(origin))
            prediction.renderPosition(predictedPosition, state.referenceBodyId)
        }
        prediction.renderRotation(predictedRotation)
        return if (prediction.isReady) predictedPosition else state.position
    }

    /**
     * Each craft's moving parts, kept between frames: the pose being eased toward the latest
     * received, and each wheel's and propeller's turn so far.
     */
    private class VesselAnimation {
        val target = VesselPose.Values()
        val shown = VesselPose.Values()
        var spin = DoubleArray(0)
        /** How fast each fuel rotor turns for the ash it breathes, eased, by part: 1 in clean air and for anything else. */
        var ashSpin = DoubleArray(0)
        var initialised = false
        /** Its parts' definitions, looked up once for [defsFor] rather than every frame. */
        var defsFor: com.rm.apogee.core.craft.CraftDesign? = null
        var defs: List<com.rm.apogee.core.part.PartDef?> = emptyList()
        /** The pose [target] was last decoded from. Snapshots come a third as often as frames. */
        var decodedFrom: ByteArray? = null
    }

    private val animations = HashMap<Long, VesselAnimation>()

    private val scratchBurn = Vec3()

    /** Parts each craft has lost, as the events said, for the HUD. */
    private val lostParts = HashMap<Long, Int>()
    /** The most parts each craft has had, since launch. */
    private val peakParts = HashMap<Long, Int>()
    /**
     * Each craft's parts when last seen, plus those it had lost before: what a total loss loses.
     */
    private val lastParts = HashMap<Long, Int>()

    /** The first hard blow each craft took, for the crash report. */
    private val firstBlow = HashMap<Long, ServerMessage.PartEvent>()
    /** What finished each part off, most recent last. */
    private val lastCause = HashMap<Long, String>()

    /** The craft the camera last framed, and how many parts it had. */
    private var framedFor = -1L
    private var framedParts = 0

    /**
     * Lifts a camera that has swung into the ground back clear and turns it to the craft. Water
     * doesn't stop it, so you can look under a boat or follow a submarine.
     */
    private fun keepCameraAboveGround(attractor: com.rm.apogee.core.orbit.CelestialBody, focus: Vec3, time: Double) {
        val terrain = attractor.terrain ?: return
        val rotation = attractor.rotationAt(time)
        attractor.toBodyFixed(cameraPosition, rotation, scratchCameraClear)
        // The solid ground, sea floor included.
        var above = cameraPosition.length - terrain.solidRadius(scratchCameraClear.normalizeInPlace())
        var clearance = CAMERA_CLEARANCE
        // Also out of the sea while the flown craft is at its surface (a boat, a swimmer), or the
        // camera goes under the next crest. Under water it goes where the craft goes.
        attractor.ocean?.let { ocean ->
            attractor.toBodyFixed(focus, rotation, scratchFocusClear)
            val focusDepth = attractor.radius + ocean.surfaceHeight(scratchFocusClear, time) - focus.length
            if (focusDepth < CAMERA_SEA_FOCUS) {
                val overSea = cameraPosition.length - attractor.radius - ocean.surfaceHeight(scratchCameraClear, time)
                if (overSea - CAMERA_SEA_CLEARANCE < above - clearance) { above = overSea; clearance = CAMERA_SEA_CLEARANCE }
            }
        }
        if (above >= clearance) return
        val r = cameraPosition.length
        cameraPosition.mulInPlace((r + clearance - above) / r)
        scratchCameraClear.setTo(focus).subInPlace(cameraPosition)
        com.rm.apogee.core.math.quatLookAt(scratchCameraClear, cameraPosition.normalized(), cameraRotation)
    }

    private val scratchFocusClear = Vec3()

    private val scratchCameraClear = Vec3()

    private val scratchCarryTurn = Quat.identity()

    /** The flown rotor's tilt, from upright to its disc, and its hub, for the part being laid out. */
    private var bladeTilt: Quat? = null
    private val bladeHub = Vec3()
    private val scratchStill = Vec3()

    /**
     * Whether [state] is at rest on its world's ground. One asleep on the sea still rides the waves
     * and is sent every snapshot.
     */
    private fun stillOnGround(state: com.rm.apogee.core.world.VesselKinematics, body: com.rm.apogee.core.orbit.CelestialBody): Boolean =
        body.surfaceVelocityAt(state.position, scratchStill).distanceTo(state.velocity) < STILL_SPEED


    /**
     * A craft's attitude at [time], turned on from its snapshot by its spin, so a tumbling stage
     * turns smoothly between snapshots.
     */
    private fun spunOn(observed: ClientVessel.Observation, time: Double): Quat {
        val state = observed.kinematics
        // Asleep, it turns with its world from whenever it was last heard of.
        if (state.asleep) {
            val body = system.bodies[state.referenceBodyId]
            if (body != null && stillOnGround(state, body)) {
                val then = body.rotationAt(observed.time)
                return body.rotationAt(time) * then.conjugate() * state.rotation
            }
        }
        val carry = (time - observed.time).coerceIn(-MAX_EXTRAPOLATION_SECONDS, MAX_EXTRAPOLATION_SECONDS)
        val w = state.angularVelocity
        val rate = w.length
        if (rate < 1e-6 || carry == 0.0) return state.rotation.copy()
        return Quat.fromAxisAngle(w.copy().mulInPlace(1.0 / rate), rate * carry) * state.rotation
    }

    /** Where each other craft was drawn last frame, and the easing still owed. */
    private class Drawn(val position: Vec3, val rotation: Quat, var observedAt: Double, var nanos: Long) {
        val offset = Vec3()
        var renderTime = 0.0
        val turn = Quat.identity()
        /** Until when (nanos) it's easing in from a dropped piece, more slowly and from further. */
        var handedUntil = 0L
    }
    private val drawn = HashMap<Long, Drawn>()

    /** A piece the replica let go of, as it was last drawn. */
    private class DroppedPiece(val partId: String, val at: Vec3, val rotation: Quat) { var taken = false }

    /** The replica's dropped pieces as last drawn, and when. */
    private val dropped = ArrayList<DroppedPiece>()
    private var droppedNanos = 0L

    /**
     * The dropped piece a craft new from the server is: the same part, the nearest to [position],
     * within [HANDOVER_REACH], drawn in the last [HANDOVER_NANOS]. Each is taken once.
     */
    private fun handedOver(partId: String?, position: Vec3, now: Long): DroppedPiece? {
        if (partId == null || dropped.isEmpty() || now - droppedNanos > HANDOVER_NANOS) return null
        val piece = dropped.filter { !it.taken && it.partId == partId && it.at.distanceTo(position) < HANDOVER_REACH }
            .minByOrNull { it.at.distanceTo(position) } ?: return null
        piece.taken = true
        return piece
    }

    /**
     * Eases [position] and [rotation] (from the newest snapshot) out of any jump since last frame.
     * The difference decays over a tenth of a second. A big one is a real jump and isn't smoothed.
     */
    private fun smoothed(id: Long, observedAt: Double, renderTime: Double, position: Vec3, rotation: Quat, velocity: Vec3, partId: String? = null) {
        val now = System.nanoTime()
        val last = drawn[id]
        if (last == null) {
            val fresh = Drawn(position.copy(), rotation.copy(), observedAt, now).also { it.renderTime = renderTime }
            drawn[id] = fresh
            // Just let go of and drawn from the replica until now: carried on from where it was
            // drawn, and eased to where the server has it, so it doesn't jump at the hand-over.
            val piece = handedOver(partId, position, now)
            if (piece != null) {
                fresh.handedUntil = now + HANDOVER_NANOS
                fresh.offset.setTo(piece.at).subInPlace(position)
                fresh.turn.setTo(piece.rotation * rotation.conjugate())
                position.setTo(piece.at)
                rotation.setTo(piece.rotation)
                fresh.position.setTo(position); fresh.rotation.setTo(rotation)
            }
            return
        }
        val dt = ((now - last.nanos) / 1e9).coerceIn(0.0, 0.1)
        if (observedAt != last.observedAt) {
            // Where it would have been, carried by the frame's clock (what the ground moved by).
            // The wall clock drifts tens of ms from it, which looks like a jump.
            val step = (renderTime - last.renderTime).coerceIn(-0.5, 0.5)
            val expected = last.position.copy().addScaledInPlace(velocity, step)
            val jump = expected.subInPlace(position)
            val limit = if (now < last.handedUntil) HANDOVER_REACH else SMOOTH_LIMIT
            if (jump.length < limit) last.offset.setTo(jump) else last.offset.setZero()
            last.turn.setTo(last.rotation * rotation.conjugate())
            last.observedAt = observedAt
        }
        val keep = kotlin.math.exp(-dt / (if (now < last.handedUntil) HANDOVER_EASE else SMOOTH_SECONDS))
        last.offset.mulInPlace(keep)
        Quat.slerp(Quat.identity(), last.turn, keep, last.turn)
        position.addInPlace(last.offset)
        rotation.setTo(last.turn * rotation).normalizeInPlace()
        last.position.setTo(position)
        last.rotation.setTo(rotation)
        last.nanos = now
        last.renderTime = renderTime
    }

    // --- sound ------------------------------------------------------------------

    /** What can be heard, rebuilt each frame, with as many voices as the device's tier allows. */
    private val sound by lazy {
        SoundScene(
            when (terrainQuality) {
                QualityTier.LOW -> 16
                QualityTier.HIGH -> 48
                else -> 32
            },
        )
    }

    /** Each craft making a sound this frame. */
    private val soundCrafts = LinkedHashMap<Long, SoundScene.Craft>()

    /** How close the camera is to breaking waves, 0..1, eased, and checked four times a second. */
    private var shore = 0.0
    private var shoreTarget = 0.0
    private var shoreLookedNanos = 0L
    private var shoreEasedNanos = 0L

    /**
     * How near [camera] (body-fixed) is to the Cape's [place] (body-fixed unit direction) to hear
     * it: 1 within [CAPE_HEARD_FULL] m and low, 0 by [CAPE_HEARD_UNTIL] or high above. Terra only.
     */
    private fun nearCape(attractor: CelestialBody, camera: Vec3, place: Vec3): Double {
        if (attractor.id != com.rm.apogee.core.orbit.SolarSystem.HOMEWORLD_ID) return 0.0
        val height = camera.length - attractor.radius - (attractor.terrain?.elevation(place) ?: 0.0)
        val across = camera.length * kotlin.math.acos((scratchCape.setTo(camera).normalizeInPlace() dot place).coerceIn(-1.0, 1.0))
        val away = kotlin.math.sqrt(across * across + height.coerceAtLeast(0.0) * height.coerceAtLeast(0.0))
        return 1.0 - smoothstepD(CAPE_HEARD_FULL, CAPE_HEARD_UNTIL, away)
    }

    /** Each body's paving, once it's built (empty for one with none). See [Paving]. */
    private val pavings = com.rm.apogee.core.concurrentMapOf<String, com.rm.apogee.render.Paving.Built>()
    private val pavingAsked = com.rm.apogee.core.concurrentSetOf<String>()

    /**
     * The Cape's paving on the turning ground at [time], when the camera is near enough. Built once
     * off the frame thread.
     */
    private fun appendPaving(items: MutableList<RenderItem>, attractor: CelestialBody, time: Double, camera: Vec3) {
        val field = attractor.terrain as? com.rm.apogee.core.terrain.TerrainField ?: return
        val built = pavings[attractor.id]
        if (built == null) {
            if (pavingAsked.add(attractor.id)) buildScope.launch(BUILDERS) {
                pavings[attractor.id] = com.rm.apogee.render.Paving.build(field)
                    ?: com.rm.apogee.render.Paving.Built(Vec3(), emptyList())
            }
            return
        }
        if (built.pieces.isEmpty()) return
        val rotation = attractor.rotationAt(time)
        val position = rotation.rotate(built.origin)
        if (position.distanceTo(camera) > PAVING_SEEN) return
        for ((k, piece) in built.pieces.withIndex()) {
            items.add(
                RenderItem(
                    shape = piece.shape,
                    position = position.copy(),
                    rotation = rotation.copy(),
                    color = piece.colour,
                    key = RenderItem.partKey(PAVING_KEY, k, 0),
                    decal = piece.shape.order,
                )
            )
        }
    }

    /**
     * The runway's approach lights, body-fixed: four beside each end where the glide slope lands,
     * on the left coming in, lowest setting outermost. Empty away from Terra.
     */
    private val approachLights: List<Pair<Vec3, Double>> by lazy {
        val terra = system.body("terra")
        val field = terra.terrain ?: return@lazy emptyList()
        val out = ArrayList<Pair<Vec3, Double>>()
        for (sense in doubleArrayOf(1.0, -1.0)) {
            val threshold = if (sense > 0) com.rm.apogee.core.terrain.TerrainField.RUNWAY_WEST else com.rm.apogee.core.terrain.TerrainField.RUNWAY_EAST
            val east = threshold + sense * com.rm.apogee.core.world.Approach.AIM
            // Landing east, the left is north. Landing west, it's south.
            for ((k, setAt) in com.rm.apogee.core.world.Approach.LIGHTS.withIndex()) {
                val out3 = com.rm.apogee.core.terrain.TerrainField.RUNWAY_HALF_WIDTH + PAPI_CLEAR + (com.rm.apogee.core.world.Approach.LIGHTS.size - 1 - k) * PAPI_SPACING
                val direction = com.rm.apogee.core.orbit.SolarSystem.capeDirection(east, com.rm.apogee.core.terrain.TerrainField.RUNWAY_NORTH + sense * out3)
                out += direction.copy().mulInPlace(terra.radius + field.elevation(direction) + PAPI_HEIGHT) to setAt
            }
        }
        out
    }

    /**
     * The approach lights, white or red by the angle they're seen from the camera, as a pilot sees
     * them. Drawn bigger far off, like a light's glare.
     */
    private fun appendApproachLights(items: MutableList<RenderItem>, attractor: CelestialBody, time: Double, camera: Vec3) {
        if (attractor.id != "terra" || mapMode) return
        val rotation = attractor.rotationAt(time)
        for ((k, light) in approachLights.withIndex()) {
            val (at, setAt) = light
            val position = rotation.rotate(at)
            val seen = Vec3().setTo(camera).subInPlace(position)
            val distance = seen.length
            if (distance > com.rm.apogee.core.world.Approach.REACH || distance < 1.0) continue
            val up = position.normalized()
            val angle = Math.toDegrees(kotlin.math.asin(((seen dot up) / distance).coerceIn(-1.0, 1.0)))
            val white = com.rm.apogee.core.world.Approach.white(angle, setAt)
            val size = (distance * PAPI_GLARE).coerceAtLeast(1.0)
            items.add(
                RenderItem(
                    shape = PAPI_LIGHT, position = position, rotation = Quat(),
                    color = if (white) PAPI_WHITE else PAPI_RED,
                    scale = Vec3(size, size, size), ambient = 1.2f, wrap = false,
                    key = RenderItem.partKey(PAPI_KEY, k, 0),
                ),
            )
        }
    }

    private val scratchCape = Vec3()
    private val scratchEar = Vec3()

    /**
     * Surf: loud where land and sea meet within a couple of hundred metres of the camera, low down;
     * nothing over open water, inland or high up. Checks a ring of points below the camera.
     */
    private fun shoreNear(attractor: CelestialBody, cameraPosition: Vec3, bodyRotation: Quat): Double {
        val now = System.nanoTime()
        val terrain = attractor.terrain
        if (terrain == null || !terrain.hasOcean || attractor.ocean == null) {
            shore = 0.0; shoreTarget = 0.0
            return 0.0
        }
        if (now - shoreLookedNanos > SHORE_LOOK_NANOS) {
            shoreLookedNanos = now
            val up = attractor.toBodyFixed(cameraPosition, bodyRotation, Vec3())
            val height = up.length - attractor.radius
            up.normalizeInPlace()
            val low = (1.0 - (height - SHORE_FULL_BELOW) / (SHORE_SILENT_ABOVE - SHORE_FULL_BELOW)).coerceIn(0.0, 1.0)
            shoreTarget = if (low <= 0.0) 0.0 else {
                val east = Vec3(0.0, 1.0, 0.0).crossInPlace(up).let { if (it.lengthSq < 1e-9) Vec3(1.0, 0.0, 0.0) else it.normalizeInPlace() }
                val north = Vec3().setTo(up).crossInPlace(east).normalizeInPlace()
                fun seaAt(distance: Double, angle: Double): Boolean {
                    val a = distance / attractor.radius
                    val d = Vec3().setTo(up)
                        .addScaledInPlace(east, kotlin.math.cos(angle) * a)
                        .addScaledInPlace(north, kotlin.math.sin(angle) * a)
                        .normalizeInPlace()
                    return terrain.isOcean(d)
                }
                val here = terrain.isOcean(up)
                var near = 0.0
                for ((distance, weight) in SHORE_RINGS) {
                    val mixed = (0 until 8).any { k -> seaAt(distance, k * Math.PI / 4) != here }
                    if (mixed) { near = weight; break }
                }
                near * low
            }
        }
        val dt = if (shoreEasedNanos == 0L) 0.0 else ((now - shoreEasedNanos) / 1e9).coerceAtMost(0.2)
        shoreEasedNanos = now
        shore += (shoreTarget - shore) * (dt / 1.5).coerceAtMost(1.0)
        return shore
    }

    private fun soundCraft(id: Long, position: Vec3, velocity: Vec3, attractor: com.rm.apogee.core.orbit.CelestialBody) =
        soundCrafts.getOrPut(id) {
            SoundScene.Craft(
                id, own = id == client.controlledVessel, position = position.copy(),
                pressure = attractor.atmosphere?.pressureRatioAt(attractor.altitudeOf(position)) ?: 0.0,
                // Through the air, which turns with the ground.
                velocity = Vec3().setTo(velocity).subInPlace(attractor.surfaceVelocityAt(position, Vec3())),
            )
        }

    /** How much the flown craft's hull is still ticking with the change of pressure. */
    private val hullSettling = com.rm.apogee.audio.HullSettling()
    private var settlingFor = -1L

    /** The flown craft as last heard, to catch it staging, lighting up and opening a chute. */
    private var heardFor = -1L
    private var heardStage = 0
    private var heardBurning = false
    private var heardChutes = emptySet<Int>()
    private var heardLegs: Map<Int, Double> = emptyMap()
    private var heardCaution = false
    private var lastCautionNanos = 0L
    /** The weather warnings last sounded, so each sounds once. */
    private val warnedOf = LongArray(8) { Long.MIN_VALUE }
    private var warnedNext = 0

    /** A blow, a breakage or a blast, as heard from here. */
    private fun hear(
        listener: SoundScene.Listener,
        event: ServerMessage.PartEvent,
        attractor: com.rm.apogee.core.orbit.CelestialBody,
        bodyFixed: Vec3,
        focusId: Long,
    ) {
        val kind = when (event.kind) {
            PartEventKind.IMPACT -> SoundScene.Kind.IMPACT
            PartEventKind.DESTROYED -> SoundScene.Kind.DESTROYED
            PartEventKind.DETACHED -> SoundScene.Kind.DETACHED
            PartEventKind.EXPLOSION -> SoundScene.Kind.EXPLOSION
            PartEventKind.DOCKED, PartEventKind.HITCHED, PartEventKind.HOOKED -> SoundScene.Kind.LATCH
            PartEventKind.UNDOCKED, PartEventKind.UNHITCHED, PartEventKind.UNHOOKED -> SoundScene.Kind.RELEASE
            // A line snapping cracks like a part torn away.
            PartEventKind.SNAPPED -> SoundScene.Kind.DETACHED
        }
        val position = attractor.rotationAt(lastRenderTime).rotate(bodyFixed, Vec3())
        val shot = sound.shot(
            listener, kind, position, event.amount, own = event.vessel == focusId,
            material = groundMaterial(attractor, bodyFixed), water = event.cause == "water",
        ) ?: return
        if (kind == SoundScene.Kind.DESTROYED || kind == SoundScene.Kind.EXPLOSION) suddenNanos = System.nanoTime()
        AudioEngine.event(shot.recipe, shot.flags, (event.time * 1000).toInt() xor event.vessel.toInt(), shot.delay, shot.params)
    }

    /**
     * The ground under a craft at [position], as its wheels hear it: crunch, and softness (0 rock
     * to 1 sand or snow). Checked a few times a second.
     */
    private fun groundUnderWheels(attractor: CelestialBody, position: Vec3): Pair<Double, Double> {
        val now = System.nanoTime()
        wheelGround?.let { if (now - wheelGroundNanos < SHORE_LOOK_NANOS) return it }
        val bodyFixed = attractor.toBodyFixed(position, attractor.rotationAt(lastRenderTime), Vec3())
        val direction = bodyFixed.normalized()
        val found = if (attractor.terrain?.isLaunchComplex(direction) == true) 0.1 to 0.0 else when (groundMaterial(attractor, bodyFixed)) {
            Materials.ROCK -> 0.9 to 0.0
            Materials.SAND -> 0.7 to 1.0
            Materials.SNOW -> 0.35 to 0.9
            Materials.WOOD -> 0.5 to 0.5
            else -> 0.45 to 0.35
        }
        wheelGround = found
        wheelGroundNanos = now
        return found
    }
    private var wheelGround: Pair<Double, Double>? = null
    private var wheelGroundNanos = 0L

    /** What the ground is at [bodyFixed], for how an impact would ring on it. */
    private fun groundMaterial(attractor: com.rm.apogee.core.orbit.CelestialBody, bodyFixed: Vec3): Int {
        val terrain = attractor.terrain ?: return Materials.ROCK
        val direction = bodyFixed.normalized()
        val material = terrain.material(direction, terrain.elevation(direction), 0.0)
        return when (material) {
            com.rm.apogee.core.terrain.SurfaceMaterial.ROCK, com.rm.apogee.core.terrain.SurfaceMaterial.BASALT,
            com.rm.apogee.core.terrain.SurfaceMaterial.ICE, com.rm.apogee.core.terrain.SurfaceMaterial.SCREE,
            com.rm.apogee.core.terrain.SurfaceMaterial.LAYERED_ROCK, com.rm.apogee.core.terrain.SurfaceMaterial.FLOW_ROCK,
            com.rm.apogee.core.terrain.SurfaceMaterial.VENT_ICE -> Materials.ROCK
            com.rm.apogee.core.terrain.SurfaceMaterial.SAND, com.rm.apogee.core.terrain.SurfaceMaterial.REGOLITH,
            com.rm.apogee.core.terrain.SurfaceMaterial.DARK_SAND, com.rm.apogee.core.terrain.SurfaceMaterial.EJECTA -> Materials.SAND
            com.rm.apogee.core.terrain.SurfaceMaterial.SNOW -> Materials.SNOW
            com.rm.apogee.core.terrain.SurfaceMaterial.FOREST -> Materials.WOOD
            else -> Materials.EARTH
        }
    }

    /** Whether the flown craft is coasting somewhere calm, and whether that's near home, for the music. */
    @Volatile var musicCalm = false
        private set
    @Volatile var musicNearHome = true
        private set
    private var musicLookedNanos = 0L

    /** When an engine last burned, a warning came on or something blew up. */
    @Volatile private var suddenNanos = Long.MIN_VALUE / 2
    val musicSudden: Boolean get() = System.nanoTime() - suddenNanos < SUDDEN_NANOS

    /** Looks at the flown craft's orbit for the music, a couple of times a second. */
    private fun listenForMusic(focus: ClientVessel, wrecked: Boolean) {
        if (wrecked) { musicCalm = false; suddenNanos = System.nanoTime(); return }
        val now = System.nanoTime()
        if (now - musicLookedNanos < MUSIC_LOOK_NANOS) return
        musicLookedNanos = now
        val state = focus.latest
        val body = state?.let { system.bodies[it.referenceBodyId] }
        musicCalm = body != null && MusicScene.coasting(
            com.rm.apogee.core.orbit.Orbit(state.position.copy(), state.velocity.copy(), body.gravitationalParameter, 0.0), body,
        )
        if (body != null) musicNearHome = MusicScene.nearHome(body)
    }

    /** This frame's held sounds, and the flown craft's staging and ignition, to the engine. */
    private fun playScene(
        listener: SoundScene.Listener,
        focus: ClientVessel,
        wrecked: Boolean,
        attractor: com.rm.apogee.core.orbit.CelestialBody,
    ) {
        listenForMusic(focus, wrecked)
        val own = if (wrecked) null else {
            val t = telemetry
            val rise = t.airspeed * t.airspeed / (2.0 * 1_005.0)
            val heat = ((rise - 1_400.0) / 1_200.0).coerceIn(0.0, 1.0).let { it * it * (3 - 2 * it) }
            val defs = focus.design.parts.mapNotNull { catalog[it.partId] }
            val onWheels = defs.any { it.hasModule<com.rm.apogee.core.part.Wheel>() } && t.heightAboveGround < 1.0
            val ground = if (onWheels) focus.latest?.let { groundUnderWheels(attractor, it.position) } else null
            if (settlingFor != focus.id) { hullSettling.reset(); settlingFor = focus.id }
            val settling = soundCrafts[focus.id]?.let { hullSettling.update(it.pressure, lastRenderTime) } ?: 0.0
            SoundScene.Own(
                airspeed = t.airspeed,
                dynamicPressure = t.dynamicPressure,
                mach = t.airspeed / SoundScene.SPEED_OF_SOUND,
                heat = if (t.inAir) heat else 0.0,
                stress = t.structure,
                crewed = defs.any { (it.module<com.rm.apogee.core.part.Command>()?.crewCapacity ?: 0) > 0 },
                wheelSpeed = if (onWheels) t.surfaceSpeed else 0.0,
                wheelLoad = if (onWheels) kotlin.math.abs(localThrottle) else 0.0,
                grit = ground?.first ?: 0.4,
                softness = ground?.second ?: 0.3,
                settling = settling,
                pumping = baseService?.refuelling == true,
            )
        }
        // Paused, everything is still.
        if (client.viewWarp <= 0.0) {
            synchronized(soundLock) { if (!soundStopped) AudioEngine.scene(0, sound.keys, sound.recipes, sound.flags, sound.params) }
            return
        }
        sound.build(listener, soundCrafts.values.toList(), own)
        synchronized(soundLock) {
            if (soundStopped) return
            AudioEngine.scene(sound.count, sound.keys, sound.recipes, sound.flags, sound.params)
            AudioEngine.room(if (listener.inAir) 0.12f else 0.45f)
        }

        // A warning coming on, now and then at most.
        val caution = !wrecked && (telemetry.overheating || telemetry.straining)
        val now = System.nanoTime()
        if (caution && !heardCaution && now - lastCautionNanos > CAUTION_SPACING_NANOS) {
            com.rm.apogee.audio.Sounds.caution()
            lastCautionNanos = now
        }
        heardCaution = caution
        if (caution) suddenNanos = now
        // A new weather warning, once each.
        weatherWarning?.let { w ->
            if (w.event !in warnedOf && now - lastCautionNanos > CAUTION_SPACING_NANOS) {
                com.rm.apogee.audio.Sounds.caution()
                lastCautionNanos = now
                suddenNanos = now
                warnedOf[warnedNext] = w.event
                warnedNext = (warnedNext + 1) % warnedOf.size
            }
        }

        // The flown craft's own moments: a stage going, an engine lighting, and a chute opening.
        if (wrecked) return
        val hull = if (listener.inAir) 0 else VoiceFlags.HULL
        fun play(recipe: Int, strength: Float) {
            val v = FloatArray(com.rm.apogee.audio.SharedParams.COUNT)
            v[0] = strength
            AudioEngine.event(recipe, hull, recipe * 7919 + heardStage, 0f, v)
        }
        // Heard when it opens, not when it's armed.
        val deploy = animations[focus.id]?.target?.deploy
        chuteState = chuteStateOf(focus, deploy)
        if (chuteState != "OPEN") framedChute = false
        // Each opening is heard: the drogue, then the main (as part + 1000).
        val chutes = focus.activatedParts.filter { i ->
            focus.design.parts.getOrNull(i)?.let { catalog[it.partId]?.hasModule<com.rm.apogee.core.part.Parachute>() } == true &&
                (deploy?.getOrNull(i) ?: 0.0) > 0.0
        }.flatMap { i ->
            if ((deploy?.getOrNull(i) ?: 0.0) > com.rm.apogee.core.part.Parachute.DROGUE_FULL + 0.01) listOf(i, i + 1000) else listOf(i)
        }.toSet()
        val craft = soundCrafts[focus.id]
        val burning = craft?.output?.any { it > 0.05 } ?: false
        // Solid motors are counted apart.
        if (burning || (craft?.solid ?: 0.0) > 0.05) suddenNanos = now
        // Legs locking down or stowing: a clunk as each one reaches the end of its travel.
        var locked = 0
        val legs = HashMap<Int, Double>()
        for ((i, placed) in focus.design.parts.withIndex()) {
            if (catalog[placed.partId]?.hasModule<com.rm.apogee.core.part.LandingLeg>() != true) continue
            if (catalog[placed.partId]?.hasModule<com.rm.apogee.core.part.Wheel>() == true) continue
            val now = deploy?.getOrNull(i) ?: continue
            legs[i] = now
            val before = heardLegs[i] ?: continue
            if ((now >= LEG_END && before < LEG_END) || (now <= 1.0 - LEG_END && before > 1.0 - LEG_END)) locked++
        }
        if (heardFor == focus.id) {
            if (locked > 0) play(Recipes.CLUNK, (0.6f + 0.1f * locked).coerceAtMost(1f))
            if (focus.currentStage > heardStage) play(Recipes.STAGE, 1f)
            if (burning && !heardBurning) play(Recipes.IGNITION, 0.8f)
            if ((chutes - heardChutes).isNotEmpty()) play(Recipes.CHUTE, 1f)
        }
        heardLegs = legs
        heardFor = focus.id
        heardStage = focus.currentStage
        heardBurning = burning
        heardChutes = chutes
    }

    /** Whether the camera has widened out for the flown craft's open chute yet. */
    private var framedChute = false

    /** The flown craft's parachute, for the HUD: "ARMED", "OPEN", or null. */
    @Volatile
    var chuteState: String? = null
        private set

    // --- docking ----------------------------------------------------------------

    /**
     * Lining up to dock: distance, closing speed, angle off square, and whether the magnets would
     * take it.
     */
    data class DockReadout(
        val distance: Double, val closing: Double, val angle: Double, val ready: Boolean, val partner: String,
        /** Our velocity relative to theirs, and the unit line from our port to theirs, inertial. */
        val relative: Vec3 = Vec3(), val line: Vec3 = Vec3(),
        /** Coming in faster than the magnets will take, and near enough to matter. */
        val tooFast: Boolean = false,
    )

    /** Somewhere the flown craft is joined and can let go: a docking part, and what it holds. */
    data class Joint(val part: Int, val label: String, val hitch: Boolean)

    /**
     * Where the flown craft's nearest free docking part stands relative to another craft's, or null
     * for nothing near.
     */
    @Volatile var dockReadout: DockReadout? = null
        private set

    /** The flown craft's docked rings and clamps, and coupled hitches. */
    @Volatile var joints: List<Joint> = emptyList()
        private set

    /** Lets go at part [part] of the craft being flown. */
    suspend fun undock(part: Int) {
        withControlledVessel { client.send(Command.Undock(it, part)) }
    }

    /** Founds the flown craft where it rests, or lets it go if [founded] is false. */
    suspend fun found(founded: Boolean) {
        withControlledVessel { client.send(Command.Anchor(it, founded)) }
    }

    /** Fills the flown craft from the base it's on or docked to, or stops. */
    suspend fun refuel(on: Boolean) {
        withControlledVessel { client.send(Command.Refuel(it, on)) }
    }

    /** Empties the flown craft's ore and water into what it stands on or is docked to, or stops. */
    suspend fun unload(on: Boolean) {
        withControlledVessel { client.send(Command.Unload(it, on)) }
    }

    /** Switches the flown craft's drills and converters. */
    suspend fun setIndustry(drilling: Boolean, refining: Boolean) {
        withControlledVessel { client.send(Command.SetIndustry(it, drilling, refining)) }
    }

    /** Switches [base]'s refinery, leaving its drills as they are. */
    suspend fun refine(base: ServerMessage.BaseStatus, on: Boolean) {
        client.send(Command.SetIndustry(base.vessel, base.drilling, on))
    }

    /** What the flown craft can do with a base right now. Null until the server has said. */
    val baseService: ServerMessage.Service?
        get() = client.service?.takeIf { it.vessel == client.controlledVessel }

    /** The founded base nearest the flown craft (or the one being flown), for its card. */
    val nearestBase: ServerMessage.BaseStatus? get() = client.nearestBase

    /** Shared with another player: who flies it ("me", "them" or "both"). */
    val sharedWith: ServerMessage.DockedWith?
        get() = client.dockedWith?.takeIf { it.vessel == client.controlledVessel }

    /** This player's id, to tell "me" from "them" in [sharedWith]. */
    val myId: String get() = client.clientId

    suspend fun setDockPilot(pilot: String) {
        withControlledVessel { client.send(Command.SetDockPilot(it, pilot)) }
    }

    /**
     * A docking part's face on craft [design] at [state]: where it is (inertial) and which way it
     * faces.
     */
    private fun portFace(design: CraftDesign, state: com.rm.apogee.core.world.VesselKinematics, part: Int, port: com.rm.apogee.core.part.DockingPort): Pair<Vec3, Vec3> {
        val placed = design.parts[part]
        val axis = state.rotation.rotate(placed.rotation.rotate(Vec3.unitY(), Vec3()), Vec3()).normalizeInPlace()
        val at = Vec3().setTo(placed.position).subInPlace(state.centreOfMass ?: designCentreOfMass(design))
        state.rotation.rotate(at, at).addInPlace(state.position).addScaledInPlace(axis, port.faceOffset)
        return at to axis
    }

    /** Works out [dockReadout] and [joints] for the craft being flown. */
    private fun updateDocking(focus: ClientVessel, state: com.rm.apogee.core.world.VesselKinematics) {
        val design = focus.design
        val hitches = client.latestSnapshot?.hitches.orEmpty()
        val list = ArrayList<Joint>()
        for ((i, placed) in design.parts.withIndex()) {
            val from = placed.dockedFrom ?: continue
            list.add(Joint(i, from.name, hitch = false))
        }
        for (h in hitches) {
            if (h.vesselA == focus.id) list.add(Joint(h.partA, client.vessel(h.vesselB)?.name ?: "", hitch = true))
            else if (h.vesselB == focus.id) list.add(Joint(h.partB, client.vessel(h.vesselA)?.name ?: "", hitch = true))
        }
        joints = list

        // Our free docking parts, and theirs on the target, or on anything close.
        val mine = design.parts.indices.mapNotNull { i ->
            val port = catalog[design.parts[i].partId]?.module<com.rm.apogee.core.part.DockingPort>() ?: return@mapNotNull null
            if (design.parts[i].dockedTo >= 0 || hitches.any { (it.vesselA == focus.id && it.partA == i) || (it.vesselB == focus.id && it.partB == i) }) null
            else Triple(i, port, portFace(design, state, i, port))
        }
        if (mine.isEmpty()) { dockReadout = null; return }
        var best: DockReadout? = null
        var bestDistance = DOCK_READOUT_RANGE
        for (other in client.vessels) {
            if (other.id == focus.id) continue
            if (localTarget >= 0 && other.id != localTarget) continue
            // Brought to the same moment as ours. Another craft's last word can be a few snapshots
            // older.
            val seen = other.observed ?: continue
            val ours = focus.observed?.time ?: seen.time
            val theirs = seen.kinematics.let { k ->
                k.copy(position = Vec3().setTo(k.position).addScaledInPlace(k.velocity, ours - seen.time))
            }
            if (theirs.referenceBodyId != state.referenceBodyId) continue
            if (theirs.position.distanceTo(state.position) > DOCK_READOUT_RANGE + 60.0) continue
            for ((j, placed) in other.design.parts.withIndex()) {
                val port = catalog[placed.partId]?.module<com.rm.apogee.core.part.DockingPort>() ?: continue
                if (placed.dockedTo >= 0) continue
                val (face, axis) = portFace(other.design, theirs, j, port)
                for ((_, own, ownFace) in mine) {
                    if (!own.matesWith(port)) continue
                    val d = ownFace.first.distanceTo(face)
                    if (d >= bestDistance) continue
                    bestDistance = d
                    val angle = Math.toDegrees(kotlin.math.acos((-(ownFace.second dot axis)).coerceIn(-1.0, 1.0)))
                    val to = Vec3().setTo(face).subInPlace(ownFace.first)
                    val rel = Vec3().setTo(state.velocity).subInPlace(theirs.velocity)
                    val closing = if (d > 1e-3) (rel dot to) / d else 0.0
                    val range = minOf(own.captureRange, port.captureRange)
                    val allowed = minOf(own.captureAngle, port.captureAngle) * (2.0 - minOf(1.0, d / range))
                    val fast = rel.length > minOf(own.captureSpeed, port.captureSpeed)
                    val ready = d <= range && (!own.rigid || angle <= allowed) && !fast
                    best = DockReadout(
                        d, closing, if (own.rigid) angle else 0.0, ready, other.name, rel.copy(),
                        if (d > 1e-3) to.copy().mulInPlace(1.0 / d) else Vec3(), tooFast = fast && d < 30.0,
                    )
                }
            }
        }
        dockReadout = best
    }

    private fun chuteStateOf(focus: ClientVessel, deploy: DoubleArray?): String? {
        var armed = false
        var open = false
        for (i in focus.activatedParts) {
            val placed = focus.design.parts.getOrNull(i) ?: continue
            if (catalog[placed.partId]?.hasModule<com.rm.apogee.core.part.Parachute>() != true) continue
            val d = deploy?.getOrNull(i) ?: 0.0
            if (d > com.rm.apogee.core.part.Parachute.DROGUE_FULL + 0.01) return "FULL"
            if (d > 0.0) open = true
            if (d == 0.0) armed = true
        }
        return if (open) "OPEN" else if (armed) "ARMED" else null
    }

    /** Whether the last frame was warped, to start the replica afresh coming out of it. */
    private var wasWarping = false

    /** The warp clock: world time as drawn, moved on at the warp rate. */
    private var warpClockTime = Double.NaN
    private var warpClockNanos = 0L

    /**
     * The world time to draw a warped frame at: a clock running at [rate] that eases toward
     * [target] (the snapshots' time). Under physics warp it runs a snapshot and a half behind and
     * never past [newest], so every craft has snapshots either side.
     */
    private fun warpClock(target: Double, rate: Double, newest: Double, warp: Double): Double {
        val now = System.nanoTime()
        val dt = if (warpClockNanos == 0L) 0.0 else ((now - warpClockNanos) / 1e9).coerceAtMost(0.1)
        warpClockNanos = now
        warpClockTime = if (warpClockTime.isNaN() || kotlin.math.abs(target - warpClockTime) > WARP_CLOCK_SNAP * maxOf(rate, 1.0)) target
            else warpClockTime + dt * rate + (target - warpClockTime) * WARP_CLOCK_EASE
        if (warp > World.PHYSICS_WARP) return warpClockTime
        return minOf(warpClockTime - 1.5 * SNAPSHOT_SPACING * rate, newest)
    }

    /**
     * How fast world time really goes under physics warp, as a multiple of real time, from the
     * snapshots over the last half second. [warp] when the host keeps up.
     */
    private fun worldRate(snapshotTime: Double, warp: Double): Double {
        val now = client.latestSnapshotNanos
        if (rateSince.isNaN() || warp != rateWarp || snapshotTime < rateSince) {
            rateSince = snapshotTime; rateSinceNanos = now; rateWarp = warp; measuredRate = warp
            return warp
        }
        val real = (now - rateSinceNanos) / 1e9
        if (real >= RATE_WINDOW) {
            val seen = (snapshotTime - rateSince) / real
            measuredRate += (seen - measuredRate) * RATE_EASE
            rateSince = snapshotTime; rateSinceNanos = now
        }
        return measuredRate.coerceIn(0.0, warp)
    }

    /**
     * The physics-warp rate as last measured, or NaN when not measured (real time, or on rails).
     */
    val worldRateNow: Double get() = if (rateSince.isNaN()) Double.NaN else measuredRate

    private var rateSince = Double.NaN
    private var rateSinceNanos = 0L
    private var rateWarp = 1.0
    private var measuredRate = 1.0

    /**
     * Where [vessel] is and how it's turned at [time], into [position] and [rotation]. Under
     * physics warp, on a curve between its last two snapshots matching both positions and
     * velocities. On rails, along its orbit from the latest.
     */
    private fun sampled(
        vessel: ClientVessel,
        time: Double,
        attractor: com.rm.apogee.core.orbit.CelestialBody,
        warp: Double,
        position: Vec3,
        rotation: Quat,
    ): Boolean {
        // The two either side of the frame's time. The frame is drawn behind the newest snapshot,
        // often before the one under it too.
        val (a, b) = vessel.around(time) ?: return false
        val newest = vessel.observed ?: b
        if (warp <= World.PHYSICS_WARP && a != null && b.time > a.time && time <= b.time &&
            a.kinematics.referenceBodyId == b.kinematics.referenceBodyId) {
            val h = b.time - a.time
            val s = ((time - a.time) / h).coerceIn(0.0, 1.0)
            val s2 = s * s
            val s3 = s2 * s
            val h00 = 2 * s3 - 3 * s2 + 1
            val h10 = s3 - 2 * s2 + s
            val h01 = -2 * s3 + 3 * s2
            val h11 = s3 - s2
            val pa = a.kinematics.position; val pb = b.kinematics.position
            val va = a.kinematics.velocity; val vb = b.kinematics.velocity
            position.setTo(
                h00 * pa.x + h10 * h * va.x + h01 * pb.x + h11 * h * vb.x,
                h00 * pa.y + h10 * h * va.y + h01 * pb.y + h11 * h * vb.y,
                h00 * pa.z + h10 * h * va.z + h01 * pb.z + h11 * h * vb.z,
            )
            Quat.slerp(a.kinematics.rotation, b.kinematics.rotation, s, rotation)
            return true
        }
        // Before everything kept, or past the newest, so carried from the nearest.
        val from = if (time < b.time && warp <= World.PHYSICS_WARP) b else newest
        position.setTo(carried(from, time, attractor, warp) ?: return false)
        rotation.setTo(from.kinematics.rotation)
        return true
    }

    /**
     * Where a craft last seen at [observed] is at [renderTime]: along its velocity at real time;
     * warped, along its orbit, or round with the ground if it's sitting on it.
     */
    private fun carried(
        observed: ClientVessel.Observation?,
        renderTime: Double,
        attractor: com.rm.apogee.core.orbit.CelestialBody,
        warp: Double,
    ): Vec3? {
        observed ?: return null
        val state = observed.kinematics
        // Asleep on the ground, it's where it was, turning with its world. The server only sends it
        // every couple of seconds (see World.snapshot).
        if (state.asleep && stillOnGround(state, attractor)) {
            val bodyFixed = attractor.toBodyFixed(state.position, attractor.rotationAt(observed.time, scratchCarryTurn), Vec3())
            return attractor.rotationAt(renderTime, scratchCarryTurn).rotate(bodyFixed, Vec3())
        }
        // Backward as well as forward, since the frame's time can sit a little behind the newest
        // snapshot.
        val carry = (renderTime - observed.time)
            .coerceIn(-MAX_EXTRAPOLATION_SECONDS, MAX_EXTRAPOLATION_SECONDS * maxOf(warp, 1.0))
        if (carry < 0.5) return Vec3().setTo(state.position).addScaledInPlace(state.velocity, carry)
        val ground = attractor.surfaceVelocityAt(state.position, Vec3())
        return if (ground.distanceTo(state.velocity) < 0.5) {
            // Parked, so it turns with the planet.
            val bodyFixed = attractor.toBodyFixed(state.position, attractor.rotationAt(observed.time), Vec3())
            attractor.rotationAt(observed.time + carry).rotate(bodyFixed, Vec3())
        } else {
            com.rm.apogee.core.orbit.Orbit(state.position, state.velocity, attractor.gravitationalParameter)
                .propagate(carry).position
        }
    }

    /** Where each craft last had a part destroyed, body-fixed, which is where its wreck is. */
    private val wreckSite = HashMap<Long, Vec3>()
    private val wreckTime = HashMap<Long, Double>()

    /** Each lost craft's wreckage, and where the camera is looking among it (body-fixed). */
    private val wreckPieces = HashMap<Long, Set<Long>>()
    private val wreckLook = HashMap<Long, Vec3>()

    /** Where the craft being flown was last drawn, body-fixed. */
    private class LastSeen(val id: Long, val bodyId: String, val bodyFixed: Vec3, val name: String)
    private var lastSeen: LastSeen? = null

    /**
     * A craft with no parts where the flown one was last seen, moving with the ground, for the
     * camera to keep looking at once it's gone. Null if never seen, or elsewhere.
     */
    private fun wreckStandIn(id: Long): ClientVessel? {
        val seen = lastSeen?.takeIf { it.id == id } ?: return null
        val body = system.bodies[seen.bodyId] ?: return null
        val time = client.viewTime +
            if (client.latestSnapshotNanos == 0L) 0.0 else (System.nanoTime() - client.latestSnapshotNanos) / 1e9
        // Where it came apart if known, otherwise where it was last seen (well short of where a
        // fast craft hit).
        val lost = wreckSite[id]?.copy() ?: seen.bodyFixed.copy()
        // Its wreckage: the pieces beside it when it went, followed as they tumble. Keeps looking
        // until some turn up, since they can arrive a snapshot late.
        val pieces = wreckPieces[id] ?: client.vessels.filter { v ->
            val at = v.latest?.let { body.toBodyFixed(it.position, body.rotationAt(time), Vec3()) }
            at != null && at.distanceTo(lost) < WRECK_PIECE_REACH
        }.map { it.id }.toSet().also { if (it.isNotEmpty()) wreckPieces[id] = it }
        val target = Vec3()
        var count = 0
        for (piece in pieces) {
            val v = client.vessel(piece)?.latest ?: continue
            target.addInPlace(body.toBodyFixed(v.position, body.rotationAt(time), Vec3()))
            count++
        }
        if (count > 0) target.mulInPlace(1.0 / count) else target.setTo(lost)
        // Never inside the ground; a couple of metres above it.
        val over = body.heightAboveTerrain(body.rotationAt(time).rotate(target, Vec3()), target)
        if (over < 2.0) target.mulInPlace((target.length - over + 2.0) / target.length)
        // Eased from where it looked last.
        val site = wreckLook[id]?.let { last -> last.addScaledInPlace(target.subInPlace(last), WRECK_EASE) } ?: target
        wreckLook[id] = site.copy()
        val position = body.rotationAt(time).rotate(site, Vec3())
        return ClientVessel(id, CraftDesign(seen.name, emptyList()), seen.name).also {
            it.observe(
                VesselKinematics(
                    vessel = id, referenceBodyId = seen.bodyId,
                    position = position, rotation = Quat.identity(),
                    velocity = body.surfaceVelocityAt(position, Vec3()), angularVelocity = Vec3(),
                ),
                time,
            )
        }
    }

    @Volatile private var wreckedId: Long? = null

    /** The player's crew lost with craft [wreckedId], as the roster remembers them, by name. */
    val crewLostWith: List<String>
        get() {
            val id = wreckedId ?: return emptyList()
            return client.roster.filter { it.status == com.rm.apogee.core.crew.CrewStatus.LOST && it.lastVessel == id }.map { it.name }
        }

    /** What happened, in a line: the first blow and what it did, or whatever else took it. */
    private fun crashReport(id: Long): String {
        val blow = firstBlow[id]
        val cause = lastCause[id]
        return when {
            cause == "burnt up" -> "Burnt up coming down"
            blow != null -> {
                val part = catalog[blow.partId]?.title ?: "It"
                "$part hit at ${blow.amount.roundToInt()} m/s"
            }
            cause != null -> cause.replaceFirstChar { it.uppercase() }
            else -> "Destroyed"
        }
    }

    /** Each craft's condition, unpacked, reused frame to frame. */
    private val conditions = HashMap<Long, VesselCondition.Values>()
    /** Each craft's straining joints, as drawn: the flex and where the seams are. */
    private val strains = HashMap<Long, com.rm.apogee.render.StrainLook>()
    private val scratchSeam = Vec3()
    private val scratchDrift = Vec3()
    private val scratchRcs = Vec3()
    private val scratchRcsAt = Vec3()
    private var lastAnimationNanos = 0L
    private var animationDt = 0.0

    /**
     * Wake and bow spray of a craft at [position] near the camera, moving at [velocity] (one wake
     * per hull, sternmost to foremost), and each bow's slap into a wave.
     */
    private fun wakes(id: Long, design: CraftDesign, centreOfMass: Vec3, position: Vec3, rotation: Quat, velocity: Vec3, attractor: CelestialBody) {
        val fx = effects ?: return
        if (seaScene == null || animationDt <= 0.0 || position.distanceTo(cameraPosition) > WAKE_REACH) return
        val bodyRotation = attractor.rotationAt(lastRenderTime, Quat())
        var keelLine: Vec3? = null
        var aft = Double.MAX_VALUE; var fore = -Double.MAX_VALUE; var beam = 0.0
        val stern = Vec3(); val bow = Vec3()
        design.parts.forEachIndexed { index, placed ->
            val def = catalog[placed.partId] ?: return@forEachIndexed
            if (def.module<com.rm.apogee.core.part.Buoyancy>() == null) return@forEachIndexed
            val box = def.mesh as? com.rm.apogee.core.part.MeshSpec.Box ?: return@forEachIndexed
            val centre = rotation.rotate(Vec3().setTo(placed.position).subInPlace(centreOfMass)).addInPlace(position)
            val along = (rotation * placed.rotation).rotate(Vec3.unitY())
            val line = keelLine ?: along.also { keelLine = it }
            val end = box.height * 0.5 * kotlin.math.abs(along dot line)
            val middle = centre.copy().subInPlace(position) dot line
            if (middle - end < aft) { aft = middle - end; stern.setTo(centre).addScaledInPlace(line, -end) }
            if (middle + end > fore) { fore = middle + end; bow.setTo(centre).addScaledInPlace(line, end) }
            beam = maxOf(beam, box.width * 0.5)
            val partBow = centre.copy().addScaledInPlace(along, box.height * 0.5)
            // A bow driving down into a wave, so the hull slaps it.
            val scene = seaScene ?: return@forEachIndexed
            val bowFixed = bodyRotation.inverseRotate(partBow, Vec3())
            scene.sampleInto(bowFixed, lastRenderTime, slapSample)
            val keel = bowFixed.length - box.depth * 0.5 - attractor.radius - slapSample.height
            val key = id * 64 + index
            val before = bowGaps.put(key, keel)
            if (before != null && before > 0.0 && keel <= 0.0) {
                val into = (before - keel) / animationDt
                if (into > SLAP_SPEED) slap(attractor, partBow, ((into - SLAP_SPEED) / 4.0).coerceIn(0.1, 1.0), id == client.controlledVessel)
            }
        }
        if (keelLine != null) fx.wake(stern, bow, beam, velocity, attractor, bodyRotation, lastRenderTime, animationDt, (id * 31).toInt())
    }

    /** A hull slapping into a wave at [where] (world), with [energy] 0..1. */
    private fun slap(attractor: CelestialBody, where: Vec3, energy: Double, own: Boolean) {
        val listener = lastListener ?: return
        val shot = sound.shot(listener, SoundScene.Kind.SLAP, where, energy, own) ?: return
        AudioEngine.event(shot.recipe, shot.flags, (lastRenderTime * 1000).toInt() xor where.hashCode(), shot.delay, shot.params)
    }

    private var lastListener: SoundScene.Listener? = null

    /**
     * Seconds to the next window for the moon of the body the craft is on, negative while open, NaN
     * with no moon. Redone now and then.
     */
    private fun moonWindowIn(attractor: com.rm.apogee.core.orbit.CelestialBody, position: Vec3, bodyRotation: Quat, time: Double): Double {
        val moon = system.bodies.values.firstOrNull { it.parentId == attractor.id } ?: return Double.NaN
        if (moonWindowAt.isNaN() || moonWindowBody != attractor.id || kotlin.math.abs(time - moonWindowFrom) > MOON_WINDOW_REFRESH ||
            time > moonWindowAt + MOON_WINDOW_OPEN
        ) {
            val site = bodyRotation.inverseRotate(position, Vec3()).normalizeInPlace()
            moonWindowAt = com.rm.apogee.core.orbit.LaunchWindows.next(attractor, site, moon, time - MOON_WINDOW_OPEN) ?: Double.NaN
            moonWindowFrom = time
            moonWindowBody = attractor.id
        }
        return moonWindowAt - time
    }

    private var moonWindowAt = Double.NaN
    private var moonWindowFrom = Double.NaN
    private var moonWindowBody = ""

    /**
     * Held between publishing a sound scene and [stop] silencing them all, so neither undoes the
     * other.
     */
    private val soundLock = Any()
    @Volatile private var soundStopped = false

    /** Toward the star, inertial, as of this frame. */
    private val frameSun = Vec3(0.0, 1.0, 0.0)
    private var frameSunStrength = 1.0
    private var frameSunSize = 0.0

    private val scratchLamp = Vec3()
    private val scratchGlow = Vec3()
    // Per part in appendVessel, frame-build thread only. Only read while drawing that part, never
    // kept in an item.
    private val scratchAnim = PartAnim()
    private val scratchOffset = Vec3()
    private val scratchPartRotation = Quat()

    /**
     * Lamps lit this frame that light their surroundings, [LAMP_FLOATS] each: body-fixed x, y, z
     * and reach, then the beam's way and the cosine of its edge.
     */
    private var lamps = DoubleArray(LAMP_FLOATS * 16)
    private var lampCount = 0
    /** Which part each of [lamps] is, and each of the ones last picked by [nearestLamps]. */
    private var lampKeys = LongArray(16)
    private var shownLampKeys = com.rm.apogee.render.WorldView.NO_LAMP_KEYS
    private val scratchBeam = Vec3()

    /** Whether a lamp flashing every [period] seconds is in a flash now, each lamp its own beat. */
    private fun flashOn(period: Double, seed: Long): Boolean {
        val phase = (lampClock / period + (seed and 0xFF) / 256.0) % 1.0
        return phase < FLASH_SHARE
    }

    /** Real seconds, for lamps flashing. */
    private val lampClock: Double get() = com.rm.apogee.platform.System.nanoTime() / 1e9

    private fun lampColour(glow: com.rm.apogee.core.part.LampGlow): FloatArray = when (glow) {
        com.rm.apogee.core.part.LampGlow.WARM -> LAMP_COLOUR
        com.rm.apogee.core.part.LampGlow.WHITE -> LAMP_WHITE
        com.rm.apogee.core.part.LampGlow.RED -> LAMP_RED
        com.rm.apogee.core.part.LampGlow.GREEN -> LAMP_GREEN
        com.rm.apogee.core.part.LampGlow.ISOTOPE -> LAMP_ISOTOPE
    }

    /**
     * How far the camera sees under the sea [depth] m down: murkier in a storm's stirred-up
     * shallows, and a little in the deep.
     */
    private fun underwaterFog(depth: Double): Double =
        UNDERWATER_FOG_DEEP + (UNDERWATER_FOG - UNDERWATER_FOG_DEEP) * kotlin.math.exp(-depth / UNDERWATER_FOG_FALL) -
            UNDERWATER_STIRRED * seaStorm * kotlin.math.exp(-depth / UNDERWATER_STIRRED_DEPTH)

    private fun waterOf(bodyId: String) =
        if (bodyId == "aurantia") com.rm.apogee.render.WorldView.AURANTIA_WATER else com.rm.apogee.render.WorldView.TERRA_WATER

    /**
     * The murk's colour [depth] m down in [bodyId]'s sea: its water lit by the daylight left there,
     * black in the deep.
     */
    private fun underwaterColour(bodyId: String, depth: Double, daylight: Float, lightScale: Float): FloatArray {
        val water = waterOf(bodyId)
        val tint = if (bodyId == "aurantia") AURANTIA_MURK else TERRA_MURK
        val light = 0.15f + 0.85f * daylight * lightScale
        return FloatArray(3) { tint[it] * light * kotlin.math.exp(-depth.coerceAtLeast(0.0) / water[it]).toFloat() }
    }

    /**
     * The lamps nearest [camera] (body-fixed) whose light could reach anything in view, nearest
     * first. As many as the renderer takes, fewer on a low tier.
     */
    private fun nearestLamps(camera: Vec3): DoubleArray {
        shownLampKeys = com.rm.apogee.render.WorldView.NO_LAMP_KEYS
        if (lampCount == 0 || mapMode) return com.rm.apogee.render.WorldView.NO_LAMPS
        val most = if (terrainQuality == QualityTier.LOW) LOW_TIER_LAMPS else com.rm.apogee.render.WorldView.MAX_LAMPS
        // Only the ones that light something: a glow alone costs nothing to draw.
        val order = (0 until lampCount).filter { lamps[LAMP_FLOATS * it + 3] > 0.0 }.sortedBy { k ->
            val o = LAMP_FLOATS * k
            val dx = lamps[o] - camera.x; val dy = lamps[o + 1] - camera.y; val dz = lamps[o + 2] - camera.z
            kotlin.math.sqrt(dx * dx + dy * dy + dz * dz) - lamps[o + 3]
        }.take(most)
        if (order.isEmpty()) return com.rm.apogee.render.WorldView.NO_LAMPS
        val out = DoubleArray(LAMP_FLOATS * order.size)
        for ((i, k) in order.withIndex()) lamps.copyInto(out, LAMP_FLOATS * i, LAMP_FLOATS * k, LAMP_FLOATS * k + LAMP_FLOATS)
        shownLampKeys = LongArray(order.size) { lampKeys[order[it]] }
        return out
    }

    /**
     * Which way a windsock at [at] hangs, in world axes: downwind of the flown craft's wind, lower
     * the lighter it blows.
     */
    private fun windsockHang(at: Vec3, bodyRotation: Quat): Vec3 {
        val up = at.copy().normalizeInPlace()
        val wind = prediction.replica?.air?.wind?.let { bodyRotation.rotate(it, Vec3()) } ?: Vec3()
        wind.addScaledInPlace(up, -(wind dot up))
        val speed = wind.length
        val out = if (speed > 0.1) wind.mulInPlace(1.0 / speed) else Vec3(0.0, 1.0, 0.0).crossInPlace(up).normalizeInPlace()
        val droop = Math.toRadians(80.0 - 75.0 * (speed / WINDSOCK_FULL_WIND).coerceIn(0.0, 1.0))
        return out.mulInPlace(kotlin.math.cos(droop)).addScaledInPlace(up, -kotlin.math.sin(droop)).normalizeInPlace()
    }

    private val staticScenery = HashMap<Long, StaticScenery>()
    /** Craft, scenery and cloud items, filled again once the GL thread is done with them. */
    private val itemPool = com.rm.apogee.render.RenderItemPool(frameBus)
    private val scratchLeafTurn = Quat()

    private fun appendVessel(
        vessel: ClientVessel,
        out: MutableList<RenderItem>,
        attractor: CelestialBody,
        overridePosition: Vec3? = null,
        overrideRotation: Quat? = null,
        /** The state [overridePosition] was carried from, so both are the same sample. */
        stateOverride: VesselKinematics? = null,
        /** The pose from the prediction replica, for the craft being flown. */
        predicted: Boolean = false,
    ) {
        val emitters = frameEmitters
        val state = stateOverride ?: vessel.latest ?: return
        val design = vessel.design
        // In a different time from this player's, it's drawn faint: there, but not to be touched.
        val ghost = kotlin.math.abs(state.lead - client.viewLead) > GHOST_APART

        // The server sends the centre of mass, and design part positions are relative to the design
        // origin, so offset by where the centre is in the design.
        val centreOfMass = liveCentreOfMass(vessel.id, design, state)
        val position = overridePosition ?: state.position
        val rotation = overrideRotation ?: state.rotation
        wakes(vessel.id, design, centreOfMass, position, rotation, state.velocity, attractor)

        // The moving parts: the flown craft's from the replica, so a surface moves with the stick,
        // everyone else's from the server's pose, eased between snapshots.
        val animation = animations.getOrPut(vessel.id) { VesselAnimation() }
        if (animation.defsFor !== design) {
            val previous = animation.defsFor
            animation.spin = remapPartAnimation(previous, design, animation.spin, 0.0)
            animation.ashSpin = remapPartAnimation(previous, design, animation.ashSpin, 1.0)
            animation.defs = design.parts.map { catalog[it.partId] }
            animation.defsFor = design
            animation.decodedFrom = null
        }
        val defs = animation.defs
        val n = design.parts.size
        // Only if it fits the design being drawn. After staging the replica has fewer parts until
        // the server's new structure arrives.
        val fresh = (if (predicted) prediction.pose(animation.target)
            else if (state.pose === animation.decodedFrom) true
            else (defs.all { it != null } && VesselPose.decode(defs.map { it!! }, state.pose, animation.target)).also { if (it) animation.decodedFrom = state.pose }) &&
            animation.target.deflection.size == n
        // Out of sight, it's left out of this frame, and its moving parts start afresh when it's
        // back. Only drawing skips it.
        if (!predicted && leftOut(vessel, state, centreOfMass, position, attractor, animation.target, fresh)) {
            animation.initialised = false
            return
        }
        animation.shown.fit(n)
        if (animation.spin.size != n) animation.spin = DoubleArray(n)
        if (animation.ashSpin.size != n) animation.ashSpin = DoubleArray(n) { 1.0 }
        if (fresh) {
            val ease = if (predicted || !animation.initialised) 1.0 else (animationDt / POSE_EASING_SECONDS).coerceIn(0.0, 1.0)
            val t = animation.target; val sh = animation.shown
            for (i in 0 until n) {
                sh.deflection[i] += (t.deflection[i] - sh.deflection[i]) * ease
                sh.steer[i] += (t.steer[i] - sh.steer[i]) * ease
                sh.compression[i] += (t.compression[i] - sh.compression[i]) * ease
                sh.deploy[i] += (t.deploy[i] - sh.deploy[i]) * ease
                sh.gimbalPitch[i] += (t.gimbalPitch[i] - sh.gimbalPitch[i]) * ease
                sh.gimbalYaw[i] += (t.gimbalYaw[i] - sh.gimbalYaw[i]) * ease
                sh.flap[i] += (t.flap[i] - sh.flap[i]) * ease
                // How hard each engine and rotor is going. Without this rotors never turned, blew
                // dust or were heard.
                sh.output[i] += (t.output[i] - sh.output[i]) * ease
                // The shorter way round, so a sail gybing across doesn't spin the long way.
                var swing = t.sailAngle[i] - sh.sailAngle[i]
                if (swing > Math.PI) swing -= 2.0 * Math.PI
                if (swing < -Math.PI) swing += 2.0 * Math.PI
                sh.sailAngle[i] += swing * ease
                sh.sailFill[i] += (t.sailFill[i] - sh.sailFill[i]) * ease
            }
            animation.initialised = true
        }

        // Wheels roll with the ground going by: angular velocity up x v / r, in craft axes. Off the
        // ground they coast to a stop.
        attractor.surfaceVelocityAt(position, scratchGroundVelocity)
        scratchGroundVelocity.mulInPlace(-1.0).addInPlace(state.velocity)
        rotation.inverseRotate(scratchGroundVelocity, scratchGroundVelocity)
        attractor.toBodyFixed(position, bodyRotation, scratchCameraBodyFixed)
        val onGround = attractor.heightAboveTerrain(position, scratchCameraBodyFixed) < WHEEL_SPIN_HEIGHT
        val up = design.orientation.up
        scratchWheelSpin.setTo(up).crossInPlace(scratchGroundVelocity)

        val caps = StackCaps.forDesign(design, catalog)
        // Once for the craft, not once for each of its parts.
        val shrouds = com.rm.apogee.render.ShroudLook.forDesign(design, catalog)
        // How hurt, hot and dented it is, as the server last said.
        val condition = conditions.getOrPut(vessel.id) { VesselCondition.Values() }
        VesselCondition.decode(n, state.condition, condition)
        // Joints near their limit: the parts beyond shudder about the seam, and the seam throws
        // sparks, for everyone watching.
        val strain = strains.getOrPut(vessel.id) { com.rm.apogee.render.StrainLook() }
        val flexing = condition.any && !mapMode &&
            strain.compute(design, defs, condition.load, lastRenderTime, vessel.id.toInt())
        // What comes off the craft (sparks, a thruster's puff) leaves with it, in the ground's
        // frame.
        attractor.surfaceVelocityAt(position, scratchDrift)
        scratchDrift.mulInPlace(-1.0).addInPlace(state.velocity)
        bodyRotation.inverseRotate(scratchDrift, scratchDrift)
        val inAir = attractor.atmosphere != null && attractor.altitudeOf(position) < attractor.atmosphereHeight
        // The wind where the flown craft is, from its replica, also while warp draws it from
        // snapshots. Without it a chute drifting with the wind leaned downwind under warp.
        val windHere = if (predicted || vessel.id == client.controlledVessel) prediction.replica?.air?.let { bodyRotation.rotate(it.wind, Vec3()) } else null
        // Which way an open chute streams: away from the motion through the air.
        val chuteTrail = Vec3().setTo(state.velocity).subInPlace(attractor.surfaceVelocityAt(position, Vec3()))
        windHere?.let { chuteTrail.subInPlace(it) }
        if (chuteTrail.length > 0.5) chuteTrail.normalizeInPlace().negateInPlace() else chuteTrail.setTo(position).normalizeInPlace()
        // Lamps: the Cape's lit after dusk, everything else's as the server says: switched on,
        // whole and powered.
        val worldLamps = vessel.owner == World.WORLD_OWNER && (
            (scratchLamp.setTo(position).normalizeInPlace() dot frameSun) < World.LAMP_DUSK ||
                (attractor.ocean != null && attractor.altitudeOf(position) < -World.LAMP_DEPTH))
        val litParts = if (vessel.owner == World.WORLD_OWNER) null else vessel.latest?.lit
        val scenery = if (!debugHideStaticScenery && vessel.anchored && vessel.owner == World.WORLD_OWNER &&
            vessel.id != client.controlledVessel && !condition.any && !ghost && frameLines.isEmpty()) {
            staticScenery[vessel.id]?.takeIf { it.design === design } ?: run {
                if (staticScenery.size >= 64) staticScenery.clear()
                StaticScenery(vessel.id, design, catalog).also { staticScenery[vessel.id] = it }
            }
        } else null
        for ((index, placed) in design.parts.withIndex()) {
            if (scenery?.append(index, centreOfMass, position, rotation, out, itemPool) == true) continue
            val def = defs[index] ?: continue
            // From the cockpit, the cockpit itself would fill the view.
            if (index == cockpitPart && vessel.id == client.controlledVessel && !mapMode) continue

            if (flexing) strain.apply(index, placed.position, scratch) else scratch.setTo(placed.position)
            scratch.subInPlace(centreOfMass)
            rotation.rotate(scratch, scratch)
            scratch.addInPlace(position)
            val placedRotation = if (flexing) strain.turn[index] * placed.rotation else placed.rotation
            if (flexing && condition.load[index] >= com.rm.apogee.render.StrainLook.SPARKS_FROM && placed.parentIndex in 0 until n) {
                // The seam moves with the part it hangs from.
                strain.apply(placed.parentIndex, strain.seams[index], scratchSeam)
                scratchSeam.subInPlace(centreOfMass)
                rotation.rotate(scratchSeam, scratchSeam).addInPlace(position)
                attractor.toBodyFixed(scratchSeam, bodyRotation, scratchSeam)
                effects?.strain(
                    scratchSeam, scratchDrift, def.jointRadius.coerceAtLeast(0.2),
                    com.rm.apogee.render.StrainLook.sparkRate(condition.load[index].toDouble()), inAir,
                    com.rm.apogee.render.PartModels.bodyColour(placed.partId), animationDt, (vessel.id * 71 + index).toInt(),
                )
            }

            if (frameLines.isNotEmpty() && frameLines.any { (it.vesselA == vessel.id && it.partA == index) || (it.vesselB == vessel.id && it.partB == index) }) {
                lineEnds[lineKey(vessel.id, index)] = scratch.copy() to rotation * placedRotation
            }

            // Every field set afresh, since it's the last part's.
            val anim = scratchAnim.apply {
                deflection = animation.shown.deflection[index]
                steer = animation.shown.steer[index]
                spin = 0.0
                compression = animation.shown.compression[index]
                deploy = animation.shown.deploy[index]
                gimbalPitch = animation.shown.gimbalPitch[index]
                gimbalYaw = animation.shown.gimbalYaw[index]
                hingeSign = 1.0
                flap = animation.shown.flap[index]
                sailAngle = animation.shown.sailAngle[index]
                sailFill = animation.shown.sailFill[index]
                jettisoned = def.module<com.rm.apogee.core.part.Fairing>() != null && index in vessel.activatedParts
            }
            PartModels.alignWheel(def, placed.rotation, design.orientation.forward, design.orientation.up, anim)
            PartModels.alignSurface(def, placed.rotation, scratchOffset.setTo(placed.position).subInPlace(centreOfMass), anim)
            PartModels.alignFlap(placed.rotation, design.orientation.up, anim)
            val wheel = def.module<com.rm.apogee.core.part.Wheel>()
            if (wheel != null && anim.wheelAlign != null) {
                // The rate about this wheel's own axle, as mounted.
                val axle = placed.rotation.rotate(anim.wheelAlign!!.rotate(Vec3(1.0, 0.0, 0.0)))
                val rate = if (onGround) (scratchWheelSpin dot axle) / wheel.radius else 0.0
                animation.spin[index] += rate * animationDt
                // Dust off the tire where it meets the ground.
                if (onGround && !mapMode) {
                    val contact = Vec3().setTo(scratch).addScaledInPlace(position.normalized(), -wheel.radius)
                    effects?.wheelDust(contact, scratchGroundVelocity.length, attractor, bodyRotation, animationDt, (vessel.id * 131 + index).toInt())
                }
            } else if (def.module<com.rm.apogee.core.part.Engine>() != null) {
                // A propeller turns as fast as its engine actually drives it, and an air propeller
                // with its engine off windmills a little.
                val engine = def.module<com.rm.apogee.core.part.Engine>()!!
                var turning = animation.shown.output.getOrElse(index) { 0.0 }
                if (engine.exhaustKind == com.rm.apogee.core.part.Exhaust.PROP && inAir) {
                    turning = maxOf(turning, (scratchGroundVelocity.length / WINDMILL_SPEED).coerceAtMost(WINDMILL_MOST))
                }
                PartModels.blades(def)?.let { blades ->
                    animation.spin[index] += turning * bladeRate(blades.radius) * animationDt
                    if (!mapMode) bladeDisc(out, vessel.id, index, blades, scratch, rotation * placedRotation, null, turning)
                }
            } else if (fresh) def.module<com.rm.apogee.core.part.Rotor>()?.let { rotor ->
                // A rotor turns as fast as it actually is. Close over the ground its downwash
                // raises dust, and it's heard.
                val speed = animation.shown.output.getOrElse(index) { 0.0 }
                val blades = PartModels.blades(def)
                if (speed > 0.0 && blades != null) {
                    // Fuel rotors in ash turn slower, down to ASH_SPIN_LEAST. Drawn only.
                    val ash = if (predicted) prediction.replica?.air?.ash ?: 0.0 else 0.0
                    val ashSpin = easeRotorAshSpin(animation.ashSpin, index, rotor, ash, dragForces, animationDt)
                    animation.spin[index] += speed * ashSpin * bladeRate(blades.radius) * animationDt
                    if (!mapMode) {
                        // The flown craft's main rotor tilts its disc the way it's pulling.
                        val tilt = if (predicted && rotor.cyclic > 0.0) {
                            prediction.replica?.rotorTilt?.takeIf { index * 3 + 2 < it.size && (it[index * 3] != 0.0 || it[index * 3 + 1] != 0.0 || it[index * 3 + 2] != 0.0) }
                                ?.let { t -> rotation.rotate(Vec3(t[index * 3], t[index * 3 + 1], t[index * 3 + 2])).normalizeInPlace() }
                        } else null
                        // The blades tip with it about the hub so they turn inside the tilted disc.
                        if (tilt != null) {
                            val partTurn = rotation * placedRotation
                            val upright = partTurn.rotate(blades.axis).normalizeInPlace()
                            bladeTilt = com.rm.apogee.core.math.quatFromTo(upright, tilt)
                            bladeHub.setTo(partTurn.rotate(blades.centre)).addInPlace(scratch)
                        }
                        bladeDisc(out, vessel.id, index, blades, scratch, rotation * placedRotation, tilt, speed)
                    }
                }
                if (speed > 0.0) {
                    if (!mapMode && !rotor.tail) {
                        val down = (rotation * placedRotation).rotate(rotor.liftDirection).normalizeInPlace().negateInPlace()
                        emitters.add(
                            EngineEmitter(
                                nozzle = scratch.copy(), out = down, radius = rotor.diameter * 0.5, exitRadius = rotor.diameter * 0.5,
                                kind = com.rm.apogee.core.part.Exhaust.PROP, throttle = speed, velocity = state.velocity.copy(),
                                seed = (vessel.id * 31 + index).toInt(),
                            ),
                        )
                    }
                    soundCraft(vessel.id, position, state.velocity, attractor).rotor(speed, rotor.diameter, animation.ashSpin.getOrElse(index) { 1.0 })
                }
            }
            // A thruster block firing: puffs come out opposite its push, with a chuff. The push is
            // in craft axes, from the replica for the flown craft, else the server.
            if (fresh && def.module<com.rm.apogee.core.part.Rcs>() != null) {
                val base = index * 3
                val push = animation.target.rcs
                if (base + 2 < push.size) {
                    scratchRcs.setTo(push[base], push[base + 1], push[base + 2])
                    val strength = scratchRcs.length.coerceAtMost(1.0)
                    if (strength > 0.02) {
                        soundCraft(vessel.id, position, state.velocity, attractor).rcs(strength)
                        if (!mapMode) {
                            // Out the way the gas goes: against the push, in the body's frame.
                            rotation.rotate(scratchRcs, scratchRcs).mulInPlace(-1.0 / strength)
                            bodyRotation.inverseRotate(scratchRcs, scratchRcs)
                            attractor.toBodyFixed(scratch, bodyRotation, scratchRcsAt)
                            effects?.rcsPuff(scratchRcsAt, scratchRcs, scratchDrift, strength, inAir, animationDt, (vessel.id * 97 + index).toInt())
                        }
                    }
                }
            }
            // A lit engine leaves a flame and smoke behind it.
            def.module<com.rm.apogee.core.part.Engine>()?.let { engine ->
                // The replica matches this design only while the part counts agree. Actual output
                // (none when dry) comes from the replica for the flown craft, else the server's
                // pose.
                val output = if (fresh) animation.target.output.getOrElse(index) { 0.0 } else 0.0
                if (output > 0.01) {
                    val heard = soundCraft(vessel.id, position, state.velocity, attractor)
                    if (engine.solid) {
                        heard.solid(output, maxOf(engine.thrustVacuum, engine.thrustSeaLevel))
                    } else {
                        heard.engine(
                            engine.exhaustKind, output, maxOf(engine.thrustVacuum, engine.thrustSeaLevel),
                            SoundScene.vacuumBuilt(engine.thrustSeaLevel, engine.thrustVacuum),
                        )
                    }
                    val partRotation = rotation * placedRotation
                    val mesh = def.mesh
                    val half = when (mesh) {
                        is com.rm.apogee.core.part.MeshSpec.Cylinder -> mesh.height * 0.5
                        is com.rm.apogee.core.part.MeshSpec.Cone -> mesh.height * 0.5
                        is com.rm.apogee.core.part.MeshSpec.Box -> mesh.height * 0.5
                        else -> 0.5
                    }
                    val radius = when (mesh) {
                        is com.rm.apogee.core.part.MeshSpec.Cylinder -> mesh.radius
                        is com.rm.apogee.core.part.MeshSpec.Cone -> mesh.bottomRadius
                        else -> 0.4
                    }
                    val thrust = engine.thrustDirection
                    val local = engine.waterProp?.copy() ?: Vec3(-thrust.x * half, -thrust.y * half, -thrust.z * half)
                    emitters.add(
                        EngineEmitter(
                            nozzle = partRotation.rotate(local).addInPlace(scratch),
                            out = partRotation.rotate(Vec3(-thrust.x, -thrust.y, -thrust.z)).normalizeInPlace(),
                            radius = radius * 0.8,
                            exitRadius = radius,
                            kind = engine.exhaustKind,
                            throttle = output,
                            velocity = state.velocity.copy(),
                            seed = (vessel.id * 31 + index).toInt(),
                            solid = engine.solid,
                        ),
                    )
                }
            }
            anim.spin = animation.spin[index] % (2 * Math.PI)
            // An open chute: its canopy, on its lines.
            def.module<com.rm.apogee.core.part.Parachute>()?.let { parachute ->
                val open = if (fresh) animation.shown.deploy.getOrElse(index) { 0.0 } else 0.0
                if (open > 0.01 && !mapMode) {
                    val chuteRadius = com.rm.apogee.render.ChuteLook.radius(parachute.deployedDragCoefficient * def.referenceArea)
                    // The flown craft's chute: widen the view once to take the canopy in.
                    if (vessel.id == client.controlledVessel && !framedChute) {
                        framedChute = true
                        camera.frameAtLeast(chuteRadius * 3.0)
                    }
                    // Sized by its drag: a small drogue, then the full canopy.
                    com.rm.apogee.render.ChuteLook.append(
                        scratch, chuteTrail, kotlin.math.sqrt(com.rm.apogee.core.part.Parachute.dragShare(open.coerceAtMost(1.0))),
                        com.rm.apogee.render.ChuteLook.radius(parachute.deployedDragCoefficient * def.referenceArea),
                        vessel.id * 131 + index, out,
                    )
                }
            }

            // A set sail (the throttle is the sheet) with the wind gone out of it flogs, louder the
            // bigger.
            def.module<com.rm.apogee.core.part.Sail>()?.let { sail ->
                if (fresh && !mapMode && state.throttle > SAIL_SET) {
                    // How full it is for how far the sheet lets it out, so a reefed sail drawing
                    // well is quiet.
                    val empty = 1.0 - (animation.shown.sailFill.getOrElse(index) { 1.0 } / state.throttle).coerceIn(0.0, 1.0)
                    val flog = empty * (sail.area / SAIL_BIG).coerceAtMost(1.0)
                    soundCraft(vessel.id, position, state.velocity, attractor).let { it.luff = maxOf(it.luff, flog) }
                }
            }

            val partRotation = scratchPartRotation.setTo(rotation).mulInPlace(placedRotation)
            val body = com.rm.apogee.render.PartModels.bodyColour(placed.partId)
            leaves.clear()
            PartModels.expand(def, caps[index], anim, leaves)
            val shroud = shrouds.getOrNull(index)
            shroud?.let { com.rm.apogee.render.ShroudLook.leaf(def, placed, it)?.let(leaves::add) }
            // A shell shed as this part's stage dropped splits and falls away, once. Not for a
            // locally staged copy the server hasn't confirmed, since its place is a guess.
            val shed = placed.shroud
            if (shroud == null && shed != null && !mapMode) {
                if (vessel.id < 0) com.rm.apogee.render.ShroudLook.leaf(def, placed, shed)?.let(leaves::add)
                else shedShroud(vessel.id, index, def, shed, scratch, rotation * placedRotation, state.velocity, attractor,
                    RenderItem.partKey(vessel.id, partIdentity(placed), 0))
            }
            val health = if (condition.any) condition.health[index] else 1f
            val heat = if (condition.any) condition.temperature[index] else 0f
            val dent = if (condition.any) ConditionLook.dent(condition.crumple, index * 3) else null
            // Badly hurt, it burns, in air only.
            if (health < BURNING_HEALTH && !mapMode && attractor.atmosphere != null &&
                attractor.altitudeOf(scratch) < attractor.atmosphereHeight * 0.6
            ) {
                attractor.toBodyFixed(scratch, bodyRotation, scratchBurn)
                effects?.burn(scratchBurn, 2.0 * def.jointRadius, animationDt, (vessel.id * 53 + index).toInt())
                soundCraft(vessel.id, position, state.velocity, attractor).burning++
            }
            // A lamp's lights, when lit, and flashing if it's a strobe.
            val lampModule = def.module<com.rm.apogee.core.part.Lamp>()?.takeIf { worldLamps || litParts?.contains(index) == true }
                ?.takeIf { it.blink <= 0.0 || flashOn(it.blink, vessel.id * 31 + index) }
            val lamp = lampModule != null
            // Only warm and white light anything round them; the rest only glow.
            val reach = lampModule?.takeIf { it.glow == com.rm.apogee.core.part.LampGlow.WARM || it.glow == com.rm.apogee.core.part.LampGlow.WHITE }?.reach ?: 0.0
            val glowColour = lampModule?.let { lampColour(it.glow) } ?: LAMP_COLOUR
            var glows = 0
            scratchGlow.setTo(0.0, 0.0, 0.0)
            val sock = placed.partId == WINDSOCK_PART
            val tipped = bladeTilt
            bladeTilt = null
            // The same for every piece of the part.
            val identity = partIdentity(placed)
            val decal = if (placed.partId.startsWith(PAINT_PART)) PAINT_DECAL else 0
            for (piece in leaves.indices) {
                val leaf = leaves[piece]
                val lit = lamp && leaf.tint == com.rm.apogee.core.part.Tint.LIGHT
                val base = when {
                    lit -> glowColour
                    // Someone in a suit wears their player's stripe and their own visor.
                    vessel.stripe >= 0 && leaf.tint == com.rm.apogee.core.part.Tint.ACCENT -> com.rm.apogee.render.SuitColours.stripe(vessel.stripe)
                    vessel.visor >= 0 && leaf.tint == com.rm.apogee.core.part.Tint.GLASS -> com.rm.apogee.render.SuitColours.visor(vessel.visor)
                    else -> PartModels.colour(leaf.tint, body)
                }
                val leafPosition = if (dent == null) leaf.position
                    else Vec3(leaf.position.x * dent.x, leaf.position.y * dent.y, leaf.position.z * dent.z)
                val item = itemPool.take()
                val leafWorld = partRotation.rotate(leafPosition, item.position).addInPlace(scratch)
                val leafRotation = item.rotation.setTo(partRotation).mulInPlace(leaf.rotation)
                if (tipped != null && leaf.spinning) {
                    tipped.rotate(leafWorld.subInPlace(bladeHub), leafWorld).addInPlace(bladeHub)
                    leafRotation.setTo(scratchLeafTurn.setTo(tipped).mulInPlace(leafRotation))
                }
                if (sock && piece == WINDSOCK_PIECE) {
                    // Blown out downwind from the top of the mast, hanging lower in a lighter wind.
                    val pivot = partRotation.rotate(WINDSOCK_PIVOT.copy()).addInPlace(scratch)
                    val axis = leafRotation.rotate(Vec3.unitY(), Vec3())
                    val hang = windsockHang(position, bodyRotation)
                    leafRotation.setTo(com.rm.apogee.core.math.quatFromTo(axis, hang) * leafRotation)
                    leafWorld.setTo(pivot.addScaledInPlace(hang, WINDSOCK_REACH))
                }
                if (lit && reach > 0.0) { scratchGlow.addInPlace(leafWorld); glows++ }
                out.add(
                    item.refill(
                        caps = leaf.caps,
                        shape = leaf.shape,
                        color = (if (condition.any && !lit) ConditionLook.colour(base, health, heat) else base)
                            .let { if (ghost) it.copyOf().also { faint -> faint[3] *= GHOST_ALPHA } else it },
                        // Lit, a lamp's glare makes it look bigger than it is.
                        scale = if (lit) LAMP_GLARE else dent?.let { ConditionLook.inLeaf(it, leaf.rotation) },
                        ambient = if (lit) 1.2f else if (condition.any) ConditionLook.ambient(0.28f, heat) else 0.28f,
                        wrap = false,
                        key = RenderItem.partKey(vessel.id, identity, piece),
                        // Runway paint lies on the paving, over it.
                        decal = decal,
                    )
                )
            }
            if (glows > 0) {
                scratchGlow.mulInPlace(1.0 / glows)
                // Aimed, so the light stands out in front over the middle of the pool it throws.
                val aim = lampModule?.aim ?: 0.0
                if (aim > 0.0) {
                    val front = partRotation.rotate(Vec3.unitZ())
                    val up = scratch.normalized()
                    front.addScaledInPlace(up, -(front dot up))
                    if (front.length > 1e-3) scratchGlow.addScaledInPlace(front.normalizeInPlace(), aim)
                }
                attractor.toBodyFixed(scratchGlow, bodyRotation, scratchGlow)
                // A beam: which way, body-fixed, and how wide.
                val cone = lampModule?.cone ?: 0.0
                val beam = if (cone > 0.0) {
                    val local = lampModule?.beam?.let { Vec3(it.x, it.y, it.z) } ?: Vec3.unitZ()
                    val world = partRotation.rotate(local).normalizeInPlace()
                    bodyRotation.inverseRotate(world, scratchBeam)
                } else null
                if (LAMP_FLOATS * lampCount + LAMP_FLOATS > lamps.size) lamps = lamps.copyOf(lamps.size * 2)
                if (lampCount >= lampKeys.size) lampKeys = lampKeys.copyOf(lampKeys.size * 2)
                lampKeys[lampCount] = RenderItem.partKey(vessel.id, identity, 0)
                val o = LAMP_FLOATS * lampCount
                lamps[o] = scratchGlow.x
                lamps[o + 1] = scratchGlow.y
                lamps[o + 2] = scratchGlow.z
                lamps[o + 3] = reach
                lamps[o + 4] = beam?.x ?: 0.0
                lamps[o + 5] = beam?.y ?: 0.0
                lamps[o + 6] = beam?.z ?: 0.0
                // The cosine of the beam's edge; past -1 lights all round.
                lamps[o + 7] = if (beam != null) kotlin.math.cos(Math.toRadians(cone)) else -2.0
                lampCount++
            }
        }

        // The air it pushes through, made visible: vapour and re-entry glow.
        if (!mapMode) {
            val throughAir = Vec3().setTo(state.velocity).subInPlace(attractor.surfaceVelocityAt(position, Vec3()))
            windHere?.let { throughAir.subInPlace(it) }
            // Where the craft meets the air first and how thick it is there, for the vapour collar
            // and shock on the nose. The tip is the leading part's end on its own axis.
            val nose = Vec3().setTo(position)
            val back = Vec3()
            var girth = 0.5
            val speed = throughAir.length
            val aeroParts = ArrayList<AeroPart>()
            if (speed > 1.0) {
                val ahead = Vec3().setTo(throughAir).mulInPlace(1.0 / speed)
                var lead = -Double.MAX_VALUE
                val offset = Vec3()
                val axis = Vec3()
                for ((index, placed) in design.parts.withIndex()) {
                    val def = defs[index] ?: continue
                    val (half, radius) = when (val mesh = def.mesh) {
                        is com.rm.apogee.core.part.MeshSpec.Cylinder -> mesh.height * 0.5 to mesh.radius
                        is com.rm.apogee.core.part.MeshSpec.Cone -> mesh.height * 0.5 to maxOf(mesh.topRadius, mesh.bottomRadius)
                        is com.rm.apogee.core.part.MeshSpec.Sphere -> mesh.radius to mesh.radius
                        is com.rm.apogee.core.part.MeshSpec.Box -> mesh.height * 0.5 to 0.0
                    }
                    if (def.module<com.rm.apogee.core.part.AeroSurface>() == null && radius > girth) girth = radius
                    rotation.rotate(offset.setTo(placed.position).subInPlace(centreOfMass), offset)
                    (rotation * placed.rotation).rotate(Vec3.unitY(), axis)
                    if (Effects.showsShape(speed)) aeroPart(def, rotation * placed.rotation, Vec3().setTo(position).addInPlace(offset))?.let { aeroParts += it }
                    if ((axis dot ahead) < 0.0) axis.negateInPlace()
                    val tip = offset.addScaledInPlace(axis, half)
                    val reach = tip dot ahead
                    if (reach > lead) {
                        lead = reach
                        nose.setTo(position).addInPlace(tip)
                        back.setTo(axis).negateInPlace()
                    }
                }
            }
            effects?.aero(
                position, throughAir, designRadii.of(design), attractor, bodyRotation,
                animationDt, lastRenderTime, vessel.id.toInt(), out, nose, girth, back.takeIf { it.lengthSq > 0.5 },
                aeroParts,
            )
        }
    }

    /**
     * A craft's bounds for leaving it out of the frame: [radius] about [centre] (its design's centre
     * of mass), the furthest its lamps light, its chutes, and the shells it has shed.
     */
    private class CullBounds(val centre: Vec3, val radius: Double, val lampReach: Double, val chutes: IntArray, val shells: IntArray)
    private val cullBounds = com.rm.apogee.platform.identityMapOf<CraftDesign, CullBounds>()
    private val craftVisibility = com.rm.apogee.render.CraftVisibility()
    private val scratchCull = Vec3()
    private val cullLeaves = ArrayList<PartModels.Leaf>()
    /** Perf-build comparison switch: draws every craft, in sight or not. */
    @Volatile var debugNoCraftCulling = false

    private fun cullBoundsOf(design: CraftDesign): CullBounds = cullBounds[design] ?: run {
        if (cullBounds.size >= 256) cullBounds.clear()
        val centre = designCentreOfMass(design)
        val shrouds = com.rm.apogee.render.ShroudLook.forDesign(design, catalog)
        var radius = 1.0
        var reach = 0.0
        val chutes = ArrayList<Int>()
        val shells = ArrayList<Int>()
        for ((index, placed) in design.parts.withIndex()) {
            if (placed.shroud != null && shrouds.getOrNull(index) == null) shells += index
            val def = catalog[placed.partId] ?: continue
            cullLeaves.clear()
            PartModels.expand(def, 0, null, cullLeaves)
            var bound = PartModels.boundingRadius(def.mesh)
            for (leaf in cullLeaves) bound = maxOf(bound, leaf.position.length + PartModels.boundingRadius(leaf.shape))
            def.module<com.rm.apogee.core.part.Lamp>()?.let { bound *= LAMP_GLARE.x; reach = maxOf(reach, it.reach) }
            if (def.module<com.rm.apogee.core.part.Parachute>() != null) chutes += index
            radius = maxOf(radius, placed.position.distanceTo(centre) + bound)
        }
        // Moving parts (legs, gear, sails) can reach past their still shape.
        CullBounds(centre, radius * CULL_SLACK + 1.0, reach, chutes.toIntArray(), shells.toIntArray()).also { cullBounds[design] = it }
    }

    /**
     * Whether [vessel] can be left out of this frame: too small to see, behind the world the camera
     * is at, or well outside the view. Flames, smoke, sparks and sound are made while drawing, so a
     * craft with any of them going is only left out from far off. Lit lamps count as far as they
     * reach. Never the flown craft, a staged piece or a craft on a winch line.
     */
    private fun leftOut(
        vessel: ClientVessel, state: VesselKinematics, centreOfMass: Vec3, position: Vec3,
        attractor: CelestialBody, pose: VesselPose.Values, fresh: Boolean,
    ): Boolean {
        if (debugNoCraftCulling || mapMode) return false
        val id = vessel.id
        if (id < 0 || id == client.controlledVessel) return false
        if (frameLines.isNotEmpty() && frameLines.any { it.vesselA == id || it.vesselB == id }) return false
        val design = vessel.design
        val bounds = cullBoundsOf(design)
        var radius = bounds.radius + centreOfMass.distanceTo(bounds.centre)
        if (vessel.owner == World.WORLD_OWNER || !vessel.latest?.lit.isNullOrEmpty()) radius += bounds.lampReach
        val heightPx = frameBus.viewHeight.takeIf { it > 0 } ?: CULL_HEIGHT_PX
        val aspect = if (frameBus.viewWidth > 0 && frameBus.viewHeight > 0) frameBus.viewWidth.toDouble() / heightPx else CULL_ASPECT
        val own = system.bodies[state.referenceBodyId] ?: attractor
        val moving = own.surfaceVelocityAt(state.position, scratchCull).subInPlace(state.velocity).length >= QUIET_SPEED
        val quiet = state.throttle <= 0.0 && state.condition.isEmpty() && !moving && !(fresh && busy(pose, bounds.chutes))
        val seen = if (quiet) {
            val ground = attractor.radius - maxOf(attractor.terrain?.maxElevation ?: 0.0, 0.0) - HORIZON_DEPTH
            craftVisibility.visible(position, radius, cameraPosition, cameraRotation, FRAME_FOV_Y, aspect, heightPx, ground)
        } else {
            position.distanceTo(cameraPosition) <= ACTIVE_REACH ||
                craftVisibility.visible(position, radius + EFFECT_REACH, cameraPosition, cameraRotation, FRAME_FOV_Y, aspect, heightPx, 0.0)
        }
        if (seen) return false
        // A shell shed while out of sight isn't split off later, when it comes back.
        for (index in bounds.shells) shedShells.add(id * 4_096L + index)
        return true
    }

    /** An engine or rotor turning, a thruster block puffing or a chute open, by [pose]. */
    private fun busy(pose: VesselPose.Values, chutes: IntArray): Boolean {
        for (o in pose.output) if (o > 0.01) return true
        for (r in pose.rcs) if (kotlin.math.abs(r) > 0.01) return true
        for (index in chutes) if (pose.deploy.getOrElse(index) { 0.0 } > 0.01) return true
        return false
    }

    /** A part's shape as the air meets it, at [centre] turned by [turn], or null if it's too small to show. */
    private fun aeroPart(def: com.rm.apogee.core.part.PartDef, turn: Quat, centre: Vec3): AeroPart? {
        val wing = def.module<com.rm.apogee.core.part.AeroSurface>() != null
        val (halves, round) = when (val mesh = def.mesh) {
            is com.rm.apogee.core.part.MeshSpec.Cylinder -> Vec3(mesh.radius, mesh.height * 0.5, mesh.radius) to true
            is com.rm.apogee.core.part.MeshSpec.Cone -> maxOf(mesh.topRadius, mesh.bottomRadius).let { Vec3(it, mesh.height * 0.5, it) } to true
            is com.rm.apogee.core.part.MeshSpec.Sphere -> Vec3(mesh.radius, mesh.radius, mesh.radius) to true
            is com.rm.apogee.core.part.MeshSpec.Box -> Vec3(mesh.width * 0.5, mesh.height * 0.5, mesh.depth * 0.5) to false
        }
        if (maxOf(halves.x, halves.y, halves.z) < 0.1) return null
        return AeroPart(centre, turn.rotate(Vec3.unitX()), turn.rotate(Vec3.unitY()), turn.rotate(Vec3.unitZ()), halves, round, wing)
    }

    /** Which part this is, in a way staging doesn't change: its kind and place in the design. */
    private fun partIdentity(placed: com.rm.apogee.core.craft.PlacedPart): Int {
        val p = placed.position
        var h = placed.partId.hashCode()
        h = h * 31 + kotlin.math.round(p.x * 1_000.0).toInt()
        h = h * 31 + kotlin.math.round(p.y * 1_000.0).toInt()
        h = h * 31 + kotlin.math.round(p.z * 1_000.0).toInt()
        return h
    }

    /**
     * How far the craft's lowest point is below its centre, in metres: negative, along [up] in
     * world axes. The height readout uses it so AGL is the gap under the craft. Uses the renderer's
     * centre so number and picture agree.
     */
    private fun lowestPointOffset(design: CraftDesign, rotation: Quat, up: Vec3, centre: Vec3 = designCentreOfMass(design)): Double {
        var lowest = 0.0
        for (placed in design.parts) {
            val def = catalog[placed.partId] ?: continue
            for (local in def.contactPoints) {
                placed.rotation.rotate(local, scratchLowest)
                scratchLowest.addInPlace(placed.position).subInPlace(centre)
                rotation.rotate(scratchLowest, scratchLowest)
                val along = scratchLowest dot up
                if (along < lowest) lowest = along
            }
        }
        return lowest
    }

    private val scratchLowest = Vec3()
    private val scratchUp = Vec3()
    private val scratchNeighbour = Vec3()
    private val scratchPosition = Vec3()

    /**
     * Whether another craft is close and still enough to weld to, from the client's view. The
     * server checks again.
     */
    @Volatile
    var joinable: Boolean = false
        private set

    private var joinFocus = -1L
    private var joinParts = -1

    /** When each craft first showed up already beside the flown one (just parted from it), or 0. */
    private val firstSeenNear = HashMap<Long, Long>()

    private fun neighbourInWeldingRange(
        focus: ClientVessel,
        state: com.rm.apogee.core.world.VesselKinematics,
    ): Boolean {
        val reach = designReach(focus.design)
        val now = System.nanoTime()
        // A different craft in hand (dropped stage, undocked ring, switch) starts afresh. Whatever
        // is beside it now was just parted from it, or left there.
        if (joinFocus != focus.id || joinParts != focus.design.parts.size) {
            joinFocus = focus.id; joinParts = focus.design.parts.size
            firstSeenNear.clear()
        }
        val hitched = client.latestSnapshot?.hitches.orEmpty()
        // Not what it stands on (a plane on a carrier) or, flying the deck, what stands on it.
        val systems = client.systems?.takeIf { it.vessel == focus.id }
        val deck = systems?.standingOn ?: -1L
        val riders = systems?.riders.orEmpty()
        for (other in client.vessels) {
            if (other.id == focus.id) continue
            if (other.id == deck || other.id in riders) continue
            // The Cape's own buildings are nobody's to weld to.
            if (other.owner == World.WORLD_OWNER) continue
            // Brought to the same moment as ours, as for docking. A snapshot apart at orbital speed
            // is tens of metres.
            val seen = other.observed ?: continue
            val theirs = seen.kinematics
            val lag = (focus.observed?.time ?: seen.time) - seen.time
            val theirPosition = scratchPosition.setTo(theirs.position).addScaledInPlace(theirs.velocity, lag)
            // Towed or towing, so it's joined already, by the hitch.
            if (hitched.any { (it.vesselA == focus.id && it.vesselB == other.id) || (it.vesselB == focus.id && it.vesselA == other.id) }) continue
            // Not a stage just let go of, or the button would blink while it drifts off.
            val born = firstSeenNear.getOrPut(other.id) {
                if (theirPosition.distanceTo(state.position) < reach + designReach(other.design) + 20.0) now else 0L
            }
            if (born != 0L && now - born < JUST_PARTED_NANOS) continue
            scratchNeighbour.setTo(state.position).subInPlace(theirPosition)
            if (scratchNeighbour.length > reach + designReach(other.design)) continue
            // Nor one let go of that's still burning, pushing the flown one while its tanks last.
            if (born != 0L && (theirs.throttle > 0.0 || solidBurning(other.design, theirs.pose))) continue
            scratchNeighbour.setTo(state.velocity).subInPlace(theirs.velocity)
            if (scratchNeighbour.length > World.JOIN_MAX_CLOSING_SPEED) continue
            return true
        }
        return false
    }

    /** Whether a solid motor in [design] is burning, by the server's [pose]. */
    private fun solidBurning(design: CraftDesign, pose: ByteArray): Boolean {
        val defs = solidDefs(design) ?: return false
        if (!VesselPose.decode(defs, pose, solidPose)) return false
        for ((index, def) in defs.withIndex()) {
            if (def.module<com.rm.apogee.core.part.Engine>()?.solid == true && solidPose.output.getOrElse(index) { 0.0 } > 0.01) return true
        }
        return false
    }

    private val solidPose = VesselPose.Values()

    /** Each design's part defs if it has a solid motor, else nothing, worked out once. Frame-build thread only. */
    private val designSolids = com.rm.apogee.platform.identityMapOf<CraftDesign, List<com.rm.apogee.core.part.PartDef>>()
    private val noSolids = emptyList<com.rm.apogee.core.part.PartDef>()

    private fun solidDefs(design: CraftDesign): List<com.rm.apogee.core.part.PartDef>? {
        val known = designSolids[design] ?: run {
            if (designSolids.size >= 256) designSolids.clear()
            val defs = design.parts.map { catalog[it.partId] ?: return null }
            val found = if (defs.any { it.module<com.rm.apogee.core.part.Engine>()?.solid == true }) defs else noSolids
            designSolids[design] = found
            found
        }
        return known.takeIf { it !== noSolids }
    }

    /** Each design's [designReach], worked out once since designs never change. Frame-build thread only. */
    private val designReaches = com.rm.apogee.platform.identityMapOf<CraftDesign, Double>()

    /** Roughly how far this design reaches from its centre, in metres. Frame-build thread only. */
    private fun designReach(design: CraftDesign): Double = designReaches[design] ?: run {
        if (designReaches.size >= 256) designReaches.clear()
        workOutReach(design).also { designReaches[design] = it }
    }

    private fun workOutReach(design: CraftDesign): Double {
        val centre = designCentreOfMass(design)
        var furthest = 0.0
        for (placed in design.parts) {
            val def = catalog[placed.partId] ?: continue
            scratchNeighbour.setTo(placed.position).subInPlace(centre)
            val reach = scratchNeighbour.length + def.boundsHalfExtents.length
            if (reach > furthest) furthest = reach
        }
        return furthest
    }

    /**
     * The design's centre of mass from dry masses. The server doesn't send the true centre with
     * propellant, so this can be tens of centimetres off along the axis. The real fix is a
     * kinematics field.
     */
    /**
     * Where [design]'s centre of mass is now, for craft [id] in [state]: the replica's for the craft
     * being flown, the server's for the rest. Worked out with full tanks, a stage that had burnt its
     * fuel was drawn metres off where it really was.
     */
    private fun liveCentreOfMass(id: Long, design: CraftDesign, state: VesselKinematics?): Vec3 {
        if (id == client.controlledVessel) {
            prediction.replica?.takeIf { prediction.isReady && it.defs.size == design.parts.size }?.let { return it.centerOfMass() }
        }
        return state?.centreOfMass?.copy() ?: designCentreOfMass(design)
    }

    private fun designCentreOfMass(design: CraftDesign): Vec3 = designRadii.centreOfMass(design)



    /**
     * How fast blades [radius] metres long are drawn turning at full speed, in rad/s. Slower than
     * real, which strobes on a screen. Big ones turn slower.
     */
    private fun bladeRate(radius: Double): Double = (BLADE_RATE_SCALE / (radius + 1.0)).coerceIn(BLADE_RATE_LEAST, BLADE_RATE_MOST)

    /**
     * The blur of fast blades as a see-through disc, fading in past a third of full [speed]. Faces
     * along [tilt] when given (a main rotor's lift), else the blades' axis.
     */
    private fun bladeDisc(
        out: MutableList<RenderItem>, vesselId: Long, index: Int, blades: PartModels.Blades,
        partPosition: Vec3, partRotation: Quat, tilt: Vec3?, speed: Double,
    ) {
        val alpha = DISC_ALPHA * smooth01((speed - DISC_FROM) / (1.0 - DISC_FROM))
        if (alpha < 0.01) return
        val centre = partRotation.rotate(blades.centre).addInPlace(partPosition)
        val axis = tilt ?: partRotation.rotate(blades.axis).normalizeInPlace()
        out.add(
            RenderItem(
                shape = BLADE_DISC, position = centre,
                rotation = com.rm.apogee.core.math.quatFromTo(Vec3.unitY(), axis),
                color = floatArrayOf(0.34f, 0.35f, 0.37f, alpha.toFloat()),
                caps = 0, scale = Vec3(blades.radius, 1.0, blades.radius), ambient = 0.5f,
                key = RenderItem.effectKey(-1_000L - vesselId * 1_024L - index, 5),
            ),
        )
    }

    private fun smooth01(x: Double): Double { val t = x.coerceIn(0.0, 1.0); return t * t * (3 - 2 * t) }

    companion object {
        /** FLAMEOUT shows with the throttle at least this open and an engine giving under this share of its thrust. */
        const val FLAMEOUT_THROTTLE = 0.05
        const val FLAMEOUT_LEFT = 0.1

        /** Rotors on fuel never fall below 0.4 of their push, so they show ROTOR LOW under this share instead. */
        const val ROTOR_CHOKED = 0.5

        /** The share of full turn rate a fuel rotor is drawn at with all its ash push gone (0.4 left), and the seconds it takes to change. */
        const val ASH_SPIN_LEAST = 0.65
        const val ASH_SPIN_EASING = 0.6

        /** Keeps surviving parts' animation through staging, whose parent indices change. */
        fun remapPartAnimation(previous: com.rm.apogee.core.craft.CraftDesign?, design: com.rm.apogee.core.craft.CraftDesign, values: DoubleArray, initial: Double): DoubleArray {
            val old = previous?.parts ?: emptyList()
            val used = BooleanArray(old.size)
            return DoubleArray(design.parts.size) { i ->
                val part = design.parts[i]
                val before = old.indices.firstOrNull { j ->
                    !used[j] && old[j].partId == part.partId && old[j].position == part.position && old[j].rotation == part.rotation
                }
                if (before == null) initial else {
                    used[before] = true
                    values.getOrElse(before) { initial }
                }
            }
        }

        /** The drawn turn rate of a fuel rotor in [ash]: 1 in clean air, [ASH_SPIN_LEAST] at the push floor. */
        fun rotorAshSpin(ash: Double, forces: com.rm.apogee.core.world.Forces): Double {
            if (ash <= 0.0) return 1.0
            val left = forces.rotorAshLeft(ash)
            return ASH_SPIN_LEAST + (1.0 - ASH_SPIN_LEAST) * ((left - 0.4) / 0.6).coerceIn(0.0, 1.0)
        }

        /**
         * Eases part [index]'s drawn ash spin in [spins] toward [rotorAshSpin] over [dt] and
         * returns it. Electric rotors stay at 1 and leave their slot alone.
         */
        fun easeRotorAshSpin(spins: DoubleArray, index: Int, rotor: com.rm.apogee.core.part.Rotor, ash: Double, forces: com.rm.apogee.core.world.Forces, dt: Double): Double {
            if (index !in spins.indices) return 1.0
            if (rotor.propellant == com.rm.apogee.core.part.ResourceType.ELECTRIC_CHARGE) return 1.0
            val aim = rotorAshSpin(ash, forces)
            spins[index] += (aim - spins[index]) * (dt / ASH_SPIN_EASING).coerceIn(0.0, 1.0)
            return spins[index]
        }

        /** Whether [craft] has an air-breathing jet lit with the throttle up and choked by ash. */
        fun flamedOut(craft: com.rm.apogee.core.craft.Vessel, forces: com.rm.apogee.core.world.Forces): Boolean {
            if (craft.control.throttle < FLAMEOUT_THROTTLE || craft.air.ash <= 0.0) return false
            return craft.activeEngines().any { i ->
                val engine = craft.defs[i].module<com.rm.apogee.core.part.Engine>()
                engine != null && forces.ashChoke(engine, craft.air.ash) < FLAMEOUT_LEFT
            }
        }

        /** Whether [craft] has a rotor on fuel, throttle up and choked by ash. */
        fun rotorLow(craft: com.rm.apogee.core.craft.Vessel, forces: com.rm.apogee.core.world.Forces): Boolean {
            if (craft.control.throttle < FLAMEOUT_THROTTLE || craft.air.ash <= 0.0) return false
            if (forces.rotorAshLeft(craft.air.ash) >= ROTOR_CHOKED) return false
            return craft.defs.any { def ->
                val rotor = def.module<com.rm.apogee.core.part.Rotor>()
                rotor != null && rotor.propellant != com.rm.apogee.core.part.ResourceType.ELECTRIC_CHARGE
            }
        }

        /** A lamp's light, lit: warm white, and drawn this much larger for its glare. */
        val LAMP_COLOUR = floatArrayOf(1.0f, 0.9f, 0.62f, 1.0f)
        val LAMP_WHITE = floatArrayOf(0.95f, 0.97f, 1.0f, 1.0f)
        val LAMP_RED = floatArrayOf(1.0f, 0.12f, 0.08f, 1.0f)
        val LAMP_GREEN = floatArrayOf(0.15f, 1.0f, 0.3f, 1.0f)
        val LAMP_ISOTOPE = floatArrayOf(0.62f, 1.0f, 0.35f, 1.0f)

        /** Floats a lamp takes in the lamps list. See [WorldView.lamps]. */
        const val LAMP_FLOATS = com.rm.apogee.render.WorldView.LAMP_FLOATS

        /** How much of each beat a strobe or beacon is lit. */
        const val FLASH_SHARE = 0.12
        val LAMP_GLARE = Vec3(2.0, 2.0, 2.0)

        /**
         * Path points kept for touching the map, and how near a finger has to be to take hold, in
         * px.
         */
        private const val MAP_SAMPLES = 256
        private const val MAP_GRAB_PIXELS = 60f

        /** The parts of building a frame that "debug-perf-build" times, in order. */
        val BUILD_PARTS = arrayOf("setup", "craft", "terrain", "docking", "near", "clouds", "sea", "listener", "effects", "sound", "particles", "plans", "publish", "camera", "vessels", "panels", "paving", "lines", "lights", "(advance)", "(reconcile)")

        /** Target ids at and below this are bodies, by their place in [targetBodies]. */
        const val BODY_TARGET = -100L

        /**
         * Edited burns are sent at most this often, and followed over the server's for this long
         * after.
         */
        private const val BURN_SEND_NANOS = 200_000_000L
        private const val BURN_EDIT_HOLD_NANOS = 3_000_000_000L
        /** Warping to a place on the path stops this many seconds before it. A burn has its own, see [BurnReadout.lead]. */
        private const val WARP_LEAD = 45.0

        /** Coming down means falling faster than this, in m/s. */
        private const val LANDING_FALLING = 1.0

        /**
         * The approach lights: metres out from the runway's edge to the first, between them, and up
         * off the ground; how much bigger they're drawn per metre away; their look; draw key.
         */
        private const val PAPI_CLEAR = 15.0
        private const val PAPI_SPACING = 9.0
        private const val PAPI_HEIGHT = 0.6
        private const val PAPI_GLARE = 0.0012
        private val PAPI_LIGHT = com.rm.apogee.core.part.MeshSpec.Sphere(0.5)
        private val PAPI_WHITE = floatArrayOf(1.0f, 0.97f, 0.9f, 1f)
        private val PAPI_RED = floatArrayOf(1.0f, 0.12f, 0.08f, 1f)
        private const val PAPI_KEY = -78L

        /**
         * The map's current arrows: colour, lift off the datum, longest as a share of the gap to
         * the next, and the speed in m/s drawn longest and brightest.
         */
        private val CURRENT_COLOR = floatArrayOf(0.35f, 0.88f, 0.82f, 1f)
        private const val CURRENT_LIFT = 1.0005
        private const val CURRENT_ARROW = 0.85
        private const val CURRENT_FAST = 0.8

        /** Throttle over which a sail counts as set, and the sail area, in m², that flogs loudest. */
        private const val SAIL_SET = 0.02
        private const val SAIL_BIG = 20.0

        /** A winch line: how many straight pieces, how thick, its colour, and its draw keys. */
        private const val LINE_PIECES = 8
        private val WINCH_LINE = com.rm.apogee.core.part.MeshSpec.Cylinder(radius = 0.015, height = 1.0)
        private val WINCH_LINE_COLOUR = floatArrayOf(0.12f, 0.12f, 0.13f, 1f)
        private const val LINE_KEY = -79_000L

        /** The highest over the runway, in metres, the approach cue shows. */
        private const val APPROACH_HIGHEST = 3_000.0

        /**
         * The weakest current shown, in m/s, and the most a craft can be above the datum, in
         * metres, and still float in it.
         */
        private const val CURRENT_SHOWN = 0.3
        private const val CURRENT_ABOVE = 5.0


        /**
         * The paving is drawn from this near, in metres, and the craft id its pieces are keyed
         * under.
         */
        private const val PAVING_SEEN = 40_000.0
        private const val PAVING_KEY = -77L

        /** Runway markings, drawn over the paving they're painted on. */
        private const val PAINT_PART = "struct-paint"
        private const val PAINT_DECAL = 20

        /** Where the Cape is heard: the middle of the pads, and the head of the jetty. */
        private val CAPE_PADS = com.rm.apogee.core.orbit.SolarSystem.capeDirection(0.0, 0.0)
        private val CAPE_JETTY = com.rm.apogee.core.orbit.SolarSystem.capeDirection(2_660.0, 350.0)

        /**
         * Heard fully this near a Cape place, in metres, and not at all past [CAPE_HEARD_UNTIL].
         */
        private const val CAPE_HEARD_FULL = 120.0
        private const val CAPE_HEARD_UNTIL = 450.0

        /** Lamps lighting the ground at once on a low tier. Each costs a little more per pixel. */
        const val LOW_TIER_LAMPS = 4

        /**
         * The windsock: its part, which piece is the sock, where it hangs from and how far out its
         * middle is.
         */
        const val WINDSOCK_PART = "struct-windsock"
        const val WINDSOCK_PIECE = 1
        val WINDSOCK_PIVOT = Vec3(0.0, 3.2, 0.1)
        const val WINDSOCK_REACH = 1.5

        /** Wind that blows a windsock straight out, in m/s. */
        const val WINDSOCK_FULL_WIND = 12.0

        /** Below this share of its health a part is on fire. */
        private const val BURNING_HEALTH = 0.35f

        /** How long a correction between snapshots takes to ease out, in seconds. */
        private const val SMOOTH_SECONDS = 0.1

        /** A disagreement bigger than this is a real jump, not jitter, in metres. */
        private const val SMOOTH_LIMIT = 20.0

        /** Real seconds between snapshots. The server sends them at 20 Hz. */
        private const val SNAPSHOT_SPACING = 0.05

        /** How much of the gap to the snapshots' time the warp clock closes each frame. */
        private const val WARP_CLOCK_EASE = 0.1

        /**
         * How long the world's real rate under warp is measured over, in seconds, and how much of
         * each new measure is taken.
         */
        private const val RATE_WINDOW = 0.5

        /** Below this share of the warp asked for, the world counts as falling behind. */
        const val BEHIND_SHARE = 0.9
        private const val RATE_EASE = 0.5

        /** Real seconds out, at the warp rate, past which the warp clock just jumps. */
        private const val WARP_CLOCK_SNAP = 0.5

        /** The least time between two warning tones. */
        private const val CAUTION_SPACING_NANOS = 4_000_000_000L
        private const val MUSIC_LOOK_NANOS = 500_000_000L
        /** How long after it an engine or a warning still counts for the music, longer than between two looks at it. */
        private const val SUDDEN_NANOS = 600_000_000L

        /**
         * Holding hands-off drift while lining up: deadband in m/s, command per m/s, and the most
         * it asks.
         */
        private const val DRIFT_DEADBAND = 0.02
        private const val DRIFT_GAIN = 0.4
        private const val DRIFT_MOST = 0.15

        /**
         * Below this height, in metres, the stick slides along the ground; above it, by the
         * camera's axes. The slide is resent when it moves this much on an axis-length scale, at
         * most this often.
         */
        private const val SLIDE_GROUNDED_BELOW = 500.0
        private const val SLIDE_RESEND = 0.01
        private const val SLIDE_RESEND_NANOS = 100_000_000L

        /** How long, in ns, a craft just parted from the flown one isn't offered for joining. */
        private const val JUST_PARTED_NANOS = 10_000_000_000L

        /** How fast a bow has to drive into the water, in m/s, to be heard slapping it. */
        private const val SLAP_SPEED = 1.2

        /** How far from the camera, in metres, a boat's wake is drawn. */
        private const val WAKE_REACH = 600.0
        /** The frame's vertical field of view, in radians. */
        private val FRAME_FOV_Y = Math.toRadians(55.0)
        /** Craft bounds are widened this much, for moving parts. */
        private const val CULL_SLACK = 1.25
        /** Before the renderer says its size, craft are judged against a tall 4K screen. */
        private const val CULL_HEIGHT_PX = 2160
        private const val CULL_ASPECT = 2.4
        /** Slower than this over the ground, in m/s, a craft throws no dust, spray or vapour. */
        private const val QUIET_SPEED = 0.5
        /** The ground the horizon test uses sits this far under the datum, in metres, below any sea floor. */
        private const val HORIZON_DEPTH = 10_000.0
        /** A busy craft is always drawn within this many metres; its sound can carry far. */
        private const val ACTIVE_REACH = 1_000_000.0
        /** How far a busy craft's flames and smoke can reach past its parts, in metres. */
        private const val EFFECT_REACH = 2_000.0

        /**
         * How far the camera sees under water, in metres: near the top, in the deep, and the depth
         * the change takes.
         */
        private const val UNDERWATER_FOG = 55.0

        /**
         * Deeper than this, in metres, a craft is under the sea rather than afloat, in the craft
         * lists.
         */
        const val UNDER_SEA = 3.0

        /** Named places on the map closer than this on screen, in px, show only the first. */
        private const val MAP_PLACE_GAP = 60f

        /** Two marks of a kind this close in time are the same one, worked out again. */
        private const val MARK_SAME_SECONDS = 30.0

        /** About how wide a world's name is on the map, in pixels, for keeping tags off it. */
        private const val MAP_NAME_WIDTH = 200f
        private const val UNDERWATER_FOG_DEEP = 45.0
        private const val UNDERWATER_FOG_FALL = 100.0

        /** How much a storm stirring the water takes off, in metres, and over about what depth. */
        private const val UNDERWATER_STIRRED = 30.0
        private const val UNDERWATER_STIRRED_DEPTH = 20.0

        /** The water's own colour, lit by a full day: Terra's blue-green, and Aurantia's brown. */
        private val TERRA_MURK = floatArrayOf(0.05f, 0.24f, 0.30f)
        private val AURANTIA_MURK = floatArrayOf(0.22f, 0.14f, 0.07f)

        /** How often a held stick is read against the screen again, at most. */
        private const val ATTITUDE_REFRESH_NANOS = 60_000_000L

        /**
         * How far from where a craft was lost its pieces are looked for, in metres, and how quickly
         * the look follows them.
         */
        private const val WRECK_PIECE_REACH = 150.0
        private const val WRECK_EASE = 0.08
        /** The size the camera frames a wreck as, in metres. */
        private const val WRECK_VIEW = 25.0

        /**
         * Craft within this many metres of touching ours are in its replica too, at most this many.
         */
        private const val NEIGHBOUR_MARGIN = 30.0
        private const val MAX_NEIGHBOURS = 4

        /**
         * How far, in metres, the dock readout looks for a partner's ring when no target is set.
         */
        private const val DOCK_READOUT_RANGE = 60.0

        /** A leg is at the end of its travel, locked or stowed, this near it. */
        private const val LEG_END = 0.995

        /**
         * Surf: checked this often, full at the water's edge up to [SHORE_FULL_BELOW] m, gone by
         * [SHORE_SILENT_ABOVE].
         */
        private const val SHORE_LOOK_NANOS = 250_000_000L
        private const val SHORE_FULL_BELOW = 25.0
        private const val SHORE_SILENT_ABOVE = 250.0
        /** Rings checked for the water's edge, in metres, and how loud each one makes it. */
        private val SHORE_RINGS = listOf(60.0 to 1.0, 180.0 to 0.7, 400.0 to 0.35)

        /** How far above the ground the camera is kept, in metres. */
        private const val CAMERA_CLEARANCE = 2.0

        /**
         * How far above the waves the camera is kept, in metres, while the flown craft is at the
         * surface (less deep than the second value, in metres).
         */
        private const val CAMERA_SEA_CLEARANCE = 2.0
        private const val CAMERA_SEA_FOCUS = 2.0

        /** How long a craft still counts as afloat after the water last held it up, in ms. */
        private const val AFLOAT_HOLD_MS = 2_000L

        /**
         * A launch window is open this many seconds either side of its moment (still within a
         * degree of the moon's plane due east). Redone at least this often, in seconds.
         */
        const val MOON_WINDOW_OPEN = 120.0
        private const val MOON_WINDOW_REFRESH = 30.0

        /** How long the place a craft was lost keeps burning, in seconds. */
        private const val WRECK_BURN_SECONDS = 60.0

        /** The most craft the target picker lists. */
        private const val MAX_TARGET_CHOICES = 12

        /** Shared by every session, so no two have a run of the same number. */
        private val RUNS = AtomicLong(0)

        /** How often a hidden session looks to see whether it's back in sight, in ms. */
        private const val HIDDEN_POLL_MILLIS = 250L

        /** Stage cards at 5 Hz, plenty for gauges. */
        private const val STAGE_CARD_INTERVAL_NANOS = 200_000_000L

        /**
         * The furthest another craft is carried past its last snapshot: enough to cover a late one,
         * short enough to stop on a stalled connection.
         */
        private const val MAX_EXTRAPOLATION_SECONDS = 0.25

        /** Moving against the ground slower than this, in m/s, a craft asleep is parked, not afloat. */
        private const val STILL_SPEED = 0.05

        /** The most a snapshot is taken to be behind the present, in seconds. */
        private const val MAX_SNAPSHOT_AGE = 0.5

        /** How quickly another craft's moving parts catch up with a new snapshot. */
        private const val POSE_EASING_SECONDS = 0.06

        /** Wheels turn with the ground below this height, and above it they coast. */
        private const val WHEEL_SPIN_HEIGHT = 1.5

        /**
         * Another world gets its own globe once it's this big in the sky, in radians (a fifth of a
         * degree).
         */
        private const val FAR_GLOBE_FROM = 0.0035
        private val VIEW_FORWARD = Vec3(0.0, 0.0, -1.0)

        /** How finely other worlds' globes are built: rings pole to pole, and twice as many round. */
        private const val FAR_GLOBE_RINGS = 48

        /** What the map shows at a place not yet found. */
        private const val UNFOUND_MARK = "?"

        /** A giant's, which fills the sky over its moons. */
        private const val FAR_GIANT_RINGS = 128

        /** The one thread other worlds' globes are built on, one after another. */
        private val FAR_GLOBES = workerPool("far-globes", 1)

        /** The one thread every hosted game's server ticks on, kept for the app's life. */
        private val SERVER_THREAD by lazy { serverThread() }

        /** One for the app's life, like the server's. See [frameThread]. */
        private val FRAME_THREAD by lazy { frameThread() }

        /**
         * A shed shell: pieces, thickness in metres, throw speed in m/s, tumble in rad/s, and how
         * long it's drawn falling, in seconds.
         */
        private const val SHROUD_PIECES = 4
        private const val SHROUD_THICKNESS = 0.04
        private const val SHROUD_THROW = 5.0
        private const val SHROUD_TUMBLE = 2.0
        private const val SHROUD_FALL_SECONDS = 6.0

        /** How long after a session starts a shed shell counts as already in pieces, in ns. */
        private const val SHELLS_SETTLE_NANOS = 5_000_000_000L

        /** How far above its part's middle the cockpit camera sits, in metres. */
        private const val SEAT_RISE = 0.35

        /** Blades turn at [BLADE_RATE_SCALE] / (radius + 1) rad/s at full speed, within these. */
        private const val BLADE_RATE_SCALE = 60.0
        private const val BLADE_RATE_LEAST = 10.0
        private const val BLADE_RATE_MOST = 24.0

        /** The blades' blur: how solid at full speed, and the share of full speed it starts at. */
        private const val DISC_ALPHA = 0.3
        private const val DISC_FROM = 0.3

        /** A thin lens, drawn as the blur of turning blades, a unit across each way. */
        private val BLADE_DISC = com.rm.apogee.core.part.ModelSpec.Lathe(
            listOf(listOf(0.0, 0.015), listOf(1.0, 0.0), listOf(0.0, -0.015)),
            segments = 28,
        )

        /** Windmilling: an idle air propeller turns at airspeed / this, up to [WINDMILL_MOST] of full. */
        private const val WINDMILL_SPEED = 120.0
        private const val WINDMILL_MOST = 0.3


        /** The surface normal at the launch complex (latitude 0, longitude 0). */
        private val HOME_DIRECTION = com.rm.apogee.core.orbit.SolarSystem.surfaceDirection(
            com.rm.apogee.core.orbit.SolarSystem.PAD_LATITUDE, com.rm.apogee.core.orbit.SolarSystem.PAD_LONGITUDE,
        )

        /** Marker size as a fraction of the framed orbit. */
        private const val MARKER_FRACTION = 0.022

        private val ORBIT_COLOR = floatArrayOf(0.70f, 0.62f, 1.0f, 1f)

        /** A craft's course over the ground on the map, and its minute marks. */
        private val COURSE_COLOR = floatArrayOf(0.55f, 0.90f, 0.95f, 1f)
        private const val TICK_FRACTION = 0.012

        /** How wide the course is drawn, as a share of what the map takes in. About three pixels. */
        private const val COURSE_WIDTH = 0.0015

        /** Where a falling craft comes down. */
        private val IMPACT_COLOR = floatArrayOf(1.0f, 0.45f, 0.35f, 1f)

        /**
         * How far ahead the course over the ground goes, in seconds, and at most in radians of the
         * world.
         */
        private const val COURSE_SECONDS = 600.0
        private const val COURSE_MOST = 1.0
        private const val COURSE_STEPS = 64
        private const val COURSE_TICKS_MOST = 10.0

        /** How far along a course [length] metres long its marks go at [speed] m/s: one a minute, or every few when they'd crowd together. */
        internal fun courseMarks(speed: Double, length: Double): List<Double> {
            // A hair under, so ten minutes less a rounding error still counts as ten.
            val every = 60.0 * maxOf(1.0, kotlin.math.ceil(length / (speed * 60.0) / COURSE_TICKS_MOST - 1e-9))
            return generateSequence(every) { it + every }.map { speed * it }.takeWhile { it <= length }.toList()
        }

        /** Slower than this over the ground, in m/s, there's no course to draw. */
        private const val COURSE_SLOWEST = 0.5

        /** Closer than this over the ground or the sea, in metres, it's on it, not falling. */
        private const val GROUNDED = 5.0
        private const val AFLOAT = 2.0

        /** In the air, this share of orbital speed and up, it's falling, not flying. */
        private const val NEAR_ORBITAL = 0.5

        /**
         * How far ahead an escaping path is searched for the ground, in seconds, and in how many
         * steps.
         */
        private const val FALL_LONGEST = 3_600.0
        private const val FALL_STEPS = 240

        /** How much the map takes in, in metres, opened on something that isn't falling. */
        private const val MAP_LOCAL = 30_000.0
        private val APOAPSIS_COLOR = floatArrayOf(0.49f, 1.0f, 0.70f, 1f)
        private val PERIAPSIS_COLOR = floatArrayOf(1.0f, 0.83f, 0.50f, 1f)
        private val CRAFT_COLOR = floatArrayOf(1.0f, 1.0f, 1.0f, 1f)
        private val BODY_MARKER_COLOR = floatArrayOf(0.62f, 0.66f, 0.74f, 1f)

        /** Worlds within this many of the map's reach get marked and named. */
        private const val MAP_LABEL_REACH = 1.6

        /** The nearest the map's marker comes, in seconds from now. */
        private const val MARKER_AHEAD = 10.0

        /** How near and how lately a dropped piece is drawn for the server's craft to take its place. */
        private const val HANDOVER_REACH = 500.0
        private const val HANDOVER_NANOS = 1_000_000_000L

        /** How long a handed-over piece takes to ease to the server's place, in seconds. */
        private const val HANDOVER_EASE = 0.3

        /** At most this many other craft get icons on the map, besides the target. */
        private const val MAP_OTHER_CRAFT = 30

        /** Seeing this far (metres) or more, the planets' orbits show. */
        private const val MAP_SYSTEM_REACH = 2.0e9

        /** How much a world looked at on the map takes in, in its radii, at most its reach. */
        private const val MAP_LOOK_RADII = 8.0
        /** A founded base on the map. */
        private val BASE_COLOR = floatArrayOf(0.55f, 0.85f, 1.0f, 1f)
        /** Ground stations, and a probe's link home through its relays. */
        private val STATION_COLOR = floatArrayOf(1.0f, 0.75f, 0.3f, 1f)
        /** A planted flag on the map. */
        private val FLAG_COLOR = floatArrayOf(1.0f, 0.4f, 0.55f, 1f)
        private val SIGNAL_COLOR = floatArrayOf(0.45f, 1.0f, 0.55f, 1f)
        /**
         * A surveyed body's ore and water on the map, and each dot's size as a share of its radius.
         */
        private val ORE_COLOR = floatArrayOf(1.0f, 0.62f, 0.25f, 1f)
        private val WATER_COLOR = floatArrayOf(0.35f, 0.8f, 1.0f, 1f)
        private const val DOT_FRACTION = 0.012
        /**
         * A leg around a moon, the path after a planned burn, the burn, a moon's own path, and its
         * reach.
         */
        private val MOON_PATH_COLOR = floatArrayOf(0.85f, 0.85f, 0.88f, 1f)
        private val BURN_PATH_COLOR = floatArrayOf(1.0f, 0.62f, 0.25f, 1f)
        private val BURN_COLOR = floatArrayOf(0.31f, 0.64f, 1.0f, 1f)
        private val ARRIVE_COLOR = floatArrayOf(0.85f, 0.85f, 0.88f, 1f)
        private val OTHER_CRAFT_COLOR = floatArrayOf(0.75f, 0.78f, 0.85f, 1f)

        /** Craft further apart in time than this, in seconds, have it on their tag. */
        private const val MAP_TIME_APART = 60.0

        /** Craft further apart in time than this, in seconds, are drawn faint, at this alpha. */
        private const val GHOST_APART = 1.0
        private const val GHOST_ALPHA = 0.35f
        private val TARGET_ORBIT_COLOR = floatArrayOf(1.0f, 0.55f, 0.85f, 0.55f)
        private val PLANET_ORBIT_COLOR = floatArrayOf(0.55f, 0.58f, 0.68f, 0.45f)
        private val STAR_COLOR = floatArrayOf(1.0f, 0.86f, 0.45f, 1f)
        private val AIR_COLOR = floatArrayOf(0.55f, 0.90f, 0.95f, 1f)
        private val NEAR_COLOR = floatArrayOf(1.0f, 0.55f, 0.85f, 1f)
        private val NODE_COLOR = floatArrayOf(0.75f, 0.70f, 1.0f, 1f)

        private val HURRICANE_COLOR = floatArrayOf(0.95f, 0.95f, 1.0f, 1f)
        private val TORNADO_COLOR = floatArrayOf(0.85f, 0.88f, 0.95f, 1f)

        /** The map's tornado icon as lines, x0 y0 x1 y1 each, in icon radii with y down. */
        val TORNADO_GLYPH = floatArrayOf(
            -0.85f, -0.7f, 0.85f, -0.7f,
            -0.55f, -0.3f, 0.65f, -0.3f,
            -0.25f, 0.1f, 0.4f, 0.1f,
            0.0f, 0.48f, 0.25f, 0.48f,
            0.12f, 0.82f, 0.18f, 0.82f,
        )

        private val TSUNAMI_COLOR = floatArrayOf(0.70f, 0.88f, 1.0f, 1f)
        private val TSUNAMI_FRONT_COLOR = floatArrayOf(0.55f, 0.78f, 0.95f, 0.7f)

        /** The map's tsunami icon: a wave rising and its crest curling over, as points x y in icon radii with y down. */
        /** Tornado icons closer than this on the screen, in px, show as one. */
        const val TORNADO_ICON_GAP = 24f

        val TSUNAMI_GLYPH = floatArrayOf(
            -0.95f, 0.62f, -0.74f, 0.55f, -0.56f, 0.40f, -0.40f, 0.19f, -0.25f, -0.04f, -0.11f, -0.27f,
            0.05f, -0.48f, 0.22f, -0.64f, 0.42f, -0.71f, 0.62f, -0.68f, 0.76f, -0.56f, 0.83f, -0.39f,
            0.81f, -0.23f, 0.72f, -0.11f, 0.59f, -0.05f, 0.47f, -0.06f, 0.37f, -0.12f, 0.32f, -0.22f,
            0.33f, -0.31f, 0.38f, -0.38f, 0.44f, -0.40f,
        )

        /**
         * A map icon where each of [tsunamis] began and its front as lines over the sea, on a world
         * of [radius] turned by [rotation], into [icons] and [lines].
         */
        fun tsunamiMarks(tsunamis: List<TsunamiScene.MapEntry>, rotation: Quat, radius: Double, icons: MutableList<MapIcon>, lines: MutableList<RenderLine>) {
            for (t in tsunamis) {
                icons += MapIcon(IconKind.TSUNAMI, rotation.rotate(Vec3().setTo(t.tsunami.origin).mulInPlace(radius), Vec3()), TSUNAMI_COLOR)
                for (run in t.front) lines += RenderLine(run.map { rotation.rotate(Vec3().setTo(it).mulInPlace(radius), Vec3()) }, TSUNAMI_FRONT_COLOR)
            }
        }

        private val DUST_COLOR = floatArrayOf(0.95f, 0.76f, 0.52f, 1f)
        private val DUST_RING_COLOR = floatArrayOf(0.95f, 0.70f, 0.45f, 0.35f)

        /** The map's dust storm icon: streaks of blowing sand going right, as segments x0 y0 x1 y1 in icon radii with y down. */
        val DUST_GLYPH = floatArrayOf(
            -0.9f, -0.5f, 0.45f, -0.5f,
            -0.5f, 0.0f, 0.9f, 0.0f,
            -0.9f, 0.5f, 0.3f, 0.5f,
            0.72f, -0.5f, 0.76f, -0.5f,
            0.58f, 0.5f, 0.62f, 0.5f,
        )

        /**
         * A map icon for each of [dust]: a haboob at the middle of its front pointing the way it's
         * going, a world storm where it began with a ring as far as it's spread, on a world of
         * [radius] turned by [rotation], into [icons] and [lines].
         */
        fun dustMarks(dust: List<com.rm.apogee.core.weather.LiveDust>, rotation: Quat, radius: Double, icons: MutableList<MapIcon>, lines: MutableList<RenderLine>) {
            for (d in dust) {
                if (d.strength < 0.05) continue
                val at = rotation.rotate(Vec3().setTo(d.centre).mulInPlace(radius), Vec3())
                if (d.kind == com.rm.apogee.core.weather.DustKind.HABOOB) {
                    icons += MapIcon(IconKind.DUST, at, DUST_COLOR, heading = rotation.rotate(d.heading, Vec3()))
                } else {
                    icons += MapIcon(IconKind.DUST, at, DUST_COLOR)
                    if (d.reach < 0.9 * kotlin.math.PI * radius) lines += RenderLine(QuakeScene.circle(d.centre, d.reach, radius).map { rotation.rotate(it.mulInPlace(radius), Vec3()) }, DUST_RING_COLOR)
                }
            }
        }

        private val BLIZZARD_COLOR = floatArrayOf(0.88f, 0.94f, 1.0f, 1f)
        private val BLIZZARD_RING_COLOR = floatArrayOf(0.82f, 0.9f, 1.0f, 0.35f)

        /** The map's blizzard icon: a six-armed snowflake with a fork on each arm, as segments x0 y0 x1 y1 in icon radii with y down. */
        val BLIZZARD_GLYPH: FloatArray = run {
            val out = ArrayList<Float>()
            for (i in 0 until 6) {
                val a = kotlin.math.PI / 3.0 * i + kotlin.math.PI / 2.0
                val c = kotlin.math.cos(a).toFloat(); val s = kotlin.math.sin(a).toFloat()
                out += listOf(0f, 0f, 0.95f * c, 0.95f * s)
                for (side in listOf(-1, 1)) {
                    val b = a + side * kotlin.math.PI / 4.0
                    out += listOf(0.55f * c, 0.55f * s, 0.55f * c + 0.3f * kotlin.math.cos(b).toFloat(), 0.55f * s + 0.3f * kotlin.math.sin(b).toFloat())
                }
            }
            out.toFloatArray()
        }

        /**
         * A map icon for each of [blizzards] at its middle, pointing the way it's going, and the
         * oval it covers, on a world of [radius] turned by [rotation], into [icons] and [lines].
         */
        fun blizzardMarks(blizzards: List<com.rm.apogee.core.weather.LiveBlizzard>, rotation: Quat, radius: Double, icons: MutableList<MapIcon>, lines: MutableList<RenderLine>) {
            for (z in blizzards) {
                if (z.strength < 0.05) continue
                icons += MapIcon(IconKind.BLIZZARD, rotation.rotate(Vec3().setTo(z.centre).mulInPlace(radius), Vec3()), BLIZZARD_COLOR,
                    heading = rotation.rotate(z.heading, Vec3()))
                val right = Vec3().setTo(z.heading).crossInPlace(z.centre).normalizeInPlace()
                val ring = (0..32).map { i ->
                    val a = 2.0 * kotlin.math.PI * i / 32
                    val p = Vec3().setTo(z.centre)
                        .addScaledInPlace(z.heading, z.halfLength * kotlin.math.cos(a) / radius)
                        .addScaledInPlace(right, z.halfWidth * kotlin.math.sin(a) / radius)
                        .normalizeInPlace().mulInPlace(radius)
                    rotation.rotate(p, Vec3())
                }
                lines += RenderLine(ring, BLIZZARD_RING_COLOR)
            }
        }

        private val ASH_COLOR = floatArrayOf(0.86f, 0.80f, 0.74f, 1f)
        private val ASH_CLOUD_COLOR = floatArrayOf(0.78f, 0.72f, 0.66f, 0.4f)

        /** The map's eruption icon: a cone with a crater and ash rising off it, as segments x0 y0 x1 y1 in icon radii with y down. */
        val ASH_GLYPH = floatArrayOf(
            -0.95f, 0.8f, -0.3f, -0.15f,
            -0.3f, -0.15f, 0.3f, -0.15f,
            0.3f, -0.15f, 0.95f, 0.8f,
            -0.95f, 0.8f, 0.95f, 0.8f,
            0.0f, -0.35f, -0.25f, -0.85f,
            0.0f, -0.35f, 0.3f, -0.75f,
            -0.25f, -0.85f, 0.05f, -0.95f,
        )

        /**
         * A map icon at the vent of each of [eruptions] still giving out ash, and the outline of the
         * ash it has drifted downwind, on a world of [radius] turned by [rotation], into [icons] and
         * [lines].
         */
        fun ashMarks(eruptions: List<com.rm.apogee.core.weather.LiveEruption>, rotation: Quat, radius: Double, icons: MutableList<MapIcon>, lines: MutableList<RenderLine>) {
            for (e in eruptions) {
                if (e.strength > 0.02) icons += MapIcon(IconKind.ASH, rotation.rotate(Vec3().setTo(e.vent).mulInPlace(radius), Vec3()), ASH_COLOR)
                if (e.length < 1_000.0) continue
                val track = e.track
                val side = Vec3()
                val start = AshScene.START_WIDTH
                // From where it starts (moving off the vent once it stops) to its far end.
                val near = e.near.coerceIn(0.0, e.length)
                fun edge(f: Double, k: Double, back: Double = 0.0): Vec3 {
                    val s = near + (e.length - near) * f
                    val w = (start + (e.halfWidth - start).coerceAtLeast(0.0) * s / e.length) * k
                    track.sideAt(s, side)
                    val p = track.pointAt(s - back, Vec3())
                        .addScaledInPlace(side, w / radius).normalizeInPlace().mulInPlace(radius)
                    return rotation.rotate(p, Vec3())
                }
                val n = 16
                val outline = (0..n).map { edge(it.toDouble() / n, 1.0) } +
                    (0..8).map { val b = Math.PI * it / 8; edge(1.0, kotlin.math.cos(b)) }.drop(1) +
                    (n downTo 0).map { edge(it.toDouble() / n, -1.0) }.drop(1) +
                    (if (near > 0.0) (0..8).map { val b = Math.PI * it / 8; val w = start + (e.halfWidth - start).coerceAtLeast(0.0) * near / e.length
                        edge(0.0, -kotlin.math.cos(b), w * kotlin.math.sin(b)) }.drop(1) else emptyList())
                lines += RenderLine(outline, ASH_CLOUD_COLOR)
            }
        }

        /** The planet's turn the kept quake marks allow, as the least |dot| of the two turns: about 0.01 degrees. */
        private val QUAKE_MARKS_TURN = kotlin.math.cos(1e-4)
        private val QUAKE_COLOR = floatArrayOf(1.0f, 0.78f, 0.52f, 1f)
        private val AFTERSHOCK_COLOR = floatArrayOf(1.0f, 0.78f, 0.52f, 0.6f)
        private val QUAKE_RING_COLOR = floatArrayOf(1.0f, 0.70f, 0.45f, 0.35f)
        private val QUAKE_FRONT_COLOR = floatArrayOf(1.0f, 0.82f, 0.60f, 0.7f)

        /** The map's quake icon: a trace jumping up and down, as points x y in icon radii with y down. */
        val QUAKE_GLYPH = floatArrayOf(
            -0.95f, 0.0f, -0.6f, 0.0f, -0.45f, -0.35f, -0.25f, 0.45f, -0.08f, -0.85f, 0.12f, 0.85f,
            0.3f, -0.5f, 0.45f, 0.3f, 0.6f, 0.0f, 0.95f, 0.0f,
        )

        /**
         * A map icon where each of [quakes] struck (aftershocks fainter), each main shock's felt
         * ring and the front of its waves while they go out, on a world of [radius] turned by
         * [rotation], into [icons] and [lines].
         */
        fun quakeMarks(quakes: List<QuakeScene.MapEntry>, rotation: Quat, radius: Double, icons: MutableList<MapIcon>, lines: MutableList<RenderLine>) {
            // Main shocks first, so an aftershock on top of one is the one left out.
            for (pass in 0..1) for (q in quakes) {
                val main = q.quake.id == q.quake.mainId
                if (main != (pass == 0)) continue
                icons += MapIcon(IconKind.QUAKE, rotation.rotate(Vec3().setTo(q.quake.epicentre).mulInPlace(radius), Vec3()), if (main) QUAKE_COLOR else AFTERSHOCK_COLOR)
                if (q.ring.isNotEmpty()) lines += RenderLine(q.ring.map { rotation.rotate(Vec3().setTo(it).mulInPlace(radius), Vec3()) }, QUAKE_RING_COLOR)
                if (q.front.isNotEmpty()) lines += RenderLine(q.front.map { rotation.rotate(Vec3().setTo(it).mulInPlace(radius), Vec3()) }, QUAKE_FRONT_COLOR)
            }
        }

        /**
         * A map icon for each of [tornadoes] at its foot, on a world of [radius] turned by
         * [rotation], into [out]. One just forming or nearly gone has none.
         */
        fun tornadoIcons(tornadoes: List<com.rm.apogee.core.weather.LiveTornado>, rotation: Quat, radius: Double, out: MutableList<MapIcon>) {
            for (t in tornadoes) {
                if (t.strength <= 0.02) continue
                out += MapIcon(IconKind.TORNADO, rotation.rotate(Vec3().setTo(t.centre).mulInPlace(radius), Vec3()), TORNADO_COLOR)
            }
        }

        /**
         * A map icon for each of [hurricanes] that shows, at its centre on a world of [radius]
         * turned by [rotation], into [out].
         */
        fun hurricaneIcons(hurricanes: List<com.rm.apogee.core.weather.LiveHurricane>, rotation: Quat, radius: Double, out: MutableList<MapIcon>) {
            for (h in hurricanes) {
                if (h.wet <= 0.0) continue
                out += MapIcon(IconKind.HURRICANE, rotation.rotate(Vec3().setTo(h.centre).mulInPlace(radius), Vec3()), HURRICANE_COLOR, mirrored = h.turn < 0.0)
            }
        }

        /** Each kind of mark's colour on the map, its tag's too. */
        fun markColour(kind: MarkKind): FloatArray = when (kind) {
            MarkKind.AP -> APOAPSIS_COLOR
            MarkKind.PE -> PERIAPSIS_COLOR
            MarkKind.BURN -> BURN_COLOR
            MarkKind.ENTER, MarkKind.LEAVE -> ARRIVE_COLOR
            MarkKind.AIR -> AIR_COLOR
            MarkKind.LAND -> IMPACT_COLOR
            MarkKind.NEAR -> NEAR_COLOR
            MarkKind.AN, MarkKind.DN -> NODE_COLOR
        }
        private val MOON_ORBIT_COLOR = floatArrayOf(0.45f, 0.45f, 0.5f, 1f)
        private val REACH_COLOR = floatArrayOf(0.3f, 0.3f, 0.36f, 1f)
        private const val PLAN_POINTS = 160

        /** Other worlds, seen from far off. See [appendBodies]. */
        private val BODY_COLOURS = mapOf(
            "terra" to floatArrayOf(0.24f, 0.44f, 0.70f, 1f),
            "luna" to floatArrayOf(0.56f, 0.56f, 0.57f, 1f),
            "celer" to floatArrayOf(0.45f, 0.43f, 0.41f, 1f),
            // Under its cloud, a plain cream ball.
            "caligo" to floatArrayOf(0.90f, 0.84f, 0.62f, 1f),
            "rubra" to floatArrayOf(0.70f, 0.38f, 0.22f, 1f),
            "timor" to floatArrayOf(0.35f, 0.32f, 0.30f, 1f),
            "pavor" to floatArrayOf(0.38f, 0.35f, 0.32f, 1f),
            "fornax" to floatArrayOf(0.85f, 0.75f, 0.35f, 1f),
            "crusta" to floatArrayOf(0.85f, 0.80f, 0.72f, 1f),
            "maxima" to floatArrayOf(0.55f, 0.52f, 0.48f, 1f),
            "cicatrix" to floatArrayOf(0.36f, 0.34f, 0.32f, 1f),
            "aurantia" to floatArrayOf(0.80f, 0.55f, 0.22f, 1f),
            "fons" to floatArrayOf(0.97f, 0.98f, 1.0f, 1f),
            "aversa" to floatArrayOf(0.72f, 0.68f, 0.66f, 1f),
            "ultima" to floatArrayOf(0.80f, 0.70f, 0.58f, 1f),
            "portitor" to floatArrayOf(0.50f, 0.50f, 0.50f, 1f),
        )
        private val BODY_COLOUR = floatArrayOf(0.6f, 0.55f, 0.5f, 1f)

        /** World [id]'s colour from far off, for a page. */
        internal fun worldColour(id: String): FloatArray = BODY_COLOURS[id] ?: BODY_COLOUR
        private const val BODY_KEY = -78L

        /** The port a host listens on unless it's taken. */
        const val DEFAULT_PORT = 45_678

        /**
         * Starts a game others can join over the local network: [hostLocal] plus a listening socket
         * and an announcement.
         */
        fun hostLan(
            frameBus: FrameBus,
            perfHints: PerfHints?,
            playerName: String,
            clientId: String,
            /** The stripe this player's crew wear, or -1 to leave it to the server. */
            stripe: Int = -1,
            serverName: String,
            design: CraftDesign? = null,
            catalog: PartCatalog = StockParts.catalog,
            scope: CoroutineScope,
            weather: com.rm.apogee.core.weather.WeatherIntensity? = null,
            clouds: com.rm.apogee.core.weather.CloudCover? = null,
            /** The world the others join: the host's own, career or sandbox. */
            world: World = World.default(catalog),
            /**
             * Where the host starts, on a fresh stock rocket, and anyone joining with nothing to
             * fly. Null keeps the host's last craft.
             */
            siteId: String? = null,
            /** When in the day to start. The clock moves on to it first. */
            launchTime: com.rm.apogee.core.world.LaunchTime = com.rm.apogee.core.world.LaunchTime.NOW,
            /** The craft offered to players joining, besides their own. Read as each joins. */
            offeredCraft: (PartCatalog) -> List<CraftDesign> = { listOf(StockCraft.starterRocket(it)) },
            /** How the players share warp. */
            warp: com.rm.apogee.server.WarpPolicy = com.rm.apogee.server.WarpPolicy.TOGETHER,
            /** What joining asks for, or blank for anyone. */
            password: String = "",
        ): GameSession {
            val session = hostLocal(
                frameBus, perfHints, playerName, clientId, stripe, design, catalog, scope,
                // The name goes to the server config as well as the beacon, since the welcome
                // message reports it.
                serverName = serverName,
                weather = weather,
                clouds = clouds,
                world = world,
                siteId = siteId,
                launchTime = launchTime,
                freshFor = if (siteId != null && design == null) clientId else null,
                offeredCraft = offeredCraft,
                warp = warp,
                password = password,
            )
            session.hostedServer?.let { session.openToLan(it, scope, serverName, locked = password.isNotEmpty()) }
            return session
        }

        /**
         * Joins a game hosted somewhere else. Returns a failure if the socket won't open, which is
         * normal when the host has gone.
         */
        suspend fun join(
            frameBus: FrameBus,
            perfHints: PerfHints?,
            playerName: String,
            clientId: String,
            /** The stripe this player's crew wear, or -1 to leave it to the server. */
            stripe: Int = -1,
            host: String,
            port: Int,
            catalog: PartCatalog = StockParts.catalog,
            /** The game's password, or blank. */
            password: String = "",
            /** Picks what to fly once in. Off when coming back to a game after a dropped link. */
            choosing: Boolean = true,
        ): Result<GameSession> = connectTo(host, port).map { transport ->
            GameSession(
                frameBus = frameBus,
                perfHints = perfHints,
                catalog = catalog,
                hostedServer = null,
                client = GameClient(transport, playerName, catalog.contentHash, clientId, stripe = stripe, choosing = choosing, password = password),
                transport = transport,
                choosing = choosing,
            )
        }

        /** Starts a solo game: a server in this process, reached over loopback. */
        fun hostLocal(
            frameBus: FrameBus,
            perfHints: PerfHints?,
            playerName: String,
            clientId: String,
            /** The stripe this player's crew wear, or -1 to leave it to the server. */
            stripe: Int = -1,
            /** What to fly. Null falls back to the stock rocket. */
            design: CraftDesign? = null,
            catalog: PartCatalog = StockParts.catalog,
            scope: CoroutineScope,
            serverName: String = "Local Game",
            /** The world to play in, passed in so single player is one persistent world. */
            world: World = World.default(catalog),
            /** The launch site for [design]. Null lets the design choose. */
            siteId: String? = null,
            /** Clear away the craft flown last time and start on a fresh one. */
            freshFlight: Boolean = false,
            /** Fly this craft of the player's, chosen from Resume Flight. */
            resumeVessel: Long? = null,
            /** How lively the weather is, from the player's setting. */
            weather: com.rm.apogee.core.weather.WeatherIntensity? = null,
            /** How cloudy it is, from the same place. */
            clouds: com.rm.apogee.core.weather.CloudCover? = null,
            /** When in the day to launch. The clock moves on to it first. Not for Resume Flight. */
            launchTime: com.rm.apogee.core.world.LaunchTime = com.rm.apogee.core.world.LaunchTime.NOW,
            /** The one player who starts on a fresh stock rocket at [siteId]: a host picking a site. */
            freshFor: String? = null,
            /** The craft offered to players joining, besides their own. */
            offeredCraft: (PartCatalog) -> List<CraftDesign> = { listOf(StockCraft.starterRocket(it)) },
            /** How players share warp once others are in. Alone, warp is always there. */
            warp: com.rm.apogee.server.WarpPolicy = com.rm.apogee.server.WarpPolicy.TOGETHER,
            /** What joining asks for, or blank for anyone. */
            password: String = "",
        ): GameSession {
            // A launch at a chosen time of day moves the clock on to it at the site before anyone
            // joins.
            if (launchTime != com.rm.apogee.core.world.LaunchTime.NOW && resumeVessel == null) {
                val site = siteId?.let { id -> World.launchSites.firstOrNull { it.id == id } }
                    ?: World.launchSiteFor(design ?: StockCraft.starterRocket(catalog), catalog)
                val body = world.system.body(site.bodyId)
                val up = Vec3(
                    kotlin.math.cos(site.latitude) * kotlin.math.cos(site.longitude),
                    kotlin.math.sin(site.latitude),
                    kotlin.math.cos(site.latitude) * kotlin.math.sin(site.longitude),
                )
                world.skipTo(launchTime.nextAt(world.system, body, up, world.time))
            }
            val server = GameServer(
                world = world,
                config = ServerConfig(
                    name = serverName,
                    starterCraft = { StockCraft.starterRocket(it) },
                    // A design of their own is coming, so no stock rocket as well.
                    assignCraftOnJoin = design == null,
                    freshFlight = freshFlight && resumeVessel == null,
                    freshFlightFor = freshFor,
                    offeredCraft = offeredCraft,
                    starterSite = siteId?.takeIf { id -> World.launchSites.any { it.id == id } },
                    resumeVessel = resumeVessel,
                    weatherIntensity = weather,
                    cloudCover = clouds,
                    // The phone's own game: pause and warp alone, and with others as the host chose.
                    allowWarp = true,
                    warp = warp,
                    password = password,
                ),
            )
            // Both ends here, so messages go across as they are.
            val link = LoopbackTransportPair(objects = true)
            server.accept(link.serverSide, scope, host = true)

            val client = GameClient(link.clientSide, playerName, catalog.contentHash, clientId, stripe = stripe)
            return GameSession(
                frameBus, perfHints, catalog, server, client, link.clientSide,
                launchDesign = design,
                launchSiteId = siteId,
            )
        }
    }
}

/** Everything the flight HUD shows, sampled once per published frame. */
class FlightTelemetry(
    /** Above the datum, which is what orbital mechanics and the atmosphere use. */
    val altitude: Double,
    /** Above the ground directly below. The one a pilot wants when landing. */
    val heightAboveGround: Double,
    val surfaceSpeed: Double,
    val orbitalSpeed: Double,
    val apoapsisAltitude: Double,
    val periapsisAltitude: Double,
    val timeToApoapsis: Double,
    val throttle: Double,
    val stage: Int,
    val inOrbit: Boolean,
    val craftName: String,
    /** Dynamic pressure, in Pa. */
    val dynamicPressure: Double,
    /** The craft's orientation, for the navball. */
    val rotation: Quat,
    /** The local vertical, for the navball. */
    val up: Vec3,
    /** The direction of travel relative to the surface, or null when it isn't moving. */
    val prograde: Vec3?,
    /** Speed through the air, in m/s: surface speed minus the wind. */
    val airspeed: Double = 0.0,
    /** The wind's speed across the ground, in m/s. */
    val windSpeed: Double = 0.0,
    /**
     * Where the wind comes from, in degrees, relative to the view across the ground, so the arrow
     * turns with the screen: 0 from straight ahead, 90 from the right, 180 from behind.
     */
    val windFrom: Double = 0.0,
    /** The compass bearing the wind comes from, in degrees clockwise from north. */
    val windBearing: Double = 0.0,
    /** Whether there's any air to speak of. The wind readouts are hidden in space. */
    /** How deep in the air it is: 0 at the top of the air, 1 at sea level. NaN with no air near. */
    val airDepth: Double = Double.NaN,
    val inAir: Boolean = false,
    /** How far under the sea the craft is, in metres. 0 or less out of it, or with no sea. */
    val depth: Double = 0.0,
    /** Under the sea, how far above its floor, in metres. NaN out of it. */
    val belowFloor: Double = Double.NaN,
    /**
     * Seconds to the next launch window for the moon (due east then flies into its plane), negative
     * while one is open, NaN for none.
     */
    val lunaWindow: Double = Double.NaN,
    /** Whose window [lunaWindow] is: the first moon of the world the craft is on. */
    val moonName: String = "",
    /**
     * The navball's frame in effect ([com.rm.apogee.core.world.NavFrame.AUTO] resolved) and as
     * chosen. [prograde] and the markers below are in it.
     */
    val frame: com.rm.apogee.core.world.NavFrame = com.rm.apogee.core.world.NavFrame.SURFACE,
    val frameChosen: com.rm.apogee.core.world.NavFrame = com.rm.apogee.core.world.NavFrame.AUTO,
    /** Out of the plane of travel, by the right hand: orbit normal. Null when it's still. */
    val normal: Vec3? = null,
    /** In the plane of travel, away from the planet. Null when it's still. */
    val radialOut: Vec3? = null,
    /** Toward the target, or null for none. */
    val toTarget: Vec3? = null,
    val targetName: String? = null,
    /** Whether the target is a craft, not a world or a place. */
    val targetIsCraft: Boolean = false,
    val targetDistance: Double = 0.0,
    /** How fast the target is closing, in m/s. Positive when it's getting nearer. */
    val closingSpeed: Double = 0.0,
    /** How fast it's moving past the target, whichever way, in m/s. */
    val relativeSpeed: Double = 0.0,
    /** The direction of travel through the air, when it's in it and moving through it. */
    val throughAir: Vec3? = null,
    /** Where the nose points, in degrees clockwise from north. */
    val heading: Double = 0.0,
    /** Up (positive) or down, over the ground, in m/s. */
    val verticalSpeed: Double = 0.0,
    /** What SAS is holding, or null when it's off. */
    val sasMode: com.rm.apogee.core.world.SasMode? = null,
    /** Every part, how hurt and how hot it is, for the damage list. Empty when all is well. */
    val parts: List<PartStatus> = emptyList(),
    /** The hottest part, as a share of what it can stand. */
    val heat: Double = 0.0,
    /** The hardest-loaded joint, as a share of its strength. */
    val structure: Double = 0.0,
    /** Parts that are hurt at all. */
    val damaged: Int = 0,
    /** Parts the craft has lost since it was launched. */
    val lost: Int = 0,
    /** What happened to it, if it's gone: the crash report. Null while it flies. */
    val destroyed: String? = null,
) {
    /** Along what's left of the next planned burn, in world axes. Null for none. */
    @Volatile var burn: Vec3? = null

    /** One part's state, for the damage list. */
    class PartStatus(val title: String, val health: Double, val heat: Double, val load: Double)

    /** Worth a warning: getting near the heat or load a part fails at, or hurt. */
    val overheating: Boolean get() = heat > CAUTION
    val straining: Boolean get() = structure > CAUTION
    val hurt: Boolean get() = damaged > 0 || lost > 0

    val orbitalFrame: Boolean get() = frame == com.rm.apogee.core.world.NavFrame.ORBIT
    /** Above this, aerodynamic loads are worth warning about. */
    val highDynamicPressure: Boolean get() = dynamicPressure > MAX_Q_WARNING

    companion object {
        /**
         * Pascals at which the HUD starts warning. Not a structural limit; it's where steering hard
         * starts wasting thrust against the air.
         */
        const val MAX_Q_WARNING = 25_000.0

        /** The share of a limit where the HUD starts to warn. */
        const val CAUTION = 0.7


        val EMPTY = FlightTelemetry(
            altitude = 0.0, heightAboveGround = 0.0, surfaceSpeed = 0.0, orbitalSpeed = 0.0,
            apoapsisAltitude = 0.0, periapsisAltitude = 0.0, timeToApoapsis = 0.0,
            throttle = 0.0, stage = 0, inOrbit = false, craftName = "",
            dynamicPressure = 0.0, rotation = Quat.identity(), up = Vec3.unitY(),
            prograde = null,
        )

        /** For a craft that's gone: its name, what happened, and what it lost. */
        fun lost(name: String, report: String, lost: Int) = FlightTelemetry(
            altitude = 0.0, heightAboveGround = 0.0, surfaceSpeed = 0.0, orbitalSpeed = 0.0,
            apoapsisAltitude = 0.0, periapsisAltitude = 0.0, timeToApoapsis = 0.0,
            throttle = 0.0, stage = 0, inOrbit = false, craftName = name,
            dynamicPressure = 0.0, rotation = Quat.identity(), up = Vec3.unitY(),
            prograde = null, lost = lost, destroyed = report,
        )

        fun from(
            vessel: ClientVessel,
            attractor: com.rm.apogee.core.orbit.CelestialBody,
            throttle: Double,
            /** The craft's position in the body's own frame, for ground height. */
            bodyFixedPosition: Vec3,
            /** Metres from the craft's centre down to its lowest point. */
            lowestPointOffset: Double = 0.0,
            /** The sea's surface over it, in metres above the datum: the tide and the waves. */
            seaHeight: Double = 0.0,
            /** The air the craft is in, with body-fixed wind, or null for none. */
            air: com.rm.apogee.core.weather.AirSample? = null,
            /** The body's rotation now, to turn the wind into the world's frame. */
            bodyRotation: Quat? = null,
            /** The craft's forward as a design axis, for the wind's direction without a view. */
            forwardAxis: Vec3 = Vec3.unitY(),
            /** How the camera is turned, since the wind is read against the view. */
            viewRotation: Quat? = null,
            navFrame: com.rm.apogee.core.world.NavFrame = com.rm.apogee.core.world.NavFrame.AUTO,
            /** The target's last state, or null for none. */
            target: com.rm.apogee.core.world.VesselKinematics? = null,
            targetName: String? = null,
            targetIsCraft: Boolean = false,
            sasMode: com.rm.apogee.core.world.SasMode? = null,
            /** Its parts' condition, as the server last said. */
            condition: com.rm.apogee.core.world.VesselCondition.Values? = null,
            /** Its part definitions, in design order. */
            defs: List<com.rm.apogee.core.part.PartDef?> = emptyList(),
            /** Joint loads from the local replica, or null. */
            jointLoad: FloatArray? = null,
            /** How many parts it has lost. */
            lost: Int = 0,
            /**
             * Seconds to the next launch window for the moon, negative while open, NaN for none.
             */
            lunaWindow: Double = Double.NaN,
            /** That moon's name. */
            moonName: String = "",
        ): FlightTelemetry {
            val state = vessel.latest ?: return EMPTY
            val orbit = Orbit(
                position = state.position,
                velocity = state.velocity,
                mu = attractor.gravitationalParameter,
            )
            val surfaceVelocity = attractor.surfaceVelocityAt(state.position)
            val relative = state.velocity - surfaceVelocity
            val altitude = attractor.altitudeOf(state.position)
            val density = attractor.atmosphere?.densityAt(altitude) ?: 0.0
            // Under the sea: below its surface, tide and waves, and above its floor.
            val floor = attractor.terrain?.takeIf { attractor.ocean != null }?.elevation(bodyFixedPosition)
            val depth = if (floor != null && floor < seaHeight) seaHeight - altitude else 0.0
            val belowFloor = if (floor != null) altitude - floor - lowestPointOffset else Double.NaN

            // The wind, and the craft's motion through the air it makes.
            val up = state.position.normalized()
            val wind = if (air != null && bodyRotation != null) bodyRotation.rotate(air.wind, Vec3()) else Vec3()
            val throughAir = relative - wind

            // The navball's markers, from the same function stability assist uses for what it
            // holds.
            val nav = com.rm.apogee.core.world.Navigation.compute(
                state.position, state.velocity, attractor, navFrame,
                target?.position, target?.velocity, com.rm.apogee.core.world.NavDirections(),
            )
            val moving = nav.velocity.length > 1.0
            val nose = state.rotation.rotate(Vec3.unitY(), Vec3())
            // Our motion toward it. Positive while the gap is shrinking.
            val past = if (target != null && nav.hasTarget) state.velocity - target.velocity else null
            val closing = if (past != null) past dot nav.toTarget else 0.0
            val horizontalWind = wind.copy().addScaledInPlace(up, -(wind dot up))
            // Ahead is into the screen along the ground; looking straight down, the screen's top
            // edge. Without a view, the nose.
            val heading = if (viewRotation != null) viewRotation.rotate(Vec3(0.0, 0.0, -1.0), Vec3())
                else state.rotation.rotate(forwardAxis, Vec3())
            heading.addScaledInPlace(up, -(heading dot up))
            if (viewRotation != null && heading.length < 0.1) {
                viewRotation.rotate(Vec3.unitY(), heading)
                heading.addScaledInPlace(up, -(heading dot up))
            }
            val windFrom = if (horizontalWind.length > 0.3 && heading.length > 1e-6) {
                heading.normalizeInPlace()
                val from = horizontalWind.copy().mulInPlace(-1.0).normalizeInPlace()
                val right = heading.cross(up)
                Math.toDegrees(kotlin.math.atan2(from dot right, from dot heading))
            } else 0.0
            val windBearing = if (horizontalWind.length > 0.3) {
                com.rm.apogee.core.world.Navigation.heading(state.position, horizontalWind.copy().mulInPlace(-1.0))
            } else 0.0

            return FlightTelemetry(
                altitude = altitude,
                heightAboveGround = (
                    attractor.heightAboveTerrain(state.position, bodyFixedPosition) +
                        lowestPointOffset
                    ).coerceAtLeast(0.0),
                surfaceSpeed = relative.length,
                orbitalSpeed = state.velocity.length,
                apoapsisAltitude = orbit.apoapsis - attractor.radius,
                periapsisAltitude = orbit.periapsis - attractor.radius,
                timeToApoapsis = orbit.timeToApoapsis,
                throttle = throttle,
                stage = vessel.currentStage,
                inOrbit = orbit.isBound &&
                    orbit.periapsis > attractor.radius + attractor.atmosphereHeight,
                craftName = vessel.name,
                dynamicPressure = 0.5 * density * relative.lengthSq,
                rotation = state.rotation.copy(),
                up = state.position.normalized(),
                // Below walking pace the direction of travel is noise, and a jittering marker is
                // worse than none.
                prograde = if (moving) nav.prograde.copy() else null,
                frame = nav.frame,
                frameChosen = navFrame,
                normal = if (moving) nav.normal.copy() else null,
                radialOut = if (moving) nav.radialOut.copy() else null,
                toTarget = if (nav.hasTarget) nav.toTarget.copy() else null,
                targetName = if (nav.hasTarget) targetName else null,
                targetIsCraft = nav.hasTarget && targetIsCraft,
                targetDistance = nav.targetDistance,
                closingSpeed = closing,
                relativeSpeed = past?.length ?: 0.0,
                throughAir = if (density > 1e-3 && throughAir.length > 5.0) throughAir.normalized() else null,
                heading = com.rm.apogee.core.world.Navigation.heading(state.position, nose),
                verticalSpeed = relative dot up,
                sasMode = sasMode,
                airspeed = throughAir.length,
                windSpeed = horizontalWind.length,
                windFrom = windFrom,
                windBearing = windBearing,
                inAir = density > 1e-3,
                airDepth = attractor.atmosphere?.takeIf { altitude < it.height * 2.0 }?.let { (1.0 - altitude / it.height).coerceIn(0.0, 1.0) } ?: Double.NaN,
                depth = depth,
                belowFloor = if (depth > 0.0) belowFloor else Double.NaN,
                lunaWindow = lunaWindow,
                moonName = moonName,
            ).withCondition(condition, defs, jointLoad, lost)
        }

        private fun FlightTelemetry.withCondition(
            condition: com.rm.apogee.core.world.VesselCondition.Values?,
            defs: List<com.rm.apogee.core.part.PartDef?>,
            jointLoad: FloatArray?,
            lost: Int,
        ): FlightTelemetry {
            val loads = jointLoad?.takeIf { it.size == defs.size }
            val hot = condition?.takeIf { it.any && it.health.size == defs.size }
            if (hot == null && loads == null && lost == 0) return this
            var heat = 0.0; var structure = 0.0; var damaged = 0
            val parts = defs.indices.mapNotNull { i ->
                val def = defs[i] ?: return@mapNotNull null
                val health = hot?.health?.get(i)?.toDouble() ?: 1.0
                // From a mild day's warmth (nothing) to what it fails at.
                val ambient = com.rm.apogee.core.craft.Vessel.AMBIENT_TEMPERATURE
                val share = hot?.let { ((it.temperature[i] - ambient) / (def.heatLimit - ambient)).coerceAtLeast(0.0) } ?: 0.0
                val load = loads?.get(i)?.toDouble() ?: 0.0
                heat = maxOf(heat, share)
                structure = maxOf(structure, load)
                if (health < 0.99) damaged++
                PartStatus(def.title, health, share, load)
            }
            return FlightTelemetry(
                altitude = altitude, heightAboveGround = heightAboveGround, surfaceSpeed = surfaceSpeed,
                orbitalSpeed = orbitalSpeed, apoapsisAltitude = apoapsisAltitude, periapsisAltitude = periapsisAltitude,
                timeToApoapsis = timeToApoapsis, throttle = throttle, stage = stage, inOrbit = inOrbit,
                craftName = craftName, dynamicPressure = dynamicPressure, rotation = rotation, up = up,
                prograde = prograde, airspeed = airspeed, windSpeed = windSpeed, windFrom = windFrom, windBearing = windBearing, inAir = inAir, airDepth = airDepth,
                frame = frame, frameChosen = frameChosen, normal = normal, radialOut = radialOut, toTarget = toTarget,
                targetName = targetName, targetIsCraft = targetIsCraft, targetDistance = targetDistance, closingSpeed = closingSpeed, relativeSpeed = relativeSpeed,
                throughAir = throughAir, heading = heading, verticalSpeed = verticalSpeed, sasMode = sasMode,
                parts = parts, heat = heat, structure = structure, damaged = damaged, lost = lost,
                depth = depth, belowFloor = belowFloor,
                lunaWindow = lunaWindow,
                moonName = moonName,
            )
        }
    }
}
