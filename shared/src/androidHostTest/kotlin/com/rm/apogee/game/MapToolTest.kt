package com.rm.apogee.game

import com.rm.apogee.core.math.Vec3
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The map's burn tool by itself: what each press and hold asks for. */
class MapToolTest {
    private class Map : MapToolTarget {
        override var selection = MapSelection()
        override var hasBurn = false
        override var canWarp = true
        override var canAuto = true
        var path = true
        var slid = 0.0
        var nudged = 0.0
        var shifted = 0.0
        val did = ArrayList<String>()
        fun pick(kind: MapPickKind, vararg actions: MapAction) { selection = MapSelection(selected = MapPick("k", "n", kind, Vec3()), actions = actions.toList()) }
        override fun placeMarker(): Boolean { if (path) pick(MapPickKind.PATH, MapAction.ADD_BURN, MapAction.WARP); return path }
        override fun slideMarker(share: Double) { slid += share }
        override fun step(by: Int) { did += "step $by" }
        override fun choose(key: String) { did += "choose $key" }
        override fun act(action: MapAction) { did += "$action"; if (action == MapAction.ADD_BURN) { hasBurn = true; selection = MapSelection() } }
        override fun dismiss() { selection = MapSelection() }
        override fun nudge(row: BurnRow, metresPerSecond: Double) { nudged += metresPerSecond }
        override fun shift(seconds: Double) { shifted += seconds }
        override fun edited() { did += "sent" }
        override fun deleteBurn() { did += "delete"; hasBurn = false }
        override fun warpToBurn() { did += "warp" }
        override fun toggleAuto() { did += "auto" }
    }

    private val map = Map()
    private val tool = MapTool()
    private fun frames(count: Int, x: Float = 0f, y: Float = 0f) = repeat(count) { tool.tick(1 / 60.0, x, y, map) }
    private fun tap(vararg keys: MapKey) { for (k in keys) { tool.press(k, map, keys = false); frames(2); tool.release(k); frames(1) } }

    @Test fun `with no path to plan on nothing opens`() {
        map.path = false
        tool.toggle(map, keys = false)
        assertFalse(tool.isOpen)
        tool.card(map, keys = false)
        assertFalse(tool.isOpen)
    }

    @Test fun `held it speeds up, on the path and on a value`() {
        tool.toggle(map, keys = false)
        tap(MapKey.RIGHT)
        assertEquals(MapTool.TAP_SHARE, map.slid, 1e-9)
        tool.press(MapKey.RIGHT, map, keys = false)
        frames(60); val first = map.slid
        frames(60); val second = map.slid - first
        assertTrue("$first then $second", second > first * 2)
        tool.release(MapKey.RIGHT)
        tap(MapKey.DO)
        tool.press(MapKey.RIGHT, map, keys = false)
        frames(60); val soon = map.nudged
        frames(60); val later = map.nudged - soon
        assertTrue("$soon then $later", later > soon * 1.5)
        assertFalse("not sent till it's let go", "sent" in map.did)
        tool.release(MapKey.RIGHT); frames(1)
        assertTrue("sent" in map.did)
    }

    @Test fun `up and down pick a line round and round, and the shoulders the step of the kind picked`() {
        map.hasBurn = true
        tool.toggle(map, keys = false)
        assertEquals(BurnRow.PRO, tool.row)
        tap(MapKey.PREVIOUS, MapKey.PREVIOUS, MapKey.PREVIOUS, MapKey.RIGHT)
        assertEquals(0.1, map.nudged, 1e-9)
        tap(MapKey.DOWN, MapKey.DOWN, MapKey.DOWN, MapKey.NEXT, MapKey.NEXT, MapKey.LEFT)
        assertEquals(-600.0, map.shifted, 1e-9)
        assertEquals(0.1, tool.speedStep, 0.0)
        tap(MapKey.UP, MapKey.UP, MapKey.UP, MapKey.UP)
        assertEquals(BurnRow.AUTO, tool.row)
        // Buttons are side by side too.
        tap(MapKey.LEFT)
        assertEquals(BurnRow.WARP, tool.row)
        map.canWarp = false
        frames(1)
        assertEquals("one that's gone lets go", BurnRow.DELETE, tool.row)
    }

    @Test fun `the stick picks once a push and changes a value by how far`() {
        map.hasBurn = true
        tool.toggle(map, keys = false)
        frames(10, y = 1f)
        assertEquals(BurnRow.NRM, tool.row)
        frames(2)
        frames(30, x = 0.5f); val half = map.nudged; map.nudged = 0.0
        frames(30, x = 1f)
        assertEquals(4.0, map.nudged / half, 0.01)
        assertEquals("sideways picks nothing", BurnRow.NRM, tool.row)
    }

    @Test fun `it goes away with what it was on, and gives way to a mouse`() {
        map.hasBurn = true
        tool.toggle(map, keys = false)
        frames(5)
        map.pick(MapPickKind.WORLD, MapAction.FOCUS)
        frames(1)
        assertEquals(MapTool.Open.CARD, tool.open)
        map.dismiss()
        frames(200)
        assertFalse(tool.isOpen)
        tool.toggle(map, keys = false)
        map.hasBurn = false
        frames(200)
        assertFalse("the burn's done", tool.isOpen)
    }
}
