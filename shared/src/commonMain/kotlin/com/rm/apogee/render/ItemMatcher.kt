package com.rm.apogee.render

/**
 * Pairs each item of a frame with itself in the frame before, for easing between them. It matches
 * by [RenderItem.key] where there is one, and otherwise by its place among the items with no key.
 * It's reused frame to frame, on the GL thread.
 *
 * Given a [FrameCarry], something with no match it can trust is matched to where it would have been
 * had it moved with the craft or the ground, so it's drawn as new and still in its place.
 */
class ItemMatcher {
    private val _partners = ArrayList<RenderItem?>()
    private val previousByKey = LongMap<RenderItem>(1024)
    private val previousUnkeyed = ArrayList<RenderItem>()

    /** Items to fill for the carried ones, used again each match. */
    private val carried = ArrayList<RenderItem>()
    private var carriedUsed = 0

    /** From the last [match]: each item's self in the last frame, or null. */
    val partners: List<RenderItem?> get() = _partners

    fun match(items: List<RenderItem>, previousItems: List<RenderItem>?, carry: FrameCarry? = null) {
        _partners.clear()
        carriedUsed = 0
        previousByKey.clear()
        previousUnkeyed.clear()
        if (previousItems != null) for (i in previousItems.indices) {
            val item = previousItems[i]
            if (item.key != 0L) previousByKey[item.key] = item else previousUnkeyed.add(item)
        }
        var unkeyed = 0
        for (i in items.indices) {
            val item = items[i]
            val previous = if (item.key != 0L) previousByKey[item.key] else previousUnkeyed.getOrNull(unkeyed++)
            val trusted = previous?.takeIf { carry == null || trusted(item, it, carry) }
            _partners.add(trusted ?: spawnPose(item, items) ?: carry?.before(item, spare()))
        }
    }

    /**
     * Whether [previous] really is [item] a frame ago. A key can pass to another shape as a part
     * changes, and weather uses its slots again. Blades that turn more than an eighth of a turn a
     * frame would be drawn cutting across their hub.
     */
    private fun trusted(item: RenderItem, previous: RenderItem, carry: FrameCarry): Boolean {
        if (previous.shape != item.shape) return false
        if (item.key == 0L || item.isWeather) return carry.near(item, previous)
        return kotlin.math.abs(previous.rotation dot item.rotation) > EIGHTH_TURN
    }

    private fun spare(): RenderItem {
        if (carriedUsed == carried.size) carried.add(RenderItemPool.blank())
        return carried[carriedUsed++]
    }

    private fun spawnPose(item: RenderItem, items: List<RenderItem>): RenderItem? {
        if (item.spawnReference == 0L) return null
        val before = previousByKey[item.spawnReference] ?: return null
        val current = items.firstOrNull { it.key == item.spawnReference } ?: return null
        val turn = before.rotation * current.rotation.conjugate()
        val position = turn.rotate(item.position.copy().subInPlace(current.position)).addInPlace(before.position)
        return RenderItem(item.shape, position, turn * item.rotation, item.color, item.caps, item.scale,
            item.ambient, item.wrap, item.key, item.decal, item.sky, item.curtain, item.orderedTransparency)
    }

    private companion object {
        /** The cosine of half of 45 degrees. */
        const val EIGHTH_TURN = 0.924
    }
}
