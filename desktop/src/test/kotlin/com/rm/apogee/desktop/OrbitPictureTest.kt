package com.rm.apogee.desktop

import com.rm.apogee.core.math.Quat
import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.math.quatFromTo
import com.rm.apogee.core.orbit.CelestialBody
import com.rm.apogee.core.orbit.SolarSystem
import com.rm.apogee.core.terrain.Terrain
import com.rm.apogee.game.TerrainBuilder
import com.rm.apogee.render.*
import com.rm.apogee.render.WorldView
import kotlinx.coroutines.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.experimental.categories.Category
import org.lwjgl.BufferUtils
import org.lwjgl.opengl.GL11C.*
import org.lwjgl.opengl.GL15C
import org.lwjgl.opengl.GL30C
import org.lwjgl.opengl.GL33C
import java.io.File
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

/**
 * Worlds from orbit with fixed cameras, on each tier: what the ground looks like, what it costs,
 * and that nothing jumps where the globe takes over from the chunks. Needs a display; writes
 * pictures to build/orbit-review.
 */
class OrbitPictureTest {
    private val system = SolarSystem.defaultSystem()
    private val width = 1280
    private val height = 800

    private fun at(lat: Double, lon: Double) = Vec3(cos(lat) * cos(lon), sin(lat), cos(lat) * sin(lon))
    private fun east(up: Vec3) = Vec3(up.z, 0.0, -up.x).normalizeInPlace()
    private fun north(up: Vec3) = Vec3().setTo(up).crossInPlace(east(up))

    /** The place with the most coast round it, on a coarse scan. */
    private fun coast(field: Terrain): Vec3 {
        var best = at(0.0, 0.0); var most = -1
        val step = Math.toRadians(4.0)
        var lat = -0.9
        while (lat < 0.9) {
            var lon = -Math.PI
            while (lon < Math.PI) {
                var changes = 0
                for (a in -4..4) {
                    var last = false
                    for (b in -4..4) {
                        val sea = field.elevation(at(lat + a * 0.03, lon + b * 0.03)) < 0.0
                        if (b > -4 && sea != last) changes++
                        last = sea
                    }
                }
                if (changes > most) { most = changes; best = at(lat, lon) }
                lon += step
            }
            lat += step
        }
        return best
    }

    private fun look(from: Vec3, at: Vec3, upHint: Vec3): Quat {
        val forward = Vec3().setTo(at).subInPlace(from).normalizeInPlace()
        val q1 = quatFromTo(Vec3(0.0, 0.0, -1.0), forward)
        val current = q1.rotate(Vec3.unitY(), Vec3())
        val wanted = Vec3().setTo(upHint).addScaledInPlace(forward, -(upHint dot forward)).normalizeInPlace()
        return quatFromTo(current, wanted) * q1
    }

    /** [ahead] is how far ahead to look, in heights: 0 for straight down. */
    private class View(val name: String, val world: String, val altitude: Double, val ahead: Double, val dusk: Boolean = false)

    private val views = listOf(
        View("low-orbit-85km", "terra", 85_000.0, 1.0),
        View("low-orbit-85km-down", "terra", 85_000.0, 0.0),
        View("orbit-190km", "terra", 190_000.0, 0.6),
        View("orbit-260km", "terra", 260_000.0, 0.6),
        View("high-orbit-450km", "terra", 450_000.0, 0.0),
        View("whole-globe", "terra", 1_000_000.0, 0.0),
        View("day-night-260km", "terra", 260_000.0, 0.6, dusk = true),
        View("ground-300m", "terra", 300.0, 20.0),
        View("ground-10km", "terra", 10_000.0, 6.0),
        View("luna-60km", "luna", 60_000.0, 0.8),
        View("luna-whole", "luna", 330_000.0, 0.0),
        View("rubra-260km", "rubra", 260_000.0, 0.6),
        View("aurantia-260km", "aurantia", 260_000.0, 0.6),
    )

    /** One world on one tier, drawn into its own buffer. */
    private inner class Stage(val body: CelestialBody, val tier: QualityTier) {
        val radius = body.radius
        val field = body.terrain!!
        private val fbo = GL30C.glGenFramebuffers()
        private val resolved = GL30C.glGenFramebuffers()
        private val buffers = IntArray(3) { GL30C.glGenRenderbuffers() }
        private val bus = FrameBus()
        val renderer: GlRenderer
        val terrain: TerrainBuilder
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val place = Vec3().setTo(if (field.hasOcean) coast(field) else at(0.1, 0.7))
        private val camera = Vec3()
        private var rotation = Quat.identity()
        private var altitude = 0.0
        private var sun = Vec3.unitY()
        private val primitives = GL15C.glGenQueries()
        private val elapsed = GL15C.glGenQueries()

        init {
            val samples = if (tier == QualityTier.LOW) 0 else minOf(4, glGetInteger(GL30C.GL_MAX_SAMPLES))
            GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, fbo)
            GL30C.glBindRenderbuffer(GL30C.GL_RENDERBUFFER, buffers[0])
            GL30C.glRenderbufferStorageMultisample(GL30C.GL_RENDERBUFFER, samples, GL_RGBA8, width, height)
            GL30C.glFramebufferRenderbuffer(GL30C.GL_FRAMEBUFFER, GL30C.GL_COLOR_ATTACHMENT0, GL30C.GL_RENDERBUFFER, buffers[0])
            GL30C.glBindRenderbuffer(GL30C.GL_RENDERBUFFER, buffers[1])
            GL30C.glRenderbufferStorageMultisample(GL30C.GL_RENDERBUFFER, samples, GL30C.GL_DEPTH24_STENCIL8, width, height)
            GL30C.glFramebufferRenderbuffer(GL30C.GL_FRAMEBUFFER, GL30C.GL_DEPTH_STENCIL_ATTACHMENT, GL30C.GL_RENDERBUFFER, buffers[1])
            GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, resolved)
            GL30C.glBindRenderbuffer(GL30C.GL_RENDERBUFFER, buffers[2])
            GL30C.glRenderbufferStorage(GL30C.GL_RENDERBUFFER, GL_RGBA8, width, height)
            GL30C.glFramebufferRenderbuffer(GL30C.GL_FRAMEBUFFER, GL30C.GL_COLOR_ATTACHMENT0, GL30C.GL_RENDERBUFFER, buffers[2])
            GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, fbo)
            com.rm.apogee.render.gl.GLES30.screenFramebuffer = fbo
            renderer = GlRenderer({ tier }, bus)
            renderer.onSurfaceCreated(); renderer.onSurfaceChanged(width, height)
            terrain = TerrainBuilder(renderer.terrainSource, tier)
        }

        fun aim(altitude: Double, ahead: Double, dusk: Boolean = false, travelled: Double = 0.0) {
            this.altitude = altitude
            val up = Vec3().setTo(place).addScaledInPlace(north(place), travelled / radius).normalizeInPlace()
            camera.setTo(up).mulInPlace(radius + maxOf(field.elevation(up), 0.0) + altitude)
            val target = Vec3().setTo(up).addScaledInPlace(north(up), altitude * ahead / radius).normalizeInPlace().mulInPlace(radius)
            rotation = look(camera, target, if (ahead == 0.0) north(up) else up)
            sun = if (dusk) Vec3().setTo(east(up)).addScaledInPlace(up, 0.05).normalizeInPlace()
            else Vec3().setTo(up).addScaledInPlace(north(up), -0.6).addScaledInPlace(east(up), 0.3).normalizeInPlace()
        }

        fun step() {
            terrain.collect()
            terrain.followCraft(body, camera, altitude, scope)
            terrain.requestGlobe(body, scope)
            draw(terrain.chunkRange)
        }

        /** Builds the globe and draws it with no chunks. */
        fun globeAlone() {
            terrain.requestGlobe(body, scope)
            while (renderer.terrainSource.globe(0) == null) Thread.sleep(4)
            draw(0.0)
        }

        /** A frame of what's listed, with the globe kept [chunkRange] away or left out. */
        fun draw(chunkRange: Double, globe: Boolean = true) {
            val world = WorldView(
                radius, body.atmosphereHeight, body.atmosphere?.scaleHeight ?: 1.0, sun, Vec3.unitY(), camera.length - radius, Quat.identity(),
                field.maxElevation, drawFarSurface = globe && terrain.farSurfaceNeeded, chunkRange = chunkRange, time = 1000.0,
                seaRadius = if (field.hasOcean) radius else 0.0,
                water = if (body.id == "aurantia") WorldView.AURANTIA_WATER else WorldView.TERRA_WATER,
            )
            bus.clear()
            bus.publish(RenderFrame(1, System.nanoTime(), camera.copy(), rotation, Math.toRadians(60.0), emptyList(), world = world, nearestDistance = 20.0))
            GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, fbo)
            renderer.onDrawFrame()
        }

        /** Draws until nothing has been built or uploaded for a while. */
        fun settle(quiet: Double = 1.0) {
            val deadline = System.nanoTime() + 120_000_000_000L
            var changes = -1; var since = System.nanoTime()
            while (System.nanoTime() < deadline) {
                step()
                val now = renderer.terrainSource.changes.get()
                if (now != changes || !terrain.patchReady || renderer.terrainSource.globe(0) == null) { changes = now; since = System.nanoTime() }
                if (System.nanoTime() - since > quiet * 1e9) return
                Thread.sleep(4)
            }
            fail("ground never settled")
        }

        /** Triangles sent and GPU milliseconds for a frame, the best of a few. */
        fun cost(): Pair<Int, Double> {
            var best = Double.MAX_VALUE; var count = 0
            repeat(12) {
                GL15C.glBeginQuery(GL30C.GL_PRIMITIVES_GENERATED, primitives)
                GL15C.glBeginQuery(GL33C.GL_TIME_ELAPSED, elapsed)
                step()
                GL15C.glEndQuery(GL33C.GL_TIME_ELAPSED)
                GL15C.glEndQuery(GL30C.GL_PRIMITIVES_GENERATED)
                count = GL15C.glGetQueryObjecti(primitives, GL15C.GL_QUERY_RESULT)
                best = minOf(best, GL33C.glGetQueryObjecti64(elapsed, GL15C.GL_QUERY_RESULT) * 1e-6)
            }
            return count to best
        }

        fun pixels(): IntArray {
            GL30C.glBindFramebuffer(GL30C.GL_READ_FRAMEBUFFER, fbo)
            GL30C.glBindFramebuffer(GL30C.GL_DRAW_FRAMEBUFFER, resolved)
            GL30C.glBlitFramebuffer(0, 0, width, height, 0, 0, width, height, GL_COLOR_BUFFER_BIT, GL_NEAREST)
            GL30C.glBindFramebuffer(GL30C.GL_READ_FRAMEBUFFER, resolved)
            val data = BufferUtils.createByteBuffer(width * height * 4)
            glReadPixels(0, 0, width, height, GL_RGBA, GL_UNSIGNED_BYTE, data)
            assertEquals(GL_NO_ERROR, glGetError())
            return IntArray(width * height) { k ->
                val i = ((height - 1 - k / width) * width + k % width) * 4
                ((data.get(i).toInt() and 255) shl 16) or ((data.get(i + 1).toInt() and 255) shl 8) or (data.get(i + 2).toInt() and 255)
            }
        }

        fun close() {
            scope.cancel(); terrain.stop(); renderer.release(); bus.clear()
            GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, 0)
            com.rm.apogee.render.gl.GLES30.screenFramebuffer = 0
            GL15C.glDeleteQueries(primitives); GL15C.glDeleteQueries(elapsed)
            GL30C.glDeleteFramebuffers(fbo); GL30C.glDeleteFramebuffers(resolved)
            for (b in buffers) GL30C.glDeleteRenderbuffers(b)
        }
    }

    private val out = File("../build/orbit-review").apply { mkdirs() }

    private fun write(name: String, pixels: IntArray) {
        val image = java.awt.image.BufferedImage(width, height, java.awt.image.BufferedImage.TYPE_INT_RGB)
        image.setRGB(0, 0, width, height, pixels, 0, width)
        javax.imageio.ImageIO.write(image, "png", File(out, "$name.png"))
    }

    /** Pixels that differ plainly between two pictures. */
    private fun changed(a: IntArray, b: IntArray): Int = a.indices.count { i ->
        fun c(shift: Int) = abs(((a[i] shr shift) and 255) - ((b[i] shr shift) and 255))
        c(16) + c(8) + c(0) > 40
    }

    @Test fun worldsFromOrbit() {
        TestGl.current()
        for (tier in QualityTier.entries) for (world in views.map { it.world }.distinct()) {
            if (tier == QualityTier.MEDIUM && world != "terra") continue
            val stage = Stage(system.body(world), tier)
            try {
                for (view in views.filter { it.world == world }) {
                    stage.aim(view.altitude, view.ahead, view.dusk)
                    stage.settle()
                    val (triangles, millis) = stage.cost()
                    write("${tier.name.lowercase()}-${view.name}", stage.pixels())
                    println("ORBIT %s %s: %d triangles, %.2f ms GPU, %d chunks listed".format(tier, view.name, triangles, millis, stage.renderer.terrainSource.drawList().size))
                }
            } finally { stage.close() }
        }
    }

    /** Climbs in small steps past where the globe takes over: the step across changes no more than its neighbours. */
    @Test fun nothingJumpsWhereTheGlobeTakesOver() {
        TestGl.current()
        for (tier in listOf(QualityTier.LOW, QualityTier.HIGH)) {
            val stage = Stage(system.body("terra"), tier)
            try {
                fun chunksAt(altitude: Double): Boolean {
                    stage.aim(altitude, 0.6); stage.step()
                    return stage.renderer.terrainSource.drawList().isNotEmpty()
                }
                stage.aim(150_000.0, 0.6); stage.settle()
                var low = 150_000.0; var high = 2_000_000.0
                while (high - low > 50.0) { val mid = (low + high) / 2; if (chunksAt(mid)) low = mid else high = mid }
                var last: IntArray? = null
                val steps = ArrayList<Int>()
                for (k in -4..4) {
                    stage.aim(low + k * 400.0 + 200.0, 0.6); stage.settle(0.6)
                    val now = stage.pixels()
                    write("${tier.name.lowercase()}-handover-${k + 4}", now)
                    last?.let { steps += changed(it, now) }
                    last = now
                }
                println("ORBIT $tier hand-over at ${low.toInt()} m, pixels changed a step: $steps")
                assertTrue("The ground jumps where the globe takes over: $steps", steps.max() < 3 * steps.sorted()[steps.size / 2])
            } finally { stage.close() }
        }
    }

    /** Over ground not built yet, the globe draws it alone until every chunk is there. */
    @Test fun theGlobeNeverHidesLoadingChunks() {
        TestGl.current()
        for (altitude in listOf(60_000.0, 100_000.0, 150_000.0)) {
            val stage = Stage(system.body("terra"), QualityTier.HIGH)
            try {
                stage.aim(altitude, 0.0)
                stage.globeAlone()
                val globe = stage.pixels()
                val source = stage.renderer.terrainSource
                val from = source.changes.get()
                var loading = 0
                val deadline = System.nanoTime() + 120_000_000_000L
                do {
                    stage.step()
                    if (stage.terrain.chunkRange == 0.0 && source.changes.get() - from > 20) {
                        val now = stage.pixels()
                        if (loading++ == 0) write("loading-${altitude.toInt() / 1000}km", now)
                        assertEquals("The globe shows among the chunks at ${altitude.toInt()} m", 0, changed(globe, now))
                    }
                    assertTrue("never loaded", System.nanoTime() < deadline)
                } while (stage.terrain.chunkRange == 0.0)
                assertTrue("Nothing was seen loading", loading > 5)
                stage.settle()
                write("loaded-${altitude.toInt() / 1000}km", stage.pixels())
                assertTrue(source.drawList().isNotEmpty() && stage.terrain.chunkRange > 0.0)
                assertTrue("The chunks add nothing", changed(globe, stage.pixels()) > 1_000)
                println("ORBIT loading at ${altitude.toInt()} m: $loading frames of the globe alone")
            } finally { stage.close() }
        }
    }

    /** Straight down on a coast with no globe under the chunks, the sky never shows between them but for a lone pixel. */
    @Test fun noSlitsBetweenChunkLevels() {
        TestGl.current()
        for (tier in QualityTier.entries) {
            val stage = Stage(system.body("terra"), tier)
            try {
                for (altitude in listOf(55_000.0, 70_000.0, 100_000.0, 200_000.0)) {
                    stage.aim(altitude, 0.0)
                    stage.settle()
                    val source = stage.renderer.terrainSource
                    val list = source.drawList()
                    stage.draw(0.0, globe = false)
                    val chunks = stage.pixels()
                    source.publishDrawList(emptyList())
                    stage.draw(0.0, globe = false)
                    val sky = stage.pixels()
                    source.publishDrawList(list)
                    fun open(x: Int, y: Int) = x in 0 until width && y in 0 until height && chunks[y * width + x] == sky[y * width + x]
                    var slits = 0; var pinholes = 0
                    for (y in 0 until height) for (x in 0 until width) if (open(x, y)) {
                        val joined = (-1..1).any { j -> (-1..1).any { i -> (i != 0 || j != 0) && open(x + i, y + j) } }
                        if (joined) slits++ else pinholes++
                    }
                    write("${tier.name.lowercase()}-coast-down-${altitude.toInt() / 1000}km", chunks)
                    write("${tier.name.lowercase()}-coast-down-${altitude.toInt() / 1000}km-sky", sky)
                    println("ORBIT $tier coast from ${altitude.toInt()} m: levels ${list.map { it.key.level }.distinct().sorted()}, $slits pixels of slits, $pinholes lone ones")
                    assertEquals("Slits at ${altitude.toInt()} m on $tier", 0, slits)
                    // Without smoothing, a corner on a coarser edge can miss a pixel's centre.
                    assertTrue("$pinholes pinholes at ${altitude.toInt()} m on $tier", pinholes <= 3)
                }
            } finally { stage.close() }
        }
    }

    @Category(RunAlone::class) @Test fun globeBuildCost() {
        for (world in listOf("terra", "luna")) for (rings in listOf(128, 192, 256)) {
            val body = system.body(world)
            var best = Double.MAX_VALUE
            var data: PlanetMesh.Data? = null
            repeat(3) {
                val from = System.nanoTime()
                data = PlanetMesh.buildGlobe(body.terrain, body.radius, rings, world)
                best = minOf(best, (System.nanoTime() - from) * 1e-6)
            }
            println("ORBIT globe %s %d: %d triangles, %.0f ms, %.1f MB".format(world, rings, data!!.indices.size / 3, best, (data!!.vertices.size + data!!.indices.size) * 4 / 1e6))
        }
        val terra = system.body("terra").terrain!!
        for (level in 2..7) {
            val n = 1 shl level
            var from = 0L
            for (k in 0 until 96) {
                if (k == 32) from = System.nanoTime()
                TerrainChunk.build(terra, ChunkKey(k % 6, level, (k * 7) % n, (k * 13) % n))
            }
            println("ORBIT chunk level $level: %.2f ms".format((System.nanoTime() - from) * 1e-6 / 64))
        }
    }
}
