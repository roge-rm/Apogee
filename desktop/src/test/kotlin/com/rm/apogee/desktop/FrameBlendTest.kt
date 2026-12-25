package com.rm.apogee.desktop

import com.rm.apogee.core.math.Quat
import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.part.MeshSpec
import com.rm.apogee.render.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.experimental.categories.Category
import org.lwjgl.BufferUtils
import org.lwjgl.opengl.GL11C.*

/** Drawn between two frames, what flies with the camera stays where the latest frame has it on screen. */
@Category(RunAlone::class)
class FrameBlendTest {
    private val speed = 1_200.0
    private val craft = Vec3(6.02e5, 0.0, 0.0)

    private fun vertices(at: Vec3): FloatArray {
        val out = FloatArray(6 * ParticleRenderer.FLOATS)
        for (k in 0 until 6) {
            val a = k * Math.PI / 3
            floatArrayOf((at.x + Math.cos(a)).toFloat(), (at.y + Math.sin(a)).toFloat(), at.z.toFloat(), 0f, 0f, 1f, 1f, 0f, speed.toFloat(), 0f)
                .copyInto(out, k * ParticleRenderer.FLOATS)
        }
        return out
    }

    /** [steps] of 16 ms along, with a part, a new part and a particle flying with the camera, or only a [post] standing still. */
    private fun frame(at: Long, steps: Double, latest: Boolean, run: Long, post: Boolean): RenderFrame {
        val camera = craft.copy().addInPlace(Vec3(0.0, speed * 0.016 * steps, 0.0))
        fun ball(x: Double, y: Double, r: Float, g: Float, key: Long) = RenderItem(MeshSpec.Sphere(1.0), camera.copy().addInPlace(Vec3(x, y, -12.0)),
            Quat.identity(), floatArrayOf(r, g, 0f, 1f), ambient = 1f, key = RenderItem.partKey(1, key.toInt(), 0))
        val items = arrayListOf(ball(-3.0, 0.0, 1f, 0f, 1))
        // Still, near where the camera gets to.
        if (post) { items.clear(); items += RenderItem(MeshSpec.Sphere(2.0), craft.copy().addInPlace(Vec3(0.0, speed * 0.016, -40.0)),
            Quat.identity(), floatArrayOf(1f, 0f, 0f, 1f), ambient = 1f, key = RenderItem.partKey(2, 1, 0)) }
        else if (latest) items += ball(0.0, 3.0, 0f, 1f, 2)
        return RenderFrame(0, at, camera, Quat.identity(), Math.toRadians(60.0), items, shadowFocus = camera.copy(), blendRun = run,
            particles = vertices(Vec3(3.0, 0.0, -12.0)), particleShapes = 1, nearestDistance = 10.0,
            world = WorldView(6.0e5, 0.0, 1.0, Vec3(0.0, 0.0, 1.0), Vec3(1.0, 0.0, 0.0), 2_000.0, Quat.identity(), 0.0, drawFarSurface = false))
    }

    @Test fun newPartsAndParticlesStayWithTheCraftBetweenFrames() {
        TestGl.current()
        val bus = FrameBus()
        val renderer = GlRenderer({ QualityTier.LOW }, bus)
        renderer.onSurfaceCreated(); renderer.onSurfaceChanged(256, 256)
        try {
            fun draw(run: Long, post: Boolean = false): ByteArray {
                bus.clear()
                val now = System.nanoTime()
                // Shown about 22 ms behind, so early in the way from one to the other.
                bus.publish(frame(now - 26_000_000L, 0.0, latest = false, run = run, post = post))
                bus.publish(frame(now - 10_000_000L, 1.0, latest = true, run = run, post = post))
                renderer.onDrawFrame()
                val pixels = BufferUtils.createByteBuffer(256 * 256 * 4)
                glReadPixels(0, 0, 256, 256, GL_RGBA, GL_UNSIGNED_BYTE, pixels)
                return ByteArray(pixels.capacity()).also { pixels.get(it) }
            }
            fun middle(image: ByteArray, channel: Int): Pair<Double, Double> {
                var x = 0.0; var y = 0.0; var n = 0
                for (i in 0 until 256 * 256) {
                    val c = image[i * 4 + channel].toInt() and 0xff
                    if (c > 90 && (0..2).all { it == channel || (image[i * 4 + it].toInt() and 0xff) < c / 2 }) { x += i % 256; y += i / 256; n++ }
                }
                assertTrue("channel $channel drawn: $n", n > 50)
                return x / n to y / n
            }
            draw(0L)
            val latest = draw(0L)
            val blended = draw(7L)
            for (channel in 0..2) {
                val a = middle(latest, channel); val b = middle(blended, channel)
                assertEquals("channel $channel across", a.first, b.first, 1.0)
                assertEquals("channel $channel up", a.second, b.second, 1.0)
            }
            // And they were drawn between the two: something standing still is where it was seen earlier.
            val still = middle(draw(0L, post = true), 0).second - middle(draw(8L, post = true), 0).second
            assertTrue("moved $still pixels", kotlin.math.abs(still) > 15)
            assertEquals(GL_NO_ERROR, glGetError())
        } finally { renderer.release(); bus.clear() }
    }
}
