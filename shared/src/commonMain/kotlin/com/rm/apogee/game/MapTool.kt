package com.rm.apogee.game

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import kotlin.math.abs
import kotlin.math.pow

/** What a controller or keyboard can press while [MapTool] is open. */
enum class MapKey { UP, DOWN, LEFT, RIGHT, DO, BACK, PREVIOUS, NEXT }

/** A line of the burn panel that can be picked. */
enum class BurnRow { PRO, NRM, RAD, TIME, DELETE, WARP, AUTO }

/** What [MapTool] works, so it can be tried without a game. */
interface MapToolTarget {
    /** What's picked on the map, as its card shows it. */
    val selection: MapSelection
    val hasBurn: Boolean
    val canWarp: Boolean
    val canAuto: Boolean
    /** Puts a marker on the path, at the burn or else the next mark. False with no path to plan on. */
    fun placeMarker(): Boolean
    /** Moves the marker by this share of the path, or puts one where the picked mark is and moves that. */
    fun slideMarker(share: Double)
    /** Picks the next (1) or last (-1) thing on the map. */
    fun step(by: Int)
    /** Picks one of the selection's choices. */
    fun choose(key: String)
    fun act(action: MapAction)
    fun dismiss()
    fun nudge(row: BurnRow, metresPerSecond: Double)
    fun shift(seconds: Double)
    fun edited()
    fun deleteBurn()
    fun warpToBurn()
    fun toggleAuto()
}

/**
 * Planning burns on the map without touching it. It has either the picked thing's card or the burn
 * panel, and while it does the D-pad, left stick, A, B and shoulders go to it. On the card, left
 * and right slide a marker along the path, up and down pick what to do and the shoulders step
 * through what's on the map. In the panel, up and down pick a line, left and right change it and
 * the shoulders set by how much.
 */
class MapTool {
    enum class Open { NOTHING, CARD, BURN }

    var open: Open by mutableStateOf(Open.NOTHING)
        private set
    val isOpen: Boolean get() = open != Open.NOTHING

    /** The action or choice picked on the card. */
    var picked: Int by mutableStateOf(0)
        private set
    /** The line picked in the burn panel. */
    var row: BurnRow by mutableStateOf(BurnRow.PRO)
        private set
    private var speedAt by mutableStateOf(COARSE_SPEED)
    private var timeAt by mutableStateOf(COARSE_TIME)
    /** How much a press changes a direction, in m/s, and the time, in seconds. */
    val speedStep: Double get() = SPEEDS[speedAt]
    val timeStep: Double get() = TIMES[timeAt]
    /** Whether the keyboard has it, not a controller, for the names of what to press. */
    var byKeys: Boolean by mutableStateOf(false)
        private set

    private val down = BooleanArray(MapKey.entries.size)
    private var heldFor = 0.0
    private var upDownFor = 0.0
    private var stickPicked = false
    private var stickFor = 0.0
    private var dirty = false
    private var gone = 0.0
    /** How long the burn panel has waited for the card before it to go, or below 0 once it has. */
    private var closing = 0.0

    /** The button for this: the burn panel if there's a burn, or a marker on the path. From the panel, the marker. From the marker, done. */
    fun toggle(target: MapToolTarget, keys: Boolean) {
        byKeys = keys
        when {
            open == Open.CARD -> close(target)
            open == Open.NOTHING && target.selection.let { it.selected != null || it.choices.isNotEmpty() } -> show(Open.CARD)
            open == Open.NOTHING && target.hasBurn -> { row = BurnRow.PRO; show(Open.BURN) }
            target.placeMarker() -> { finish(target); show(Open.CARD) }
        }
    }

    /** Takes over the card of what's just been picked, if anything was. */
    fun card(target: MapToolTarget, keys: Boolean) {
        byKeys = keys
        if (target.selection.let { it.selected != null || it.choices.isNotEmpty() }) show(Open.CARD)
    }

    private fun show(what: Open) {
        open = what
        picked = 0
        gone = 0.0
        closing = 0.0
        letGo()
    }

    /** Puts it away, and what was picked with it. */
    fun close(target: MapToolTarget) {
        if (!isOpen) return
        finish(target)
        if (open == Open.CARD) target.dismiss()
        leave()
    }

    /** Leaves the map as it is, for a finger. Changes not sent yet go to [target]. */
    fun leave(target: MapToolTarget? = null) {
        target?.let(::finish)
        dirty = false
        open = Open.NOTHING
        letGo()
    }

    /** Nothing's held any more. */
    fun letGo() {
        down.fill(false)
        heldFor = 0.0
        upDownFor = 0.0
        stickPicked = false
        stickFor = 0.0
    }

    fun release(key: MapKey) { down[key.ordinal] = false }

    fun press(key: MapKey, target: MapToolTarget, keys: Boolean) {
        if (!isOpen) return
        byKeys = keys
        down[key.ordinal] = true
        when (key) {
            MapKey.LEFT, MapKey.RIGHT -> heldFor = 0.0
            MapKey.UP, MapKey.DOWN -> upDownFor = 0.0
            else -> Unit
        }
        step(key, target)
    }

    private fun step(key: MapKey, target: MapToolTarget) {
        if (open == Open.CARD) card(key, target) else panel(key, target)
    }

    private fun card(key: MapKey, target: MapToolTarget) {
        val now = target.selection
        val count = if (now.selected == null) now.choices.size else now.actions.size
        val sideways = if (key == MapKey.LEFT) -1 else 1
        when (key) {
            MapKey.UP, MapKey.DOWN -> pick(if (key == MapKey.UP) -1 else 1, count)
            MapKey.LEFT, MapKey.RIGHT -> if (onPath(now)) target.slideMarker(sideways * TAP_SHARE) else pick(sideways, count)
            MapKey.PREVIOUS, MapKey.NEXT -> { target.step(if (key == MapKey.PREVIOUS) -1 else 1); picked = 0 }
            MapKey.BACK -> close(target)
            MapKey.DO -> {
                if (now.selected == null) {
                    now.choices.getOrNull(picked)?.let { target.choose(it.key); picked = 0 }
                    return
                }
                val action = now.actions.getOrNull(picked) ?: return
                target.act(action)
                when (action) {
                    MapAction.ADD_BURN, MapAction.MOVE_BURN, MapAction.EDIT_BURN -> { row = BurnRow.PRO; show(Open.BURN) }
                    MapAction.DELETE_BURN, MapAction.WARP, MapAction.FLY -> leave()
                    else -> Unit
                }
            }
        }
    }

    private fun pick(by: Int, count: Int) { if (count > 0) picked = (picked.coerceIn(0, count - 1) + by).mod(count) }

    private fun rows(target: MapToolTarget) =
        BurnRow.entries.filter { (it != BurnRow.WARP || target.canWarp) && (it != BurnRow.AUTO || target.canAuto) }

    private fun panel(key: MapKey, target: MapToolTarget) {
        val sideways = if (key == MapKey.LEFT) -1 else 1
        when (key) {
            MapKey.UP, MapKey.DOWN -> move(if (key == MapKey.UP) -1 else 1, target)
            MapKey.LEFT, MapKey.RIGHT -> if (row > BurnRow.TIME) move(sideways, target) else change(sideways, target)
            MapKey.PREVIOUS, MapKey.NEXT -> {
                val by = if (key == MapKey.PREVIOUS) -1 else 1
                if (row == BurnRow.TIME) timeAt = (timeAt + by).coerceIn(TIMES.indices)
                else if (row < BurnRow.TIME) speedAt = (speedAt + by).coerceIn(SPEEDS.indices)
            }
            MapKey.BACK -> close(target)
            MapKey.DO -> when (row) {
                BurnRow.DELETE -> { dirty = false; target.deleteBurn(); leave() }
                BurnRow.WARP -> { finish(target); target.warpToBurn(); leave() }
                BurnRow.AUTO -> { finish(target); target.toggleAuto() }
                else -> Unit
            }
        }
    }

    private fun move(by: Int, target: MapToolTarget) {
        val rows = rows(target)
        row = rows[(rows.indexOf(row) + by).mod(rows.size)]
    }

    private fun change(by: Int, target: MapToolTarget) {
        dirty = true
        if (row == BurnRow.TIME) target.shift(by * timeStep) else target.nudge(row, by * speedStep)
    }

    /** Sends what's been changed. */
    private fun finish(target: MapToolTarget) {
        if (dirty) { dirty = false; target.edited() }
    }

    /**
     * Once a frame, [dt] seconds after the last: what's held goes on, faster the longer it is.
     * [x] and [y] are the left stick, right and down positive.
     */
    fun tick(dt: Double, x: Float, y: Float, target: MapToolTarget) {
        if (!isOpen) return
        val now = target.selection
        val anything = now.selected != null || now.choices.isNotEmpty()
        // A mouse picked something else, or closed the card.
        if (open == Open.BURN) {
            if (!anything) closing = -1.0 else if (closing >= 0.0) closing += dt
            if (anything && (closing < 0.0 || closing > GONE_AFTER)) show(Open.CARD)
        }
        // What it was on can go: the burn done or the path changed. A new burn takes a moment to come.
        gone = if (if (open == Open.CARD) anything else target.hasBurn) 0.0 else gone + dt
        if (gone > GONE_AFTER) { leave(); return }

        if (open == Open.BURN && row !in rows(target)) row = BurnRow.DELETE
        val sideways = (if (down[MapKey.RIGHT.ordinal]) 1 else 0) - (if (down[MapKey.LEFT.ordinal]) 1 else 0)
        val values = if (open == Open.CARD) onPath(now) else row <= BurnRow.TIME
        if (sideways != 0) {
            val before = heldFor
            heldFor += dt
            if (heldFor > HOLD_AFTER) {
                if (open == Open.CARD && values) {
                    target.slideMarker(sideways * dt * (SLOW_SHARE * (FAST_SHARE / SLOW_SHARE).pow(((heldFor - HOLD_AFTER) / SPEED_UP).coerceAtMost(1.0))))
                } else {
                    val times = if (values) repeats(heldFor) - repeats(before) else every(heldFor) - every(before)
                    repeat(times) { step(if (sideways < 0) MapKey.LEFT else MapKey.RIGHT, target) }
                }
            }
        }
        val updown = (if (down[MapKey.DOWN.ordinal]) 1 else 0) - (if (down[MapKey.UP.ordinal]) 1 else 0)
        if (updown != 0) {
            val before = upDownFor
            upDownFor += dt
            repeat(every(upDownFor) - every(before)) { step(if (updown < 0) MapKey.UP else MapKey.DOWN, target) }
        }
        val leaning = stick(dt, x, y, values, target)
        if (sideways == 0 && !leaning) finish(target)
    }

    /** The stick: up and down pick, and sideways changes a value the harder it's pushed. True while it does. */
    private fun stick(dt: Double, x: Float, y: Float, values: Boolean, target: MapToolTarget): Boolean {
        val tall = abs(y) > abs(x)
        val push = if (tall || !values) (if (tall) y else x) else 0f
        if (abs(push) < STICK_OFF) { stickPicked = false; stickFor = 0.0 }
        else if (abs(push) > STICK_ON || stickPicked) {
            byKeys = false
            val before = stickFor
            if (stickPicked) stickFor += dt
            repeat(if (stickPicked) every(stickFor) - every(before) else 1) {
                step(if (tall) { if (push < 0) MapKey.UP else MapKey.DOWN } else if (push < 0) MapKey.LEFT else MapKey.RIGHT, target)
            }
            stickPicked = true
        }
        if (tall || !values || x == 0f || dt <= 0.0) return false
        byKeys = false
        // Squared, so it's fine near the middle, like the sliders.
        val share = (x * abs(x)).toDouble()
        when {
            open == Open.CARD -> target.slideMarker(share * FAST_SHARE * dt)
            row == BurnRow.TIME -> { dirty = true; target.shift(share * timeStep * STICK_STEPS * dt) }
            else -> { dirty = true; target.nudge(row, share * speedStep * STICK_STEPS * dt) }
        }
        return true
    }

    private fun onPath(now: MapSelection) = now.selected?.kind.let { it == MapPickKind.PATH || it == MapPickKind.EVENT || it == MapPickKind.BURN }

    companion object {
        val SPEEDS = listOf(0.1, 1.0, 10.0, 100.0)
        val TIMES = listOf(1.0, 10.0, 60.0, 600.0)
        private const val COARSE_SPEED = 2
        private const val COARSE_TIME = 1

        /** The share of the path a press slides the marker, and a second of holding, at first and at most. */
        const val TAP_SHARE = 0.002
        private const val SLOW_SHARE = 0.01
        private const val FAST_SHARE = 0.25

        /** Seconds before a hold counts, and then until it's at its fastest. */
        private const val HOLD_AFTER = 0.35
        private const val SPEED_UP = 2.0
        private const val REPEAT_EVERY = 0.15

        /** How many steps a second the stick makes, all the way over. */
        private const val STICK_STEPS = 20.0
        private const val STICK_ON = 0.6f
        private const val STICK_OFF = 0.3f
        private const val GONE_AFTER = 1.5

        /** Steps a line or button has moved after this long held, at an even pace. */
        private fun every(held: Double): Int = if (held < HOLD_AFTER) 0 else 1 + ((held - HOLD_AFTER) / REPEAT_EVERY).toInt()

        /** Steps a value has moved after this long held: 6 a second, up to 25. */
        private fun repeats(held: Double): Int {
            val t = held - HOLD_AFTER
            if (t < 0.0) return 0
            val rising = t.coerceAtMost(SPEED_UP)
            return (6.0 * t + 19.0 * (rising * rising / (2 * SPEED_UP) + (t - rising))).toInt()
        }
    }
}
