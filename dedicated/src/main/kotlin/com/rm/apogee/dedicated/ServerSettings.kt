package com.rm.apogee.dedicated

import java.io.File

/**
 * The standalone server's settings, read from environment variables since it's meant to run in a
 * container. The world and craft live in [stateDirectory], written by the server.
 */
class ServerSettings(
    val serverName: String,
    val port: Int,
    val stateDirectory: File,
    val controlSocket: File?,
    val autosaveSeconds: Int,
    val lanDiscovery: Boolean,
    val tickHz: Int,
    val snapshotHz: Int,
    val maxPlayers: Int,
) {
    val worldFile: File get() = File(stateDirectory, "world.json")

    /**
     * Beside the control socket, and there only while the world is being played, for a container's
     * healthcheck. The socket is up for a refused world too. Null with no control channel.
     */
    val readyFile: File? get() = controlSocket?.let { File(it.absoluteFile.parentFile, "ready") }

    fun describe(): String = buildString {
        appendLine("  name        $serverName")
        appendLine("  port        $port")
        appendLine("  state       ${stateDirectory.absolutePath}")
        appendLine("  control     ${controlSocket?.absolutePath ?: "(disabled)"}")
        appendLine("  autosave    ${if (autosaveSeconds > 0) "${autosaveSeconds}s" else "off"}")
        appendLine("  discovery   ${if (lanDiscovery) "on" else "off"}")
        appendLine("  tick rate   ${tickHz}Hz, snapshots ${snapshotHz}Hz")
        append("  max players ${if (maxPlayers > 0) maxPlayers.toString() else "unlimited"}")
    }

    companion object {
        fun fromEnvironment(env: Map<String, String> = System.getenv()): ServerSettings {
            fun text(key: String, fallback: String) = env[key]?.takeIf { it.isNotBlank() } ?: fallback
            fun number(key: String, fallback: Int) = env[key]?.toIntOrNull() ?: fallback
            fun flag(key: String, fallback: Boolean) = when (env[key]?.lowercase()) {
                null, "" -> fallback
                "0", "false", "no", "off" -> false
                else -> true
            }

            val stateDirectory = File(text("APOGEE_STATE_DIR", "./state"))
            val socketPath = text("APOGEE_CONTROL_SOCKET", "")

            return ServerSettings(
                serverName = text("APOGEE_SERVER_NAME", "Apogee Server"),
                port = number("APOGEE_PORT", DEFAULT_PORT),
                stateDirectory = stateDirectory,
                // Unset means no control channel, the right default from a terminal.
                controlSocket = socketPath.takeIf { it.isNotBlank() }?.let { File(it) },
                autosaveSeconds = number("APOGEE_AUTOSAVE_SECONDS", 60),
                lanDiscovery = flag("APOGEE_LAN_DISCOVERY", true),
                tickHz = number("APOGEE_TICK_HZ", 60),
                snapshotHz = number("APOGEE_SNAPSHOT_HZ", 20),
                maxPlayers = number("APOGEE_MAX_PLAYERS", 0),
            )
        }

        const val DEFAULT_PORT = 45_678
    }
}
