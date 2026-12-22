package com.rm.apogee.render

import com.rm.apogee.core.math.Quat
import com.rm.apogee.core.math.Vec3

/**
 * Where a thing in the latest frame would have been in the one before, going by what it moves with:
 * the flown craft or the turning ground. Positions are round the world's centre, so even a parked
 * craft moves metres a frame, and something new has to be carried along with the rest.
 */
class FrameCarry {
    /** Turns the latest frame's ground back to the previous frame's. */
    private val back = Quat.identity()
    private val x = Vec3(); private val y = Vec3(); private val z = Vec3()
    private val craft = Vec3()
    private val craftBack = Vec3()
    private var hasCraft = false
    private val at = Vec3()

    /** The time between the two frames in the world's seconds, or real ones if that's longer. */
    private var seconds = 0.0

    fun set(previous: RenderFrame, latest: RenderFrame) {
        val before = previous.world; val now = latest.world
        if (before != null && now != null) back.setTo(before.bodyRotation * now.bodyRotation.conjugate()) else back.setTo(Quat.identity())
        back.rotate(Vec3.unitX(), x); back.rotate(Vec3.unitY(), y); back.rotate(Vec3.unitZ(), z)
        val from = previous.shadowFocus; val to = latest.shadowFocus
        hasCraft = from != null && to != null
        if (from != null && to != null) { craft.setTo(to); craftBack.setTo(from).subInPlace(to) }
        seconds = (latest.timestampNanos - previous.timestampNanos) / 1e9 * maxOf(1.0, now?.warp ?: 1.0)
    }

    /** Where [position] on the ground was in the previous frame, into [out]. */
    fun groundBefore(position: Vec3, out: Vec3): Vec3 {
        val px = position.x; val py = position.y; val pz = position.z
        return out.setTo(
            x.x * px + y.x * py + z.x * pz,
            x.y * px + y.y * py + z.y * pz,
            x.z * px + y.z * py + z.z * pz,
        )
    }

    /** Whether [previous] is near enough to be weather or scenery [item] a frame ago, not something else in its slot. */
    fun near(item: RenderItem, previous: RenderItem): Boolean {
        val most = FASTEST * seconds + 1.0
        return groundBefore(item.position, at).distanceTo(previous.position) <= most
    }

    /** [item] into [out], back where it would have been: with the craft if it's by it, or else with the ground. */
    fun before(item: RenderItem, out: RenderItem): RenderItem {
        out.refillFrom(item)
        if (hasCraft && item.key != 0L && !item.isWeather && item.position.distanceTo(craft) < BY_CRAFT) {
            out.position.addInPlace(craftBack)
        } else {
            groundBefore(item.position, out.position)
            out.rotation.setTo(back).mulInPlace(item.rotation)
        }
        return out
    }

    private companion object {
        /** Faster over the ground than any weather, in m/s. */
        const val FASTEST = 300.0
        const val BY_CRAFT = 300.0
    }
}
