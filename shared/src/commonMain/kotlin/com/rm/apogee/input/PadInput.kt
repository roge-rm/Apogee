package com.rm.apogee.input

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.rm.apogee.game.MapKey

/**
 * Where controller input goes: the craft, the Vehicle Assembly's camera, or nowhere (a menu or
 * panel has it).
 */
enum class PadMode { FLIGHT, BUILDER, MENU }

/**
 * A controller right now: how far each button is pressed (0 or 1, between on a trigger) and the
 * sticks, -1 to 1, down and right positive. The host keeps one and fills it from its events.
 */
class PadState {
    val buttons = FloatArray(PadButton.entries.size)
    var leftX = 0f
    var leftY = 0f
    var rightX = 0f
    var rightY = 0f

    operator fun get(button: PadButton): Float = buttons[button.ordinal]
    operator fun set(button: PadButton, value: Float) { buttons[button.ordinal] = value }
    fun press(button: PadButton, down: Boolean) { buttons[button.ordinal] = if (down) 1f else 0f }
}

/** What the controller works, so [PadInput] can be tried without a game. */
interface PadTarget {
    /** The stick: pitch and yaw, -1 to 1, the same as the touch stick. */
    fun steer(pitch: Float, yaw: Float)
    fun roll(roll: Float)
    /** Turns the camera by these angles, in radians. */
    fun look(yaw: Double, pitch: Double)
    /** Over 1 closer, under 1 further. */
    fun zoom(factor: Float)
    val throttle: Float
    fun setThrottle(value: Float)
    fun act(action: PadAction)
    /** How far a held A has got toward staging, 0 to 1. */
    fun stageHold(fraction: Float) {}
    /** The controller was used, so the touch stick can get out of the way. */
    fun used() {}
}

/** A panel on the map that takes the D-pad, left stick, A, B and shoulders while it's [open]. */
interface PadPanel {
    val open: Boolean
    fun press(key: MapKey)
    fun release(key: MapKey)
    /** The left stick, right and down positive, [dt] seconds on. */
    fun tick(dt: Double, x: Float, y: Float)
}

/** How the controller's set up, from the settings. */
data class PadConfig(
    val bindings: PadBindings = PadBindings.RETROID_MINI,
    val deadZone: Float = 0.15f,
    val lookSpeed: Float = 1f,
    val invertLook: Boolean = false,
    val holdToStage: Boolean = true,
)

/**
 * A controller turned into flying.
 *
 * The host passes the state to [update] whenever it changes, and [tick] runs once a frame. A
 * one-shot button fires on press, even if released before the frame. A held one (throttle, roll,
 * zoom) works every frame it's down. Sticks have a dead zone and a gentle curve, and steering is
 * only sent when it changes, like the keys.
 *
 * A button belongs to whichever of the craft and the menus had the controller when it went down.
 * Held while the other takes over, it does nothing more until it's let go. The sticks carry on.
 */
class PadInput(
    /** Where the controller goes right now, for a press between frames. */
    private val mode: () -> PadMode = { PadMode.FLIGHT },
    private val config: () -> PadConfig,
) {

    /** The last button pressed, anywhere, so settings can show which is which. */
    var lastPressed: PadButton? by mutableStateOf(null)
        private set

    /** Counts presses, so pressing the same button twice still shows. */
    var presses: Int by mutableStateOf(0)
        private set

    private val state = PadState()
    private val down = BooleanArray(PadButton.entries.size)
    private val pressed = BooleanArray(PadButton.entries.size)
    private var usedSinceTick = false
    /** Whether the last frame was a menu's. */
    private var inMenu = false

    private var lastNanos = 0L
    private var sentPitch = 0f
    private var sentYaw = 0f
    private var sentRoll = 0f

    /** A button just pressed that does one thing on a tap and another held, until it's known which. */
    private var tapButton: PadButton? = null
    private var tapSince = 0L
    /** Whether it's done its held thing already, so letting go isn't a tap. */
    private var tapHeld = false

    /** The button held to stage, when it went down, and whether it's staged already this hold. */
    private var stageButton: PadButton? = null
    private var stageSince = 0L
    private var staged = false
    private var shownHold = 0f

    private val shaped = FloatArray(2)

    /** Buttons held at all, a trigger from its first touch. */
    private val held = BooleanArray(PadButton.entries.size)
    /** Buttons the craft, and the menus, have had since they went down. */
    private val flown = BooleanArray(PadButton.entries.size)
    private val inMenus = BooleanArray(PadButton.entries.size)

    /** Buttons a [PadPanel] took, which do nothing else until they're let go. */
    private val taken = BooleanArray(PadButton.entries.size)

    fun update(from: PadState) {
        val dead = config().deadZone
        val flying = mode() == PadMode.FLIGHT
        for (button in PadButton.entries) {
            val i = button.ordinal
            val value = from.buttons[i]
            state.buttons[i] = value
            val holding = value >= TRIGGER_FLOOR
            if (!holding) { flown[i] = false; inMenus[i] = false }
            else if (!held[i]) { if (flying) flown[i] = true else inMenus[i] = true }
            held[i] = holding
            val now = value > PRESSED
            if (now && !down[i]) {
                pressed[i] = true
                usedSinceTick = true
                lastPressed = button
                presses++
            }
            down[i] = now
        }
        state.leftX = from.leftX; state.leftY = from.leftY
        state.rightX = from.rightX; state.rightY = from.rightY
        if (kotlin.math.hypot(from.leftX, from.leftY) > dead || kotlin.math.hypot(from.rightX, from.rightY) > dead) {
            usedSinceTick = true
        }
    }

    /** Whether the menus can use [button]: it's down, and the craft hasn't had it since it was pressed. */
    fun forMenus(button: PadButton): Boolean = held[button.ordinal] && !flown[button.ordinal]

    /** Lets go of everything, as when the controller's gone. */
    fun clear() {
        update(PadState())
        pressed.fill(false)
    }

    fun tick(nanos: Long, mode: PadMode, layer: PadLayer, target: PadTarget, panel: PadPanel? = null) {
        val dt = if (lastNanos == 0L) 0.0 else ((nanos - lastNanos) / 1e9).coerceIn(0.0, MAX_STEP)
        lastNanos = nanos
        val setup = config()
        val bindings = setup.bindings
        val had = if (mode == PadMode.FLIGHT) flown else inMenus
        for (i in held.indices) if (held[i]) had[i] = true
        when (mode) {
            PadMode.MENU -> {
                letGo(target)
                pressed.fill(false)
                // A card can take the focus once a controller's in hand.
                if (usedSinceTick) { target.used(); usedSinceTick = false }
                inMenu = true
                return
            }
            PadMode.BUILDER -> {
                letGo(target)
                pressed.fill(false)
                usedSinceTick = false
                // The Vehicle Assembly's camera: the look stick turns it and the triggers zoom. The
                // rest of the controller works its menus.
                look(bindings.stickFor(PadLayer.FLYING, StickUse.LOOK), setup, dt, target)
                val zoom = amount(PadButton.R2) - amount(PadButton.L2)
                if (zoom != 0f && dt > 0.0) target.zoom(kotlin.math.exp(zoom * ZOOM_PER_SECOND * dt).toFloat())
                return
            }
            PadMode.FLIGHT -> Unit
        }
        // The press that closed a list doesn't stage or brake too.
        if (inMenu) { inMenu = false; pressed.fill(false) }
        for (i in pressed.indices) if (inMenus[i]) pressed[i] = false
        if (usedSinceTick) { target.used(); usedSinceTick = false }

        val open = panel?.open == true
        for ((button, key) in PANEL_KEYS) {
            val i = button.ordinal
            if (open && pressed[i]) {
                taken[i] = true
                pressed[i] = false
                panel.press(key)
            } else if (open && down[i]) taken[i] = true
            if (taken[i] && !down[i]) { taken[i] = false; panel?.release(key) }
        }
        if (open) {
            if (stageButton?.let { it in PANEL_KEYS } == true) stageButton = null
            if (tapButton?.let { it in PANEL_KEYS } == true) tapButton = null
        }
        if (panel?.open == true) {
            stick(PadStick.LEFT, setup.deadZone)
            panel.tick(dt, shaped[0], shaped[1])
        }

        // Steering, only when it's changed.
        val steerStick = bindings.stickFor(layer, StickUse.STEER).takeUnless { open && it == PadStick.LEFT }
        if (steerStick != null) {
            stick(steerStick, setup.deadZone)
            // Stick up is pitch up, like W. (0 - y, not -y, so centred is 0, not -0.)
            val pitch = 0f - shaped[1]
            val yaw = shaped[0]
            if (changed(pitch, sentPitch) || changed(yaw, sentYaw)) {
                sentPitch = pitch; sentYaw = yaw
                target.steer(pitch, yaw)
            }
        } else if (sentPitch != 0f || sentYaw != 0f) {
            sentPitch = 0f; sentYaw = 0f
            target.steer(0f, 0f)
        }
        // Every stick that looks, so on the map either thumb turns the view.
        for (s in PadStick.entries) if (bindings.stick(layer, s) == StickUse.LOOK && !(open && s == PadStick.LEFT)) look(s, setup, dt, target)

        // What's held: throttle, roll and zoom, as hard as each is pressed.
        var throttle = 0f; var roll = 0f; var zoom = 0f
        for (button in PadButton.entries) {
            val amount = amount(button)
            if (amount == 0f || taken[button.ordinal] || inMenus[button.ordinal]) continue
            when (bindings.action(layer, button)) {
                PadAction.THROTTLE_UP -> throttle += amount
                PadAction.THROTTLE_DOWN -> throttle -= amount
                PadAction.ROLL_RIGHT -> roll += amount
                PadAction.ROLL_LEFT -> roll -= amount
                PadAction.ZOOM_IN -> zoom += amount
                PadAction.ZOOM_OUT -> zoom -= amount
                else -> Unit
            }
        }
        if (throttle != 0f && dt > 0.0) {
            val next = (target.throttle + throttle * (dt / THROTTLE_SECONDS).toFloat()).coerceIn(0f, 1f)
            if (next != target.throttle) target.setThrottle(next)
        }
        roll = roll.coerceIn(-1f, 1f)
        if (changed(roll, sentRoll)) {
            sentRoll = roll
            target.roll(roll)
        }
        if (zoom != 0f && dt > 0.0) target.zoom(kotlin.math.exp(zoom * ZOOM_PER_SECOND * dt).toFloat())

        // What happens once, as a button goes down.
        for (button in PadButton.entries) {
            if (!pressed[button.ordinal]) continue
            pressed[button.ordinal] = false
            val action = bindings.action(layer, button)
            when {
                action.held || action == PadAction.NONE -> Unit
                action == PadAction.STAGE && setup.holdToStage -> {
                    stageButton = button; stageSince = nanos; staged = false
                }
                // Gear or SAS on a tap, lights or its list on a hold: wait to see which.
                heldFor(action) != null -> { tapButton = button; tapSince = nanos; tapHeld = false }
                else -> target.act(action)
            }
        }

        // Let go of quickly, or held long enough.
        tapButton?.let { button ->
            val action = bindings.action(layer, button)
            val held = heldFor(action)
            when {
                held == null -> tapButton = null
                !down[button.ordinal] -> { tapButton = null; if (!tapHeld) target.act(action) }
                nanos - tapSince < (if (tapHeld) NEXT_NANOS else HOLD_NANOS) -> Unit
                // The navball goes on to the next until it's let go.
                held == PadAction.NAV_FRAME -> { tapHeld = true; tapSince = nanos; target.act(held) }
                else -> { tapButton = null; target.act(held) }
            }
        }

        // Staging, once it's been held long enough.
        val holding = stageButton
        var hold = 0f
        if (holding != null) {
            if (!down[holding.ordinal] || bindings.action(layer, holding) != PadAction.STAGE) {
                stageButton = null
            } else if (!staged) {
                hold = ((nanos - stageSince).toFloat() / STAGE_HOLD_NANOS).coerceIn(0f, 1f)
                if (hold >= 1f) {
                    staged = true
                    hold = 0f
                    target.act(PadAction.STAGE)
                }
            }
        }
        if (hold != shownHold) {
            shownHold = hold
            target.stageHold(hold)
        }
    }

    /** Lets go of the stick and roll, if they were holding anything, and of a stage being held. */
    private fun letGo(target: PadTarget) {
        if (sentPitch != 0f || sentYaw != 0f) {
            sentPitch = 0f; sentYaw = 0f
            target.steer(0f, 0f)
        }
        if (sentRoll != 0f) {
            sentRoll = 0f
            target.roll(0f)
        }
        stageButton = null
        tapButton = null
        if (shownHold != 0f) {
            shownHold = 0f
            target.stageHold(0f)
        }
    }

    private fun look(stick: PadStick?, setup: PadConfig, dt: Double, target: PadTarget) {
        if (stick == null || dt <= 0.0) return
        stick(stick, setup.deadZone)
        if (shaped[0] == 0f && shaped[1] == 0f) return
        val rate = LOOK_RADIANS_PER_SECOND * setup.lookSpeed * dt
        val up = if (setup.invertLook) -1.0 else 1.0
        target.look(shaped[0] * rate, -shaped[1] * rate * up)
    }

    /** How far [button] is pressed, with a trigger resting a little open read as not at all. */
    private fun amount(button: PadButton): Float {
        val value = state.buttons[button.ordinal]
        return if (value < TRIGGER_FLOOR) 0f else value.coerceAtMost(1f)
    }

    /** A stick through the dead zone and the curve, into [shaped]. */
    private fun stick(stick: PadStick, dead: Float) {
        val x = if (stick == PadStick.LEFT) state.leftX else state.rightX
        val y = if (stick == PadStick.LEFT) state.leftY else state.rightY
        val length = kotlin.math.hypot(x, y)
        if (length <= dead || length == 0f) { shaped[0] = 0f; shaped[1] = 0f; return }
        val out = ((length - dead) / (1f - dead)).coerceIn(0f, 1f)
        val curved = out * (0.5f + 0.5f * out)
        shaped[0] = x / length * curved
        shaped[1] = y / length * curved
    }

    private fun changed(now: Float, sent: Float): Boolean =
        kotlin.math.abs(now - sent) > SEND_STEP || (now == 0f && sent != 0f)

    companion object {
        /** A trigger past half way counts as pressed. */
        const val PRESSED = 0.5f

        /** What a [PadPanel] takes. */
        val PANEL_KEYS = mapOf(
            PadButton.UP to MapKey.UP, PadButton.DOWN to MapKey.DOWN, PadButton.LEFT to MapKey.LEFT, PadButton.RIGHT to MapKey.RIGHT,
            PadButton.A to MapKey.DO, PadButton.B to MapKey.BACK, PadButton.L1 to MapKey.PREVIOUS, PadButton.R1 to MapKey.NEXT,
        )
        const val TRIGGER_FLOOR = 0.05f
        /** A trigger held all the way moves the throttle end to end in this long, like the keys. */
        const val THROTTLE_SECONDS = 1.5
        /** How fast a held zoom goes: three times closer a second. */
        val ZOOM_PER_SECOND = kotlin.math.ln(3.0)
        const val LOOK_RADIANS_PER_SECOND = 2.4
        /** How long A has to be held to stage. */
        const val STAGE_HOLD_NANOS = 300_000_000f

        /** How long the gear or SAS button is held for what else it does, in nanoseconds. */
        const val HOLD_NANOS = 500_000_000L
        /** And how long between the navball's, still held. */
        const val NEXT_NANOS = 900_000_000L

        /** What [action]'s button does held instead of tapped, or null for the same. */
        fun heldFor(action: PadAction): PadAction? = when (action) {
            PadAction.DEPLOY -> PadAction.LIGHTS
            PadAction.SAS -> PadAction.SAS_LIST
            PadAction.CAMERA_MODE -> PadAction.NAV_FRAME
            else -> null
        }

        /** How much the stick has to move before it's sent again. */
        const val SEND_STEP = 0.02f
        const val MAX_STEP = 0.1

        /**
         * The next time warp from [current], faster or slower, through [rates] (in order, from
         * paused up). Null at either end.
         */
        fun warpStep(current: Double, faster: Boolean, rates: List<Double>): Double? =
            if (faster) rates.firstOrNull { it > current + 1e-9 } else rates.lastOrNull { it < current - 1e-9 }
    }
}
