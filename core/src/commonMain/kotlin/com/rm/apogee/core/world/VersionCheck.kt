package com.rm.apogee.core.world

/** What to tell a player whose game and server can't play together, and which of the two to update. */
object VersionCheck {
    const val UPDATE_GAME = "Update the game to join. The server is newer."
    const val UPDATE_SERVER = "The server needs an update. The game is newer."
    /** The same release with different parts, ground or worlds, such as two test builds. */
    const val UPDATE_BOTH = "The game and the server don't match. Update both."

    /** Which side is older, by protocol, then release, then terrain. A release of 0 is 0.11.0 or older. */
    fun update(
        gameProtocol: Int, gameRelease: Int, serverProtocol: Int, serverRelease: Int,
        gameTerrain: Int = 0, serverTerrain: Int = 0,
    ): String {
        val game = compareValuesBy(
            Triple(gameProtocol, gameRelease, gameTerrain), Triple(serverProtocol, serverRelease, serverTerrain),
            { it.first }, { it.second }, { it.third },
        )
        return if (game < 0) UPDATE_GAME else if (game > 0) UPDATE_SERVER else UPDATE_BOTH
    }

    /**
     * A server's [reason] for turning this game away, in plain words. Servers up to 0.11.0 send
     * hashes and numbers for a mismatch, and are older than this game unless the protocol says not.
     */
    fun plain(reason: String): String {
        PROTOCOL.find(reason)?.let { found ->
            val server = found.groupValues[1].toIntOrNull() ?: return UPDATE_BOTH
            return update(gameProtocol = Protocol.VERSION, gameRelease = Protocol.RELEASE, serverProtocol = server, serverRelease = 0)
        }
        return if (OLD_MISMATCHES.any(reason::startsWith)) UPDATE_SERVER else reason
    }

    private val PROTOCOL = Regex("^Protocol mismatch: server speaks (\\d+)")
    private val OLD_MISMATCHES = listOf("Part catalogue mismatch", "Terrain mismatch", "Solar system mismatch")
}
