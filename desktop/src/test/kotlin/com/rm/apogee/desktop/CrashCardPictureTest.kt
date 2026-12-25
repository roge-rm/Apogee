package com.rm.apogee.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.InternalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.unit.Density
import com.rm.apogee.game.FlightTelemetry
import com.rm.apogee.game.HudState
import com.rm.apogee.ui.screens.FlightScreen
import com.rm.apogee.ui.screens.RewindActions
import com.rm.apogee.ui.theme.ApogeeTheme
import org.jetbrains.skia.EncodedImageFormat
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/** The crash card on small and near-square screens, to build/crash-review, and worked from a controller. */
@OptIn(ExperimentalComposeUiApi::class, InternalComposeUiApi::class)
class CrashCardPictureTest {
    private fun crashed(tutorial: Boolean = false, guest: Boolean = false) = HudState().apply {
        connecting = false
        surfaceReady = true
        telemetry = FlightTelemetry.lost("Wayfarer Heavy", "Hit the ground at 142 m/s", 23)
        crewLost = listOf("Ada Finch", "Milo Reyes", "Juno Okafor")
        ownedCraft = if (tutorial) 0 else 2
        canRestart = tutorial
        canRewind = !tutorial && !guest
        canRevert = !guest
        savePoint = "2:05 p.m."
    }

    private fun scene(width: Int, height: Int, density: Float, hud: HudState, rewind: RewindActions = RewindActions(), onExit: () -> Unit = {}) =
        ImageComposeScene(width, height, Density(density)) {
            ApogeeTheme {
                Box(Modifier.fillMaxSize().background(Color(0xFF35506B))) {
                    FlightScreen(
                        hud = hud, controlOpacity = 1f, showDebugOverlay = false, leftHandMode = false,
                        onThrottleChange = {}, onAttitude = { _, _ -> }, onRoll = {}, onStage = {}, onToggleSas = {},
                        onToggleBrakes = {}, onToggleMap = {}, onJoin = {}, onExit = onExit, rewind = rewind,
                    )
                }
            }
        }

    @Test fun pictures() {
        val out = File("../build/crash-review").apply { mkdirs() }
        for ((name, size) in mapOf("square" to Triple(1240, 1080, 2.625f), "phone" to Triple(2400, 1080, 2.625f), "upright" to Triple(1080, 2400, 2.625f), "small" to Triple(960, 600, 1.5f))) {
            for ((kind, hud) in mapOf("solo" to crashed(), "tutorial" to crashed(tutorial = true), "guest" to crashed(guest = true))) {
                val scene = scene(size.first, size.second, size.third, hud)
                scene.render()
                val image = scene.render(500_000_000L)
                File(out, "crash-$name-$kind.png").writeBytes(image.encodeToData(EncodedImageFormat.PNG)!!.bytes)
                scene.close()
            }
        }
    }

    @Test fun aControllerStartsOnTheFirstButtonAndMovesAlong() {
        val pressed = ArrayList<String>()
        val hud = crashed(tutorial = true).apply { padActive = true }
        val scene = scene(1240, 1080, 2.625f, hud, RewindActions(onRestart = { pressed += "restart" }), onExit = { pressed += "leave" })
        // MenuPad's keys: A is Enter, down is Tab.
        fun key(key: Key) {
            scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown))
            scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp))
        }
        var now = 0L
        fun settle() = repeat(20) { now += 100_000_000L; scene.render(now); Thread.sleep(50) }
        scene.render(now)
        key(Key.Enter)
        assertEquals("a press as it goes down does nothing", emptyList<String>(), pressed)
        settle()
        key(Key.Enter)
        settle()
        assertEquals(listOf("restart"), pressed)
        key(Key.Tab)
        settle()
        key(Key.Enter)
        settle()
        assertEquals(listOf("restart", "leave"), pressed)
        scene.close()
    }

    private fun flying() = crashed().apply {
        telemetry = FlightTelemetry.EMPTY
        crewLost = emptyList()
    }

    /**
     * A card that comes up after a touch in [hud]'s flight: the first press of a controller puts the
     * focus on it, then A presses its first button and nothing behind it.
     */
    private fun aControllerTakesTheCard(hud: HudState, rewind: RewindActions, onExit: () -> Unit, pressed: List<String>, onPassword: ((String) -> Unit)? = null, each: Boolean = false, cardUp: () -> Unit) {
        var behind = 0
        val act = { behind++; Unit }
        val scene = ImageComposeScene(1240, 1080, Density(2.625f)) {
            ApogeeTheme {
                FlightScreen(
                    hud = hud, controlOpacity = 1f, showDebugOverlay = false, leftHandMode = false,
                    onThrottleChange = { behind++ }, onAttitude = { _, _ -> behind++ }, onRoll = { behind++ }, onStage = { behind++ }, onToggleSas = { behind++ },
                    onToggleBrakes = { behind++ }, onToggleMap = { behind++ }, onJoin = { behind++ }, onExit = onExit, rewind = rewind,
                    onJoinWithPassword = onPassword ?: {},
                    burnActions = com.rm.apogee.ui.components.BurnActions(
                        onNudge = { _, _, _ -> act() }, onShift = { act() }, onDelete = act, onWarpTo = act, onAutoBurn = { act() },
                        onMapSelect = { act() }, onMapDismiss = act, onMapAction = { act() },
                    ),
                    crewActions = com.rm.apogee.ui.components.CrewActions(onEva = { act() }, onMove = { act() }),
                )
            }
        }
        var now = 0L
        fun settle(times: Int = 20) = repeat(times) {
            androidx.compose.runtime.snapshots.Snapshot.sendApplyNotifications()
            now += 100_000_000L; scene.render(now); Thread.sleep(50)
        }
        val target = object : com.rm.apogee.input.PadTarget {
            override fun steer(pitch: Float, yaw: Float) {}
            override fun roll(roll: Float) {}
            override fun look(yaw: Double, pitch: Double) {}
            override fun zoom(factor: Float) {}
            override val throttle = 0f
            override fun setThrottle(value: Float) {}
            override fun act(action: com.rm.apogee.input.PadAction) { behind++ }
            override fun used() { hud.padActive = true }
        }
        val pad = com.rm.apogee.input.PadInput { com.rm.apogee.input.PadConfig() }
        val menus = com.rm.apogee.input.MenuPad { name, shift ->
            val key = when (name) { "Tab" -> Key.Tab; "Enter" -> Key.Enter; "ArrowLeft" -> Key.DirectionLeft; else -> Key.DirectionRight }
            val used = scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyDown, isShiftPressed = shift))
            scene.sendKeyEvent(KeyEvent(key, KeyEventType.KeyUp, isShiftPressed = shift))
            used
        }
        val state = com.rm.apogee.input.PadState()
        var millis = 0.0
        fun tap(button: com.rm.apogee.input.PadButton) = listOf(true, false).forEach { down ->
            state.press(button, down)
            millis += 100.0
            pad.update(state)
            menus.update(state, millis)
            pad.tick((millis * 1e6).toLong(), com.rm.apogee.input.PadMode.MENU, com.rm.apogee.input.PadLayer.FLYING, target)
            settle(4)
        }
        settle()
        // A finger on the empty view, so the screen's in touch mode.
        for (type in listOf(androidx.compose.ui.input.pointer.PointerEventType.Press, androidx.compose.ui.input.pointer.PointerEventType.Release)) {
            scene.sendPointerEvent(type, androidx.compose.ui.geometry.Offset(620f, 500f), type = androidx.compose.ui.input.pointer.PointerType.Touch)
        }
        settle(4)
        hud.padActive = false
        // Unless that landed on what was open there.
        behind = 0
        cardUp()
        settle()
        // Any button puts the focus on the card, without pressing anything.
        tap(com.rm.apogee.input.PadButton.X)
        assertEquals("the first press only takes the focus", emptyList<String>(), pressed)
        tap(com.rm.apogee.input.PadButton.A)
        assertEquals("$pressed", 1, pressed.size)
        // All the way round the card and back: only its own buttons.
        if (onPassword != null) { scene.close(); return }
        repeat(3) { tap(com.rm.apogee.input.PadButton.UP) }
        repeat(6) { tap(com.rm.apogee.input.PadButton.DOWN) }
        if (each) {
            // A pressed at every stop, past everything the flight behind has.
            val before = pressed.size
            repeat(40) { k ->
                tap(com.rm.apogee.input.PadButton.DOWN)
                tap(com.rm.apogee.input.PadButton.A)
                assertEquals("stop $k, and $behind behind", before + k + 1, pressed.size)
            }
            assertEquals("nothing behind the card", 0, behind)
            scene.close()
            return
        }
        hud.padActive = false
        settle(4)
        tap(com.rm.apogee.input.PadButton.A)
        assertEquals("$pressed", 2, pressed.size)
        assertEquals("nothing behind the card", 0, behind)
        assertEquals("nothing opened behind the card", false, hud.panelOpen || hud.chatOpen)
        scene.close()
    }

    @Test fun theCrashCardTakesTheControllerAfterATouch() {
        val pressed = ArrayList<String>()
        // A tutorial's card restarts and leaves without asking.
        val hud = flying().apply { canRestart = true; canRewind = false; canRevert = false; ownedCraft = 0 }
        aControllerTakesTheCard(hud, RewindActions(onRestart = { pressed += "restart" }), { pressed += "leave" }, pressed) {
            hud.telemetry = FlightTelemetry.lost("Wayfarer Heavy", "Hit the ground at 142 m/s", 23)
        }
    }

    @Test fun theLostGameCardTakesTheControllerAfterATouch() {
        val pressed = ArrayList<String>()
        val hud = flying().apply { multiplayer = true }
        aControllerTakesTheCard(hud, RewindActions(), { pressed += "leave" }, pressed) { hud.linkLost = true }
    }

    @Test fun aLostGameLeavesTheBurnPanelAlone() = lostGameOver("burn")
    @Test fun aLostGameLeavesTheMapsChoicesAlone() = lostGameOver("choices")
    @Test fun aLostGameLeavesTheCrewPanelAlone() = lostGameOver("crew")

    private fun lostGameOver(panel: String) {
        val burn = com.rm.apogee.game.GameSession.BurnReadout(
            startsIn = 430.0, burn = com.rm.apogee.core.world.PlannedBurn(500.0, prograde = 850.0), left = 850.0, duration = 52.0,
            apoapsis = 11_900_000.0, periapsis = 100_000.0, meets = "Luna", meetsAt = 230_000.0, auto = false,
        )
        fun pick(key: String) = com.rm.apogee.game.MapPick(key, key, com.rm.apogee.game.MapPickKind.WORLD, com.rm.apogee.core.math.Vec3())
        val open: Map<String, HudState.() -> Unit> = mapOf(
            "burn" to { mapMode = true; this.burn = burn; burnUnfolded = true },
            "choices" to { mapMode = true; mapSelection = com.rm.apogee.game.MapSelection(choices = listOf(pick("Luna"), pick("Rubra"), pick("Celer"))) },
            "crew" to {
                crewSeats = 2
                crew = listOf(HudState.CrewSeat(1L, "Ada Finch", "Pod", mine = true, canMove = true), HudState.CrewSeat(2L, "Milo Reyes", "Pod", mine = true, canMove = true))
                statusOpen = HudState.STATUS_CREW
            },
        )
        val pressed = ArrayList<String>()
        val hud = flying().apply { multiplayer = true; open.getValue(panel)() }
        aControllerTakesTheCard(hud, RewindActions(), { pressed += "leave" }, pressed, each = true) { hud.linkLost = true }
    }

    @Test fun couldNotJoinTakesTheControllerAfterATouch() {
        for (password in listOf(false, true)) {
            val pressed = ArrayList<String>()
            val hud = flying()
            aControllerTakesTheCard(hud, RewindActions(), { pressed += "back" }, pressed, onPassword = if (password) { _ -> pressed += "join" } else null) {
                hud.needsPassword = password
                hud.connectionError = "The game is full"
            }
            // With a password to type, its field is on the way round.
            assertEquals(if (password) listOf("back") else listOf("back", "back"), pressed)
        }
    }
}
