package com.rm.apogee.input

import com.rm.apogee.game.MapKey

/** The keyboard in flight, on the desktop and in a browser: which key does what once, by the browser's key codes. */
object FlightKeys {
    private val flying = mapOf(
        "Space" to PadAction.STAGE,
        "KeyZ" to PadAction.THROTTLE_FULL,
        "KeyX" to PadAction.THROTTLE_CUT,
        "KeyM" to PadAction.MAP,
        "KeyP" to PadAction.MAP_BURN,
        "KeyC" to PadAction.CAMERA_MODE,
        "KeyO" to PadAction.NAV_FRAME,
        "KeyV" to PadAction.STEERING,
        "KeyT" to PadAction.SAS,
        "KeyR" to PadAction.RCS,
        "KeyB" to PadAction.BRAKES,
        "KeyG" to PadAction.DEPLOY,
        "KeyF" to PadAction.FLAPS,
        "Period" to PadAction.WARP_FASTER,
        "Comma" to PadAction.WARP_SLOWER,
        "KeyN" to PadAction.WARP_NORMAL,
        "KeyL" to PadAction.LIGHTS,
        "Digit1" to PadAction.GROUP_1,
        "Digit2" to PadAction.GROUP_2,
        "Digit3" to PadAction.GROUP_3,
        "KeyJ" to PadAction.DOCK,
        "KeyH" to PadAction.HOOK,
        "KeyK" to PadAction.WINCH,
    )

    /** On foot, where there's nothing to stage, brake or fold. The rest are as in a craft. */
    private val onFoot = flying + mapOf(
        "Space" to PadAction.JUMP,
        "KeyB" to PadAction.BOARD,
        "KeyG" to PadAction.GRAB,
    )

    /** What a key does while the map's burn tool is open. */
    fun mapKey(code: String): MapKey? = when (code) {
        "KeyW", "ArrowUp" -> MapKey.UP
        "KeyS", "ArrowDown" -> MapKey.DOWN
        "KeyA", "ArrowLeft" -> MapKey.LEFT
        "KeyD", "ArrowRight" -> MapKey.RIGHT
        "KeyQ" -> MapKey.PREVIOUS
        "KeyE" -> MapKey.NEXT
        "Enter", "NumpadEnter" -> MapKey.DO
        "Escape" -> MapKey.BACK
        else -> null
    }

    fun action(code: String, onFoot: Boolean): PadAction? = (if (onFoot) this.onFoot else flying)[code]

    /** The key for [action] in a craft, as it's marked on a keyboard, or null for none. */
    fun label(action: PadAction): String? = when (action) {
        PadAction.THROTTLE_UP -> "Shift"
        PadAction.THROTTLE_DOWN -> "Ctrl"
        PadAction.MAP_PICK -> "Enter"
        else -> flying.entries.firstOrNull { it.value == action }?.key?.removePrefix("Key")?.removePrefix("Digit")
    }

    /**
     * The rate a warp [action] asks for from [requested], or null for nothing to do. The same
     * choices as the warp button: none where it isn't shown, and no pause without [canPause].
     */
    fun warpRate(action: PadAction, requested: Double, allowed: Boolean, canPause: Boolean, rates: List<Double>): Double? {
        if (!allowed) return null
        val next = when (action) {
            PadAction.WARP_FASTER -> PadInput.warpStep(requested, true, rates)
            PadAction.WARP_SLOWER -> PadInput.warpStep(requested, false, rates)
            PadAction.WARP_NORMAL -> 1.0.takeIf { requested != 1.0 }
            else -> null
        }
        return next?.takeIf { it > 0.0 || canPause }
    }
}
