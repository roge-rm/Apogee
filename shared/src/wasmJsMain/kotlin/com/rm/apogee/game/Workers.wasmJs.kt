package com.rm.apogee.game

import com.rm.apogee.core.runBackgroundWork
import com.rm.apogee.net.Transport
import com.rm.apogee.server.GameServer
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers

actual fun workerPool(name: String, threads: Int): CoroutineDispatcher = BUILDERS

actual val BUILDERS: CoroutineDispatcher get() = slices.rest

actual val GROUND_BUILDERS: CoroutineDispatcher get() = slices.ground

private val slices = SliceQueue({ (now() * 1e6).toLong() }, ::wake)

/** When building last had a turn, and whether a timer's set to give it one. In ms. */
private var lastTurn = 0.0
private var waking = false

/**
 * Does about [budgetMillis] of waiting building, the ground craft stand on first. Called each frame
 * drawn.
 */
fun buildInSlices(budgetMillis: Double) {
    val started = now()
    lastTurn = started
    runBackgroundWork(budgetMillis * (1.0 - LEFT_SHARE))
    slices.run(((budgetMillis - (now() - started)).coerceAtLeast(budgetMillis * LEFT_SHARE) * 1e6).toLong())
}

/** What's always left of a turn for the drawn ground, the sea and the sky. */
private const val LEFT_SHARE = 0.25

/** Keeps building going while no frames are drawn. */
private fun wake() {
    if (waking) return
    waking = true
    after(IDLE_MILLIS) {
        waking = false
        if (now() - lastTurn >= IDLE_MILLIS) buildInSlices(IDLE_BUDGET_MILLIS)
        if (!slices.isEmpty) wake()
    }
}

private const val IDLE_MILLIS = 60
private const val IDLE_BUDGET_MILLIS = 12.0

private fun now(): Double = js("performance.now()")

private fun after(millis: Int, block: () -> Unit): Unit = js("{ setTimeout(block, millis); }")

actual fun serverThread(): CoroutineDispatcher = Dispatchers.Default

actual fun frameThread(): CoroutineDispatcher = Dispatchers.Default

actual class Worker actual constructor(name: String) {
    private val background = com.rm.apogee.core.Background(name)
    actual fun execute(task: () -> Unit) = background.execute(task)
}

actual fun openToNetwork(server: GameServer, scope: CoroutineScope, serverName: String, catalogHash: String, locked: Boolean): NetworkHost? = null

actual suspend fun connectTo(host: String, port: Int): Result<Transport> =
    Result.failure(UnsupportedOperationException("Joining games isn't possible from a browser"))
