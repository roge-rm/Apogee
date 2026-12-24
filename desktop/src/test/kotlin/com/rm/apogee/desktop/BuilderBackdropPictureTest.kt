package com.rm.apogee.desktop

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.unit.Density
import com.rm.apogee.core.craft.CraftDesign
import com.rm.apogee.core.craft.CraftStore
import com.rm.apogee.core.craft.StockCraft
import com.rm.apogee.core.part.StockParts
import com.rm.apogee.game.BuilderSession
import com.rm.apogee.render.FrameBus
import com.rm.apogee.render.GlRenderer
import com.rm.apogee.render.PartModels
import com.rm.apogee.render.QualityTier
import com.rm.apogee.settings.GameSettings
import com.rm.apogee.ui.screens.BuilderScreen
import com.rm.apogee.ui.theme.ApogeeTheme
import org.jetbrains.skia.EncodedImageFormat
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.lwjgl.BufferUtils
import org.lwjgl.opengl.GL11C.*
import org.lwjgl.opengl.GL30C
import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.Files

/**
 * The craft builder with a tall, a flat, a pale and a dark craft, from beside, above and below, to build/looks-review.
 * `LOOKS_PICTURES=1 ./gradlew :desktop:test --tests '*BuilderBackdropPicture*'`
 */
@OptIn(ExperimentalComposeUiApi::class)
class BuilderBackdropPictureTest {
    private val out = File("../build/looks-review").apply { mkdirs() }
    private val catalog = StockParts.catalog

    /** A stack of the [count] tanks and engines whose own colour is darkest, or palest. */
    private fun shaded(dark: Boolean): CraftDesign {
        fun light(id: String) = PartModels.bodyColour(id).let { 0.2126f * it[0] + 0.7152f * it[1] + 0.0722f * it[2] }
        val stacked = catalog.parts.values.filter { p -> p.attachNodes.any { it.id == "top" } && p.attachNodes.any { it.id == "bottom" } }.sortedBy { light(it.id) }
        val pick = (if (dark) stacked else stacked.reversed()).take(5).map { it.id }
        println("${if (dark) "dark" else "pale"}: " + pick.joinToString { "$it ${light(it)}" })
        val builder = com.rm.apogee.core.craft.CraftBuilder(catalog)
        builder.placeRoot(pick.first())
        for (id in pick.drop(1)) builder.openNodes().firstOrNull { it.node.id == "bottom" }?.let { builder.attach(id, it) }
        return builder.design
    }

    private fun shot(name: String, design: CraftDesign, w: Int, h: Int, yaw: Double = 0.7, pitch: Double = 0.12, ui: Boolean = false, hold: String? = null) {
        val store = CraftStore(Files.createTempDirectory("looks-craft").toFile())
        val bus = FrameBus()
        val session = BuilderSession(bus, catalog, store)
        session.edit(design)
        session.setViewSize(w.toFloat(), h.toFloat())
        session.recentre()
        session.camera.yaw = yaw; session.camera.pitch = pitch
        hold?.let { session.selectPart(it) }
        val publish = BuilderSession::class.java.getDeclaredMethod("publishFrame").apply { isAccessible = true }
        val fbo = GL30C.glGenFramebuffers()
        val buffers = IntArray(2) { GL30C.glGenRenderbuffers() }
        GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, fbo)
        GL30C.glBindRenderbuffer(GL30C.GL_RENDERBUFFER, buffers[0])
        GL30C.glRenderbufferStorage(GL30C.GL_RENDERBUFFER, GL_RGBA8, w, h)
        GL30C.glFramebufferRenderbuffer(GL30C.GL_FRAMEBUFFER, GL30C.GL_COLOR_ATTACHMENT0, GL30C.GL_RENDERBUFFER, buffers[0])
        GL30C.glBindRenderbuffer(GL30C.GL_RENDERBUFFER, buffers[1])
        GL30C.glRenderbufferStorage(GL30C.GL_RENDERBUFFER, GL30C.GL_DEPTH24_STENCIL8, w, h)
        GL30C.glFramebufferRenderbuffer(GL30C.GL_FRAMEBUFFER, GL30C.GL_DEPTH_STENCIL_ATTACHMENT, GL30C.GL_RENDERBUFFER, buffers[1])
        val renderer = GlRenderer({ QualityTier.LOW }, bus)
        renderer.shadowChoice = com.rm.apogee.render.ShadowQuality.OFF
        try {
            renderer.onSurfaceCreated()
            renderer.onSurfaceChanged(w, h)
            repeat(3) {
                publish.invoke(session)
                GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, fbo)
                renderer.onDrawFrame()
            }
            val data = BufferUtils.createByteBuffer(w * h * 4)
            glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, data)
            val image = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
            for (y in 0 until h) for (x in 0 until w) {
                val i = ((h - 1 - y) * w + x) * 4
                image.setRGB(x, y, ((data.get(i).toInt() and 255) shl 16) or ((data.get(i + 1).toInt() and 255) shl 8) or (data.get(i + 2).toInt() and 255))
            }
            val file = File(out, "looks-builder-$name.png")
            if (!ui) { javax.imageio.ImageIO.write(image, "png", file); return }
            val settings = GameSettings(Files.createTempDirectory("looks-settings").toFile())
            val scene = ImageComposeScene(w, h, Density(2.625f)) {
                ApogeeTheme {
                    Box(Modifier.fillMaxSize()) {
                        Image(image.toComposeImageBitmap(), null, Modifier.fillMaxSize())
                        BuilderScreen(session, catalog, settings, emptyMap(), {}, {})
                    }
                }
            }
            scene.render()
            file.writeBytes(scene.render(500_000_000L).encodeToData(EncodedImageFormat.PNG)!!.bytes)
            scene.close()
        } finally {
            renderer.release()
            GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, 0)
            GL30C.glDeleteFramebuffers(fbo)
            for (b in buffers) GL30C.glDeleteRenderbuffers(b)
        }
    }

    @Test fun pictures() {
        assumeTrue(System.getenv("LOOKS_PICTURES") == "1")
        TestGl.current()
        shot("pale-phone", shaded(false), 2400, 1080, ui = true)
        shot("dark-phone", shaded(true), 2400, 1080, ui = true)
        shot("dark-square", shaded(true), 1240, 1080, ui = true)
        shot("pale-square", shaded(false), 1240, 1080, ui = true)
        shot("rocket", StockCraft.starterRocket(catalog), 1200, 800)
        shot("plane", StockCraft.sparrow(catalog), 1200, 800, pitch = 0.3)
        shot("above", StockCraft.starterRocket(catalog), 1200, 800, pitch = 1.2)
        shot("below", StockCraft.starterRocket(catalog), 1200, 800, pitch = -0.7)
        shot("holding", StockCraft.starterRocket(catalog), 1200, 800, hold = "tank-cask2")
        shot("empty", CraftDesign("", emptyList()), 1200, 800)
    }
}
