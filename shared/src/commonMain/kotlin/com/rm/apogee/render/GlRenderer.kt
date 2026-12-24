package com.rm.apogee.render

import com.rm.apogee.render.gl.GLES30
import com.rm.apogee.render.gl.GlData
import com.rm.apogee.core.math.Mat4
import com.rm.apogee.core.math.Quat
import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.part.MeshSpec
import com.rm.apogee.platform.AtomicLong
import kotlin.math.max
import kotlin.math.tan
import com.rm.apogee.platform.System
import com.rm.apogee.platform.synchronized
import com.rm.apogee.platform.format
import com.rm.apogee.core.math.Math
import kotlin.concurrent.Volatile

/**
 * Draws whatever the game thread last published to the [FrameBus].
 *
 * Runs on GLSurfaceView's own thread, continuously. It never touches simulation state (it reads an
 * immutable [RenderFrame] pair and interpolates), so rendering can't stall physics or the reverse.
 *
 * Two depth passes. A 600 km planet and a 1 m tank can't share a depth buffer: no near/far pair
 * resolves centimetres on a part and also reaches the horizon. So the world is drawn against a far
 * frustum, depth is cleared, and craft are drawn against a near one. GLES has no reliable
 * `glClipControl` for reversed-Z, and logarithmic depth misbehaves on a planet's huge triangles.
 *
 * The cost: a craft always draws in front of the planet, even behind it. With a chase camera that
 * never comes up; other players' craft on a world's far side would need sorting into the far pass.
 */
class GlRenderer(
    /** Picks the device's quality tier, once there's a context to judge it by. */
    private val detectTier: () -> QualityTier,
    private val frameBus: FrameBus,
    /**
     * Called once on the GL thread as soon as a context exists and the device can really be judged,
     * so Settings can show the real tier.
     */
    private val onTierDetected: (QualityTier) -> Unit = {},
) {

    /** Published for the debug overlay, and read from the UI thread. */
    val lastFrameTimeNanos = AtomicLong(0)

    /** Frames drawn since the start, for the debug performance log. */
    val framesDrawn = AtomicLong(0)

    /**
     * Debug: time each pass, finishing the GPU before reading the clock. Slower, but each pass's
     * share is its own.
     */
    @Volatile var timePasses = false
    @Volatile var debugCpuTiming = false
    @Volatile var debugNoCloudCulling = false
    @Volatile var debugLegacyTsunamiTerrain = false
    @Volatile var debugNoAshVeil = false
    @Volatile var debugNoTsunamiTerrain = false
    @Volatile var debugLegacyTerrainCulling = false
    private val terrainVisibility = TerrainVisibility()
    private val cloudVisibility = CloudVisibility()
    private val passNanos = LongArray(PASS_NAMES.size)
    private var passFrames = 0
    private var passMark = 0L
    private var passItems = 0L
    private var passFarItems = 0L
    private var passParticles = 0L
    private var passSingles = 0L
    private var passBatches = 0L

    /** Debug: bytes allocated in each pass, while [com.rm.apogee.platform.AllocProbe] is on. No glFinish. */
    private val passBytes = LongArray(PASS_NAMES.size)
    private var passBytesMark = 0L
    private var passBytesFrames = 0

    private fun allocMark(pass: Int) {
        val probe = com.rm.apogee.platform.AllocProbe.threadBytes ?: return
        val bytes = probe()
        synchronized(passBytes) { passBytes[pass] += bytes - passBytesMark }
        passBytesMark = bytes
    }

    /** The bytes allocated in each pass since the last call, as a line, or null. */
    fun takePassAllocReport(): String? = synchronized(passBytes) {
        if (passBytesFrames == 0) return null
        val line = PASS_NAMES.indices.joinToString(" ") { "%s %d".format(PASS_NAMES[it], passBytes[it] / passBytesFrames) } +
            " B/frame over %d frames".format(passBytesFrames)
        passBytes.fill(0); passBytesFrames = 0
        line
    }

    private fun mark(pass: Int) {
        allocMark(pass)
        if (!timePasses) return
        GLES30.glFinish()
        val now = System.nanoTime()
        passNanos[pass] += now - passMark
        passMark = now
    }

    /** The pass timings since the last call, as a line, or null if there are none. */
    fun takePassReport(): String? = synchronized(passNanos) {
        if (passFrames == 0) return null
        val line = PASS_NAMES.indices.joinToString(" ") { "%s %.1f".format(PASS_NAMES[it], passNanos[it] / 1e6 / passFrames) } +
            " ms | items %d far %d particles %d | see-through drawn singly %d, in batches %d".format(
                passItems / passFrames, passFarItems / passFrames, passParticles / passFrames, passSingles / passFrames, passBatches / passFrames,
            )
        passNanos.fill(0); passFrames = 0; passItems = 0; passFarItems = 0; passParticles = 0; passSingles = 0; passBatches = 0
        line
    }

    @Volatile var qualityChoice: QualityTier? = null
    private var detectedQuality = QualityTier.MEDIUM
    @Volatile var qualityTier: QualityTier = QualityTier.MEDIUM
        private set

    private var vesselProgram: ShaderProgram? = null
    private var skyProgram: ShaderProgram? = null

    // How much sun reaches the camera this frame, and the fog as it looks in it.
    private var frameDaylight = 1f

    /** This frame's lamps, camera-relative x, y, z and reach. See [WorldView.lamps]. */
    private val frameLamps = FloatArray(4 * WorldView.MAX_LAMPS)
    private val frameBeams = FloatArray(4 * WorldView.MAX_LAMPS)
    private var frameLampCount = 0

    /**
     * The body's centre (camera-relative), the sea's surface radius, and how far light gets through
     * it. See [WorldView.seaRadius].
     */
    private val frameSea = FloatArray(4)
    private val frameWater = FloatArray(3) { 1f }
    private val scratchLamp = Vec3()
    private val frameFog = FloatArray(3)
    private var terrainProgram: ShaderProgram? = null

    /** The terrain without tsunami work, for frames with none near. See [Shaders.TERRAIN_VERTEX_CALM]. */
    private var terrainCalmProgram: ShaderProgram? = null

    /** The terrain with a tsunami near on the LOW tier. See [Shaders.TERRAIN_FRAGMENT_LOW]. */
    private var terrainLowProgram: ShaderProgram? = null
    private var legacyTerrainProgram: ShaderProgram? = null
    private var legacyTerrainLowProgram: ShaderProgram? = null

    /**
     * Terrain geometry, handed over by the game thread. Sampling the height field is too slow for
     * the GL thread, so the producer swaps a finished mesh in here and it's uploaded next frame.
     */
    val terrainSource = TerrainSource()
    private var globeMesh: TerrainMesh? = null
    private var globePatches: PlanetMesh.Patches? = null
    /** Half the frame's view at one metre, up and down. */
    private var frameTanY = 1.0
    /** The radius the uploaded globe was built for, in metres; 0 for unknown. */
    private var uploadedGlobeRadius = 0.0
    private var particleRenderer: ParticleRenderer? = null
    private var uploadedGlobe = 0

    /** The triangle list every chunk shares. */
    private var chunkIndices: SharedIndexBuffer? = null
    private var scatterRenderer: ScatterRenderer? = null

    /** Chunks on the GPU. The builder decides when each one goes. See TerrainSource.release. */
    private val chunkMeshes = HashMap<ChunkKey, TerrainMesh>()
    private val chunkShownAt = HashMap<ChunkKey, Long>()
    private var drawnChunks = emptySet<ChunkKey>()

    /**
     * One mesh per distinct shape, built the first time it's seen. Keyed by the shape value, so
     * three identical tanks upload one mesh. Cleared when the GL context is recreated, since every
     * handle in it is dangling then.
     */
    private val meshes = HashMap<Pair<com.rm.apogee.core.part.Shape, Int>, Mesh>()
    private var lineProgram: ShaderProgram? = null
    /** Reused across frames. Orbits are uploaded again, not reallocated. */
    private val lineMeshes = ArrayList<LineMesh>()
    private var emptyVao = IntArray(1)
    private var lineScratch = FloatArray(0)

    // Allocated up front, so the GC stays off the render path.
    private val modelMatrix = Mat4()
    private val viewMatrix = Mat4()
    private val nearProjection = Mat4()
    private val farProjection = Mat4()
    private val nearViewProjection = Mat4()
    private val farViewProjection = Mat4()
    private val interpolatedPosition = Vec3()
    private val interpolatedRotation = Quat()
    private val interpolatedCameraPos = Vec3()
    private val interpolatedCameraRot = Quat()

    /**
     * The planet's rotation for this displayed frame, interpolated exactly as the camera and craft
     * are, so the ground doesn't jitter under a still craft between publishes.
     */
    private val interpolatedBodyRotation = Quat()
    private val cameraRight = Vec3()
    private val cameraUp = Vec3()
    private val cameraForward = Vec3()
    private val upDirection = Vec3()
    private val scratchChunkCentre = Vec3()

    private var viewportWidth = 1
    private var viewportHeight = 1
    private var lastDrawNanos = 0L

    // --- the sea ------------------------------------------------------------

    /**
     * Sets [shader]'s model matrix and look-ahead for the sea built at [sea]. Warped, a build lasts
     * longer in world time, so it's carried further.
     */
    private fun placeSea(sea: SeaSurface, cameraPos: Vec3, shader: ShaderProgram, time: Double, warp: Double) {
        interpolatedBodyRotation.rotate(sea.origin, seaOrigin)
        modelMatrix.setFromTrs(seaOrigin, interpolatedBodyRotation, cameraPos)
        shader.setMat4("uModel", modelMatrix.m)
        val most = SEA_LOOKAHEAD * warp.coerceAtLeast(1.0)
        shader.setFloat("uAhead", (time - sea.time).coerceIn(-most, most).toFloat())
        val o = sea.origin
        val l = o.length.coerceAtLeast(1.0)
        shader.setVec3("uUp", (o.x / l).toFloat(), (o.y / l).toFloat(), (o.z / l).toFloat())
        shader.setVec3("uFrothOrigin", froth(o.x), froth(o.y), froth(o.z))
    }

    /** [x] metres modulo the froth's 4096 m repeat (see Shaders.SEA_FRAGMENT). */
    private fun froth(x: Double): Float = (x - 4_096.0 * kotlin.math.floor(x / 4_096.0)).toFloat()

    /**
     * The sea, after everything solid. See-through over the shallows so the bottom shows, and
     * two-faced for looking up at it from beneath.
     */
    private fun drawSea(world: WorldView, cameraPos: Vec3) {
        val mesh = seaMesh ?: return
        val sea = mesh.surface ?: return
        val field = world.tsunami.takeIf { qualityTier != QualityTier.LOW && world.water !== WorldView.AURANTIA_WATER }
        val shader = (if (field == null) seaBakedProgram else seaProgram) ?: return
        shader.use()
        shader.setMat4("uViewProjection", nearViewProjection.m)
        placeSea(sea, cameraPos, shader, frameTime, world.warp)
        shader.setVec3("uSunDirection", world.sunDirection.x.toFloat(), world.sunDirection.y.toFloat(), world.sunDirection.z.toFloat())
        shader.setFloat("uAtmosphereFactor", atmosphereFactorAt(world))
        shader.setFloat("uHazeDistance", (world.atmosphereScaleHeight * 8.0).toFloat())
        shader.setVec3("uBodyCentre", (-cameraPos.x).toFloat(), (-cameraPos.y).toFloat(), (-cameraPos.z).toFloat())
        shader.setFloat("uDaylight", frameDaylight)
        shader.setFloat("uLightScale", world.lightScale)
        shader.setFloat("uFlash", world.flash)
        setHaze(shader, world)
        shader.setFloat("uFogDistance", world.fogDistance.toFloat())
        world.sky.seaSky.let { shader.setVec3("uSeaSky", it[0], it[1], it[2]) }
        shader.setVec3("uFogColor", frameFog[0], frameFog[1], frameFog[2])
        shader.setFloat("uSeaReach", world.seaReach.toFloat())
        shader.setFloat("uUnderwater", if (world.underwater) 1f else 0f)
        applyShadowUniforms(shader, true)
        applyLamps(shader, true)
        if (field != null) applyTsunami(shader, field, world.radius, cameraPos, frameTime)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        mesh.draw()
        GLES30.glEnable(GLES30.GL_CULL_FACE)
        GLES30.glDisable(GLES30.GL_BLEND)
    }

    // --- shadows ------------------------------------------------------------

    /** The player's choice, or null to go by the device. Set from the UI thread. */
    @Volatile var shadowChoice: ShadowQuality? = null

    private var shadowQuality = ShadowQuality.OFF
    private var nearMap: ShadowMap? = null
    private var farMap: ShadowMap? = null
    private val nearFrustum = ShadowFrustum()
    private val farFrustum = ShadowFrustum()
    private var vesselDepth: ShaderProgram? = null

    /** The shadow pass's solid items many to a call, as the main pass draws them. See [drawShadowBatches]. */
    private var vesselDepthInstanced: ShaderProgram? = null
    private val shadowBuffer = IntArray(1)
    private val shadowGroups = LinkedHashMap<com.rm.apogee.core.part.Shape, Array<IntList?>>()
    private val shadowCommands = IntList()
    private val shadowShapes = ArrayList<com.rm.apogee.core.part.Shape>()
    private val shadowCaps = IntList()
    private var seaProgram: ShaderProgram? = null
    private var seaBakedProgram: ShaderProgram? = null
    private var seaMesh: SeaMesh? = null
    private val seaOrigin = Vec3()
    private var terrainDepth: ShaderProgram? = null
    private var nearOn = false
    private var farOn = false
    private var farValid = false
    private var farDrawnNanos = 0L
    private var farDay = true
    private val farCameraFixed = Vec3()
    private var shadowStrength = 0f
    private val toLight = Vec3()
    private val shadowMatcher = ItemMatcher()
    private val cloudTexture = IntArray(1)
    private var cloudRevision = -1

    /** A tsunami's flood grid on unit 4 for the ground's vertices, and the one last uploaded. */
    private val floodTexture = IntArray(1)
    private var floodUploaded: TsunamiFlood? = null
    private val tsunamiTexture = IntArray(1)
    private var tsunamiUploaded: TsunamiField? = null
    private val tsunamiTexels = FloatArray(TsunamiField.SIDE * TsunamiField.SIDE * 4)
    private var tsunamiStaging: GlData? = null

    /**
     * 1 by 1 stand-ins for the shadow maps and cloud shadow, bound while they're off: a shadow
     * sampler on an empty unit is undefined, and one desktop driver crashes on it.
     */
    private val standIns = IntArray(2)
    private val cloudMatrix = FloatArray(16)
    private var cloudOn = 0f
    private val scratchShadow = Vec3()
    private val scratchShadow2 = Vec3()

    /** A GL context exists, new or made again, so everything's built for it. On the GL thread. */
    fun onSurfaceCreated() {
        detectedQuality = detectTier()
        qualityTier = qualityChoice ?: detectedQuality
        onTierDetected(detectedQuality)

        GLES30.glClearColor(0.01f, 0.012f, 0.03f, 1f)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        GLES30.glEnable(GLES30.GL_CULL_FACE)
        GLES30.glCullFace(GLES30.GL_BACK)

        // The EGL context can be lost and recreated, so every GL object is rebuilt here, not in the
        // constructor. Anything cached across this boundary is a dangling name.
        releaseGlObjects()

        vesselProgram = ShaderProgram(Shaders.VESSEL_VERTEX, Shaders.VESSEL_FRAGMENT, "vessel")
        cloudProgram = ShaderProgram(Shaders.CLOUD_INSTANCED_VERTEX, Shaders.CLOUD_INSTANCED_FRAGMENT, "cloud")
        GLES30.glGenBuffers(1, instanceBuffer, 0)
        GLES30.glGenBuffers(1, solidBuffer, 0)
        skyProgram = ShaderProgram(Shaders.SKY_VERTEX, Shaders.SKY_FRAGMENT, "sky")
        terrainProgram = ShaderProgram(Shaders.TERRAIN_VERTEX_TEXTURE, Shaders.TERRAIN_FRAGMENT, "terrain")
        terrainCalmProgram = ShaderProgram(Shaders.TERRAIN_VERTEX_CALM, Shaders.TERRAIN_FRAGMENT_CALM, "terrain-calm")
        terrainLowProgram = ShaderProgram(Shaders.TERRAIN_VERTEX_TEXTURE, Shaders.TERRAIN_FRAGMENT_LOW, "terrain-low")
        lineProgram = ShaderProgram(Shaders.LINE_VERTEX, Shaders.LINE_FRAGMENT, "line")

        globeMesh = TerrainMesh()
        uploadedGlobe = 0
        chunkIndices = SharedIndexBuffer(TerrainChunk.indices)
        scatterRenderer = ScatterRenderer().also { it.shadows = { program -> applyShadowUniforms(program, true); applyLamps(program, true) } }
        particleRenderer = ParticleRenderer()
        vesselDepth = ShaderProgram(Shaders.VESSEL_VERTEX, Shaders.DEPTH_FRAGMENT, "vessel-depth")
        vesselDepthInstanced = ShaderProgram(Shaders.CLOUD_INSTANCED_VERTEX, Shaders.DEPTH_FRAGMENT, "vessel-depth-instanced")
        GLES30.glGenBuffers(1, shadowBuffer, 0)
        seaProgram = ShaderProgram(Shaders.SEA_VERTEX, Shaders.SEA_FRAGMENT, "sea")
        seaBakedProgram = ShaderProgram(Shaders.SEA_VERTEX_BAKED, Shaders.SEA_FRAGMENT_BAKED, "sea-baked")
        terrainDepth = ShaderProgram(Shaders.TERRAIN_VERTEX, Shaders.DEPTH_FRAGMENT, "terrain-depth")

        // The sky shader makes its own vertices, but GLES still needs a bound VAO to draw.
        GLES30.glGenVertexArrays(1, emptyVao, 0)
        makeStandIns()
    }

    fun onSurfaceChanged(width: Int, height: Int) {
        viewportWidth = max(1, width)
        viewportHeight = max(1, height)
        frameBus.viewWidth = viewportWidth
        frameBus.viewHeight = viewportHeight
        GLES30.glViewport(0, 0, viewportWidth, viewportHeight)
    }

    fun onDrawFrame() {
        qualityTier = qualityChoice ?: detectedQuality
        val now = System.nanoTime()
        if (lastDrawNanos != 0L) lastFrameTimeNanos.set(now - lastDrawNanos)
        lastDrawNanos = now
        framesDrawn.incrementAndGet()
        com.rm.apogee.platform.AllocProbe.threadBytes?.let { probe ->
            synchronized(passBytes) { passBytesFrames++ }
            passBytesMark = probe()
        }

        drawThumbnails()
        if (timePasses) { GLES30.glFinish(); passMark = System.nanoTime() }

        GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)

        val pair = playback.pick(frameBus.latest(), now)
        frameBus.drawInterval = playback.drawInterval
        if (pair == null) return
        val latest = pair.latest
        // Null where the two frames don't blend, so everything's drawn where the latest has it.
        val previous = pair.previous.takeIf { playback.blending }
        val alpha = playback.alpha
        carry = if (previous != null) frameCarry.also { it.set(previous, latest) } else null
        val time = latest.world?.time ?: 0.0
        frameTime = previous?.world?.let { lerp(it.time, time, alpha) } ?: time

        val cameraPos = interpolateCamera(previous, latest, alpha)
        fogUp.setTo(cameraPos).let { if (it.lengthSq > 0.0) it.normalizeInPlace() else it.setTo(0.0, 1.0, 0.0) }
        frameDaylight = latest.world?.let { daylightAt(it, cameraPos) } ?: 1f
        nightDim(latest.world?.fogColor ?: CLEAR_FOG_COLOR, frameDaylight, frameFog)
        // A strike lights the fog it's in.
        latest.world?.flash?.takeIf { it > 0f }?.let { f -> for (c in 0 until 3) frameFog[c] += NightLight.FLASH[c] * NightLight.FLASH_AIR * f }
        latest.world?.let { now ->
            val before = previous?.world
            // Only between frames of the same body; across a sphere of influence change the
            // rotations are unrelated.
            if (before != null && before.radius == now.radius) {
                Quat.slerp(before.bodyRotation, now.bodyRotation, alpha, interpolatedBodyRotation)
            } else {
                interpolatedBodyRotation.setTo(now.bodyRotation)
            }
        }
        frameLampCount = latest.world?.let { placeLamps(it, previous?.world, alpha, cameraPos) } ?: 0
        frameSea[0] = (-cameraPos.x).toFloat(); frameSea[1] = (-cameraPos.y).toFloat(); frameSea[2] = (-cameraPos.z).toFloat()
        frameSea[3] = (latest.world?.seaRadius ?: 0.0).toFloat()
        latest.world?.water?.copyInto(frameWater)
        val aspect = viewportWidth.toDouble() / viewportHeight.toDouble()

        frameTanY = tan(latest.fovYRadians / 2)
        viewMatrix.setViewFromCameraRotation(interpolatedCameraRot)
        interpolatedCameraRot.rotate(Vec3.unitX(), cameraRight)
        interpolatedCameraRot.rotate(Vec3.unitY(), cameraUp)
        interpolatedCameraRot.rotate(Vec3(0.0, 0.0, -1.0), cameraForward)

        // Allocation in taking the sea goes under "upload", with the terrain's.
        allocMark(0)
        // The newest sea onto the GPU first, since it casts shadows too.
        latest.world?.sea?.let { next -> (seaMesh ?: SeaMesh().also { seaMesh = it }).take(next) }
        if (latest.world?.sea == null) seaMesh?.let { it.release(); seaMesh = null }
        allocMark(3)

        mark(0)
        prepareShadows(latest, previous, alpha, cameraPos)
        mark(1)

        // --- far pass: sky and planet -------------------------------------
        val world = latest.world
        var chunksFar = false
        // One list for the whole frame, so the globe and the chunks agree on who covers what.
        val chunks = terrainSource.drawList()
        if (world != null && world.underwater) {
            // Under the water there's no sky, only the murk.
            GLES30.glClearColor(frameFog[0], frameFog[1], frameFog[2], 1f)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
            GLES30.glClearColor(0.01f, 0.012f, 0.03f, 1f)
        } else if (world != null) {
            // Move the near plane out with the map camera so clouds retain depth above the globe.
            val farFar = maxOf(FAR_FAR_PLANE, latest.farReach)
            farProjection.setPerspective(latest.fovYRadians, aspect, FarProjection.nearPlane(latest, cameraPos, farFar), farFar)
            farViewProjection.setMultiplied(farProjection, viewMatrix)

            val atmosphereFactor = atmosphereFactorAt(world)
            drawSky(latest, world, cameraPos, aspect, atmosphereFactor)
            mark(2)
            uploadPendingTerrain()
            mark(3)
            drawGlobe(world, cameraPos, atmosphereFactor, chunks)
            chunksFar = terrainSource.chunksFar
            if (chunksFar) drawChunks(world, cameraPos, atmosphereFactor, chunks, far = true)
            mark(4)
            drawItems(latest.farItems, null, latest, 0.0, cameraPos, farViewProjection.m)
            drawFarGlobes(latest.farGlobes, world, cameraPos, atmosphereFactor)
            drawCloudShell(world, cameraPos)
            drawHurricaneVeil(world, cameraPos, farViewProjection.m, HURRICANE_VEIL_SPLIT, Float.MAX_VALUE)
            drawDustVeil(world, cameraPos, farViewProjection.m, HURRICANE_VEIL_SPLIT, Float.MAX_VALUE)
            drawSnowVeil(world, cameraPos, farViewProjection.m, HURRICANE_VEIL_SPLIT, Float.MAX_VALUE)
            drawAshVeil(world, cameraPos, farViewProjection.m, HURRICANE_VEIL_SPLIT, Float.MAX_VALUE)
            mark(5)
            // Paths use the far projection, since an orbit is hundreds of kilometres across and the
            // near frustum would clip it. Drawn last, over everything, so near ground can't cover a
            // rover's course.
            linesDue = true

            // Take back the whole depth range for the near pass.
            GLES30.glClear(GLES30.GL_DEPTH_BUFFER_BIT)
        }
        latest.room?.let { drawRoom(it, cameraPos, aspect) }

        // --- near pass: craft ----------------------------------------------
        val nearest = previous?.let { minOf(it.nearestDistance, latest.nearestDistance) } ?: latest.nearestDistance
        val nearPlane = (nearest * 0.5).coerceIn(NEAR_NEAR_PLANE, MAX_NEAR_PLANE)
        nearProjection.setPerspective(latest.fovYRadians, aspect, nearPlane, NEAR_FAR_PLANE)
        nearViewProjection.setMultiplied(nearProjection, viewMatrix)
        // The patch belongs in the near pass: the far pass starts at 100 m, which would leave the
        // craft on the edge of a hole.
        mark(6)
        if (world != null && !chunksFar) drawChunks(world, cameraPos, atmosphereFactorAt(world), chunks, far = false)
        mark(7)
        if (world != null) drawScatter(world, cameraPos, atmosphereFactorAt(world))
        mark(8)
        drawVessels(latest, previous, alpha, cameraPos)
        mark(9)
        if (world != null) drawSea(world, cameraPos)
        mark(10)
        // Cloud after the sea, or the blended sea lays a disc of blue over the cloud deck below a
        // high craft.
        drawDeferredTranslucent(latest, alpha, cameraPos)
        // Hurricanes nearer than the far pass drew them, behind near ground and craft. After the
        // puffs: it only shows from above 12 km, over a veil 10 km up, so the puffs are under it.
        if (world != null && !world.underwater) {
            drawHurricaneVeil(world, cameraPos, nearViewProjection.m, 0f, HURRICANE_VEIL_SPLIT)
            drawDustVeil(world, cameraPos, nearViewProjection.m, 0f, HURRICANE_VEIL_SPLIT)
            drawSnowVeil(world, cameraPos, nearViewProjection.m, 0f, HURRICANE_VEIL_SPLIT)
            drawAshVeil(world, cameraPos, nearViewProjection.m, 0f, HURRICANE_VEIL_SPLIT)
        }
        mark(12)
        latest.particles?.let { particles ->
            val world = latest.world
            particlesBefore(previous, latest, alpha, cameraPos)
            particleRenderer?.draw(
                particles, latest.particleShapes, nearViewProjection.m,
                (world?.fogDistance ?: WorldView.CLEAR_FOG).toFloat(), frameFog, particleShift, particleBack,
            ) { setDustFog(it, world) }
        }
        mark(11)
        if (linesDue) {
            linesDue = false
            GLES30.glDisable(GLES30.GL_DEPTH_TEST)
            drawLines(latest, cameraPos)
            GLES30.glEnable(GLES30.GL_DEPTH_TEST)
        }
        // Lines' allocation goes under "lines"; their time stays in "particles".
        allocMark(6)
        com.rm.apogee.platform.AllocProbe.note("gl")
        if (timePasses) synchronized(passNanos) {
            passFrames++
            passItems += latest.items.size
            passFarItems += latest.farItems.size
            passParticles += latest.particleShapes
        }
        // Done with these frames' items, so the frame builder can fill older ones again.
        frameBus.drawn(pair)
    }

    /** Which frames to draw between, and how far along. */
    private val playback = FramePlayback()
    private val frameCarry = FrameCarry()
    /** [frameCarry] while this draw blends two frames, or null. */
    private var carry: FrameCarry? = null
    /** Universe time as drawn. */
    private var frameTime = 0.0

    private val particleShift = FloatArray(3)
    private var particleBack = 0f

    /**
     * Particles are placed from the latest frame's camera at its time. Works out how to draw them
     * at this draw's: moved with the ground to where [cameraPos] sees them, and each back along its
     * own way by [particleBack] seconds.
     */
    private fun particlesBefore(previous: RenderFrame?, latest: RenderFrame, alpha: Double, cameraPos: Vec3) {
        particleShift.fill(0f); particleBack = 0f
        val world = latest.world ?: return
        if (previous == null) return
        world.bodyRotation.inverseRotate(latest.cameraPosition, scratchParticle)
        interpolatedBodyRotation.rotate(scratchParticle, scratchParticle).subInPlace(cameraPos)
        particleShift[0] = scratchParticle.x.toFloat()
        particleShift[1] = scratchParticle.y.toFloat()
        particleShift[2] = scratchParticle.z.toFloat()
        // Paused, they hold still. A long gap between frames only moves them a tenth of a second.
        if (world.warp > 0.0) {
            val span = (latest.timestampNanos - previous.timestampNanos) / 1e9
            particleBack = ((1.0 - alpha) * span.coerceIn(0.0, 0.1)).toFloat()
        }
    }
    private val scratchParticle = Vec3()

    /** The air's colour over distance, for every lit shader. This world's. */
    private fun setHaze(shader: ShaderProgram, world: WorldView?) {
        val haze = (world?.sky ?: SkyColours.TERRA).haze
        shader.setVec3("uHaze", haze[0], haze[1], haze[2])
        setDustFog(shader, world)
    }

    /** Up at the camera this frame, render space, for the dust layer's fog. */
    private val fogUp = Vec3()

    /** The dust layer's fog (see Shaders.DUST_FOG): off with no dust, so it costs nothing. */
    private fun setDustFog(shader: ShaderProgram, world: WorldView?) {
        val fog = world?.dustFog ?: 0.0
        shader.setFloat("uDustFog", fog.toFloat())
        if (fog <= 0.0) return
        shader.setFloat("uDustTop", world!!.dustTop.toFloat())
        shader.setVec3("uFogUp", fogUp.x.toFloat(), fogUp.y.toFloat(), fogUp.z.toFloat())
    }

    /**
     * How much atmosphere is overhead: 1 at the datum, 0 in vacuum. On the simulation's density
     * curve, so the sky fades where drag and engines say it should.
     */
    private fun atmosphereFactorAt(world: WorldView): Float {
        if (world.atmosphereHeight <= 0.0) return 0f
        if (world.cameraAltitude >= world.atmosphereHeight) return 0f
        val density = kotlin.math.exp(
            -world.cameraAltitude.coerceAtLeast(0.0) / world.atmosphereScaleHeight
        )
        // Raised to a fractional power so the sky stays solid through the low atmosphere. Plain
        // density is already 0.87 at 800 m, enough for stars to show by day just off the pad. Thin
        // air makes only a little sky: black overhead, a glow at the rim.
        return Math.pow(density, 0.30).toFloat() * world.sky.depth
    }

    private fun drawSky(
        frame: RenderFrame,
        world: WorldView,
        cameraPos: Vec3,
        aspect: Double,
        atmosphereFactor: Float,
    ) {
        val shader = skyProgram ?: return
        shader.use()
        // The sky is behind everything, so it neither tests nor writes depth.
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthMask(false)

        shader.setVec3("uCameraRight", cameraRight.x.toFloat(), cameraRight.y.toFloat(), cameraRight.z.toFloat())
        shader.setVec3("uCameraUp", cameraUp.x.toFloat(), cameraUp.y.toFloat(), cameraUp.z.toFloat())
        shader.setVec3("uCameraForward", cameraForward.x.toFloat(), cameraForward.y.toFloat(), cameraForward.z.toFloat())
        shader.setFloat("uTanHalfFov", tan(frame.fovYRadians * 0.5).toFloat())
        shader.setFloat("uAspect", aspect.toFloat())

        upDirection.setTo(cameraPos).normalizeInPlace()
        if (upDirection.lengthSq < 0.5) upDirection.setTo(Vec3.unitY())
        shader.setVec3("uUpDirection", upDirection.x.toFloat(), upDirection.y.toFloat(), upDirection.z.toFloat())
        shader.setVec3(
            "uSunDirection",
            world.sunDirection.x.toFloat(),
            world.sunDirection.y.toFloat(),
            world.sunDirection.z.toFloat(),
        )
        shader.setFloat("uAtmosphereFactor", atmosphereFactor)
        shader.setFloat("uLightScale", frame.world?.lightScale ?: 1f)
        shader.setFloat("uFlash", frame.world?.flash ?: 0f)
        setHaze(shader, frame.world)
        (frame.world?.sky ?: SkyColours.TERRA).let { sky ->
            shader.setVec3("uZenith", sky.zenith[0], sky.zenith[1], sky.zenith[2])
            shader.setVec3("uHorizon", sky.horizon[0], sky.horizon[1], sky.horizon[2])
            shader.setVec3("uSunset", sky.sunset[0], sky.sunset[1], sky.sunset[2])
            shader.setVec3("uRim", sky.rim[0], sky.rim[1], sky.rim[2])
        }
        val sunSize = frame.world?.sunSize ?: 0.0
        shader.setFloat("uSunCos", if (sunSize > 0.0) kotlin.math.cos(sunSize).toFloat() else 2f)
        shader.setFloat("uSunGlow", kotlin.math.sqrt((frame.world?.sunStrength ?: 1.0).coerceIn(0.0, 1.0)).toFloat())
        shader.setFloat("uSkyFog", frame.world?.skyFog ?: 0f)
        shader.setVec3("uFogColor", frameFog[0], frameFog[1], frameFog[2])
        shader.setFloat("uDaylight", frameDaylight)

        GLES30.glBindVertexArray(emptyVao[0])
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
        GLES30.glBindVertexArray(0)

        GLES30.glDepthMask(true)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
    }

    private var roomProgram: ShaderProgram? = null

    /** The builder's wall and floor, behind everything. One triangle over the screen. */
    private fun drawRoom(room: BuilderRoom, cameraPos: Vec3, aspect: Double) {
        val shader = roomProgram ?: ShaderProgram(Shaders.SKY_VERTEX, Shaders.ROOM_FRAGMENT, "room").also { roomProgram = it }
        shader.use()
        GLES30.glDisable(GLES30.GL_DEPTH_TEST)
        GLES30.glDepthMask(false)
        fun vec(name: String, v: Vec3) = shader.setVec3(name, v.x.toFloat(), v.y.toFloat(), v.z.toFloat())
        vec("uCameraRight", cameraRight)
        vec("uCameraUp", cameraUp)
        vec("uCameraForward", cameraForward)
        shader.setFloat("uTanHalfFov", frameTanY.toFloat())
        shader.setFloat("uAspect", aspect.toFloat())
        vec("uCamera", cameraPos)
        vec("uUp", room.up)
        vec("uAhead", room.ahead)
        vec("uCentre", room.centre)
        shader.setFloat("uFloor", room.floor.toFloat())
        shader.setFloat("uReach", room.reach.toFloat())
        GLES30.glBindVertexArray(emptyVao[0])
        GLES30.glDrawArrays(GLES30.GL_TRIANGLES, 0, 3)
        GLES30.glBindVertexArray(0)
        GLES30.glDepthMask(true)
        GLES30.glEnable(GLES30.GL_DEPTH_TEST)
    }

    /** Takes whatever the game thread has finished building. */
    private fun uploadPendingTerrain() {
        terrainSource.globe(uploadedGlobe)?.let { pending ->
            globeMesh?.upload(pending.data.vertices, pending.data.indices)
            globePatches = pending.data.patches
            uploadedGlobe = pending.revision
            uploadedGlobeRadius = pending.radius
        }
    }

    private var cloudShellProgram: ShaderProgram? = null
    private var cloudShellMesh: CloudShellMesh? = null

    /**
     * The planet's cloud over the globe on the map: a blended veil, its far half hidden by depth
     * already drawn.
     */
    private fun drawCloudShell(world: WorldView, cameraPos: Vec3) {
        val shell = world.cloudShell ?: return
        val shader = cloudShellProgram ?: ShaderProgram(Shaders.CLOUD_SHELL_VERTEX, Shaders.CLOUD_SHELL_FRAGMENT, "cloud-shell").also { cloudShellProgram = it }
        val mesh = cloudShellMesh ?: CloudShellMesh().also { cloudShellMesh = it }
        if (mesh.revision != shell.revision) mesh.upload(shell)
        shader.use()
        modelMatrix.setFromTrs(Vec3.zero(), interpolatedBodyRotation, cameraPos, world.radius)
        shader.setMat4("uModel", modelMatrix.m)
        shader.setMat4("uViewProjection", farViewProjection.m)
        shader.setVec3("uSunDirection", world.sunDirection.x.toFloat(), world.sunDirection.y.toFloat(), world.sunDirection.z.toFloat())
        // Cells about 40 km across, drifting one across in a couple of hours.
        shader.setFloat("uNoiseScale", (world.radius / CLOUD_SHELL_CELL).toFloat())
        shader.setFloat("uDrift", ((frameTime / CLOUD_SHELL_DRIFT) % 1_000.0).toFloat())
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glDepthMask(false)
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        mesh.draw()
        GLES30.glEnable(GLES30.GL_CULL_FACE)
        GLES30.glDepthMask(true)
        GLES30.glDisable(GLES30.GL_BLEND)
    }

    private var hurricaneVeilProgram: ShaderProgram? = null
    private var dustVeilProgram: ShaderProgram? = null
    private var hurricaneVeilMesh: CloudShellMesh? = null

    /**
     * The hurricanes' discs, between [from] and [to] metres from the camera, over what's already
     * drawn with [viewProjection]. Blended and leaving depth alone; the world's ball hides the far
     * side.
     */
    private fun drawHurricaneVeil(world: WorldView, cameraPos: Vec3, viewProjection: FloatArray, from: Float, to: Float) {
        val veil = world.hurricaneVeil ?: return
        if (world.hurricaneVeilAlpha <= 0.01f) return
        val mesh = hurricaneVeilMesh ?: CloudShellMesh().also { hurricaneVeilMesh = it }
        val shader = hurricaneVeilProgram ?: ShaderProgram(Shaders.HURRICANE_VEIL_VERTEX, Shaders.HURRICANE_VEIL_FRAGMENT, "hurricane-veil").also { hurricaneVeilProgram = it }
        drawVeil(shader, veil, mesh, world.hurricaneVeilAlpha, world, cameraPos, viewProjection, from, to)
    }

    private var dustVeilMesh: CloudShellMesh? = null

    /** Dust storms' sheets and a world storm's veil, drawn as the hurricanes' are. */
    private fun drawDustVeil(world: WorldView, cameraPos: Vec3, viewProjection: FloatArray, from: Float, to: Float) {
        val veil = world.dustVeil ?: return
        if (world.dustVeilAlpha <= 0.01f) return
        val mesh = dustVeilMesh ?: CloudShellMesh().also { dustVeilMesh = it }
        val shader = dustVeilProgram ?: ShaderProgram(Shaders.HURRICANE_VEIL_VERTEX, Shaders.DUST_VEIL_FRAGMENT, "dust-veil").also { dustVeilProgram = it }
        drawVeil(shader, veil, mesh, world.dustVeilAlpha, world, cameraPos, viewProjection, from, to)
    }

    private var snowVeilMesh: CloudShellMesh? = null

    /** Blizzards' white sheets, drawn as the dust's are, in their own colour. */
    private fun drawSnowVeil(world: WorldView, cameraPos: Vec3, viewProjection: FloatArray, from: Float, to: Float) {
        val veil = world.snowVeil ?: return
        if (world.snowVeilAlpha <= 0.01f) return
        val mesh = snowVeilMesh ?: CloudShellMesh().also { snowVeilMesh = it }
        val shader = dustVeilProgram ?: ShaderProgram(Shaders.HURRICANE_VEIL_VERTEX, Shaders.DUST_VEIL_FRAGMENT, "dust-veil").also { dustVeilProgram = it }
        drawVeil(shader, veil, mesh, world.snowVeilAlpha, world, cameraPos, viewProjection, from, to)
    }

    private var ashVeilMesh: CloudShellMesh? = null

    /** Ash clouds' ribbons, drawn as the dust's are, in their own colour. */
    private fun drawAshVeil(world: WorldView, cameraPos: Vec3, viewProjection: FloatArray, from: Float, to: Float) {
        if (debugNoAshVeil) return
        val veil = world.ashVeil ?: return
        if (world.ashVeilAlpha <= 0.01f) return
        val mesh = ashVeilMesh ?: CloudShellMesh().also { ashVeilMesh = it }
        val shader = dustVeilProgram ?: ShaderProgram(Shaders.HURRICANE_VEIL_VERTEX, Shaders.DUST_VEIL_FRAGMENT, "dust-veil").also { dustVeilProgram = it }
        drawVeil(shader, veil, mesh, world.ashVeilAlpha, world, cameraPos, viewProjection, from, to)
    }

    private fun drawVeil(shader: ShaderProgram, veil: CloudShell, mesh: CloudShellMesh, alpha: Float, world: WorldView, cameraPos: Vec3, viewProjection: FloatArray, from: Float, to: Float) {
        if (mesh.revision != veil.revision) mesh.upload(veil)
        shader.use()
        modelMatrix.setFromTrs(Vec3.zero(), interpolatedBodyRotation, cameraPos, world.radius)
        shader.setMat4("uModel", modelMatrix.m)
        shader.setMat4("uViewProjection", viewProjection)
        shader.setVec3("uSunDirection", world.sunDirection.x.toFloat(), world.sunDirection.y.toFloat(), world.sunDirection.z.toFloat())
        shader.setFloat("uNoiseScale", (world.radius / HURRICANE_VEIL_CELL).toFloat())
        shader.setFloat("uDrift", ((frameTime / CLOUD_SHELL_DRIFT) % 1_000.0).toFloat())
        shader.setFloat("uAlpha", alpha)
        shader.setFloat("uFrom", from)
        shader.setFloat("uTo", to)
        shader.setVec3("uCentre", (-cameraPos.x).toFloat(), (-cameraPos.y).toFloat(), (-cameraPos.z).toFloat())
        shader.setFloat("uRadius", (world.radius * 0.999).toFloat())
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glDepthMask(false)
        GLES30.glDisable(GLES30.GL_CULL_FACE)
        mesh.draw()
        GLES30.glEnable(GLES30.GL_CULL_FACE)
        GLES30.glDepthMask(true)
        GLES30.glDisable(GLES30.GL_BLEND)
    }

    /** Other worlds' globe meshes, by body id, uploaded once each. */
    private val farGlobeMeshes = HashMap<String, TerrainMesh>()
    private val farGlobeCentre = Vec3()

    /**
     * Other worlds big enough in the sky, each as its own globe lit by the sun where it really is.
     * Its sea is the flat water the globe carries, and our air's haze isn't laid over it, only the
     * day sky's wash.
     */
    private fun drawFarGlobes(globes: List<FarGlobe>, world: WorldView, cameraPos: Vec3, atmosphereFactor: Float) {
        if (globes.isEmpty()) return
        val shader = terrainCalmProgram ?: return
        shader.use()
        // The calm program may not have drawn this frame's ground, so set its water and lamps here.
        applyLamps(shader, false)
        for (far in globes) {
            val mesh = farGlobeMeshes.getOrPut(far.id) { TerrainMesh().also { it.upload(far.globe.vertices, far.globe.indices) } }
            if (!mesh.isReady) continue
            modelMatrix.setFromTrs(far.position, far.rotation, cameraPos, far.radius)
            applySurfaceUniforms(shader, world, atmosphereFactor, cameraPos)
            farGlobeCentre.setTo(far.position).subInPlace(cameraPos)
            shader.setVec3("uBodyCentre", farGlobeCentre.x.toFloat(), farGlobeCentre.y.toFloat(), farGlobeCentre.z.toFloat())
            shader.setFloat("uSeaReach", 0f)
            shader.setFloat("uTide", 0f)
            applyTsunami(shader, null, far.radius, cameraPos, 0.0)
            shader.setFloat("uMethane", if (far.id == "aurantia") 1f else 0f)
            shader.setFloat("uHasAtmosphere", if (far.hasAir) 1f else 0f)
            shader.setFloat("uDiscardNearer", 0f)
            shader.setFloat("uSkyBody", 1f)
            shader.setVec3("uFarRim", far.rim[0], far.rim[1], far.rim[2])
            shader.setVec4("uFarDust", far.dustColour[0], far.dustColour[1], far.dustColour[2], far.dust)
            applyShadowUniforms(shader, false)
            drawPatches(mesh, far.globe.patches, shader, far.position, far.rotation, far.radius, cameraPos, 0.0)
        }
        shader.setFloat("uSkyBody", 0f)
        shader.setFloat("uGlobe", 0f)
    }

    /** The terrain program for [world]: the tsunami one only with a tsunami near, its cheaper one on LOW. */
    private fun terrainFor(world: WorldView): ShaderProgram? = when {
        world.tsunami == null || debugNoTsunamiTerrain -> terrainCalmProgram
        debugLegacyTsunamiTerrain && qualityTier == QualityTier.LOW -> legacyTerrainLowProgram
            ?: ShaderProgram(Shaders.TERRAIN_VERTEX, Shaders.TERRAIN_FRAGMENT_LOW, "terrain-low-legacy").also { legacyTerrainLowProgram = it }
        debugLegacyTsunamiTerrain -> legacyTerrainProgram
            ?: ShaderProgram(Shaders.TERRAIN_VERTEX, Shaders.TERRAIN_FRAGMENT, "terrain-legacy").also { legacyTerrainProgram = it }
        qualityTier == QualityTier.LOW -> terrainLowProgram
        else -> terrainProgram
    }

    /** The whole body, for the view from any distance. */
    private fun drawGlobe(world: WorldView, cameraPos: Vec3, atmosphereFactor: Float, chunks: List<DrawEntry>) {
        val shader = terrainFor(world) ?: return
        val mesh = globeMesh ?: return
        if (!mesh.isReady || !world.drawFarSurface) return
        // Just into another world's pull, the last world's globe isn't drawn at this one's size.
        if (uploadedGlobeRadius > 0.0 && kotlin.math.abs(uploadedGlobeRadius - world.radius) > 1.0) return

        shader.use()
        // Globe vertices are in body radii, so the model matrix scales them, and rotates them since
        // terrain turns with the planet.
        modelMatrix.setFromTrs(Vec3.zero(), interpolatedBodyRotation, cameraPos, world.radius)
        applySurfaceUniforms(shader, world, atmosphereFactor, cameraPos)
        applyShadowUniforms(shader, false)
        applyLamps(shader, false)
        // A little inside the chunks' reach, so there's no gap. The frame can be older than the list.
        val covered = if (chunks.isEmpty()) 0.0 else world.chunkRange * 0.85
        shader.setFloat("uDiscardNearer", covered.toFloat())
        drawPatches(mesh, globePatches, shader, NO_OFFSET, interpolatedBodyRotation, world.radius, cameraPos, covered)
        shader.setFloat("uGlobe", 0f)
    }

    private val patchCentre = Vec3()
    private val patchFrom = Vec3()
    private val patchToCamera = Vec3()
    private var patchRuns = IntArray(64)

    /**
     * Draws what can be seen of a globe [radius] metres in radius at [position]: squares on screen,
     * this side of its horizon and not wholly nearer than [covered] metres.
     */
    private fun drawPatches(
        mesh: TerrainMesh, patches: PlanetMesh.Patches?, shader: ShaderProgram,
        position: Vec3, rotation: Quat, radius: Double, cameraPos: Vec3, covered: Double,
    ) {
        shader.setFloat("uGlobe", if (patches != null) 1f else 0f)
        if (patches == null) return mesh.draw()
        val spheres = patches.spheres
        val from = patchFrom.setTo(cameraPos).subInPlace(position)
        val away = (from.length / radius).coerceAtLeast(patches.lowest)
        val toCamera = rotation.inverseRotate(from, patchToCamera).normalizeInPlace()
        // How far round the globe its lowest ground lets its highest show.
        val horizon = kotlin.math.acos(patches.lowest / away) + kotlin.math.acos(patches.lowest / patches.highest)
        val tanY = frameTanY
        val aspect = viewportWidth.toDouble() / viewportHeight
        var runs = 0
        var last = -2
        for (k in 0 until patches.count) {
            val o = k * 4
            val x = spheres[o].toDouble(); val y = spheres[o + 1].toDouble(); val z = spheres[o + 2].toDouble()
            val length = kotlin.math.sqrt(x * x + y * y + z * z)
            // Room for the tide and a tsunami on its water.
            val reach = spheres[o + 3] + PATCH_MARGIN / radius
            val round = horizon + kotlin.math.asin((reach / length).coerceAtMost(1.0))
            if (round < Math.PI && x * toCamera.x + y * toCamera.y + z * toCamera.z < length * kotlin.math.cos(round)) continue
            rotation.rotate(patchCentre.setTo(x, y, z), patchCentre).mulInPlace(radius).subInPlace(from)
            if (patchCentre.length + reach * radius < covered) continue
            if (!terrainVisibility.visible(patchCentre, reach * radius, interpolatedCameraRot, tanY, aspect)) continue
            if (k == last + 1) {
                patchRuns[runs * 2 - 1] = k
            } else {
                if (runs * 2 + 2 > patchRuns.size) patchRuns = patchRuns.copyOf(patchRuns.size * 2)
                patchRuns[runs * 2] = k; patchRuns[runs * 2 + 1] = k
                runs++
            }
            last = k
        }
        mesh.drawRuns(patchRuns, runs, PlanetMesh.PATCH_INDICES)
    }

    /** Chunk meshes that aren't drawn any more, kept to be written over. A few at most. */
    private val spareChunkMeshes = ArrayList<TerrainMesh>()

    private fun retire(mesh: TerrainMesh) {
        if (spareChunkMeshes.size < MAX_SPARE_CHUNK_MESHES) spareChunkMeshes.add(mesh) else mesh.release()
    }

    /**
     * The chunks the game side chose, drawn over the globe: in the near pass, or from orbit in the
     * far one, whose depth reaches that far. Vertices are metres
     * from each chunk's centre and the camera is subtracted here in double, so float only sees a
     * few metres and the ground doesn't shimmer.
     */
    private fun drawChunks(world: WorldView, cameraPos: Vec3, atmosphereFactor: Float, list: List<DrawEntry>, far: Boolean) {
        val projection = if (far) farViewProjection else nearViewProjection
        val tsunamiShader = terrainFor(world) ?: return
        val indices = chunkIndices ?: return

        // Upload a few new ones per frame: each is a buffer allocation and copy, and dozens at once
        // over new ground is a visible hitch. Anything not uploaded is skipped this frame (the
        // builder only lists built chunks, so it's a frame late, not a lasting hole).
        //
        // Releases go first: a chunk released then rebuilt is queued in that order, and freeing
        // after uploading would free the new one.
        while (true) {
            val key = terrainSource.nextReleased() ?: break
            chunkMeshes.remove(key)?.let(::retire)
            chunkShownAt.remove(key)
        }
        // Up to a count and a time: low and fast over new ground there are always more waiting.
        var uploads = 0
        val uploadStarted = System.nanoTime()
        while (uploads < MAX_CHUNK_UPLOADS_PER_FRAME && (uploads == 0 || System.nanoTime() - uploadStarted < CHUNK_UPLOAD_BUDGET_NANOS)) {
            val chunk = terrainSource.nextToUpload() ?: break
            val vertices = chunk.vertices ?: continue
            chunkMeshes.remove(chunk.key)?.let(::retire)
            // A retired mesh is the same size as any other, so its buffers are written over, not
            // remade.
            val mesh = if (spareChunkMeshes.isNotEmpty()) spareChunkMeshes.removeAt(spareChunkMeshes.size - 1) else TerrainMesh(indices)
            mesh.upload(vertices, coarse = chunk.coarseVertices)
            chunk.vertices = null
            chunk.coarseVertices = null
            chunkShownAt.remove(chunk.key)
            chunkMeshes[chunk.key] = mesh
            terrainSource.markUploaded(chunk.key)
            uploads++
        }

        var shader: ShaderProgram? = null
        val now = System.nanoTime()
        val tanY = frameTanY
        val aspect = viewportWidth.toDouble() / viewportHeight
        // The packed field bounds the shader's interpolated wave height. Flood levels use two bytes.
        var waterMargin = Shaders.SEA_BLEND_SINK + kotlin.math.abs(world.tide) + maxOf(1.0, world.radius * 1e-6)
        world.tsunami?.let { field ->
            var wave = 0.0
            for (height in field.values) wave = maxOf(wave, kotlin.math.abs(height.toDouble()) * 0.01)
            waterMargin += wave + TsunamiFlood.MAX_LEVEL
        }
        val morphFocus = terrainSource.focus()
        for (entry in list) {
            val chunk = entry.chunk
            val mesh = chunkMeshes[chunk.key] ?: continue
            if (chunk.key !in drawnChunks || chunk.key !in chunkShownAt) {
                chunkShownAt[chunk.key] = if (chunk.key.parent in drawnChunks) now else now - TERRAIN_MORPH_NANOS
            }
            val appeared = chunkShownAt.getValue(chunk.key)
            val arrival = GridMorph.smooth(0.0, TERRAIN_MORPH_NANOS.toDouble(), (now - appeared).toDouble()).toFloat()
            if (arrival == 1f) terrainSource.markSettled(chunk.key)
            interpolatedBodyRotation.rotate(chunk.centre, scratchChunkCentre)
            // Reject only whole spheres outside the view, including any water they may draw.
            // The legacy path keeps the original ground-only check behind the camera.
            scratchChunkCentre.subInPlace(cameraPos)
            if (debugLegacyTerrainCulling) {
                if ((scratchChunkCentre dot cameraForward) < -chunk.boundingRadius) continue
            } else if (!terrainVisibility.visible(scratchChunkCentre, chunk.waterRadius + waterMargin,
                    interpolatedCameraRot, tanY, aspect)) continue
            scratchChunkCentre.addInPlace(cameraPos)
            val program = if (!debugLegacyTsunamiTerrain && tsunamiSafeGround(chunk, world.radius, world.tide))
                terrainCalmProgram ?: tsunamiShader else tsunamiShader
            if (shader !== program) {
                shader = program
                program.use()
                applySurfaceUniforms(program, world, atmosphereFactor, cameraPos)
                // In the far pass, no shadows and no sea dark, as on the globe: coarse triangles dip
                // under the datum between their corners.
                applyShadowUniforms(program, !far)
                applyLamps(program, !far)
                program.setMat4("uViewProjection", projection.m)
                program.setFloat("uDiscardNearer", 0f)
            }
            program.setFloat("uMorph", 1f - entry.detailAt(morphFocus) * arrival)
            program.setFloat("uSkirtDrop", TerrainChunk.skirtDrop(world.radius, chunk.key.level).toFloat())
            modelMatrix.setFromTrs(scratchChunkCentre, interpolatedBodyRotation, cameraPos)
            program.setMat4("uModel", modelMatrix.m)
            mesh.drawQuadrants(entry.quadrants)
        }
        drawnChunks = list.mapTo(HashSet()) { it.key }
    }

    private fun drawScatter(world: WorldView, cameraPos: Vec3, atmosphereFactor: Float) {
        scatterRenderer?.draw(
            terrainSource.scatter.drawList(),
            interpolatedBodyRotation,
            cameraPos,
            cameraForward,
            nearViewProjection.m,
            world.sunDirection,
            atmosphereFactor,
            (world.atmosphereScaleHeight * 8.0).toFloat(),
            world,
            frameDaylight,
            frameFog,
            frameTime,
        ) { setDustFog(it, world) }
    }

    private fun applySurfaceUniforms(
        shader: ShaderProgram,
        world: WorldView,
        atmosphereFactor: Float,
        cameraPos: Vec3,
    ) {
        shader.setFloat("uMorph", 0f)
        shader.setFloat("uGlobe", 0f)
        shader.setMat4("uModel", modelMatrix.m)
        shader.setMat4("uViewProjection", farViewProjection.m)
        shader.setVec3(
            "uSunDirection",
            world.sunDirection.x.toFloat(),
            world.sunDirection.y.toFloat(),
            world.sunDirection.z.toFloat(),
        )
        shader.setFloat("uAtmosphereFactor", atmosphereFactor)
        shader.setFloat("uHazeDistance", (world.atmosphereScaleHeight * 8.0).toFloat())
        shader.setFloat("uHasAtmosphere", if (world.atmosphereHeight > 0.0) 1f else 0f)
        shader.setFloat("uLightScale", world.lightScale)
        shader.setFloat("uFlatLight", world.flatLight.coerceIn(0f, 1f))
        shader.setFloat("uFlash", world.flash)
        setHaze(shader, world)
        shader.setFloat("uFogDistance", world.fogDistance.toFloat())
        shader.setVec3("uFogColor", frameFog[0], frameFog[1], frameFog[2])
        shader.setFloat("uDaylight", frameDaylight)
        // The body's centre, camera-relative: the scene is drawn round the camera, and the body
        // sits at the world origin.
        shader.setVec3("uBodyCentre", (-cameraPos.x).toFloat(), (-cameraPos.y).toFloat(), (-cameraPos.z).toFloat())
        shader.setFloat("uSeaReach", if (world.sea != null) world.seaReach.toFloat() else 0f)
        shader.setFloat("uTide", world.tide.toFloat())
        if (shader !== terrainCalmProgram) applyTsunami(shader, world.tsunami, world.radius, cameraPos, frameTime)
        shader.setFloat("uMethane", if (world.water === WorldView.AURANTIA_WATER) 1f else 0f)
        world.sky.seaSky.let { shader.setVec3("uSeaSky", it[0], it[1], it[2]) }
    }

    private val tsunamiScratch = Vec3()

    /** A tsunami's sea round the camera for the flat water past the waves, or none. See [TsunamiField]. */
    private fun applyTsunami(shader: ShaderProgram, field: TsunamiField?, r: Double, cameraPos: Vec3, time: Double) {
        shader.setInt("uTsunamiFlood", 4)
        applyFlood(shader, field?.flood, r, cameraPos)
        if (field == null) {
            shader.setVec3("uTsunamiGrid", 1f, 0f, 0f)
            shader.setVec4("uTsunamiWave2", 0f, 0f, 0f, 0f)
            return
        }
        // At the datum under its centre, camera-relative.
        interpolatedBodyRotation.rotate(field.centre, tsunamiScratch)
        shader.setVec3("uTsunamiCentre", (tsunamiScratch.x * r - cameraPos.x).toFloat(), (tsunamiScratch.y * r - cameraPos.y).toFloat(), (tsunamiScratch.z * r - cameraPos.z).toFloat())
        interpolatedBodyRotation.rotate(field.east, tsunamiScratch)
        shader.setVec3("uTsunamiEast", tsunamiScratch.x.toFloat(), tsunamiScratch.y.toFloat(), tsunamiScratch.z.toFloat())
        interpolatedBodyRotation.rotate(field.north, tsunamiScratch)
        shader.setVec3("uTsunamiNorth", tsunamiScratch.x.toFloat(), tsunamiScratch.y.toFloat(), tsunamiScratch.z.toFloat())
        if (shader === terrainProgram || shader === terrainLowProgram || shader === seaProgram) {
            applyTsunamiTexture(field)
            shader.setInt("uTsunamiField", 5)
        } else {
            shader.setVec4Array("uTsunami", field.values, TsunamiField.VEC4S)
            shader.setVec4Array("uTsunamiFirst", field.first, TsunamiField.VEC4S)
            shader.setVec4Array("uTsunamiSecond", field.second, TsunamiField.VEC4S)
        }
        shader.setVec4("uTsunamiWave", field.period.toFloat(), (time - field.time).toFloat(), field.coastCap.toFloat(), field.shoalScale.toFloat())
        shader.setVec4("uTsunamiWave2", field.period2.toFloat(), field.coastCap2.toFloat(), 0f, 0f)
        shader.setVec3("uTsunamiGrid", field.spacing.toFloat(), 1f, 0f)
    }

    /** The same packed floats as the uniforms, fetched without dynamically indexing big arrays. */
    private fun applyTsunamiTexture(field: TsunamiField) {
        GLES30.glActiveTexture(GLES30.GL_TEXTURE5)
        if (tsunamiTexture[0] == 0) {
            GLES30.glGenTextures(1, tsunamiTexture, 0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tsunamiTexture[0])
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        } else GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, tsunamiTexture[0])
        if (tsunamiUploaded !== field) {
            for (i in 0 until TsunamiField.SIDE * TsunamiField.SIDE) {
                tsunamiTexels[4 * i] = field.values[i]
                tsunamiTexels[4 * i + 1] = field.first[i]
                tsunamiTexels[4 * i + 2] = field.second[i]
            }
            val buffer = tsunamiStaging ?: GlData(tsunamiTexels.size * 4).also { tsunamiStaging = it }
            buffer.putFloats(tsunamiTexels)
            GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RGBA32F, TsunamiField.SIDE, TsunamiField.SIDE, 0,
                GLES30.GL_RGBA, GLES30.GL_FLOAT, buffer)
            tsunamiUploaded = field
        }
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
    }

    /** A tsunami's flood over low land past the waves, or none, on unit 4. See [TsunamiFlood]. */
    private fun applyFlood(shader: ShaderProgram, flood: TsunamiFlood?, r: Double, cameraPos: Vec3) {
        if (flood == null) {
            shader.setVec4("uFloodGrid", 1f, 0f, 0f, 1f)
            return
        }
        if (flood !== floodUploaded) {
            if (floodTexture[0] == 0) {
                GLES30.glGenTextures(1, floodTexture, 0)
                GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, floodTexture[0])
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
                GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
            }
            GLES30.glActiveTexture(GLES30.GL_TEXTURE4)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, floodTexture[0])
            val buffer = GlData(flood.texels.size)
            buffer.putBytes(flood.texels)
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
            GLES30.glTexImage2D(
                GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RG8, flood.side, flood.side, 0,
                GLES30.GL_RG, GLES30.GL_UNSIGNED_BYTE, buffer,
            )
            GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
            floodUploaded = flood
        }
        interpolatedBodyRotation.rotate(flood.centre, tsunamiScratch)
        shader.setVec3("uFloodCentre", (tsunamiScratch.x * r - cameraPos.x).toFloat(), (tsunamiScratch.y * r - cameraPos.y).toFloat(), (tsunamiScratch.z * r - cameraPos.z).toFloat())
        interpolatedBodyRotation.rotate(flood.east, tsunamiScratch)
        shader.setVec3("uFloodEast", tsunamiScratch.x.toFloat(), tsunamiScratch.y.toFloat(), tsunamiScratch.z.toFloat())
        interpolatedBodyRotation.rotate(flood.north, tsunamiScratch)
        shader.setVec3("uFloodNorth", tsunamiScratch.x.toFloat(), tsunamiScratch.y.toFloat(), tsunamiScratch.z.toFloat())
        // The camera's height over the datum, worked out in double so the ground's height can be.
        shader.setVec4("uFloodGrid", flood.spacing.toFloat(), 1f, (cameraPos.length - r).toFloat(), r.toFloat())
    }

    /** Whether this frame's far pass set up the lines to be drawn at its end. */
    private var linesDue = false

    /**
     * Draws path polylines as ribbons a few pixels wide, over everything. The parts behind a world
     * in [RenderFrame.occluders] are drawn dim and broken, so a path still reads as one loop without
     * showing through the planet.
     */
    private fun drawLines(frame: RenderFrame, cameraPos: Vec3) {
        if (frame.lines.isEmpty()) return
        val shader = lineProgram ?: return
        shader.use()
        shader.setMat4("uViewProjection", farViewProjection.m)
        modelMatrix.setIdentity()
        shader.setMat4("uModel", modelMatrix.m)
        GLES30.glUniform4f(
            shader.uniform("uScreen"), viewportWidth * 0.5f, viewportHeight * 0.5f,
            maxOf(1.2f, minOf(viewportWidth, viewportHeight) / LINE_WIDTH_SHARE), 0f,
        )
        GLES30.glDepthMask(false)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        // A ribbon's quads face either way, depending on which way the path runs on screen.
        GLES30.glDisable(GLES30.GL_CULL_FACE)

        val occluders = frame.occluders
        var meshes = 0
        // Long segments are cut short, so one passing behind a world from one side of it to the
        // other is hidden in the middle rather than drawn across it.
        var shortest = Double.MAX_VALUE
        var k = 3
        while (k < occluders.size) { shortest = minOf(shortest, occluders[k]); k += 4 }
        val step = if (shortest < Double.MAX_VALUE) shortest * LINE_STEP_SHARE else Double.MAX_VALUE
        frame.lines.forEach { line ->
            val points = line.points
            linePoints.clear()
            // At most so many points a line, whatever its length.
            val most = (LINE_MOST_POINTS / maxOf(1, points.size)).coerceIn(1, LINE_MAX_PIECES)
            for (i in points.indices) {
                if (i > 0) {
                    val a = points[i - 1]; val p = points[i]
                    val pieces = (a.distanceTo(p) / step).toInt().coerceIn(1, most)
                    for (j in 1 until pieces) {
                        val t = j.toDouble() / pieces
                        linePoints.add(Vec3(a.x + (p.x - a.x) * t, a.y + (p.y - a.y) * t, a.z + (p.z - a.z) * t))
                    }
                }
                linePoints.add(points[i])
            }
            val count = linePoints.size
            val needed = count * 3
            if (lineScratch.size < needed) lineScratch = FloatArray(needed)
            if (lineHidden.size < count) lineHidden = BooleanArray(count)
            linePoints.forEachIndexed { i, point ->
                // Camera-relative, subtracted in double before narrowing.
                lineScratch[i * 3] = (point.x - cameraPos.x).toFloat()
                lineScratch[i * 3 + 1] = (point.y - cameraPos.y).toFloat()
                lineScratch[i * 3 + 2] = (point.z - cameraPos.z).toFloat()
                lineHidden[i] = occluders.isNotEmpty() && behindAWorld(point, cameraPos, occluders)
            }
            val hidden = lineHidden
            val anyHidden = (0 until count).any { hidden[it] }
            // In view, then behind: every other segment, dimmed.
            for (pass in 0..(if (anyHidden) 1 else 0)) {
                if (lineMeshes.size <= meshes) lineMeshes.add(LineMesh())
                val mesh = lineMeshes[meshes++]
                if (pass == 0) mesh.upload(lineScratch, count) { k -> !(hidden[k] && hidden[k + 1]) }
                else mesh.upload(lineScratch, count) { k -> hidden[k] && hidden[k + 1] && (k / HIDDEN_DASH) % 2 == 0 }
                val c = line.color
                lineColour[0] = c[0]; lineColour[1] = c[1]; lineColour[2] = c[2]
                lineColour[3] = (if (c.size > 3) c[3] else 1f) * (if (pass == 0) 1f else HIDDEN_ALPHA)
                shader.setVec4("uColor", lineColour)
                mesh.draw()
            }
        }

        GLES30.glDisable(GLES30.GL_BLEND)
        GLES30.glEnable(GLES30.GL_CULL_FACE)
        GLES30.glDepthMask(true)
    }

    private var lineHidden = BooleanArray(0)
    private val linePoints = ArrayList<Vec3>()
    private val lineColour = FloatArray(4)

    /**
     * Whether [point] is behind one of [occluders] (x, y, z, radius) from [camera]: the sight line
     * meets the sphere before it reaches the point.
     */
    private fun behindAWorld(point: Vec3, camera: Vec3, occluders: DoubleArray): Boolean {
        val dx = point.x - camera.x; val dy = point.y - camera.y; val dz = point.z - camera.z
        val length = kotlin.math.sqrt(dx * dx + dy * dy + dz * dz)
        if (length < 1e-6) return false
        val ux = dx / length; val uy = dy / length; val uz = dz / length
        var k = 0
        while (k + 3 < occluders.size) {
            val ox = occluders[k] - camera.x; val oy = occluders[k + 1] - camera.y; val oz = occluders[k + 2] - camera.z
            val r = occluders[k + 3]
            k += 4
            val along = ox * ux + oy * uy + oz * uz
            if (along <= 0.0) continue
            val closest2 = ox * ox + oy * oy + oz * oz - along * along
            if (closest2 >= r * r) continue
            // Where the sight line first enters the sphere: the point's behind it if it's further.
            val entry = along - kotlin.math.sqrt(r * r - closest2)
            if (length > entry + r * 0.002) return true
        }
        return false
    }

    private fun drawVessels(
        latest: RenderFrame,
        previous: RenderFrame?,
        alpha: Double,
        cameraPos: Vec3,
    ) = drawItems(latest.items, previous?.items, latest, alpha, cameraPos, nearViewProjection.m, deferTranslucent = true)

    /** The see-through items [drawVessels] left for after the sea. */
    private fun drawDeferredTranslucent(latest: RenderFrame, alpha: Double, cameraPos: Vec3) {
        if (!translucentDeferred) return
        translucentDeferred = false
        if (translucent.isEmpty()) return
        val shader = vesselProgram ?: return
        setItemUniforms(shader, latest, nearViewProjection.m)
        cloudProgram?.let { setItemUniforms(it, latest, nearViewProjection.m); it.setFloat("uWrap", 1f); it.setFloat("uReceivesShadow", 0f) }
        shader.use()
        drawTranslucentPass(latest.items, alpha, cameraPos, shader)
    }

    private var translucentDeferred = false

    private fun drawTranslucentPass(items: List<RenderItem>, alpha: Double, cameraPos: Vec3, shader: ShaderProgram) {
        sortFarToNear(items, cameraPos)
        GLES30.glEnable(GLES30.GL_BLEND)
        GLES30.glBlendFunc(GLES30.GL_SRC_ALPHA, GLES30.GL_ONE_MINUS_SRC_ALPHA)
        GLES30.glDepthMask(false)
        drawTranslucent(items, alpha, cameraPos, shader)
        GLES30.glDepthMask(true)
        GLES30.glDisable(GLES30.GL_BLEND)
    }

    private fun drawItems(
        items: List<RenderItem>,
        previousItems: List<RenderItem>?,
        latest: RenderFrame,
        alpha: Double,
        cameraPos: Vec3,
        viewProjection: FloatArray,
        /** Leave the see-through ones for [drawDeferredTranslucent], after the sea. */
        deferTranslucent: Boolean = false,
    ) {
        if (items.isEmpty()) return
        val shader = vesselProgram ?: return
        setItemUniforms(shader, latest, viewProjection)
        cloudProgram?.let { setItemUniforms(it, latest, viewProjection); it.setFloat("uWrap", 1f); it.setFloat("uReceivesShadow", 0f) }
        shader.use()

        // Solid things first, then see-through ones (cloud) far to near with blending on and depth
        // writes off, so each layer shows through those in front and nothing solid behind is lost.
        matchPrevious(items, previousItems)
        translucent.clear()
        // Solid parts by shape, many per call. The Cape's buildings alone are some 800 pieces.
        val batching = cloudProgram != null && solidBuffer[0] != 0
        val tanY = tan(latest.fovYRadians * 0.5)
        val aspect = viewportWidth.toDouble() / viewportHeight
        for ((index, item) in items.withIndex()) {
            if (!debugNoCloudCulling && !cloudVisibility.visible(item, partners[index], cameraPos,
                    interpolatedCameraRot, tanY, aspect)) continue
            // Cloud edges and camera-entry fades need blending even at full base opacity.
            if (item.color[3] < 0.999f || item.wrap || item.curtain) { translucent.add(index); continue }
            if (batching && !item.wrap && item.decal == 0 && !item.sky) solidGroup(item.shape, item.caps).add(index)
            else drawItem(item, partners[index], alpha, cameraPos, shader)
        }
        if (batching) drawSolidBatches(items, alpha, cameraPos, shader)
        if (deferTranslucent) { translucentDeferred = true; return }
        if (translucent.isNotEmpty()) drawTranslucentPass(items, alpha, cameraPos, shader)
    }

    private val translucent = ArrayList<Int>()

    /** A growable list of ints, cleared instead of made again each frame. */
    private class IntList {
        var values = IntArray(8)
        var size = 0
        fun add(v: Int) { if (size == values.size) values = values.copyOf(size * 2); values[size++] = v }
    }

    /** This frame's solid items, by shape and then by caps. See [drawSolidBatches]. */
    private val solidGroups = LinkedHashMap<com.rm.apogee.core.part.Shape, Array<IntList?>>()
    private val solidBuffer = IntArray(1)
    private val solidCaps = ArrayList<Int>()

    private fun solidGroup(shape: com.rm.apogee.core.part.Shape, caps: Int): IntList {
        val byCaps = solidGroups.getOrPut(shape) { arrayOfNulls(4) }
        return byCaps[caps] ?: IntList().also { byCaps[caps] = it }
    }

    /**
     * The solid items [solidGroups] holds. A shape with one item is drawn alone; a shape with more
     * is drawn instanced, with each piece's place, colour and glow in its instance.
     */
    private fun drawSolidBatches(items: List<RenderItem>, alpha: Double, cameraPos: Vec3, shader: ShaderProgram) {
        val instanced = cloudProgram ?: return
        commands.clear()
        commandShapes.clear()
        solidCaps.clear()
        var floats = 0
        for ((shape, byCaps) in solidGroups) {
            for (caps in byCaps.indices) {
                val group = byCaps[caps] ?: continue
                if (group.size == 0) continue
                if (group.size == 1) {
                    val index = group.values[0]
                    drawItem(items[index], partners[index], alpha, cameraPos, shader)
                    passSingles++
                } else {
                    commands.add(floats / Mesh.INSTANCE_FLOATS); commands.add(group.size)
                    commandShapes.add(shape); solidCaps.add(caps)
                    for (k in 0 until group.size) floats = writeInstance(items, group.values[k], alpha, cameraPos, floats)
                }
                group.size = 0
            }
        }
        if (commands.isEmpty()) return
        uploadInstances(solidBuffer[0], floats)
        instanced.use()
        instanced.setFloat("uWrap", 0f)
        instanced.setFloat("uReceivesShadow", 1f)
        for (k in commandShapes.indices) {
            meshFor(commandShapes[k], solidCaps[k]).drawInstanced(solidBuffer[0], commands[2 * k], commands[2 * k + 1])
            passBatches++
        }
        // Back the way the clouds want it.
        instanced.setFloat("uWrap", 1f)
        instanced.setFloat("uReceivesShadow", 0f)
        commandShapes.clear()
        commands.clear()
        shader.use()
    }

    /**
     * The shadow pass's solid items, grouped in [shadowGroups]: one alone drawn by [shader], more
     * of a shape all at once.
     */
    private fun drawShadowBatches(items: List<RenderItem>, alpha: Double, cameraPos: Vec3, shader: ShaderProgram) {
        val instanced = vesselDepthInstanced ?: return
        shadowCommands.size = 0
        shadowCaps.size = 0
        shadowShapes.clear()
        var floats = 0
        for ((shape, byCaps) in shadowGroups) {
            for (caps in byCaps.indices) {
                val group = byCaps[caps] ?: continue
                if (group.size == 0) continue
                if (group.size == 1) {
                    val index = group.values[0]
                    placeItem(items[index], shadowMatcher.partners[index], alpha, cameraPos, shader)
                    meshFor(shape, caps).draw()
                } else {
                    shadowCommands.add(floats / Mesh.INSTANCE_FLOATS); shadowCommands.add(group.size)
                    shadowShapes.add(shape); shadowCaps.add(caps)
                    for (k in 0 until group.size) {
                        val index = group.values[k]
                        floats = writeInstanceOf(items[index], shadowMatcher.partners[index], alpha, cameraPos, floats)
                    }
                }
                group.size = 0
            }
        }
        if (shadowShapes.isEmpty()) return
        uploadInstances(shadowBuffer[0], floats)
        instanced.use()
        instanced.setMat4("uViewProjection", nearFrustum.viewProjection)
        for (k in shadowShapes.indices) {
            meshFor(shadowShapes[k], shadowCaps.values[k]).drawInstanced(shadowBuffer[0], shadowCommands.values[2 * k], shadowCommands.values[2 * k + 1])
        }
        shader.use()
    }

    /**
     * Item [index]'s instance (model matrix, 1/scale^2, glow, colour) into [instanceData] at
     * [floats]. Returns the floats after it.
     */
    private fun writeInstance(items: List<RenderItem>, index: Int, alpha: Double, cameraPos: Vec3, floats: Int): Int =
        writeInstanceOf(items[index], partners[index], alpha, cameraPos, floats)

    /** [item]'s instance, eased from [previous], into [instanceData] at [floats]. Returns the floats after it. */
    private fun writeInstanceOf(item: RenderItem, previous: RenderItem?, alpha: Double, cameraPos: Vec3, floats: Int): Int {
        modelOf(item, previous, alpha, cameraPos)
        val at = ensureInstanceRoom(floats)
        modelMatrix.m.copyInto(instanceData, at, 0, 0 + 16)
        instanceData[at + 16] = invScale[0]; instanceData[at + 17] = invScale[1]; instanceData[at + 18] = invScale[2]
        instanceData[at + 19] = item.ambient
        item.color.copyInto(instanceData, at + 20, 0, 0 + 4)
        return at + Mesh.INSTANCE_FLOATS
    }

    /** The first [floats] of [instanceData] up into [buffer]. */
    private fun uploadInstances(buffer: Int, floats: Int) {
        if (instanceBytes == null || instanceBytes!!.capacity < floats * 4) {
            instanceBytes = GlData(instanceData.size * 4)
        }
        val bytes = instanceBytes!!
        bytes.putFloats(instanceData, floats)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, buffer)
        GLES30.glBufferData(GLES30.GL_ARRAY_BUFFER, floats * 4, bytes, GLES30.GL_STREAM_DRAW)
        GLES30.glBindBuffer(GLES30.GL_ARRAY_BUFFER, 0)
    }

    /** What every item shader needs for the frame: projection, light, fog, haze and shadows. */
    private fun setItemUniforms(shader: ShaderProgram, latest: RenderFrame, viewProjection: FloatArray) {
        shader.use()
        shader.setMat4("uViewProjection", viewProjection)

        // Light from the star when there is one, otherwise a fixed key light so the assembly
        // building isn't lit from nowhere.
        val sun = latest.world?.sunDirection
        if (sun != null) {
            shader.setVec3("uLightDirection", (-sun.x).toFloat(), (-sun.y).toFloat(), (-sun.z).toFloat())
        } else {
            shader.setVec3("uLightDirection", -0.42f, -0.57f, -0.71f)
        }
        val world = latest.world
        shader.setFloat("uLightScale", world?.lightScale ?: 1f)
        shader.setFloat("uFlash", world?.flash ?: 0f)
        setHaze(shader, world)
        shader.setFloat("uDaylight", frameDaylight)
        shader.setFloat("uFogDistance", (world?.fogDistance ?: WorldView.CLEAR_FOG).toFloat())
        shader.setVec3("uFogColor", frameFog[0], frameFog[1], frameFog[2])
        shader.setFloat("uHazeDistance", ((world?.atmosphereScaleHeight ?: 1.0e6) * 8.0).toFloat())
        shader.setFloat("uAtmosphereFactor", if (world != null) atmosphereFactorAt(world) else 0f)
        applyShadowUniforms(shader, true)
        applyLamps(shader, world != null)
    }

    /** Each item's self in the previous frame. See [ItemMatcher]. */
    private val matcher = ItemMatcher()
    private val partners: List<RenderItem?> get() = matcher.partners

    private fun matchPrevious(items: List<RenderItem>, previousItems: List<RenderItem>?) =
        matcher.match(items, previousItems, carry.takeIf { previousItems != null })

    /**
     * The see-through items, far to near. Cloud lobes are drawn many per call, one distance band at
     * a time with a call per shape, and anything else one by one in its place. Clouds and rain retain exact order; neighbouring identical meshes still share a call.
     */
    private fun drawTranslucent(items: List<RenderItem>, alpha: Double, cameraPos: Vec3, shader: ShaderProgram) {
        val clouds = cloudProgram
        if (clouds == null || instanceBuffer[0] == 0) {
            for (index in translucent) drawItem(items[index], partners[index], alpha, cameraPos, shader)
            return
        }
        // Lay out every lobe's instance first, in drawing order, so the buffer goes up once, then
        // draw.
        commands.clear()
        var floats = 0
        var i = 0
        val n = translucent.size
        while (i < n) {
            val item = items[translucent[i]]
            if (!instanced(item)) { commands.add(-1 - translucent[i]); i++; continue }
            if (item.orderedTransparency) {
                val first = floats / Mesh.INSTANCE_FLOATS
                var count = 0
                while (i < n) {
                    val next = items[translucent[i]]
                    if (!instanced(next) || !next.orderedTransparency || next.shape != item.shape) break
                    floats = writeInstance(items, translucent[i], alpha, cameraPos, floats)
                    count++; i++
                }
                commands.add(first); commands.add(count); commandShapes.add(item.shape)
                continue
            }
            val floor = distances[i] / BAND_RATIO
            bands.clear()
            while (i < n) {
                val next = items[translucent[i]]
                if (!instanced(next) || next.orderedTransparency || distances[i] < floor) break
                bands.getOrPut(next.shape) { ArrayList() }.add(translucent[i])
                i++
            }
            for ((shape, members) in bands) {
                val first = floats / Mesh.INSTANCE_FLOATS
                for (index in members) floats = writeInstance(items, index, alpha, cameraPos, floats)
                commands.add(first); commands.add(members.size); commandShapes.add(shape)
            }
        }
        if (floats > 0) uploadInstances(instanceBuffer[0], floats)
        var current: ShaderProgram? = null
        var c = 0
        var shapeIndex = 0
        while (c < commands.size) {
            val command = commands[c]
            if (command < 0) {
                if (current !== shader) { shader.use(); current = shader }
                val index = -1 - command
                drawItem(items[index], partners[index], alpha, cameraPos, shader)
                passSingles++
                c++
            } else {
                passBatches++
                if (current !== clouds) { clouds.use(); current = clouds }
                meshFor(commandShapes[shapeIndex++], StackCaps.BOTH).drawInstanced(instanceBuffer[0], command, commands[c + 1])
                c += 2
            }
        }
        commandShapes.clear()
        shader.use()
    }

    /**
     * [translucent] far to near by distance from [cameraPos]. Each distance is worked out once into
     * [distances] and sorted as plain numbers; boxed distances recomputed per comparison took 12 ms
     * a frame over a HIGH sky.
     */
    private fun sortFarToNear(items: List<RenderItem>, cameraPos: Vec3) {
        val n = translucent.size
        if (sortKeys.size < n) { sortKeys = LongArray(n * 2); distances = DoubleArray(n * 2) }
        for (k in 0 until n) {
            val d = items[translucent[k]].position.distanceTo(cameraPos).toFloat()
            // Far first: the distance's bits, inverted, ahead of the index.
            sortKeys[k] = ((d.toRawBits().toLong() xor 0x7FFFFFFFL) shl 32) or translucent[k].toLong()
        }
        sortKeys.sort(0, n)
        for (k in 0 until n) {
            val index = (sortKeys[k] and 0xFFFFFFFFL).toInt()
            translucent[k] = index
            distances[k] = items[index].position.distanceTo(cameraPos)
        }
    }

    private var sortKeys = LongArray(1024)
    private var distances = DoubleArray(1024)

    /** Whether [item] can be drawn among many in one call, like a cloud lobe. */
    private fun instanced(item: RenderItem): Boolean =
        item.shape is CloudPuff && item.caps == StackCaps.BOTH && item.scale != null

    private fun ensureInstanceRoom(floats: Int): Int {
        if (floats + Mesh.INSTANCE_FLOATS > instanceData.size) instanceData = instanceData.copyOf(instanceData.size * 2)
        return floats
    }

    private var cloudProgram: ShaderProgram? = null
    private val instanceBuffer = IntArray(1)
    private var instanceData = FloatArray(Mesh.INSTANCE_FLOATS * 512)
    private var instanceBytes: GlData? = null
    private val commands = ArrayList<Int>()
    private val commandShapes = ArrayList<com.rm.apogee.core.part.Shape>()
    private val bands = LinkedHashMap<com.rm.apogee.core.part.Shape, ArrayList<Int>>()
    private val invScale = FloatArray(3)

    private fun drawItem(item: RenderItem, prevItem: RenderItem?, alpha: Double, cameraPos: Vec3, shader: ShaderProgram) {
        placeItem(item, prevItem, alpha, cameraPos, shader)
        shader.setVec4("uColor", item.color)
        shader.setFloat("uAmbient", item.ambient)
        // Clouds wrap their light and thin at the edges; a flame (ambient 1 or more) glows whole.
        shader.setFloat("uWrap", if (item.wrap) 1f else 0f)
        // A part is shaded by what's between it and the light; a cloud or flame isn't.
        shader.setFloat("uReceivesShadow", if (item.wrap || item.ambient >= 1f || item.sky) 0f else 1f)
        shader.setFloat("uSkyBody", if (item.sky) 1f else 0f)
        shader.setFloat("uCurtain", if (item.curtain) 1f else 0f)
        if (item.decal > 0) {
            // Paving: over the ground it lies on, with later layers over earlier ones.
            GLES30.glEnable(GLES30.GL_POLYGON_OFFSET_FILL)
            GLES30.glPolygonOffset(-1f, -4f * item.decal)
            meshFor(item.shape, item.caps).draw()
            GLES30.glDisable(GLES30.GL_POLYGON_OFFSET_FILL)
            return
        }
        meshFor(item.shape, item.caps).draw()
    }

    /** Sets where [item] is drawn this frame (eased from [prevItem]) as [shader]'s model matrix. */
    private fun placeItem(item: RenderItem, prevItem: RenderItem?, alpha: Double, cameraPos: Vec3, shader: ShaderProgram) {
        modelOf(item, prevItem, alpha, cameraPos)
        shader.setVec3("uInvScaleSq", invScale[0], invScale[1], invScale[2])
        shader.setMat4("uModel", modelMatrix.m)
    }

    /** Where [item] is drawn this frame (eased from [prevItem]) into [modelMatrix], and its 1/scale^2 into [invScale]. */
    private fun modelOf(item: RenderItem, prevItem: RenderItem?, alpha: Double, cameraPos: Vec3) {
        run {
            val position: Vec3
            val rotation: Quat
            if (prevItem != null) {
                interpolatedPosition.setTo(
                    lerp(prevItem.position.x, item.position.x, alpha),
                    lerp(prevItem.position.y, item.position.y, alpha),
                    lerp(prevItem.position.z, item.position.z, alpha),
                )
                if (item.shape is CloudPuff) {
                    // A cloud only turns with the planet between frames, so a normalised straight
                    // blend is as good and far cheaper over two thousand of them.
                    val a = prevItem.rotation; val b = item.rotation
                    val sign = if (a.x * b.x + a.y * b.y + a.z * b.z + a.w * b.w < 0.0) -1.0 else 1.0
                    val t = alpha; val u = 1.0 - alpha
                    interpolatedRotation.x = u * a.x + t * sign * b.x
                    interpolatedRotation.y = u * a.y + t * sign * b.y
                    interpolatedRotation.z = u * a.z + t * sign * b.z
                    interpolatedRotation.w = u * a.w + t * sign * b.w
                    interpolatedRotation.normalizeInPlace()
                } else {
                    Quat.slerp(prevItem.rotation, item.rotation, alpha, interpolatedRotation)
                }
                position = interpolatedPosition
                rotation = interpolatedRotation
            } else {
                position = item.position
                rotation = item.rotation
            }

            val scale = item.scale
            if (scale == null) {
                modelMatrix.setFromTrs(position, rotation, cameraPos)
                invScale[0] = 1f; invScale[1] = 1f; invScale[2] = 1f
            } else {
                modelMatrix.setFromTrs(position, rotation, cameraPos, scale.x, scale.y, scale.z)
                // The shape only, relative to the largest axis. The shader normalises the result,
                // and a kilometre-wide cloud's 1/scale^2 (near 1e-7) rounds to zero on a phone GPU,
                // giving a zero normal and random colours.
                val largest = maxOf(scale.x, scale.y, scale.z)
                invScale[0] = ((largest / scale.x) * (largest / scale.x)).toFloat()
                invScale[1] = ((largest / scale.y) * (largest / scale.y)).toFloat()
                invScale[2] = ((largest / scale.z) * (largest / scale.z)).toFloat()
            }
        }
    }

    // --- shadows ------------------------------------------------------------

    /**
     * Draws and binds this frame's shadow maps and the clouds' shadows: the near map round the
     * craft every frame, and the mountains' when due. Lit by the sun by day and the moon by night,
     * fading across twilight.
     */
    private fun prepareShadows(latest: RenderFrame, previous: RenderFrame?, alpha: Double, cameraPos: Vec3) {
        shadowQuality = shadowChoice ?: ShadowQuality.defaultFor(qualityTier)
        nearOn = false; farOn = false; cloudOn = 0f
        // Never read a map while drawing into it.
        for (unit in 1..3) {
            GLES30.glActiveTexture(GLES30.GL_TEXTURE0 + unit)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
        }
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        val world = latest.world ?: return
        val latestFocus = latest.shadowFocus ?: return
        val focus = previous?.shadowFocus?.let { it.copy().mulInPlace(1.0 - alpha).addScaledInPlace(latestFocus, alpha) } ?: latestFocus
        if (!shadowQuality.on) return

        val day = frameDaylight >= 0.3f
        toLight.setTo(world.sunDirection)
        if (!day) toLight.mulInPlace(-1.0)
        shadowStrength = if (day) smooth01((frameDaylight - 0.3f) / 0.2f) else smooth01((0.3f - frameDaylight) / 0.2f)
        // A whiteout's light comes from everywhere.
        shadowStrength *= 1f - world.flatLight.coerceIn(0f, 1f)

        if (shadowStrength > 0.01f) {
            drawNearMap(latest, previous, alpha, cameraPos, world, focus)
            if (shadowQuality.mountains) drawFarMap(world, cameraPos, day)
        }
        world.cloudShadow?.let { grid ->
            if (grid.revision != cloudRevision) uploadCloudShadow(grid)
            grid.matrix(interpolatedBodyRotation, cameraPos, cloudMatrix)
            // Gone before the grid would look like a patch on the globe below: it reaches tens of
            // kilometres, and from orbit an overcast inside it would be a dark square.
            val height = interpolatedBodyRotation.inverseRotate(cameraPos, scratchShadow).length - world.radius
            cloudOn = grid.strength * (1f - smooth01(((height - CLOUD_SHADOW_HIGH) / CLOUD_SHADOW_HIGH).toFloat()))
        }
        GLES30.glActiveTexture(GLES30.GL_TEXTURE1)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, nearMap?.texture?.takeIf { nearOn } ?: standIns[0])
        GLES30.glActiveTexture(GLES30.GL_TEXTURE2)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, farMap?.texture?.takeIf { farOn } ?: standIns[0])
        GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, if (cloudOn > 0f) cloudTexture[0] else standIns[1])
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
    }

    /** Makes [standIns] and binds them to units 1, 2, 3 and 4. */
    private fun makeStandIns() {
        GLES30.glGenTextures(2, standIns, 0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, standIns[0])
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_DEPTH_COMPONENT24, 1, 1, 0,
            GLES30.GL_DEPTH_COMPONENT, GLES30.GL_UNSIGNED_INT, null,
        )
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_COMPARE_MODE, GLES30.GL_COMPARE_REF_TO_TEXTURE)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_COMPARE_FUNC, GLES30.GL_LEQUAL)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, standIns[1])
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage2D(GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RG8, 1, 1, 0, GLES30.GL_RG, GLES30.GL_UNSIGNED_BYTE, null)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_NEAREST)
        GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_NEAREST)
        for ((unit, texture) in listOf(GLES30.GL_TEXTURE1 to standIns[0], GLES30.GL_TEXTURE2 to standIns[0], GLES30.GL_TEXTURE3 to standIns[1], GLES30.GL_TEXTURE4 to standIns[1], GLES30.GL_TEXTURE5 to standIns[1])) {
            GLES30.glActiveTexture(unit)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, texture)
        }
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, 0)
    }

    /** The craft, and the trees and rocks around it, from the light's side. */
    private fun drawNearMap(latest: RenderFrame, previous: RenderFrame?, alpha: Double, cameraPos: Vec3, world: WorldView, focus: Vec3) {
        val size = shadowQuality.nearSize
        val map = nearMap?.takeIf { it.size == size } ?: run { nearMap?.release(); ShadowMap(size).also { nearMap = it } }
        val reach = latest.shadowRadius.coerceAtLeast(20.0)
        val latestFocus = latest.shadowFocus ?: focus
        nearFrustum.update(toLight, focus, cameraPos, reach, reach + 400.0, size)
        map.begin()
        val shader = vesselDepth ?: return
        shader.use()
        shader.setMat4("uViewProjection", nearFrustum.viewProjection)
        shadowMatcher.match(latest.items, previous?.items, carry)
        // By shape, many to a call where there's more than one, as the main pass draws them. One
        // call each was 800 calls a frame for the launch complex alone.
        val batching = vesselDepthInstanced != null && shadowBuffer[0] != 0
        for ((index, item) in latest.items.withIndex()) {
            // Solid, lit things cast shadows, not cloud, flame, vapour or rain.
            if (item.color[3] < 0.999f || item.ambient >= 1f || item.wrap || item.shape is CloudPuff || item.decal > 0) continue
            if (item.position.distanceTo(latestFocus) > reach * 1.5 + 30.0) continue
            if (batching) {
                val byCaps = shadowGroups.getOrPut(item.shape) { arrayOfNulls(4) }
                (byCaps[item.caps] ?: IntList().also { byCaps[item.caps] = it }).add(index)
            } else {
                placeItem(item, shadowMatcher.partners[index], alpha, cameraPos, shader)
                meshFor(item.shape, item.caps).draw()
            }
        }
        if (batching) drawShadowBatches(latest.items, alpha, cameraPos, shader)
        scatterRenderer?.drawDepth(
            terrainSource.scatter.drawList(), interpolatedBodyRotation, cameraPos,
            nearFrustum.viewProjection, world, focus, reach, frameTime,
        )
        // Not the sea: its shadow made the seabed a dark square round the craft through clear
        // shallows. Waves are shaded by their slope anyway.
        map.end(viewportWidth, viewportHeight)
        nearOn = true
    }

    /**
     * The ground for kilometres round, from the light's side, for the hills' shadows. Redrawn every
     * second or two, or when the camera has gone a fair way. Made in the planet's turning frame, so
     * it stays on its mountains as they turn.
     */
    private fun drawFarMap(world: WorldView, cameraPos: Vec3, day: Boolean) {
        val size = shadowQuality.farSize
        val reach = shadowQuality.farReach
        val cameraFixed = interpolatedBodyRotation.inverseRotate(cameraPos, scratchShadow)
        // Not from high up: from orbit the ground on screen is the globe, not the terrain this map
        // is drawn from, and where they disagree a dark square followed the craft. A mountain's
        // shadow can't be seen from there anyway.
        if (cameraFixed.length - world.radius > reach) return
        val due = !farValid || farMap?.size != size || farDay != day ||
            (System.nanoTime() - farDrawnNanos) / 1e9 > shadowQuality.farEvery ||
            cameraFixed.distanceTo(farCameraFixed) > reach * 0.2
        if (!due) {
            farFrustum.place(cameraFixed, interpolatedBodyRotation)
            farOn = true
            return
        }
        val map = farMap?.takeIf { it.size == size } ?: run { farMap?.release(); ShadowMap(size).also { farMap = it } }
        val lightFixed = interpolatedBodyRotation.inverseRotate(toLight, scratchShadow2)
        val ground = Vec3().setTo(cameraFixed).normalizeInPlace().mulInPlace(world.radius)
        farFrustum.aim(lightFixed, ground, reach, reach + 15_000.0, size)
        farFrustum.place(cameraFixed, interpolatedBodyRotation)
        val shader = terrainDepth ?: return
        // Barely pushed back. In a low sun the ground is steep to the light (a texel's slope is 100
        // m of depth at dawn), and the usual push hid every shadow near its ridge. The receivers'
        // normal offset does the rest.
        map.begin(slope = 0.5f, units = 2f)
        shader.use()
        shader.setMat4("uViewProjection", farFrustum.viewProjection)
        // The sea as flat water to the light, since it couldn't see waves cast anything.
        shader.setFloat("uSeaReach", 0f)
        shader.setFloat("uTide", world.tide.toFloat())
        // With the tsunami's water, as the colour pass has it.
        applyTsunami(shader, world.tsunami, world.radius, cameraPos, frameTime)
        shader.setVec3("uBodyCentre", (-cameraPos.x).toFloat(), (-cameraPos.y).toFloat(), (-cameraPos.z).toFloat())
        val groundWorld = interpolatedBodyRotation.rotate(ground, Vec3())
        for (entry in terrainSource.drawList()) {
            val chunk = entry.chunk
            val mesh = chunkMeshes[chunk.key] ?: continue
            interpolatedBodyRotation.rotate(chunk.centre, scratchChunkCentre)
            if (scratchChunkCentre.distanceTo(groundWorld) > reach * 1.5 + chunk.boundingRadius) continue
            modelMatrix.setFromTrs(scratchChunkCentre, interpolatedBodyRotation, cameraPos)
            shader.setMat4("uModel", modelMatrix.m)
            val appeared = chunkShownAt[chunk.key]
            val arrival = if (appeared == null) 1f else GridMorph.smooth(0.0, TERRAIN_MORPH_NANOS.toDouble(), (System.nanoTime() - appeared).toDouble()).toFloat()
            shader.setFloat("uMorph", 1f - entry.detailAt(terrainSource.focus()) * arrival)
            mesh.drawQuadrants(entry.quadrants)
        }
        map.end(viewportWidth, viewportHeight)
        farValid = true
        farOn = true
        farDay = day
        farDrawnNanos = System.nanoTime()
        farCameraFixed.setTo(cameraFixed)
    }

    private fun uploadCloudShadow(grid: CloudShadowGrid) {
        if (cloudTexture[0] == 0) {
            GLES30.glGenTextures(1, cloudTexture, 0)
            GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, cloudTexture[0])
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MIN_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_MAG_FILTER, GLES30.GL_LINEAR)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_S, GLES30.GL_CLAMP_TO_EDGE)
            GLES30.glTexParameteri(GLES30.GL_TEXTURE_2D, GLES30.GL_TEXTURE_WRAP_T, GLES30.GL_CLAMP_TO_EDGE)
        }
        GLES30.glActiveTexture(GLES30.GL_TEXTURE3)
        GLES30.glBindTexture(GLES30.GL_TEXTURE_2D, cloudTexture[0])
        val buffer = GlData(grid.data.size)
        buffer.putBytes(grid.data)
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 1)
        GLES30.glTexImage2D(
            GLES30.GL_TEXTURE_2D, 0, GLES30.GL_RG8, grid.size, grid.size, 0,
            GLES30.GL_RG, GLES30.GL_UNSIGNED_BYTE, buffer,
        )
        GLES30.glPixelStorei(GLES30.GL_UNPACK_ALIGNMENT, 4)
        GLES30.glActiveTexture(GLES30.GL_TEXTURE0)
        cloudRevision = grid.revision
    }

    /**
     * [world]'s lamps into [frameLamps], camera-relative, on the ground as turned this frame, so a
     * pool stays put.
     */
    private fun placeLamps(world: WorldView, before: WorldView?, alpha: Double, cameraPos: Vec3): Int {
        val count = minOf(world.lamps.size / WorldView.LAMP_FLOATS, WorldView.MAX_LAMPS)
        for (k in 0 until count) {
            val o = WorldView.LAMP_FLOATS * k
            // Its place in the frame before, as the nearest lamps change order. New, it stays put.
            val key = if (before != null && k < world.lampKeys.size) before.lampKeys.indexOf(world.lampKeys[k]) else -1
            val was = if (key >= 0) before!!.lamps else world.lamps
            val p = if (key >= 0) WorldView.LAMP_FLOATS * key else o
            scratchLamp.setTo(
                lerp(was[p], world.lamps[o], alpha), lerp(was[p + 1], world.lamps[o + 1], alpha), lerp(was[p + 2], world.lamps[o + 2], alpha),
            )
            interpolatedBodyRotation.rotate(scratchLamp, scratchLamp).subInPlace(cameraPos)
            frameLamps[4 * k] = scratchLamp.x.toFloat()
            frameLamps[4 * k + 1] = scratchLamp.y.toFloat()
            frameLamps[4 * k + 2] = scratchLamp.z.toFloat()
            frameLamps[4 * k + 3] = world.lamps[o + 3].toFloat()
            // The beam turned with the ground, and its edge.
            scratchLamp.setTo(
                lerp(was[p + 4], world.lamps[o + 4], alpha), lerp(was[p + 5], world.lamps[o + 5], alpha), lerp(was[p + 6], world.lamps[o + 6], alpha),
            )
            interpolatedBodyRotation.rotate(scratchLamp, scratchLamp)
            frameBeams[4 * k] = scratchLamp.x.toFloat()
            frameBeams[4 * k + 1] = scratchLamp.y.toFloat()
            frameBeams[4 * k + 2] = scratchLamp.z.toFloat()
            frameBeams[4 * k + 3] = world.lamps[o + 7].toFloat()
        }
        return count
    }

    /** The lamps' light, for a program lit by them. None where there's no world. */
    private fun applyLamps(shader: ShaderProgram, lit: Boolean) {
        val count = if (lit) frameLampCount else 0
        shader.setInt("uLampCount", count)
        if (count > 0) {
            shader.setVec4Array("uLamps", frameLamps, count)
            shader.setVec4Array("uLampBeams", frameBeams, count)
        }
        // The sea's dark goes with the lamps: wherever they light, it does too.
        shader.setVec4("uSea", if (lit) frameSea else NO_SEA)
        shader.setVec3("uWater", frameWater[0], frameWater[1], frameWater[2])
    }

    /**
     * Tells a lit program where the shadows are this frame. Its samplers always point at units 1, 2
     * and 3, even with shadows off, since two sampler types on one unit is an error when it draws.
     */
    private fun applyShadowUniforms(shader: ShaderProgram, receives: Boolean) {
        shader.setInt("uNearShadow", 1)
        shader.setInt("uFarShadow", 2)
        shader.setInt("uCloudShadow", 3)
        shader.setFloat("uNearOn", if (receives && nearOn) 1f else 0f)
        shader.setFloat("uFarOn", if (receives && farOn) 1f else 0f)
        shader.setFloat("uCloudOn", if (receives) cloudOn else 0f)
        shader.setMat4("uNearShadowMatrix", nearFrustum.texture)
        shader.setMat4("uFarShadowMatrix", farFrustum.texture)
        shader.setMat4("uCloudMatrix", cloudMatrix)
        shader.setFloat("uNearTexel", 1f / maxOf(1, shadowQuality.nearSize))
        shader.setFloat("uFarTexel", 1f / maxOf(1, shadowQuality.farSize))
        shader.setFloat("uNearOffset", (nearFrustum.texelSize * 1.5).toFloat())
        shader.setFloat("uFarOffset", (farFrustum.texelSize * 1.0).toFloat())
        shader.setFloat("uKernel", shadowQuality.kernel.toFloat())
        shader.setFloat("uShadowStrength", shadowStrength)
    }

    private fun smooth01(x: Float): Float {
        val t = x.coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }

    /**
     * Builds and caches the GPU mesh for a shape the first time it's drawn. Keyed on the cap mask
     * as well, since a tank buried in a stack and one standing alone are different meshes (at most
     * four variants per shape, in practice two).
     */
    private fun meshFor(spec: com.rm.apogee.core.part.Shape, caps: Int): Mesh = meshes.getOrPut(spec to caps) {
        when (spec) {
            is MeshSpec.Cylinder ->
                MeshBuilder.cylinder(spec.radius.toFloat(), spec.height.toFloat(), caps = caps)
            is MeshSpec.Cone -> MeshBuilder.frustum(
                spec.bottomRadius.toFloat(),
                spec.topRadius.toFloat(),
                spec.height.toFloat(),
                caps = caps,
            )
            is MeshSpec.Box -> MeshBuilder.box(
                (spec.width * 0.5).toFloat(),
                (spec.height * 0.5).toFloat(),
                (spec.depth * 0.5).toFloat(),
            )
            is MeshSpec.Sphere -> MeshBuilder.sphere(spec.radius.toFloat())
            is com.rm.apogee.core.part.ModelSpec -> ModelShapes.build(spec, caps).let { Mesh(it.vertices, it.indices) }
            is CloudPuff -> CloudShapes.puff(spec).let { Mesh(it.vertices, it.indices) }
            is FunnelPiece -> CloudShapes.funnel(spec).let { Mesh(it.vertices, it.indices) }
            is PavingShape -> Mesh(spec.vertices, spec.indices)
            else -> throw IllegalArgumentException("Cannot draw $spec")
        }
    }

    private fun interpolateCamera(previous: RenderFrame?, latest: RenderFrame, alpha: Double): Vec3 {
        // Across a change of world the two frames' positions are round different centres.
        if (previous == null || previous.world?.radius != latest.world?.radius) {
            interpolatedCameraRot.setTo(latest.cameraRotation)
            return interpolatedCameraPos.setTo(latest.cameraPosition)
        }
        Quat.slerp(previous.cameraRotation, latest.cameraRotation, alpha, interpolatedCameraRot)
        return interpolatedCameraPos.setTo(
            lerp(previous.cameraPosition.x, latest.cameraPosition.x, alpha),
            lerp(previous.cameraPosition.y, latest.cameraPosition.y, alpha),
            lerp(previous.cameraPosition.z, latest.cameraPosition.z, alpha),
        )
    }

    // --- part pictures ---------------------------------------------------------

    /** Where the drawer's part pictures are asked for and handed back. */
    @Volatile var thumbnails: PartThumbnails? = null

    private val thumbFbo = IntArray(1)
    private val thumbColour = IntArray(1)
    private val thumbDepth = IntArray(1)
    private var thumbTarget = false
    private val thumbProjection = Mat4()
    private val thumbViewProjection = Mat4()
    private val thumbPixels = GlData(THUMB_RENDER * THUMB_RENDER * 4)
    private val thumbBytes = ByteArray(THUMB_RENDER * THUMB_RENDER * 4)

    /**
     * A few waiting part pictures, drawn off screen before the frame at twice size and halved for
     * smooth edges without multisampling, lit by the builder's key light with no shadows.
     */
    private fun drawThumbnails() {
        val source = thumbnails ?: return
        var job = source.next() ?: return
        var drawn = 0
        if (!thumbTarget) {
            GLES30.glGenFramebuffers(1, thumbFbo, 0)
            GLES30.glGenRenderbuffers(1, thumbColour, 0)
            GLES30.glBindRenderbuffer(GLES30.GL_RENDERBUFFER, thumbColour[0])
            GLES30.glRenderbufferStorage(GLES30.GL_RENDERBUFFER, GLES30.GL_RGBA8, THUMB_RENDER, THUMB_RENDER)
            GLES30.glGenRenderbuffers(1, thumbDepth, 0)
            GLES30.glBindRenderbuffer(GLES30.GL_RENDERBUFFER, thumbDepth[0])
            GLES30.glRenderbufferStorage(GLES30.GL_RENDERBUFFER, GLES30.GL_DEPTH_COMPONENT24, THUMB_RENDER, THUMB_RENDER)
            GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, thumbFbo[0])
            GLES30.glFramebufferRenderbuffer(GLES30.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0, GLES30.GL_RENDERBUFFER, thumbColour[0])
            GLES30.glFramebufferRenderbuffer(GLES30.GL_FRAMEBUFFER, GLES30.GL_DEPTH_ATTACHMENT, GLES30.GL_RENDERBUFFER, thumbDepth[0])
            GLES30.glBindRenderbuffer(GLES30.GL_RENDERBUFFER, 0)
            thumbTarget = true
        }
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, thumbFbo[0])
        GLES30.glClearColor(0f, 0f, 0f, 0f)
        val near = nearOn; val far = farOn; val cloud = cloudOn
        nearOn = false; farOn = false; cloudOn = 0f
        frameDaylight = 1f
        nightDim(CLEAR_FOG_COLOR, 1f, frameFog)
        while (true) {
            // Drawn at twice the picture's size, in the corner of a target big enough for the largest.
            val render = job.size * 2
            GLES30.glViewport(0, 0, render, render)
            GLES30.glClear(GLES30.GL_COLOR_BUFFER_BIT or GLES30.GL_DEPTH_BUFFER_BIT)
            viewMatrix.setViewFromCameraRotation(job.cameraRotation)
            thumbProjection.setPerspective(job.fovY, 1.0, 0.02, 200.0)
            thumbViewProjection.setMultiplied(thumbProjection, viewMatrix)
            val frame = RenderFrame(0, 0, job.cameraPosition, job.cameraRotation, job.fovY, job.items)
            drawItems(job.items, null, frame, 1.0, job.cameraPosition, thumbViewProjection.m)
            GLES30.glReadPixels(0, 0, render, render, GLES30.GL_RGBA, GLES30.GL_UNSIGNED_BYTE, thumbPixels)
            thumbPixels.getBytes(thumbBytes, render * render * 4)
            // Read bottom row first, so flipped, and halved for smooth edges.
            source.done(job.key, halved(thumbBytes, render), job.size)
            // Only taken off the queue once there's time to draw it.
            if (++drawn >= THUMBS_PER_FRAME) break
            job = source.next() ?: break
        }
        nearOn = near; farOn = far; cloudOn = cloud
        GLES30.glBindFramebuffer(GLES30.GL_FRAMEBUFFER, 0)
        GLES30.glViewport(0, 0, viewportWidth, viewportHeight)
        GLES30.glClearColor(0.01f, 0.012f, 0.03f, 1f)
    }

    /**
     * [rgba] ([size] square, bottom row first as GL reads it) flipped and halved, each pixel the
     * average of four, as 0xAARRGGBB.
     */
    private fun halved(rgba: ByteArray, size: Int): IntArray {
        val half = size / 2
        val out = IntArray(half * half)
        for (y in 0 until half) for (x in 0 until half) {
            var r = 0; var g = 0; var b = 0; var a = 0
            for (dy in 0..1) for (dx in 0..1) {
                val i = (((y * 2 + dy) * size) + x * 2 + dx) * 4
                r += rgba[i].toInt() and 0xFF
                g += rgba[i + 1].toInt() and 0xFF
                b += rgba[i + 2].toInt() and 0xFF
                a += rgba[i + 3].toInt() and 0xFF
            }
            out[(half - 1 - y) * half + x] = ((a / 4) shl 24) or ((r / 4) shl 16) or ((g / 4) shl 8) or (b / 4)
        }
        return out
    }

    /**
     * Frees its GL objects, for a host that keeps the context for the next renderer. On the GL
     * thread.
     */
    fun release() {
        releaseGlObjects()
        if (thumbFbo[0] != 0) {
            GLES30.glDeleteFramebuffers(1, thumbFbo, 0)
            GLES30.glDeleteRenderbuffers(1, thumbColour, 0)
            GLES30.glDeleteRenderbuffers(1, thumbDepth, 0)
            thumbFbo[0] = 0; thumbColour[0] = 0; thumbDepth[0] = 0
        }
        if (emptyVao[0] != 0) { GLES30.glDeleteVertexArrays(1, emptyVao, 0); emptyVao[0] = 0 }
    }

    private fun releaseGlObjects() {
        // Names from a lost context are gone with it, and made again when next needed.
        thumbTarget = false
        vesselProgram?.release(); vesselProgram = null
        cloudProgram?.release(); cloudProgram = null
        if (instanceBuffer[0] != 0) { GLES30.glDeleteBuffers(1, instanceBuffer, 0); instanceBuffer[0] = 0 }
        if (solidBuffer[0] != 0) { GLES30.glDeleteBuffers(1, solidBuffer, 0); solidBuffer[0] = 0 }
        skyProgram?.release(); skyProgram = null
        roomProgram?.release(); roomProgram = null
        terrainProgram?.release(); terrainProgram = null
        terrainCalmProgram?.release(); terrainCalmProgram = null
        terrainLowProgram?.release(); terrainLowProgram = null
        legacyTerrainProgram?.release(); legacyTerrainProgram = null
        legacyTerrainLowProgram?.release(); legacyTerrainLowProgram = null
        cloudShellProgram?.release(); cloudShellProgram = null
        cloudShellMesh?.release(); cloudShellMesh = null
        hurricaneVeilProgram?.release(); hurricaneVeilProgram = null
        dustVeilProgram?.release(); dustVeilProgram = null
        hurricaneVeilMesh?.release(); hurricaneVeilMesh = null
        dustVeilMesh?.release(); dustVeilMesh = null
        snowVeilMesh?.release(); snowVeilMesh = null
        ashVeilMesh?.release(); ashVeilMesh = null
        globeMesh?.release(); globeMesh = null
        for (mesh in farGlobeMeshes.values) mesh.release()
        farGlobeMeshes.clear()
        uploadedGlobe = 0
        // Every chunk on the GPU went with the context, so say so and they're rebuilt.
        for (key in chunkMeshes.keys) terrainSource.discarded(key)
        chunkMeshes.values.forEach { it.release() }
        chunkMeshes.clear()
        chunkShownAt.clear()
        drawnChunks = emptySet()
        spareChunkMeshes.forEach { it.release() }
        spareChunkMeshes.clear()
        chunkIndices?.release(); chunkIndices = null
        scatterRenderer?.release(); scatterRenderer = null
        particleRenderer?.release(); particleRenderer = null
        meshes.values.forEach { it.release() }
        meshes.clear()
        lineProgram?.release(); lineProgram = null
        lineMeshes.forEach { it.release() }
        lineMeshes.clear()
        nearMap?.release(); nearMap = null
        farMap?.release(); farMap = null
        vesselDepth?.release(); vesselDepth = null
        vesselDepthInstanced?.release(); vesselDepthInstanced = null
        if (shadowBuffer[0] != 0) { GLES30.glDeleteBuffers(1, shadowBuffer, 0); shadowBuffer[0] = 0 }
        seaProgram?.release(); seaProgram = null
        seaBakedProgram?.release(); seaBakedProgram = null
        seaMesh = null
        terrainDepth?.release(); terrainDepth = null
        farValid = false
        if (cloudTexture[0] != 0) GLES30.glDeleteTextures(1, cloudTexture, 0)
        cloudTexture[0] = 0
        cloudRevision = -1
        if (floodTexture[0] != 0) GLES30.glDeleteTextures(1, floodTexture, 0)
        floodTexture[0] = 0
        floodUploaded = null
        if (tsunamiTexture[0] != 0) GLES30.glDeleteTextures(1, tsunamiTexture, 0)
        tsunamiTexture[0] = 0
        tsunamiUploaded = null
        tsunamiStaging = null
        if (standIns[0] != 0) GLES30.glDeleteTextures(2, standIns, 0)
        standIns.fill(0)
    }

    private fun lerp(a: Double, b: Double, t: Double) = a + (b - a) * t

    private companion object {
        /** For what the sea's dark doesn't reach: the globe from far off. */
        val NO_SEA = FloatArray(4)

        /** Where the world being flown over is drawn. */
        val NO_OFFSET = Vec3()

        /** How far a globe's water can move off its squares' own shape, in metres. */
        const val PATCH_MARGIN = 500.0

        /** Cloud lobes within this ratio of distance share a band, drawn many per call. */
        const val BAND_RATIO = 1.6

        /** The passes [timePasses] measures, in order. */
        val PASS_NAMES = arrayOf("setup", "shadows", "sky", "upload", "globe", "far", "lines", "terrain", "scatter", "items", "sea", "particles", "transparent")

        /** How big a cell of the map's cloud texture is, in metres, and how long it takes to drift one, in seconds. */
        private const val CLOUD_SHELL_CELL = 40_000.0
        private const val CLOUD_SHELL_DRIFT = 7_200.0

        /** A hurricane veil's texture cells, in metres. */
        private const val HURRICANE_VEIL_CELL = 12_000.0

        /**
         * Nearer than this the veil is drawn in the near pass, behind near ground and craft; further,
         * in the far pass. Inside the near pass's far plane, [NEAR_FAR_PLANE].
         */
        private const val HURRICANE_VEIL_SPLIT = 225_000f

        /** Above this height, in metres, the clouds' shadows fade out, and they're gone at twice it. */
        private const val CLOUD_SHADOW_HIGH = 15_000.0

        /** The fog colour with no weather. Never seen, since the fog distance is huge. */
        val CLEAR_FOG_COLOR = floatArrayOf(0.75f, 0.77f, 0.8f)

        /** Part pictures are drawn at this size, in pixels, and halved. */
        const val THUMB_RENDER = PartThumbnails.LARGE * 2

        /** A path ribbon's half width is the screen's short side over this, in pixels. */
        const val LINE_WIDTH_SHARE = 420f

        /** Behind a world, a path is drawn this bright, in dashes this many segments long. */
        const val HIDDEN_ALPHA = 0.3f
        const val HIDDEN_DASH = 3

        /** Path segments are cut to this share of the smallest hiding world's radius, in at most this many pieces. */
        const val LINE_STEP_SHARE = 0.1
        const val LINE_MAX_PIECES = 200
        const val LINE_MOST_POINTS = 6_000
        const val THUMBS_PER_FRAME = 3

        /** The most the sea is carried on from when it was built, in seconds. */
        const val SEA_LOOKAHEAD = 0.25

        /** Time to reveal a newly built terrain level, independent of the universe clock. */
        const val TERRAIN_MORPH_NANOS = 300_000_000L

        /**
         * Terrain chunks uploaded per frame at most, about 50 KB each, so new ground spreads over a
         * few frames.
         */
        const val MAX_CHUNK_UPLOADS_PER_FRAME = 12

        /** And no more than this long a frame on them, in ns, after the first. */
        const val CHUNK_UPLOAD_BUDGET_NANOS = 3_000_000L

        /** Retired chunk meshes kept for reuse. */
        const val MAX_SPARE_CHUNK_MESHES = 48

        /**
         * Near pass: parts and the ground underfoot. Half a metre, since nothing is closer than the
         * camera's stand-off, and each doubling of the near plane doubles depth precision, which
         * this pass needs for terrain out to the patch as well as parts at arm's length.
         */
        const val NEAR_NEAR_PLANE = 0.5

        /** The furthest the near plane is pushed out, in metres, however far away everything is. */
        const val MAX_NEAR_PLANE = 2_000.0

        /**
         * Far enough for the largest patch. Depth resolution at the far end is about 20 m, which a
         * heightfield doesn't mind since nothing in it lies in the same plane.
         */
        const val NEAR_FAR_PLANE = 250_000.0

        /** Far pass: the planet and anything else at world scale. */
        const val FAR_NEAR_PLANE = FarProjection.MIN_NEAR
        const val FAR_FAR_PLANE = 1.0e8
    }

    /**
     * [colour] as it looks with [daylight] of the sun. Moonlit cloud and fog are a dim blue-grey,
     * not white.
     */
    private fun nightDim(colour: FloatArray, daylight: Float, out: FloatArray) {
        val light = NightLight.NIGHT_AIR + (1f - NightLight.NIGHT_AIR) * daylight
        out[0] = colour[0] * light
        out[1] = colour[1] * light
        out[2] = colour[2] * (light + (1f - daylight) * 0.04f)
    }

    private fun daylightAt(world: WorldView, cameraPos: Vec3): Float =
        NightLight.daylight(cameraPos, world.radius, world.sunDirection)
}
