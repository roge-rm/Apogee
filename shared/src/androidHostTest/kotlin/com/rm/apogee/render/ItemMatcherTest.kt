package com.rm.apogee.render

import com.rm.apogee.core.math.Quat
import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.part.MeshSpec
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ItemMatcherTest {

    private val shape = MeshSpec.Cylinder(radius = 1.0, height = 2.0)

    private fun item(key: Long) = RenderItem(shape, Vec3(), Quat.identity(), floatArrayOf(1f, 1f, 1f, 1f), key = key)

    @Test
    fun `a flame lighting ahead of the craft doesn't shift its parts onto each other`() {
        val a0 = item(RenderItem.partKey(1, 11, 0)); val b0 = item(RenderItem.partKey(1, 22, 0))
        val cloud0 = item(0L)
        val a1 = item(a0.key); val b1 = item(b0.key); val cloud1 = item(0L)
        val flame = item(RenderItem.effectKey(31, 0))
        val matcher = ItemMatcher()
        // Last frame was a, b, cloud. This frame a flame comes first.
        matcher.match(listOf(flame, a1, b1, cloud1), listOf(a0, b0, cloud0))
        assertNull("new this frame: nothing to ease from", matcher.partners[0])
        assertSame(a0, matcher.partners[1])
        assertSame(b0, matcher.partners[2])
        assertSame("the unkeyed keep their own order", cloud0, matcher.partners[3])
    }

    @Test
    fun `a part gone this frame leaves the rest matched to themselves`() {
        val a0 = item(RenderItem.partKey(1, 11, 0)); val b0 = item(RenderItem.partKey(1, 22, 0)); val c0 = item(RenderItem.partKey(1, 33, 0))
        val matcher = ItemMatcher()
        val b1 = item(b0.key); val c1 = item(c0.key)
        matcher.match(listOf(b1, c1), listOf(a0, b0, c0))
        assertSame(b0, matcher.partners[0])
        assertSame(c0, matcher.partners[1])
    }

    private val colour = floatArrayOf(1f, 1f, 1f, 1f)

    private fun frame(at: Long, craft: Vec3, turn: Quat) = RenderFrame(0, at, craft, Quat.identity(), 1.0, emptyList(), shadowFocus = craft, world = WorldView(
        radius = 6.0e5, atmosphereHeight = 0.0, atmosphereScaleHeight = 1.0, sunDirection = Vec3(1.0, 0.0, 0.0),
        homeDirection = Vec3(1.0, 0.0, 0.0), cameraAltitude = 0.0, bodyRotation = turn, maxElevation = 0.0,
    ))

    // The craft goes 30 m along while the ground turns 2 m under it.
    private val turn = Quat.fromAxisAngle(Vec3.unitZ(), 2.0 / 6.0e5)
    private val craft0 = Vec3(6.0e5, 0.0, 0.0)
    private val craft1 = Vec3(6.0e5, 30.0, 0.0)
    private val carry = FrameCarry().also { it.set(frame(0L, craft0, Quat.identity()), frame(16_666_667L, craft1, turn)) }

    @Test
    fun `something new by the craft moves with it, and new weather with the ground`() {
        val flame = RenderItem(shape, craft1.copy().addInPlace(Vec3(0.0, -3.0, 0.0)), Quat.identity(), colour, key = RenderItem.effectKey(31, 0))
        val puff = RenderItem(shape, craft1.copy(), turn, colour, key = RenderItem.cloudKey(5, 1))
        val matcher = ItemMatcher()
        matcher.match(listOf(flame, puff), emptyList(), carry)
        assertTrue(matcher.partners[0]!!.position.distanceTo(Vec3(6.0e5, -3.0, 0.0)) < 1e-6)
        assertTrue("${matcher.partners[1]!!.position}", matcher.partners[1]!!.position.distanceTo(Vec3(6.0e5, 28.0, 0.0)) < 1e-3)
    }

    @Test
    fun `a weather slot used again, a changed shape and fast blades snap in place`() {
        val puff = RenderItem(shape, Vec3(6.0e5, 502.0, 0.0), turn, colour, key = RenderItem.cloudKey(5, 1))
        val elsewhere = RenderItem(shape, Vec3(6.0e5, 100.0, 0.0), Quat.identity(), colour, key = puff.key)
        val drifted = RenderItem(shape, Vec3(6.0e5, 499.0, 0.0), Quat.identity(), colour, key = puff.key)
        val matcher = ItemMatcher()
        matcher.match(listOf(puff), listOf(elsewhere), carry)
        assertTrue(matcher.partners[0]!!.position.distanceTo(Vec3(6.0e5, 500.0, 0.0)) < 1e-2)
        matcher.match(listOf(puff), listOf(drifted), carry)
        assertSame(drifted, matcher.partners[0])

        val key = RenderItem.partKey(1, 11, 0)
        val other = RenderItem(MeshSpec.Sphere(1.0), craft0.copy(), Quat.identity(), colour, key = key)
        val blade0 = RenderItem(shape, craft0.copy(), Quat.identity(), colour, key = key)
        val blade1 = RenderItem(shape, craft1.copy(), Quat.fromAxisAngle(Vec3.unitX(), 2.0), colour, key = key)
        for (before in listOf(other, blade0)) {
            matcher.match(listOf(blade1), listOf(before), carry)
            assertTrue(matcher.partners[0]!!.position.distanceTo(craft0) < 1e-6)
            assertTrue(kotlin.math.abs(matcher.partners[0]!!.rotation dot blade1.rotation) > 1 - 1e-9)
        }
    }
}
