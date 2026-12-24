package com.rm.apogee.desktop

import com.rm.apogee.core.math.Quat
import com.rm.apogee.core.math.Vec3
import com.rm.apogee.render.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.lwjgl.BufferUtils
import org.lwjgl.opengl.GL11C.*
import org.lwjgl.opengl.GL30C

/** Rocks stay drawn after the graphics context goes, and after a drive long enough for the renderer to drop them. */
class ScatterUploadTest {
    private val size = 128
    private var fbo = 0
    private val buffers = IntArray(2)

    @Before fun open() {
        TestGl.current()
        fbo = GL30C.glGenFramebuffers()
        GL30C.glGenRenderbuffers(buffers)
        GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, fbo)
        for ((k, format, at) in listOf(Triple(0, GL_RGBA8, GL30C.GL_COLOR_ATTACHMENT0), Triple(1, GL30C.GL_DEPTH24_STENCIL8, GL30C.GL_DEPTH_STENCIL_ATTACHMENT))) {
            GL30C.glBindRenderbuffer(GL30C.GL_RENDERBUFFER, buffers[k])
            GL30C.glRenderbufferStorage(GL30C.GL_RENDERBUFFER, format, size, size)
            GL30C.glFramebufferRenderbuffer(GL30C.GL_FRAMEBUFFER, at, GL30C.GL_RENDERBUFFER, buffers[k])
        }
        glViewport(0, 0, size, size)
    }

    @After fun close() {
        if (fbo == 0) return
        GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, 0)
        GL30C.glDeleteFramebuffers(fbo)
        GL30C.glDeleteRenderbuffers(buffers)
    }

    /** One big boulder 10 m ahead of the camera, under [key], [count] of them. */
    private fun block(key: Long, revision: Int = 0, count: Int = 1): ScatterDraw {
        val counts = IntArray(ScatterDraw.KINDS); counts[ScatterDraw.STONES] = count
        val offsets = IntArray(ScatterDraw.KINDS) { if (it > ScatterDraw.STONES) count else 0 }
        val data = FloatArray(count * ScatterDraw.INSTANCE_FLOATS)
        for (k in 0 until count) data[k * ScatterDraw.INSTANCE_FLOATS + 3] = 3f
        return ScatterDraw(
            key, revision, Vec3(0.0, 0.0, -10.0), ScatterDraw.basis(Vec3(1.0, 0.0, 0.0), Vec3(0.0, 1.0, 0.0), Vec3(0.0, 0.0, 1.0)),
            5.0, data, offsets, counts, "luna",
        )
    }

    private val world = WorldView(1000.0, 0.0, 1.0, Vec3(0.0, 0.0, 1.0), Vec3.unitY(), 0.0, Quat.identity(), 0.0)
    private val view = FloatArray(16).also {
        // Looking down -z, 60 degrees.
        val f = 1.732f; val near = 0.1f; val far = 100f
        it[0] = f; it[5] = f; it[10] = (far + near) / (near - far); it[11] = -1f; it[14] = 2f * far * near / (near - far)
    }

    /** How many pixels [list] covers in a frame. */
    private fun ScatterRenderer.pixels(list: List<ScatterDraw>): Int {
        GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, fbo)
        glClearColor(1f, 0f, 1f, 1f); glDepthMask(true); glDisable(GL_BLEND); glEnable(GL_DEPTH_TEST)
        glClear(GL_COLOR_BUFFER_BIT or GL_DEPTH_BUFFER_BIT)
        draw(list, Quat.identity(), Vec3(), Vec3(0.0, 0.0, -1.0), view, Vec3(0.0, 0.0, 1.0), 0f, 1e6f, world)
        val data = BufferUtils.createByteBuffer(size * size * 4)
        glReadPixels(0, 0, size, size, GL_RGBA, GL_UNSIGNED_BYTE, data)
        assertEquals(GL_NO_ERROR, glGetError())
        return (0 until size * size).count { (data.get(it * 4).toInt() and 255) != 255 || data.get(it * 4 + 1).toInt() != 0 }
    }

    @Test fun `rocks come back with a new context`() {
        val list = listOf(block(1L))
        val old = scatterRenderer()
        val before = old.pixels(list)
        assertTrue("drew $before", before > 20)
        old.release()
        val new = scatterRenderer()
        try { assertEquals(before, new.pixels(list)) } finally { new.release() }
    }

    @Test fun `rocks come back after the renderer dropped them`() {
        val renderer = scatterRenderer()
        try {
            val start = listOf(block(1L))
            val before = renderer.pixels(start)
            assertTrue("drew $before", before > 20)
            // Far enough that well over the renderer's limit goes by, a few blocks a frame.
            for (k in 0 until 200) renderer.pixels((0 until 8).map { block(100L + k * 8 + it) })
            assertEquals(before, renderer.pixels(start))
        } finally { renderer.release() }
    }

    /** Another world or tier can have a block of the same key and revision. */
    @Test fun `a block built again is uploaded again`() {
        val renderer = scatterRenderer()
        try {
            assertEquals(0, renderer.pixels(listOf(block(1L, count = 0))))
            assertTrue(renderer.pixels(listOf(block(1L))) > 20)
        } finally { renderer.release() }
    }

    private fun scatterRenderer(): ScatterRenderer {
        val lit = ShaderProgram(Shaders.SCATTER_VERTEX, Shaders.SCATTER_FRAGMENT, "scatter")
        return ScatterRenderer({ lit }, { lit })
    }
}
