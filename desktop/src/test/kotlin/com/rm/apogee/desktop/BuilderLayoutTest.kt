package com.rm.apogee.desktop

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.toComposeImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.pointer.PointerEventType
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.rm.apogee.core.craft.CraftDesign
import com.rm.apogee.core.craft.CraftStore
import com.rm.apogee.core.craft.StockCraft
import com.rm.apogee.core.part.StockParts
import com.rm.apogee.game.BuilderSession
import com.rm.apogee.game.tutorial.TutorialLine
import com.rm.apogee.render.FrameBus
import com.rm.apogee.render.GlRenderer
import com.rm.apogee.render.QualityTier
import com.rm.apogee.settings.GameSettings
import com.rm.apogee.ui.screens.BuilderScreen
import com.rm.apogee.ui.theme.ApogeeTheme
import org.jetbrains.skia.EncodedImageFormat
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.lwjgl.BufferUtils
import org.lwjgl.opengl.GL11C.*
import org.lwjgl.opengl.GL30C
import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.Files

/**
 * Where the builder's controls go on short and square screens, and that a controller gets to them all.
 * `LOOKS_PICTURES=1 ./gradlew :desktop:test --tests '*BuilderLayout*'` also puts pictures in build/looks-review.
 */
@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class BuilderLayoutTest {
    private val catalog = StockParts.catalog
    private val out = File("../build/looks-review").apply { mkdirs() }

    /** Width, height and density. The first is a Retroid Pocket Mini V2. */
    private val shapes = mapOf(
        "square" to Triple(1240, 1080, 2.625f), "square-large" to Triple(1240, 1080, 2.625f), "even" to Triple(1080, 1080, 2.625f),
        "small" to Triple(1280, 720, 2f), "tiny" to Triple(1136, 640, 2f), "narrow" to Triple(1920, 1080, 2.625f),
        "phone" to Triple(2400, 1080, 2.625f), "upright" to Triple(1080, 2400, 2.625f), "desktop" to Triple(1920, 1080, 1.25f),
    )
    private val short = listOf("square", "square-large", "even", "small", "tiny", "narrow")

    /** The builder as it opens the first time, over [behind]. */
    private inner class Screen(shape: String, design: CraftDesign, tutorial: TutorialLine? = null) {
        val width = shapes.getValue(shape).first
        val height = shapes.getValue(shape).second
        val bus = FrameBus()
        val settings = GameSettings(Files.createTempDirectory("builder-settings").toFile())
        val session = BuilderSession(bus, catalog, CraftStore(Files.createTempDirectory("builder-craft").toFile()))
        var behind by mutableStateOf<ImageBitmap?>(null)
        private var now = 0L
        val scene = ImageComposeScene(width, height, Density(shapes.getValue(shape).third, if (shape.endsWith("large")) 1.3f else 1f)) {
            ApogeeTheme {
                Box(Modifier.fillMaxSize()) {
                    behind?.let { Image(it, null, Modifier.fillMaxSize()) }
                    BuilderScreen(session, catalog, settings, emptyMap(), {}, {}, tutorialLine = tutorial)
                }
            }
        }

        init {
            session.edit(design)
            session.setViewSize(width.toFloat(), height.toFloat())
            session.recentre()
            settle()
        }

        fun settle() = repeat(8) {
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
            now += 100_000_000L; scene.render(now); Thread.sleep(5)
        }

        fun nodes(): List<SemanticsNode> {
            val all = ArrayList<SemanticsNode>()
            fun walk(n: SemanticsNode) { all.add(n); n.children.forEach(::walk) }
            scene.semanticsOwners.forEach { walk(it.unmergedRootSemanticsNode) }
            return all
        }

        private fun rect(n: SemanticsNode) = Rect(n.positionInRoot, Size(n.size.width.toFloat(), n.size.height.toFloat()))
        private fun name(n: SemanticsNode): String? =
            (n.config.getOrNull(SemanticsProperties.ContentDescription) ?: n.config.getOrNull(SemanticsProperties.Text)?.map { it.text })?.joinToString()
                ?: n.children.firstNotNullOfOrNull(::name)

        /** The panels and controls on screen, by tag. One slid away is past the left edge. */
        fun parts(): Map<String, Rect> = nodes().mapNotNull { n ->
            n.config.getOrNull(SemanticsProperties.TestTag)?.takeIf { it.startsWith("build-") }?.let { it to rect(n) }
        }.filter { it.second.right > 0f && it.second.height > 0f }.toMap()

        /** What can be pressed now, by name. */
        fun buttons(): Map<String, Rect> = nodes().filter {
            SemanticsActions.OnClick in it.config && SemanticsProperties.Disabled !in it.config && it.boundsInRoot.width > 1f && it.boundsInRoot.height > 1f
        }.associate { (name(it) ?: "?") to it.boundsInRoot }.filter { it.value.right > 0f }

        fun focused(): String? = nodes().firstOrNull { it.config.getOrNull(SemanticsProperties.Focused) == true && SemanticsActions.OnClick in it.config }?.let(::name)

        fun press(button: String) {
            val at = buttons().entries.first { it.key.startsWith(button) }.value.center
            for (type in listOf(PointerEventType.Press, PointerEventType.Release)) scene.sendPointerEvent(type, at)
            settle()
        }

        fun key(key: Key) {
            for (type in listOf(KeyEventType.KeyDown, KeyEventType.KeyUp)) scene.sendKeyEvent(KeyEvent(key, type))
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
            now += 30_000_000L; scene.render(now)
        }

        fun png(): ByteArray { settle(); return scene.render(now).encodeToData(EncodedImageFormat.PNG)!!.bytes }
        fun close() = scene.close()
    }

    private val rocket = StockCraft.starterRocket(catalog)

    private fun check(where: String, screen: Screen, wrong: MutableList<String>) {
        val all = Rect(0f, 0f, screen.width.toFloat(), screen.height.toFloat())
        val parts = screen.parts().entries.toList()
        for (need in listOf("build-tools", "build-stats", "build-from", "build-launch")) if (parts.none { it.key == need }) wrong += "$where: no $need"
        for ((i, a) in parts.withIndex()) {
            if (a.value.intersect(all) != a.value) wrong += "$where: ${a.key} off the screen ${a.value}"
            for (b in parts.drop(i + 1)) if (a.value.overlaps(b.value)) wrong += "$where: ${a.key} ${a.value} over ${b.key} ${b.value}"
        }
        // The space left for the craft, between the side panels, the toolbar and the launch controls.
        val top = parts.filter { it.key in listOf("build-tools", "build-held") || it.key == "build-stats" && it.value.height < screen.height * 0.25f }.maxOf { it.value.bottom }
        val bottom = parts.filter { it.key in listOf("build-from", "build-launch") }.minOf { it.value.top }
        val left = parts.firstOrNull { it.key == "build-left" }?.value?.right ?: 0f
        val right = parts.firstOrNull { it.key == "build-stats" && it.value.height >= screen.height * 0.25f }?.value?.left ?: screen.width.toFloat()
        println("BUILDER $where: craft has ${(right - left).toInt()} x ${(bottom - top).toInt()} of ${screen.width} x ${screen.height}")
        if (!where.startsWith("tiny") && !where.startsWith("even") && !where.contains("large") && !where.endsWith("holding") && (bottom - top < screen.height * 0.4f || right - left < screen.width * 0.4f))
            wrong += "$where: craft has only ${right - left} x ${bottom - top}"
    }

    @Test fun nothingOverlapsOnAShortScreen() {
        val wrong = ArrayList<String>()
        for (shape in short) {
            val screen = Screen(shape, rocket)
            try {
                check("$shape parts open", screen, wrong)
                screen.press("Edit stages")
                check("$shape stages open", screen, wrong)
                screen.press("Back to parts")
                screen.press("Δv")
                assertFalse("$shape: the drawer makes room for the stats", screen.settings.builderPartsOpen)
                check("$shape stats open", screen, wrong)
                screen.press("Show the parts")
                assertFalse("$shape: and the stats for the drawer", screen.settings.builderStatsOpenTight)
                screen.press("Put the parts away")
                check("$shape parts away", screen, wrong)
                screen.session.selectPart("tank-cask2")
                screen.press("Show the parts")
                check("$shape holding", screen, wrong)
            } finally { screen.close() }
        }
        assertTrue(wrong.joinToString("\n"), wrong.isEmpty())
    }

    /** The bigger screens open as they always have. */
    @Test fun wideAndUprightScreensKeepTheirPlaces() {
        for (shape in listOf("phone", "desktop")) {
            val screen = Screen(shape, rocket)
            try {
                val parts = screen.parts(); val density = shapes.getValue(shape).third
                assertEquals(shape, screen.width / 2f, parts.getValue("build-tools").center.x, density + 1f)
                assertEquals(shape, screen.width / 2f, parts.getValue("build-launch").center.x, density + 1f)
                assertEquals(shape, 230f * density, parts.getValue("build-stats").width, 2f)
                assertEquals(shape, 8f * density, parts.getValue("build-left").top, 2f)
                assertEquals(0f, screen.session.bottomInset, 0f)
            } finally { screen.close() }
        }
        val upright = Screen("upright", rocket)
        try {
            assertEquals(112f * 2.625f, upright.parts().getValue("build-left").top, 2f)
            assertEquals(0f, upright.session.topInset, 0f)
        } finally { upright.close() }
    }

    /** Going round with a controller, which steps like Tab, lands on everything that can be pressed and nothing that's put away. */
    @Test fun aControllerReachesEverything() {
        for (shape in listOf("square", "small")) for (open in listOf(true, false)) {
            val screen = Screen(shape, rocket)
            try {
                // A tab with a few parts, so the list doesn't scroll on for ever.
                screen.settings.builderTabVertical = "AIR"
                if (!open) screen.press("Put the parts away")
                screen.settle()
                val wanted = screen.buttons().keys
                val seen = LinkedHashSet<String>()
                repeat(90) { screen.key(Key.Tab); screen.focused()?.let { seen += it } }
                val missed = wanted - seen
                assertTrue("$shape open=$open missed $missed, got $seen", missed.isEmpty())
                if (!open) assertFalse("$shape: went into the drawer that's away, $seen", "Put the parts away" in seen)
            } finally { screen.close() }
        }
    }

    @Test fun pictures() {
        assumeTrue(System.getenv("LOOKS_PICTURES") == "1")
        TestGl.current()
        for (shape in listOf("square", "phone", "small", "upright")) for ((craft, design) in listOf("rocket" to rocket, "plane" to StockCraft.sparrow(catalog))) {
            for (state in listOf("open", "closed", "stats", "stages", "tutorial", "selected")) {
                if (state in listOf("stages", "tutorial", "selected") && (craft == "plane" || shape != "square")) continue
                val line = if (state == "tutorial") TutorialLine("Tap LAUNCH when it looks right", 6, 7, false, false) else null
                val screen = Screen(shape, design, line)
                try {
                    when (state) {
                        "closed" -> screen.press("Put the parts away")
                        "stats" -> if (screen.buttons().keys.any { it.startsWith("Δv") }) screen.press("Δv")
                        "stages" -> screen.press("Edit stages")
                    }
                    var drawn = gl(screen)
                    if (state == "selected") {
                        val room = screen.parts()
                        val x = (room.getValue("build-left").right + screen.width) / 2f
                        for (y in 45..60 step 3) if (screen.session.selection == null) screen.session.tap(x, screen.height * y / 100f, screen.width.toFloat(), screen.height.toFloat())
                        assertNotNull("tapped nothing", screen.session.selection)
                        drawn = gl(screen)
                    }
                    screen.behind = drawn.toComposeImageBitmap()
                    File(out, "looks-builder-layout-$shape-$craft-$state.png").writeBytes(screen.png())
                } finally { screen.close() }
            }
        }
    }

    /** The craft behind the controls, once the view has eased to where the open panels leave it. */
    private fun gl(screen: Screen): BufferedImage {
        val w = screen.width; val h = screen.height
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
        com.rm.apogee.render.gl.GLES30.screenFramebuffer = fbo
        val renderer = GlRenderer({ QualityTier.LOW }, screen.bus)
        renderer.shadowChoice = com.rm.apogee.render.ShadowQuality.OFF
        try {
            renderer.onSurfaceCreated(); renderer.onSurfaceChanged(w, h)
            repeat(60) { publish.invoke(screen.session) }
            repeat(3) { publish.invoke(screen.session); GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, fbo); renderer.onDrawFrame() }
            val data = BufferUtils.createByteBuffer(w * h * 4)
            glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, data)
            val image = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
            for (y in 0 until h) for (x in 0 until w) {
                val i = ((h - 1 - y) * w + x) * 4
                image.setRGB(x, y, ((data.get(i).toInt() and 255) shl 16) or ((data.get(i + 1).toInt() and 255) shl 8) or (data.get(i + 2).toInt() and 255))
            }
            return image
        } finally {
            renderer.release()
            com.rm.apogee.render.gl.GLES30.screenFramebuffer = 0
            GL30C.glBindFramebuffer(GL30C.GL_FRAMEBUFFER, 0)
            GL30C.glDeleteFramebuffers(fbo)
            for (b in buffers) GL30C.glDeleteRenderbuffers(b)
        }
    }
}
