package com.rm.apogee.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.unit.Density
import com.rm.apogee.core.world.PlannedBurn
import com.rm.apogee.game.FlightTelemetry
import com.rm.apogee.game.GameSession
import com.rm.apogee.game.HudState
import com.rm.apogee.game.StageCard
import com.rm.apogee.game.tutorial.Control
import com.rm.apogee.game.tutorial.TutorialLine
import com.rm.apogee.input.FlightKeys
import com.rm.apogee.input.PadBindings
import com.rm.apogee.input.PadLayer
import com.rm.apogee.ui.screens.FlightScreen
import com.rm.apogee.ui.theme.ApogeeTheme
import org.jetbrains.skia.EncodedImageFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** Where the flight controls go on screens of every shape, and a tutorial lighting one up, with pictures to build/first-flight-review. */
@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class HudLayoutTest {
    private val out = File("../build/first-flight-review").apply { mkdirs() }

    /** Width, height and density. The first is a Retroid Pocket Mini V2. */
    private val shapes = mapOf(
        "square" to Triple(1240, 1080, 2.625f), "phone" to Triple(2400, 1080, 2.625f), "small" to Triple(1280, 720, 2f),
        "tiny" to Triple(1136, 640, 2f), "upright" to Triple(1080, 2400, 2.625f), "narrow" to Triple(720, 1280, 2f),
        "tablet" to Triple(1920, 1200, 1.5f), "desktop" to Triple(1920, 1080, 1.25f), "even" to Triple(1080, 1080, 2.625f),
        "square-large" to Triple(1240, 1080, 2.625f), "phone-large" to Triple(2400, 1080, 2.625f),
        "slim" to Triple(720, 1600, 2f),
    )

    /** In orbit with a target, the widest the strip gets. */
    private val orbit = FlightTelemetry(
        altitude = 900_000.0, heightAboveGround = 900_000.0, surfaceSpeed = 2_000.0, orbitalSpeed = 2_280.0, apoapsisAltitude = 999_990.0,
        periapsisAltitude = 888_880.0, timeToApoapsis = 86_399.0, throttle = 0.0, stage = 1, inOrbit = true, craftName = "Long Reach Explorer",
        dynamicPressure = 0.0, rotation = FlightTelemetry.EMPTY.rotation, up = FlightTelemetry.EMPTY.up, prograde = null,
        targetName = "Luna", targetDistance = 777_770.0,
    )

    private fun flying(busy: Int = 0) = HudState().apply {
        connecting = false
        surfaceReady = true
        ownedCraft = 1
        crewSeats = 1
        warpAllowed = true
        stages = listOf(
            StageCard(0, true, "3 engines · separation", emptyList(), 0.6f, 1_200.0, 60.0),
            StageCard(1, false, "2 engines · separation", emptyList(), 1f, 900.0, 60.0),
            StageCard(2, false, "chute", emptyList(), null, null, null),
        )
        if (busy >= 1) { hasRcs = true; rcsArmed = true; hasWheels = true; hasFlaps = true }
        if (busy >= 2) { hasFoldouts = true; hasDrill = true; hasConverter = true; groupsUsed = listOf(1, 2, 3) }
        // Every switch there is.
        if (busy >= 3) power = lit.copy(gearFolds = true, ballast = 0.5f, hasKeeper = true, hooked = true)
    }

    /** Powered, with lamps and nothing else to switch. */
    private val lit = HudState.PowerReadout(
        charge = 1f, capacity = 1f, net = 0f, powered = true, needsSignal = false, signal = com.rm.apogee.core.world.Signal.entries.first(),
        relays = 0, controllable = true, deployed = false, lamps = true,
    )

    private fun scene(shape: String, hud: HudState, leftHand: Boolean = false, pad: Boolean = false, touched: () -> Unit = {}, holes: List<Rect> = emptyList(), hint: (Control) -> String? = { null }): ImageComposeScene {
        val (w, h, density) = shapes.getValue(shape)
        return ImageComposeScene(w, h, Density(density, if (shape.endsWith("large")) 1.3f else 1f)) {
            androidx.compose.runtime.CompositionLocalProvider(com.rm.apogee.ui.LocalCutouts provides holes) { ApogeeTheme {
                Box(Modifier.fillMaxSize().background(Color(0xFF35506B))) {
                    FlightScreen(
                        hud = hud, controlOpacity = 1f, showDebugOverlay = false, leftHandMode = leftHand, hideTouchStick = pad,
                        onThrottleChange = { touched() }, onAttitude = { _, _ -> touched() }, onRoll = { touched() }, onStage = touched, onToggleSas = touched,
                        onToggleBrakes = touched, onToggleRcs = touched, onToggleMap = {}, onJoin = {}, onExit = {}, onCycleFrame = touched, onSteering = { touched() }, controlHint = hint,
                    )
                }
            } }
        }
    }

    private fun nodes(scene: ImageComposeScene): List<SemanticsNode> {
        val all = ArrayList<SemanticsNode>()
        fun walk(n: SemanticsNode) { if (n.layoutInfo.isPlaced) { all.add(n); n.children.forEach(::walk) } }
        scene.semanticsOwners.forEach { walk(it.unmergedRootSemanticsNode) }
        return all
    }

    private fun tagged(scene: ImageComposeScene, start: String): List<Pair<String, Rect>> = nodes(scene).mapNotNull { n ->
        n.config.getOrNull(SemanticsProperties.TestTag)?.takeIf { it.startsWith(start) }
            ?.let { it to Rect(n.positionInRoot, androidx.compose.ui.geometry.Size(n.size.width.toFloat(), n.size.height.toFloat())) }
    }

    private fun save(scene: ImageComposeScene, name: String) {
        scene.render()
        scene.render(200_000_000L)
        File(out, "first-flight-$name.png").writeBytes(scene.render(500_000_000L).encodeToData(EncodedImageFormat.PNG)!!.bytes)
    }

    @Test fun nothingOverlapsInAnyShape() {
        val wrong = ArrayList<String>()
        for (shape in shapes.keys) for (busy in 0..3) for (leftHand in listOf(false, true)) for (pad in listOf(false, true)) for (high in listOf(false, true)) {
            val name = "$shape${if (high) " orbit" else ""} busy=$busy${if (leftHand) " left" else ""}${if (pad) " pad" else ""}"
            val scene = scene(shape, flying(busy).apply {
                if (high) { telemetry = orbit; tutorial = TutorialLine("Hold the SAS button and pick Retrograde", 3, 9, false, false, Control.SAS) }
            }, leftHand, pad)
            scene.render(); scene.render(200_000_000L)
            val (w, h) = shapes.getValue(shape)
            val screen = Rect(0f, 0f, w.toFloat(), h.toFloat())
            val at = tagged(scene, "hud-") + tagged(scene, "top-")
            assertEquals(name, 8, at.count { it.first != "top-prompt" })
            val parts = tagged(scene, "part-")
            // Seventeen switches don't fit a tiny or a square screen left-handed, or near square with large text.
            if (busy == 3 && (shape == "square-large" || leftHand && shape in listOf("even", "tiny"))) { scene.close(); continue }
            for ((i, a) in at.withIndex()) {
                if (a.second.intersect(screen) != a.second) wrong += "$name: ${a.first} off the screen ${a.second}"
                for (b in at.drop(i + 1)) if (a.first != "top-prompt" && b.first != "top-prompt" && a.second.overlaps(b.second)) wrong += "$name: ${a.first} ${a.second} over ${b.first} ${b.second}"
            }
            // A tall stack of switches, large text or a tiny screen puts a prompt over the controls while it shows.
            val prompt = at.first { it.first == "top-prompt" }.second
            val clear = if (busy >= 2 || shape.endsWith("large") || shape == "tiny") at.filter { it.first.startsWith("top-") } else at.filter { it.first != "hud-left" && it.first != "hud-right" } + parts + tagged(scene, if (leftHand) "hud-left" else "hud-right")
            for (b in clear) if (b.first != "top-prompt" && prompt.width > 0f && prompt.overlaps(b.second)) wrong += "$name: prompt $prompt over ${b.first} ${b.second}"
            if (!leftHand || high && busy >= 2) save(scene, "layout-$shape-$busy${if (high) "-orbit" else ""}${if (pad) "-pad" else ""}${if (leftHand) "-left" else ""}")
            scene.close()
        }
        assertTrue(wrong.joinToString("\n"), wrong.isEmpty())
    }

    /** A shared career with warp, and [chips] besides the crew's: heat, damage, load, a base, and a long goal. */
    private fun crowded(busy: Int, chips: Int, multiplayer: Boolean = true) = flying(busy).apply {
        career = com.rm.apogee.core.career.CareerState("me")
        this.multiplayer = multiplayer
        telemetry = FlightTelemetry(
            altitude = 900_000.0, heightAboveGround = 900_000.0, surfaceSpeed = 2_000.0, orbitalSpeed = 2_280.0, apoapsisAltitude = 999_990.0,
            periapsisAltitude = 888_880.0, timeToApoapsis = 86_399.0, throttle = 0.0, stage = 1, inOrbit = true, craftName = "Long Reach Explorer",
            dynamicPressure = 0.0, rotation = FlightTelemetry.EMPTY.rotation, up = FlightTelemetry.EMPTY.up, prograde = null,
            targetName = "Dock Probe", targetIsCraft = true, targetDistance = 4_440.0, closingSpeed = -1_234.5,
            heat = if (chips >= 2) 0.8 else 0.0, damaged = if (chips >= 3) 12 else 0, lost = if (chips >= 3) 3 else 0, structure = if (chips >= 4) 0.93 else 0.0,
        )
        if (chips >= 5) nearBase = com.rm.apogee.core.world.ServerMessage.BaseStatus(1L, "Tranquillity Base", true, 1f, 1f, 0f, 0f, 0f, 0f, 0f, 0, 10f)
        if (chips >= 1) goal = com.rm.apogee.core.career.Feat.entries.maxBy { it.title.length }
    }

    private fun described(scene: ImageComposeScene, what: String): Rect? = nodes(scene).firstOrNull { n ->
        n.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty().any { it.startsWith(what) }
    }?.let { n -> generateSequence(n) { it.parent }.firstOrNull { androidx.compose.ui.semantics.SemanticsActions.OnClick in it.config } ?: n }
        ?.let { Rect(it.positionInRoot, androidx.compose.ui.geometry.Size(it.size.width.toFloat(), it.size.height.toFloat())) }

    /** A row of chips and every top button, on every shape: nothing over anything, and each chip still readable. */
    @Test fun manyChipsAndButtonsKeepApart() {
        val wrong = ArrayList<String>()
        for (shape in shapes.keys) for (busy in 0..3) for (chips in 1..5) for (leftHand in listOf(false, true)) for (tutored in listOf(false, true)) {
            // Where the rest can't all fit, the top and the switches still keep apart.
            val full = busy == 3 || shape.endsWith("large") || shape == "tiny" || leftHand && busy == 2 && shape == "even"
            val name = "$shape busy=$busy chips=$chips${if (leftHand) " left" else ""}${if (tutored) " tutorial" else ""}"
            val (w, h, density) = shapes.getValue(shape)
            val scene = scene(shape, crowded(busy, chips).apply {
                if (tutored) tutorial = TutorialLine("Hold the SAS button and pick Retrograde", 3, 9, false, false, null)
            }, leftHand)
            scene.render(); scene.render(100_000_000L); scene.render(200_000_000L)
            val screen = Rect(0f, 0f, w.toFloat(), h.toFloat())
            val at = tagged(scene, "hud-") + tagged(scene, "top-").filter { it.first != "top-prompt" && it.first != "top-buttons" } +
                tagged(scene, "part-") + BUTTONS.map { it to (described(scene, it) ?: error("$name: no $it")) }
            // A low screen's second row of chips can touch the roll buttons.
            val slack = if (shape == "small" && chips == 5) 5f * density else 0f
            for ((i, a) in at.withIndex()) {
                if (a.second.intersect(screen) != a.second) wrong += "$name: ${a.first} off the screen ${a.second}"
                for (b in at.drop(i + 1)) {
                    // The rail and the throttle are in one of the corners.
                    if (a.first in CORNERS && b.first.startsWith("part-")) continue
                    if (full && (loose(a.first) || loose(b.first))) continue
                    val shared = a.second.intersect(b.second)
                    if (a.second.overlaps(b.second) && shared.height > slack) wrong += "$name: ${a.first} ${a.second} over ${b.first} ${b.second}"
                }
            }
            for (chip in chipBoxes(scene)) if (chip.width < 28f * density || chip.height < 20f * density) wrong += "$name: a chip of $chip"
            val prompt = tagged(scene, "top-prompt").single().second
            if (tutored) for (b in at) if ((b.first.startsWith("top-") || b.first in BUTTONS) && prompt.overlaps(b.second)) wrong += "$name: prompt $prompt over ${b.first} ${b.second}"
            if (!tutored && chips >= 4 && busy == 2) save(scene, "crowded-$shape-$chips${if (leftHand) "-left" else ""}")
            scene.close()
        }
        assertTrue(wrong.joinToString("\n"), wrong.isEmpty())
    }

    /** One of the bottom pieces, but not the switches. */
    private fun loose(what: String) = what.startsWith("hud-") || what == "part-throttle"

    private fun chipBoxes(scene: ImageComposeScene): List<Rect> {
        val chips = nodes(scene).first { it.config.getOrNull(SemanticsProperties.TestTag) == "top-chips" }
        val out = ArrayList<Rect>()
        fun walk(n: SemanticsNode) {
            if (androidx.compose.ui.semantics.SemanticsActions.OnClick in n.config) out += n.boundsInRoot
            n.children.forEach(::walk)
        }
        walk(chips)
        return out
    }

    /** Upright with a camera hole anywhere along the top, every button can be tapped. */
    @Test fun aHoleLeavesEveryButtonInReach() {
        val wrong = ArrayList<String>()
        for (shape in listOf("slim", "narrow", "upright")) {
            val (w, _, density) = shapes.getValue(shape)
            for (middle in listOf(null) + (1..9).map { it / 10f }) {
                val hole = middle?.let { Rect(w * it - 18f * density, 0f, w * it + 18f * density, 40f * density) }
                val name = "$shape hole=$middle"
                val hud = crowded(1, 1)
                val scene = scene(shape, hud, holes = listOfNotNull(hole))
                scene.render(); scene.render(100_000_000L); scene.render(200_000_000L)
                val at = BUTTONS.map { it to described(scene, it)!! } + tagged(scene, "top-strip") + tagged(scene, "top-chips")
                for ((i, a) in at.withIndex()) {
                    if (a.second.left < 0f || a.second.right > w) wrong += "$name: ${a.first} off the screen ${a.second}"
                    if (hole != null && a.second.overlaps(hole)) wrong += "$name: ${a.first} ${a.second} under the hole $hole"
                    for (b in at.drop(i + 1)) if (a.second.overlaps(b.second)) wrong += "$name: ${a.first} ${a.second} over ${b.first} ${b.second}"
                }
                val p = at.first { it.first == "Program" }.second.center
                scene.sendPointerEvent(androidx.compose.ui.input.pointer.PointerEventType.Press, p, timeMillis = 300, type = androidx.compose.ui.input.pointer.PointerType.Touch)
                scene.sendPointerEvent(androidx.compose.ui.input.pointer.PointerEventType.Release, p, timeMillis = 340, type = androidx.compose.ui.input.pointer.PointerType.Touch)
                if (!hud.programOpen || hud.chatOpen) wrong += "$name: a tap on Program doesn't open it"
                if (middle == null || middle == 0.5f) { hud.programOpen = false; save(scene, "hole-$shape-${middle ?: "none"}") }
                scene.close()
            }
        }
        assertTrue(wrong.joinToString("\n"), wrong.isEmpty())
    }

    /** A planned burn with long numbers, and one with the usual ones. */
    private fun burn(long: Boolean) = GameSession.BurnReadout(
        startsIn = if (long) 86_300.0 else 430.0, burn = PlannedBurn(500.0, prograde = if (long) -1_850.0 else 850.0, normal = if (long) -1_200.0 else 0.0),
        left = 850.0, duration = if (long) 132.0 else 52.0, apoapsis = if (long) 111_900_000.0 else 11_900_000.0, periapsis = if (long) -1.0 else 100_000.0,
        meets = if (long) "Long Reach Explorer" else "Luna", meetsAt = 230_000.0, auto = long,
    )

    private fun texts(scene: ImageComposeScene): List<Pair<String, Rect>> = nodes(scene).mapNotNull { n ->
        n.config.getOrNull(SemanticsProperties.Text)?.joinToString("") { it.text }
            ?.let { it to Rect(n.positionInRoot, androidx.compose.ui.geometry.Size(n.size.width.toFloat(), n.size.height.toFloat())) }
    }

    /** The burn panel on the map, under a tutorial's line: all of it on the screen, and its touches its own. */
    @Test fun theBurnPanelFitsUnderATutorialsLine() {
        val wrong = ArrayList<String>()
        for (shape in shapes.keys) for (long in listOf(false, true)) for (pad in listOf(false, true)) for (survey in listOf(false, true)) {
            val name = "$shape${if (long) " long" else ""}${if (pad) " pad" else ""}${if (survey) " survey" else ""}"
            val (w, h, density) = shapes.getValue(shape)
            var under = 0
            val hud = flying(1).apply {
                telemetry = orbit; mapMode = true; burn = burn(long); surveyedHere = survey
                tutorial = TutorialLine("Close the map, hold SAS and pick Retrograde", 4, 16, false, false, null)
            }
            val scene = scene(shape, hud, pad = pad, touched = { under++ })
            scene.render(); scene.render(200_000_000L)
            if (!survey && !pad) save(scene, "burn-$shape${if (long) "-long" else ""}")
            val screen = Rect(0f, 0f, w.toFloat(), h.toFloat())
            val at = texts(scene)
            val line = at.first { it.first.startsWith("Close the map") }.second
            fun said(start: String) = at.filter { it.first.startsWith(start) }
            val buttons = listOf("DELETE", "WARP TO", "AUTO").map { said(it).single() }
            val rows = listOf("PRO", "NRM", "RAD", "TIME", "−60s", "+60s", "AP ").map { said(it).last() } + at.last { (if (long) "Long Reach Explorer" else "Luna") in it.first && "230 km" in it.first }
            val parts = listOf(said("BURN").single()) + buttons + rows + said("MAP")
            val scrolls = nodes(scene).any { n -> n.config.getOrNull(SemanticsProperties.VerticalScrollAxisRange)?.let { it.maxValue() > 0f } == true }
            for ((text, box) in parts) {
                // Squeezed to nothing counts as gone.
                val seen = box.intersect(screen) == box && box.height > 12f * density && box.width > 8f * density
                if (box.top < line.bottom && !(scrolls && rows.any { it.second === box })) wrong += "$name: $text $box over the step $line"
                if (!seen && !(scrolls && rows.any { it.second === box })) wrong += "$name: $text $box off the screen"
            }
            // Only with large text or on a tiny screen is there too much for it.
            if (scrolls && !shape.endsWith("large") && shape != "tiny") wrong += "$name: scrolls"
            for ((i, a) in buttons.withIndex()) for (b in rows + buttons.drop(i + 1)) if (!scrolls && a.second.overlaps(b.second)) wrong += "$name: ${a.first} over ${b.first}"
            // A tap in any gap of it goes no further.
            val all = parts.filter { it.first != "MAP" }.map { it.second }
            val panel = Rect(all.minOf { it.left }, all.minOf { it.top }, all.maxOf { it.right }, minOf(h - 1f, all.maxOf { it.bottom }))
            // Below its first line, which folds it.
            var y = said("T−").single().second.bottom + 4f
            var time = 1_000L
            while (y < panel.bottom) {
                var x = panel.left + 2f
                while (x < panel.right) {
                    val p = androidx.compose.ui.geometry.Offset(x, y)
                    scene.sendPointerEvent(androidx.compose.ui.input.pointer.PointerEventType.Press, p, timeMillis = time, type = androidx.compose.ui.input.pointer.PointerType.Touch)
                    scene.sendPointerEvent(androidx.compose.ui.input.pointer.PointerEventType.Release, p, timeMillis = time + 40, type = androidx.compose.ui.input.pointer.PointerType.Touch)
                    time += 1_000L
                    x += 9f * density
                }
                y += 9f * density
            }
            if (under > 0) wrong += "$name: $under touches went through"
            scene.close()
        }
        assertTrue(wrong.joinToString("\n"), wrong.isEmpty())
    }

    /** The burn panel folded to its first line, the map's layers show under it. */
    @Test fun theMapsLayersShowUnderAFoldedBurn() {
        for (shape in shapes.keys) {
            val scene = scene(shape, flying(1).apply {
                telemetry = orbit; mapMode = true; burn = burn(false); surveyedHere = true
                tutorial = TutorialLine("Close the map, hold SAS and pick Retrograde", 4, 16, false, false, null)
            })
            scene.render(); scene.render(200_000_000L)
            val p = texts(scene).single { it.first == "BURN" }.second.center
            scene.sendPointerEvent(androidx.compose.ui.input.pointer.PointerEventType.Press, p, timeMillis = 300, type = androidx.compose.ui.input.pointer.PointerType.Touch)
            scene.render(300_000_000L)
            scene.sendPointerEvent(androidx.compose.ui.input.pointer.PointerEventType.Release, p, timeMillis = 340, type = androidx.compose.ui.input.pointer.PointerType.Touch)
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
            scene.render(500_000_000L); scene.render(700_000_000L)
            val (w, h) = shapes.getValue(shape)
            val at = texts(scene)
            assertTrue("$shape folds", at.none { it.first == "DELETE" })
            val layers = at.single { it.first == "MAP" }.second
            assertTrue("$shape $layers", layers.bottom <= h && layers.right <= w && layers.height > 0f)
            scene.close()
        }
    }

    private fun tap(scene: ImageComposeScene, p: androidx.compose.ui.geometry.Offset, at: Long) {
        scene.sendPointerEvent(androidx.compose.ui.input.pointer.PointerEventType.Press, p, timeMillis = at, type = androidx.compose.ui.input.pointer.PointerType.Touch)
        scene.render(at * 1_000_000L)
        scene.sendPointerEvent(androidx.compose.ui.input.pointer.PointerEventType.Release, p, timeMillis = at + 40, type = androidx.compose.ui.input.pointer.PointerType.Touch)
        androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
        scene.render((at + 200) * 1_000_000L); scene.render((at + 400) * 1_000_000L)
    }

    /** The switches, by their boxes. */
    private fun switches(scene: ImageComposeScene): List<Rect> {
        fun walk(n: SemanticsNode): List<SemanticsNode> = (if (androidx.compose.ui.semantics.SemanticsActions.OnClick in n.config) listOf(n) else emptyList()) + n.children.flatMap(::walk)
        return walk(nodes(scene).first { it.config.getOrNull(SemanticsProperties.TestTag) == "part-rail" })
            .map { Rect(it.positionInRoot, androidx.compose.ui.geometry.Size(it.size.width.toFloat(), it.size.height.toFloat())) }
    }

    /** The longest step with a burn or a landing up. */
    private val longStep = TutorialLine("Close the map, hold SAS and pick Retrograde", 16, 16, false, false, null)

    /**
     * Nearly square, a planned burn or a landing in flight keeps off the craft and every control,
     * with a tutorial's line over it too, for either hand. Every switch there is takes a tap.
     */
    @Test fun flightChipsKeepOffTheCraftWhenNearlySquare() {
        val wrong = ArrayList<String>()
        for (busy in 0..3) for (landing in listOf(false, true)) for (pad in listOf(false, true)) for (long in listOf(false, true)) for (leftHand in listOf(false, true)) for (tutored in listOf(false, true)) {
            // No tutorial's craft has every switch.
            if (busy == 3 && tutored) continue
            val name = "busy=$busy${if (landing) " landing" else ""}${if (pad) " pad" else ""}${if (long) " long" else ""}${if (leftHand) " left" else ""}${if (tutored) " tutorial" else ""}"
            var taps = 0
            val scene = scene("square", flying(busy).apply {
                if (tutored) tutorial = longStep
                telemetry = orbit
                if (landing) this.landing = GameSession.LandingReadout(impactIn = if (long) 599.0 else 42.0, impactSpeed = 2_110.0, brakeIn = 12.0, canAuto = true, auto = long)
                else burn = burn(long)
            }, leftHand, pad, touched = { taps++ })
            scene.render(); scene.render(200_000_000L); scene.render(300_000_000L)
            val (w, h, density) = shapes.getValue("square")
            // The burn or landing, by its words, and the step's line over it.
            val slot = tagged(scene, "top-prompt").single().second
            val words = texts(scene).filter { it.second.intersect(slot) == it.second }
            val chip = words.map { it.second }.filter { it != words.firstOrNull { w -> tutored && w.first == longStep.text }?.second && !(tutored && it.top < slot.top + 24f * density) }
                .reduce { a, b -> Rect(minOf(a.left, b.left), minOf(a.top, b.top), maxOf(a.right, b.right), maxOf(a.bottom, b.bottom)) }
                .let { Rect(it.left - 10f * density, it.top - 4f * density, it.right + 10f * density, it.bottom + 4f * density) }
            val prompts = listOf(chip) + if (tutored) listOf(Rect(slot.left, slot.top, slot.right, slot.top + 26f * density)) else emptyList()
            val craft = Rect(w / 2f - 20f * density, h / 2f - 20f * density, w / 2f + 20f * density, h / 2f + 20f * density)
            for (prompt in prompts) if (prompt.overlaps(craft)) wrong += "$name: $prompt over the craft"
            for (prompt in prompts) for ((what, box) in tagged(scene, "hud-") + tagged(scene, "top-") + tagged(scene, "part-"))
                if (what != "top-prompt" && what != "hud-left" && what != "hud-right" && prompt.overlaps(box)) wrong += "$name: $prompt over $what $box"
            for (button in if (landing) listOf("AUTO LAND") else listOf("WARP TO", "AUTO"))
                if (texts(scene).none { it.first.startsWith(button) && it.second.width > 30f * density }) wrong += "$name: no $button"
            if (tutored) texts(scene).single { it.first == longStep.text }.second.let { if (it.height > 26f * density) wrong += "$name: the step wraps, $it" }
            if (busy > 0) {
                val rail = switches(scene)
                if (rail.size != listOf(0, 4, 10, 17)[busy]) wrong += "$name: ${rail.size} switches"
                val corner = tagged(scene, if (leftHand) "hud-left" else "hud-right").single().second
                for ((i, s) in rail.withIndex()) {
                    if (s.intersect(Rect(0f, 0f, w.toFloat(), h.toFloat())) != s || s.height < 36f * density || s.width < 43f * density) wrong += "$name: switch $i $s"
                    if (prompts.any(s::overlaps) || s.overlaps(corner)) wrong += "$name: switch $i $s covered"
                }
                // The top one, which works the brakes or reverse.
                if (busy == 1) for (what in listOf("BRK", "RCS")) {
                    val before = taps
                    tap(scene, described(scene, what)!!.center, 1_000L + 1_000L * taps)
                    if (taps != before + 1) wrong += "$name: a tap on $what is lost"
                }
            }
            if (busy >= 1 && !long) save(scene, "square-$busy-${if (landing) "landing" else "burn"}${if (pad) "-pad" else ""}${if (long) "-long" else ""}${if (leftHand) "-left" else ""}${if (tutored) "-tutorial" else ""}")
            scene.close()
        }
        assertTrue(wrong.joinToString("\n"), wrong.isEmpty())
    }

    /** Nearly square, the open burn panel takes the bottom of the map from the controls, and folding it gives them back. */
    @Test fun theBurnPanelTakesTheBottomWhenNearlySquare() {
        for (shape in listOf("square", "even", "square-large")) for (pad in listOf(false, true)) for (leftHand in listOf(false, true)) {
            val scene = scene(shape, flying(1).apply { telemetry = orbit; mapMode = true; burn = burn(false); power = lit }, leftHand, pad)
            scene.render(); scene.render(200_000_000L)
            if (!pad) save(scene, "$shape-map-burn${if (leftHand) "-left" else ""}")
            val h = shapes.getValue(shape).second
            assertTrue("$shape: controls under the panel", tagged(scene, "hud-").none { it.first in listOf("hud-left", "hud-right", "hud-navball", "hud-stage") } && described(scene, "LIGHTS") == null)
            val first = texts(scene).single { it.first == "BURN" }.second
            if (shape == "square") assertTrue("$shape: the panel starts at ${first.top}", first.top > h * 0.52f)
            tap(scene, first.center, 700)
            assertTrue("$shape folds", texts(scene).none { it.first == "DELETE" })
            assertTrue("$shape: the controls come back", tagged(scene, "hud-").any { it.first == "hud-left" } && described(scene, "LIGHTS") != null)
            assertTrue("$shape: the first line goes back up", texts(scene).single { it.first == "BURN" }.second.top < h * 0.5f)
            if (!pad) save(scene, "$shape-map-folded${if (leftHand) "-left" else ""}")
            val rail = tagged(scene, "part-rail").single().second
            if (shape == "square") assertTrue("the folded line is over the switches", !tagged(scene, "top-prompt").single().second.overlaps(rail))
            tap(scene, texts(scene).single { it.first == "BURN" }.second.center, 1_700)
            assertTrue("$shape opens", texts(scene).any { it.first == "DELETE" })
            scene.close()
        }
        // Wider screens keep their controls.
        val wide = scene("phone", flying(1).apply { telemetry = orbit; mapMode = true; burn = burn(false) })
        wide.render(); wide.render(200_000_000L)
        assertTrue(tagged(wide, "hud-").any { it.first == "hud-left" })
        wide.close()
    }

    private fun settle(scene: ImageComposeScene, from: Long) {
        for (k in 0..3) { androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications(); scene.render((from + k * 100) * 1_000_000L) }
    }

    /** With no chips, or a wide row of them, the burn and a step's line still miss the throttle, for either hand. */
    @Test fun aBurnMissesTheThrottleWhateverTheChips() {
        val wrong = ArrayList<String>()
        for (chips in listOf(-1, 0, 2, 3, 4)) for (leftHand in listOf(false, true)) for (tutored in listOf(false, true)) for (busy in listOf(1, 2)) {
            val hud = (if (chips < 0) flying(busy).apply { crewSeats = 0; telemetry = orbit } else crowded(busy, chips, multiplayer = false).apply { goal = null }).apply {
                burn = burn(true); if (tutored) tutorial = longStep
            }
            val scene = scene("square", hud, leftHand)
            settle(scene, 0)
            val name = "chips=$chips busy=$busy${if (leftHand) " left" else ""}${if (tutored) " tutorial" else ""}"
            save(scene, "square-chips$chips-$busy${if (leftHand) "-left" else ""}${if (tutored) "-tutorial" else ""}")
            val slot = tagged(scene, "top-prompt").single().second
            val strip = tagged(scene, "top-strip").single().second
            // Too many chips for it to go beside, it's under them as on other screens.
            if (slot.top > strip.bottom + 12f * 2.625f) { println("$name: under the chips"); scene.close(); continue }
            val chip = texts(scene).filter { it.first.startsWith("BURN IN") || it.first.startsWith("850 m/s") || it.first.startsWith("AUTO") || it.first == "WARP TO" }.map { it.second }
            val throttle = tagged(scene, "part-throttle").single().second
            for (b in chip) for ((what, box) in switches(scene).map { "a switch" to it } + ("the throttle" to throttle)) if (b.overlaps(box)) wrong += "$name: $b over $what $box"
            if (tutored) texts(scene).single { it.first == longStep.text }.second.let { if (it.height > 26f * 2.625f) wrong += "$name: the step wraps, $it" }
            scene.close()
        }
        assertTrue(wrong.joinToString("\n"), wrong.isEmpty())
    }

    /** A landing too far off to show leaves the prompts where they were. */
    @Test fun aFarLandingLeavesTheSwitchesAlone() {
        val rails = listOf(null, 601.0, 42.0).map { due ->
            val scene = scene("square", flying(2).apply { telemetry = orbit; landing = due?.let { GameSession.LandingReadout(it, 2_110.0, 12.0, false) } })
            settle(scene, 0)
            tagged(scene, "part-rail").single().second.also { scene.close() }
        }
        assertEquals(rails[0], rails[1])
        assertTrue("${rails[2]}", rails[2].top > rails[0].top)
    }

    /** With the burn panel over the flight controls, a step about one of them lights up MAP, unless a button or key is named for it. */
    @Test fun aStepUnderTheBurnPanelLightsUpTheMap() {
        val line = TutorialLine("Full throttle when it says Burn now", 7, 16, false, false, Control.THROTTLE)
        for (hint in listOf(null, "RT")) {
            val hud = flying(1).apply { telemetry = orbit; mapMode = true; burn = burn(false).copy(startsIn = -1.0); tutorial = line }
            val scene = scene("square", hud, hint = { hint })
            settle(scene, 0)
            assertEquals("MAP lit, hint $hint", hint == null, amber(scene, ringed(scene, "Map view"), 2.625f, 500_000_000L))
            if (hint == null) save(scene, "square-map-step")
            hud.mapMode = false
            settle(scene, 700)
            assertTrue("the throttle lit in flight", amber(scene, ringed(scene, "part-throttle"), 2.625f, 1_200_000_000L))
            assertTrue("MAP dark in flight", !amber(scene, ringed(scene, "Map view"), 2.625f, 1_300_000_000L))
            hud.mapMode = true
            settle(scene, 1_500)
            assertTrue("the panel is as it was", texts(scene).any { it.first == "DELETE" })
            scene.close()
        }
    }

    /** The SAS list opened over the burn panel folds it, shows on the screen, and gives it back after. */
    @Test fun theSasListShowsOverTheBurnPanel() {
        for (shape in listOf("square", "even", "square-large")) for (leftHand in listOf(false, true)) {
            val hud = flying(1).apply { telemetry = orbit; mapMode = true; burn = burn(false); stagesExpanded = true }
            val scene = scene(shape, hud, leftHand)
            settle(scene, 0)
            assertTrue("$shape: no stage list behind the panel", texts(scene).none { it.first.startsWith("chute") })
            hud.sasPickerOpen = true
            settle(scene, 500)
            assertTrue("$shape folds", texts(scene).none { it.first == "DELETE" })
            val (w, h) = shapes.getValue(shape)
            val screen = Rect(0f, 0f, w.toFloat(), h.toFloat())
            val prograde = texts(scene).single { it.first.equals("prograde", ignoreCase = true) }.second
            assertTrue("$shape: the list at $prograde", prograde.width > 0f && prograde.intersect(screen) == prograde)
            save(scene, "$shape-map-sas${if (leftHand) "-left" else ""}")
            tap(scene, prograde.center, 1_000)
            assertTrue("$shape: a pick closes it", !hud.sasPickerOpen)
            assertTrue("$shape: the panel comes back", texts(scene).any { it.first == "DELETE" })
            scene.close()
        }
    }

    /** The stick, a roll button or the throttle's + held as the burn panel hides them still let go. */
    @Test fun aHeldControlLetsGoWhenHidden() {
        for (what in listOf("stick", "roll", "nudge")) {
            var stick = 0f to 0f
            var roll = 0f
            var nudges = 0
            val hud = flying(1).apply { telemetry = orbit; burn = burn(false) }
            val scene = ImageComposeScene(1240, 1080, Density(2.625f)) {
                ApogeeTheme {
                    FlightScreen(
                        hud = hud, controlOpacity = 1f, showDebugOverlay = false, leftHandMode = false,
                        onThrottleChange = { nudges++ }, onAttitude = { p, y -> stick = p to y }, onRoll = { roll = it }, onStage = {}, onToggleSas = {},
                        onToggleBrakes = {}, onToggleMap = {}, onJoin = {}, onExit = {},
                    )
                }
            }
            settle(scene, 0)
            fun send(type: androidx.compose.ui.input.pointer.PointerEventType, p: androidx.compose.ui.geometry.Offset, at: Long) {
                scene.sendPointerEvent(type, p, timeMillis = at, type = androidx.compose.ui.input.pointer.PointerType.Touch)
                settle(scene, at)
            }
            val at = when (what) {
                "stick" -> tagged(scene, "hud-right").single().second.let { androidx.compose.ui.geometry.Offset(it.center.x - 40f, it.center.y + 60f) }
                "roll" -> texts(scene).single { it.first == "↻" }.second.center
                else -> texts(scene).single { it.first == "+" }.second.center
            }
            val to = at + androidx.compose.ui.geometry.Offset(60f, -50f)
            send(androidx.compose.ui.input.pointer.PointerEventType.Press, at, 500)
            if (what == "stick") { send(androidx.compose.ui.input.pointer.PointerEventType.Move, at + androidx.compose.ui.geometry.Offset(40f, 0f), 900); send(androidx.compose.ui.input.pointer.PointerEventType.Move, to, 1_300) }
            assertTrue("$what held", when (what) { "stick" -> stick != (0f to 0f); "roll" -> roll != 0f; else -> nudges > 0 })
            hud.mapMode = true
            settle(scene, 1_700)
            assertTrue("hidden", tagged(scene, "hud-").none { it.first == "hud-right" })
            send(androidx.compose.ui.input.pointer.PointerEventType.Release, if (what == "stick") to else at, 2_200)
            assertEquals("the $what lets go of the stick", 0f, kotlin.math.abs(stick.first) + kotlin.math.abs(stick.second), 0f)
            assertEquals("the roll lets go", 0f, roll, 0f)
            val after = nudges
            for (k in 0..5) { Thread.sleep(100); settle(scene, 3_000L + k * 500) }
            assertEquals("the throttle stops", after, nudges)
            scene.close()
        }
    }

    /** Every switch's words fit on it. */
    @Test fun switchesFitTheirWords() {
        for (shape in shapes.keys) {
            val scene = scene(shape, flying(3).apply { power = power!!.copy(lights = com.rm.apogee.core.part.LightMode.ON) })
            scene.render(); scene.render(200_000_000L)
            val density = shapes.getValue(shape).third
            fun words(start: SemanticsNode): List<SemanticsNode> = listOf(start) + start.children.flatMap(::words)
            val rail = nodes(scene).first { it.config.getOrNull(SemanticsProperties.TestTag) == "part-rail" }
            val said = words(rail).filter { SemanticsProperties.Text in it.config }
            assertTrue("$shape", said.any { it.config[SemanticsProperties.Text].first().text == "LIGHTS ON" })
            for (n in said) {
                val laid = ArrayList<androidx.compose.ui.text.TextLayoutResult>()
                n.config[androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult].action!!(laid)
                val wide = laid.single().getLineRight(0) - laid.single().getLineLeft(0)
                assertTrue("$shape: ${n.config[SemanticsProperties.Text]} is $wide", wide <= 43f * density && !laid.single().hasVisualOverflow)
            }
            if (shape == "desktop") save(scene, "lights-desktop")
            scene.close()
        }
    }

    /** Each step of Rendezvous takes one line of the tutorial's box. */
    @Test fun theRendezvousStepsTakeOneLine() {
        val tutorial = com.rm.apogee.game.tutorial.Tutorials.byId("rendezvous")!!
        for (shape in listOf("square", "phone")) for ((i, step) in tutorial.steps.withIndex()) {
            val map = i in listOf(0, 1, 2, 5)
            val hud = flying(1).apply {
                telemetry = FlightTelemetry(
                    altitude = 101_000.0, heightAboveGround = 101_000.0, surfaceSpeed = 2_000.0, orbitalSpeed = 2_280.0, apoapsisAltitude = 140_000.0,
                    periapsisAltitude = 100_000.0, timeToApoapsis = 900.0, throttle = 0.0, stage = 4, inOrbit = true, craftName = "Moonshot",
                    dynamicPressure = 0.0, rotation = FlightTelemetry.EMPTY.rotation, up = FlightTelemetry.EMPTY.up, prograde = null,
                    targetName = "Dock Probe", targetIsCraft = true, targetDistance = 420.0, closingSpeed = 8.0, relativeSpeed = 8.2, sasMode = com.rm.apogee.core.world.SasMode.TARGET,
                )
                sasEnabled = true; mapMode = map
                if (i == 2) burn = burn(false).copy(burn = PlannedBurn(900.0, prograde = 25.0), left = 25.0, duration = 1.4, apoapsis = 140_000.0, meets = null, meetsAt = Double.NaN, passes = "Dock Probe", passesAt = 1_800.0)
                this.tutorial = TutorialLine(step.text, i + 1, tutorial.steps.size, false, false, null)
            }
            val scene = scene(shape, hud, pad = shape == "square")
            scene.render(); scene.render(200_000_000L)
            val line = texts(scene).single { it.first == step.text }.second
            assertTrue("$shape: ${step.text} $line", line.height < 30f * shapes.getValue(shape).third)
            if (i == 2 || shape == "square" && i in listOf(5, 8, 9)) save(scene, "rendezvous-${i + 1}-$shape")
            scene.close()
        }
    }

    /** The strip opened out and a chip's details stay on the screen. */
    @Test fun openDetailsStayOnTheScreen() {
        for (shape in shapes.keys) for (strip in listOf(true, false)) {
            val (w, h) = shapes.getValue(shape)
            val scene = scene(shape, flying(1).apply { telemetry = orbit; if (strip) stripOpen = true else statusOpen = HudState.STATUS_CREW })
            save(scene, "open-${if (strip) "strip" else "crew"}-$shape")
            val at = tagged(scene, "top-strip").single().second
            assertTrue("$shape $at", at.bottom <= h && at.left >= 0f && at.right <= w)
            scene.close()
        }
    }

    /** The strip keeps its row whatever it shows. */
    @Test fun theStripStaysInItsRow() {
        for (shape in shapes.keys) {
            val hud = flying(1)
            val scene = scene(shape, hud)
            scene.render(); scene.render(200_000_000L)
            val before = tagged(scene, "")
            hud.telemetry = orbit
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
            scene.render(300_000_000L); scene.render(400_000_000L)
            val after = tagged(scene, "").toMap()
            for ((tag, at) in before) if (tag.startsWith("hud-") || tag == "top-strip") assertEquals("$shape $tag", at.top, after.getValue(tag).top)
            scene.close()
        }
    }

    /** What a step's ring goes round, by its picture's name or its tag. */
    private fun ringed(scene: ImageComposeScene, description: String): Rect =
        nodes(scene).first { description in it.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty() || description == it.config.getOrNull(SemanticsProperties.TestTag) }.boundsInRoot

    @Test fun aStepLightsUpItsControl() {
        val keys: (Control) -> String? = { c -> c.action?.let(FlightKeys::label) }
        val buttons: (Control) -> String? = { c -> c.action?.let { PadBindings.RETROID_MINI.buttonFor(PadLayer.FLYING, it)?.label } }
        val steps = listOf(
            Triple("sas", TutorialLine("Turn on SAS to fly straight", 1, 7, false, false, Control.SAS), "Stability assist"),
            Triple("throttle", TutorialLine("Push the throttle all the way up", 2, 7, false, false, Control.THROTTLE), null),
            Triple("stage", TutorialLine("Tap Stage to light the engine", 3, 7, false, false, Control.STAGE), "hud-stage"),
            Triple("map", TutorialLine("Open the map", 7, 9, false, false, Control.MAP), "Map view"),
        )
        for (shape in listOf("square", "phone", "upright", "desktop")) for ((name, line, described) in steps) {
            val hud = flying().apply { tutorial = line }
            val pad = shape == "square"
            val scene = scene(shape, hud, pad = pad, hint = if (pad) buttons else if (shape == "desktop") keys else ({ null }))
            save(scene, "$name-$shape")
            if (described != null) {
                val lit = amber(scene, ringed(scene, described), shapes.getValue(shape).third, 800_000_000L)
                assertTrue("$name lit on $shape", lit)
                hud.tutorial = line.copy(ticked = true, point = null)
                androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
                scene.render(900_000_000L); scene.render(1_000_000_000L)
                assertTrue("$name dark once done on $shape", !amber(scene, ringed(scene, described), shapes.getValue(shape).third, 1_100_000_000L))
            }
            scene.close()
        }
        save(scene("square", flying().apply { tutorial = steps[0].second }), "sas-square-touch")
    }

    /** Whether there's a ring's amber close round [button]. */
    private fun amber(scene: ImageComposeScene, button: Rect, density: Float, at: Long): Boolean {
        val image = org.jetbrains.skia.Bitmap.makeFromImage(scene.render(at))
        val y = button.center.y.toInt()
        for (x in (button.left - 20 * density).toInt().coerceAtLeast(0)..button.left.toInt()) {
            val c = image.getColor(x, y)
            val r = c shr 16 and 255; val g = c shr 8 and 255; val b = c and 255
            if (r > 220 && g in 140..230 && b < 140) return true
        }
        return false
    }

    private companion object {
        /** The top buttons, by what they say. */
        val BUTTONS = listOf("Leave", "Map view", "Camera", "Your craft", "Real time", "Program", "Chat")
        val CORNERS = listOf("hud-left", "hud-right")
    }
}
