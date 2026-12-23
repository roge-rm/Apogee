package com.rm.apogee.dedicated

import com.rm.apogee.core.part.StockParts
import com.rm.apogee.core.world.Protocol
import com.rm.apogee.core.world.World
import com.rm.apogee.core.world.WorldStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import java.util.concurrent.CountDownLatch

/**
 * Reads the saved world in [store] into [world]. Gives why it can't be played, or null if it can.
 * A refused world's files are as they were, and mustn't be saved over.
 */
internal fun openWorld(store: WorldStore, world: World, log: LogRing): String? {
    when (val opened = store.open()) {
        WorldStore.Opened.Nothing -> log.info("No saved world at ${store.path}; starting a new one")
        WorldStore.Opened.SetAside -> log.warn("The world at ${store.path} couldn't be read. It's kept beside it as .unreadable; starting a new one")
        is WorldStore.Opened.Newer -> return "The world at ${store.path} is from a newer version. Update the server to run it"
        WorldStore.Opened.Stuck -> return "The world at ${store.path} couldn't be read or moved aside"
        is WorldStore.Opened.Loaded -> {
            opened.warning?.let { log.warn(it) }
            val problems = world.restore(opened.save)
            problems.forEach { log.warn(it) }
            // Craft this build has no parts for are left out, so keep the save that has them.
            if (world.vessels.size < opened.save.vessels.size && !store.keepCopy()) {
                return "The world at ${store.path} has craft this version can't open, and a copy of it couldn't be kept"
            }
            log.info(
                "Loaded world: ${world.vessels.size} craft, " +
                    "universe time ${"%.0f".format(world.time)}s"
            )
        }
    }
    return null
}

/** The control channel for a world that isn't played: it says [why] and can be stopped, and that's all. */
internal class RefusedWorld(
    private val settings: ServerSettings,
    private val log: LogRing,
    private val why: String,
    private val onStop: () -> Unit,
) : ControlServer.ControlHandler {
    override fun status(): Map<String, JsonElement> = mapOf(
        "running" to JsonPrimitive(false),
        "reason" to JsonPrimitive(why),
        "serverName" to JsonPrimitive(settings.serverName),
        "protocolVersion" to JsonPrimitive(Protocol.VERSION),
        "catalogHash" to JsonPrimitive(StockParts.catalog.contentHash),
        "worldPath" to JsonPrimitive(settings.worldFile.absolutePath),
    )

    override fun players(): List<Map<String, JsonElement>> = emptyList()

    override fun logLines(count: Int): List<String> = log.recent(count).map { it.toString() }

    // The channel answers these with the reason.
    override fun saveNow(): Map<String, JsonElement> = throw IllegalStateException(why)
    override fun broadcast(text: String): Unit = throw IllegalStateException(why)
    override fun kick(playerName: String): Boolean = throw IllegalStateException(why)

    override fun requestStop() {
        log.info("Stop requested over the control channel")
        onStop()
    }
}

/**
 * Logs [why] and stays up, only answering the control channel, until told to stop. Exiting would
 * only get it restarted.
 */
internal fun waitForStop(settings: ServerSettings, log: LogRing, why: String) {
    log.error(why)
    val stopped = CountDownLatch(1)
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val control = settings.controlSocket?.let { ControlServer(it, RefusedWorld(settings, log, why) { stopped.countDown() }, log) }
    runCatching { control?.start(scope) }.onFailure { log.error("Couldn't open the control socket: ${it.message}") }
    Runtime.getRuntime().addShutdownHook(
        Thread {
            control?.stop()
            log.info("Stopped")
            // A stop that was asked for isn't a failure.
            Runtime.getRuntime().halt(0)
        }
    )
    stopped.await()
    control?.stop()
    scope.cancel()
}
