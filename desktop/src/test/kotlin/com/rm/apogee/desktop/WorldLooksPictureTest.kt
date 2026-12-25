package com.rm.apogee.desktop

import com.rm.apogee.core.math.Quat
import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.math.quatFromTo
import com.rm.apogee.core.orbit.CelestialBody
import com.rm.apogee.core.orbit.SolarSystem
import com.rm.apogee.core.terrain.CubeSphere
import com.rm.apogee.core.terrain.ScatterField
import com.rm.apogee.core.terrain.ScatterKind
import com.rm.apogee.game.ScatterStreamer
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
import kotlin.math.cos
import kotlin.math.sin

/**
 * Luna and Rubra from standing height up to orbit, with fixed cameras and two suns, on the highest
 * and lowest tiers, and what each view costs. Needs a display; writes pictures to
 * build/world-looks, named with LOOKS_SUFFIX at the end.
 */
class WorldLooksPictureTest {
    private val system = SolarSystem.defaultSystem()
    private val width = 1280
    private val height = 800

    private fun east(up: Vec3) = Vec3(up.z, 0.0, -up.x).normalizeInPlace()
    private fun north(up: Vec3) = Vec3().setTo(up).crossInPlace(east(up))
    private fun at(lat: Double, lon: Double): Vec3 {
        val a = Math.toRadians(lat); val b = Math.toRadians(lon)
        return Vec3(cos(a) * cos(b), sin(a), cos(a) * sin(b))
    }

    private fun look(from: Vec3, at: Vec3, upHint: Vec3): Quat {
        val forward = Vec3().setTo(at).subInPlace(from).normalizeInPlace()
        val q1 = quatFromTo(Vec3(0.0, 0.0, -1.0), forward)
        val current = q1.rotate(Vec3.unitY(), Vec3())
        val wanted = Vec3().setTo(upHint).addScaledInPlace(forward, -(upHint dot forward)).normalizeInPlace()
        return quatFromTo(current, wanted) * q1
    }

    /** A camera [altitude] over the ground, looking at the ground [ahead] heights away. */
    private class View(val name: String, val altitude: Double, val ahead: Double)

    private class Place(val name: String, val world: String, val lat: Double, val lon: Double, val views: List<View>)

    private val ground = View("ground", 3.0, 25.0)
    private val low = listOf(ground, View("300m", 300.0, 4.0))
    private val all = low + listOf(View("3km", 3_000.0, 3.0), View("30km", 30_000.0, 1.5))

    private val places = listOf(
        Place("", "luna", LUNA_LAT, LUNA_LON, all + View("orbit", 60_000.0, 0.8) + View("whole", 330_000.0, 0.0)),
        Place("-mare", "luna", LUNA_MARE_LAT, LUNA_MARE_LON, low),
        Place("", "rubra", RUBRA_LAT, RUBRA_LON, all + View("orbit", 260_000.0, 0.6) + View("whole", 700_000.0, 0.0)),
        Place("-dunes", "rubra", RUBRA_DUNES_LAT, RUBRA_DUNES_LON, low),
        Place("-steps", "rubra", RUBRA_STEPS_LAT, RUBRA_STEPS_LON, low),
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
        private val scatter: ScatterStreamer
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        var place = Vec3.unitY()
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
            scatter = ScatterStreamer(renderer.terrainSource.scatter, tier)
        }

        /** [sunHeight] in degrees over the horizon, off to the side. */
        fun aim(view: View, sunHeight: Double) {
            altitude = view.altitude
            val up = Vec3().setTo(place)
            camera.setTo(up).mulInPlace(radius + field.elevation(up) + altitude)
            val target = Vec3().setTo(up).addScaledInPlace(north(up), altitude * view.ahead / radius).normalizeInPlace()
            // Standing, look level rather than at whatever hill or hollow is ahead.
            target.mulInPlace(radius + if (view === ground) field.elevation(up) else field.elevation(target))
            rotation = look(camera, target, if (view.ahead == 0.0) north(up) else up)
            val a = Math.toRadians(sunHeight)
            val side = Vec3().setTo(east(up)).addScaledInPlace(north(up), -0.35).normalizeInPlace()
            sun = Vec3().setTo(up).mulInPlace(sin(a)).addScaledInPlace(side, cos(a)).normalizeInPlace()
        }

        fun step() {
            terrain.collect()
            terrain.followCraft(body, camera, altitude, scope)
            terrain.requestGlobe(body, scope)
            scatter.follow(body, camera, altitude, emptySet(), 0, scope)
            val world = WorldView(
                radius, body.atmosphereHeight, body.atmosphere?.scaleHeight ?: 1.0, sun, Vec3.unitY(), camera.length - radius, Quat.identity(),
                field.maxElevation, drawFarSurface = terrain.farSurfaceNeeded, chunkRange = terrain.chunkRange, time = 1000.0, seaRadius = 0.0,
                sky = SkyColours.of(body.id),
            )
            bus.clear()
            bus.publish(RenderFrame(1, System.nanoTime(), camera.copy(), rotation, Math.toRadians(60.0), emptyList(), world = world, nearestDistance = minOf(altitude * 0.5, 20.0)))
            GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, fbo)
            renderer.onDrawFrame()
        }

        /** Draws until nothing has been built or uploaded for a while. */
        fun settle(quiet: Double = 0.8) {
            val deadline = System.nanoTime() + 120_000_000_000L
            var changes = -1; var rocks = -1; var since = System.nanoTime()
            while (System.nanoTime() < deadline) {
                step()
                val now = renderer.terrainSource.changes.get()
                val blocks = renderer.terrainSource.scatter.drawList().size
                if (now != changes || blocks != rocks || !terrain.patchReady || renderer.terrainSource.globe(0) == null) {
                    changes = now; rocks = blocks; since = System.nanoTime()
                }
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
            scope.cancel(); terrain.stop(); scatter.stop(); renderer.release(); bus.clear()
            GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, 0)
            com.rm.apogee.render.gl.GLES30.screenFramebuffer = 0
            GL15C.glDeleteQueries(primitives); GL15C.glDeleteQueries(elapsed)
            GL30C.glDeleteFramebuffers(fbo); GL30C.glDeleteFramebuffers(resolved)
            for (b in buffers) GL30C.glDeleteRenderbuffers(b)
        }
    }

    private val out = File("../build/world-looks").apply { mkdirs() }

    private fun write(name: String, pixels: IntArray) {
        val image = java.awt.image.BufferedImage(width, height, java.awt.image.BufferedImage.TYPE_INT_RGB)
        image.setRGB(0, 0, width, height, pixels, 0, width)
        javax.imageio.ImageIO.write(image, "png", File(out, "looks-$name${System.getenv("LOOKS_SUFFIX") ?: ""}.png"))
    }

    @Test fun lunaAndRubra() {
        TestGl.current()
        for (world in listOf("luna", "rubra")) for (tier in listOf(QualityTier.HIGH, QualityTier.LOW)) {
            val stage = Stage(system.body(world), tier)
            try {
                for (place in places.filter { it.world == world }) for (view in place.views) {
                    stage.place = at(place.lat, place.lon)
                    for ((sun, degrees) in listOf("lowsun" to 16.0, "highsun" to 55.0)) {
                        stage.aim(view, degrees)
                        stage.settle()
                        val (triangles, millis) = stage.cost()
                        val name = "$world${place.name}-${view.name}-$sun-${tier.name.lowercase()}"
                        write(name, stage.pixels())
                        if (sun == "lowsun") continue
                        val source = stage.renderer.terrainSource
                        val rocks = source.scatter.drawList()
                        println("LOOKS %s: %d triangles, %.2f ms GPU, %d chunks, %d rock blocks, %d rock draws, %d rocks".format(
                            name, triangles, millis, source.drawList().size, rocks.size, rocks.sumOf { b -> b.counts.count { it > 0 } }, rocks.sumOf { b -> b.counts.sum() }))
                    }
                }
            } finally { stage.close() }
        }
    }

    /** Trees, shrubs, rocks and ice on the other worlds, from a few metres up beside a thick patch of each. */
    @Test fun scatter() {
        TestGl.current()
        val sights = listOf(
            Triple("terra", "conifer", ScatterKind.CONIFER), Triple("terra", "broadleaf", ScatterKind.BROADLEAF),
            Triple("terra", "shrub", ScatterKind.SHRUB), Triple("terra", "cactus", ScatterKind.CACTUS), Triple("terra", "rocks", ScatterKind.BOULDER_LARGE),
            Triple("crusta", "spires", ScatterKind.ICE_SPIRE), Triple("crusta", "blocks", ScatterKind.ICE_BLOCK),
            Triple("fornax", "rocks", ScatterKind.BOULDER_LARGE), Triple("ultima", "blocks", ScatterKind.ICE_BLOCK),
        )
        for ((world, tiers) in listOf("terra" to listOf(QualityTier.HIGH, QualityTier.LOW), "crusta" to listOf(QualityTier.HIGH), "fornax" to listOf(QualityTier.HIGH), "ultima" to listOf(QualityTier.HIGH))) for (tier in tiers) {
            val stage = Stage(system.body(world), tier)
            try {
                for ((_, name, kind) in sights.filter { it.first == world }) {
                    val patch = thickest(stage.field.scatter!!, kind)
                    stage.place = Vec3().setTo(patch).addScaledInPlace(north(patch), -22.0 / stage.radius).normalizeInPlace()
                    for ((sun, degrees) in listOf("lowsun" to 16.0, "highsun" to 55.0)) {
                        stage.aim(View("near", 5.0, 5.0), degrees)
                        stage.settle()
                        val (triangles, millis) = stage.cost()
                        write("scatter-$world-$name-$sun-${tier.name.lowercase()}", stage.pixels())
                        println("LOOKS scatter %s %s %s %s: %d triangles, %.2f ms GPU".format(world, name, sun, tier, triangles, millis))
                    }
                }
            } finally { stage.close() }
        }
    }

    /** The middle one of the block with the most [kind], of a few thousand spread over the world. */
    private fun thickest(field: ScatterField, kind: ScatterKind): Vec3 {
        var best: Vec3? = null; var most = 0
        for (n in 0 until 6_000) {
            val y = 1.0 - 2.0 * (n + 0.5) / 6_000
            val r = kotlin.math.sqrt(1.0 - y * y)
            val c = Vec3(); val face = CubeSphere.locate(Vec3(r * cos(n * 2.399963), y, r * sin(n * 2.399963)), c)
            val block = field.block(face, ((c.x + 1) / 2 * field.tilesPerFace).toInt().coerceAtMost(field.tilesPerFace - 1), ((c.y + 1) / 2 * field.tilesPerFace).toInt().coerceAtMost(field.tilesPerFace - 1))
            val ours = (0 until block.count).filter { block.kinds[it].toInt() == kind.ordinal }
            if (ours.size <= most) continue
            val k = ours[ours.size / 2]
            val at = Vec3(block.x[k], block.y[k], block.z[k])
            if (field.terrain.hasOcean && at.length < field.terrain.bodyRadius + 5.0) continue
            most = ours.size; best = at.normalizeInPlace()
        }
        return best ?: error("no $kind on ${field.world}")
    }

    /** Milliseconds to build a chunk at each level under the pictures' places, and a globe. */
    @Category(RunAlone::class) @Test fun buildCost() {
        for (world in listOf("terra", "luna", "rubra")) {
            val body = system.body(world)
            val field = body.terrain!!
            val finest = TerrainChunk.finestLevel(field.tiles.tilesPerFace)
            val spots = places.filter { it.world == world }.ifEmpty { listOf(Place("", "terra", 30.0, 10.0, emptyList())) }.map { at(it.lat, it.lon) }
            for (level in listOf(3, 5, finest - 2, finest)) {
                val n = 1 shl level
                val keys = spots.flatMap { spot ->
                    val c = Vec3(); val face = CubeSphere.locate(spot, c)
                    val i = ((c.x + 1) / 2 * n).toInt(); val j = ((c.y + 1) / 2 * n).toInt()
                    (-2..2).flatMap { a -> (-2..2).map { b -> ChunkKey(face, level, (i + a).coerceIn(0, n - 1), (j + b).coerceIn(0, n - 1)) } }
                }
                var best = Double.MAX_VALUE
                repeat(4) {
                    val recent = RecentGround()
                    val from = System.nanoTime()
                    for (key in keys) TerrainChunk.build(field, key, recent)
                    best = minOf(best, (System.nanoTime() - from) * 1e-6 / keys.size)
                }
                println("LOOKS build $world level $level of $finest: %.3f ms a chunk".format(best))
            }
            for (rings in listOf(128, 256)) {
                var best = Double.MAX_VALUE
                repeat(3) {
                    val from = System.nanoTime(); PlanetMesh.buildGlobe(field, body.radius, rings, world)
                    best = minOf(best, (System.nanoTime() - from) * 1e-6)
                }
                println("LOOKS build $world globe $rings: %.0f ms".format(best))
            }
        }
    }

    private companion object {
        const val LUNA_LAT = -12.0; const val LUNA_LON = 25.0
        const val LUNA_MARE_LAT = 7.55; const val LUNA_MARE_LON = 7.9
        const val RUBRA_LAT = -20.0; const val RUBRA_LON = 20.0
        const val RUBRA_DUNES_LAT = 30.0; const val RUBRA_DUNES_LON = 30.0
        const val RUBRA_STEPS_LAT = -12.4; const val RUBRA_STEPS_LON = -52.5
    }
}
