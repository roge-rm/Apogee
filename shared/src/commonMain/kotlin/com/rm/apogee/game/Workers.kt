package com.rm.apogee.game

import com.rm.apogee.server.GameServer
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import com.rm.apogee.net.Transport

/**
 * A pool of [threads] named [name] for background building, just below normal priority. In a
 * browser there's one thread, so it's [BUILDERS].
 */
expect fun workerPool(name: String, threads: Int): CoroutineDispatcher

/**
 * The shared pool, for building that isn't the ground. In a browser it's done in slices, a few
 * milliseconds a frame (see [SliceQueue]).
 */
expect val BUILDERS: CoroutineDispatcher

/** The same for the ground, which goes first in a browser. */
expect val GROUND_BUILDERS: CoroutineDispatcher

/**
 * The thread a hosted game's server ticks on. It's its own, ahead of the drawing helpers, so a tick
 * never waits behind sea or ground being built.
 */
expect fun serverThread(): CoroutineDispatcher

/**
 * The thread frames are built on, and the flown craft's own physics with them. Like the server's,
 * it's its own and up with the display, so the frame never waits in the shared pool.
 */
expect fun frameThread(): CoroutineDispatcher

/** One background thread named [name], for jobs run one after another. */
expect class Worker(name: String) {
    fun execute(task: () -> Unit)
}

/** A game opened to the network: the port it's reached on, and how to close it again. */
class NetworkHost(val port: Int, val stop: () -> Unit)

/**
 * Opens [server] to the network and announces it as [serverName], or null where there's no network
 * to open it to (a browser).
 */
expect fun openToNetwork(server: GameServer, scope: CoroutineScope, serverName: String, catalogHash: String, locked: Boolean = false): NetworkHost?

/** A connection to a game hosted at [host]:[port], or a failure (always, in a browser). */
expect suspend fun connectTo(host: String, port: Int): Result<Transport>
