package com.rm.apogee.desktop

import com.rm.apogee.core.math.Vec3
import com.rm.apogee.game.CloudScene
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.suspendCoroutineUninterceptedOrReturn
import kotlinx.coroutines.runBlocking

/** Lists a [scene]'s clouds on the test's own thread, for a camera and time of its choosing. */
internal class CloudLists(private val scene: CloudScene) {
    private val list = method("list", Vec3::class.java, java.lang.Double.TYPE, java.lang.Double.TYPE,
        java.lang.Double.TYPE, java.lang.Boolean.TYPE, Continuation::class.java)
    private val merged = method("merged", List::class.java, List::class.java, Vec3::class.java)
    private val lobes = scene.javaClass.getDeclaredField("lobes").also { it.isAccessible = true }

    /** The clouds from [inner] to [reach] metres round [camera]. */
    fun list(camera: Vec3, time: Double, inner: Double, reach: Double): List<*> = runBlocking {
        suspendCoroutineUninterceptedOrReturn<Any?> { list.call(camera, time, inner, reach, false, it) } as List<*>
    }

    /** The [near] and [far] listings as one, as the scene joins them. */
    fun merged(near: List<*>, far: List<*>, camera: Vec3): List<*> = merged.call(near, far, camera) as List<*>

    /** Gives the scene [listed] to draw. */
    fun show(listed: List<*>) = lobes.set(scene, listed)

    private fun method(name: String, vararg takes: Class<*>): Method =
        scene.javaClass.getDeclaredMethod(name, *takes).also { it.isAccessible = true }

    private fun Method.call(vararg with: Any?): Any? =
        try { invoke(scene, *with) } catch (e: InvocationTargetException) { throw e.targetException }
}
