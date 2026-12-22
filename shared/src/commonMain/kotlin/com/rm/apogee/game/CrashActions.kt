package com.rm.apogee.game

/** What the crash card can offer, in the order it shows them. */
enum class CrashAction(val label: String) {
    REVERT("Revert to launch"),
    LOAD("Load save point"),
    RESTART("Restart tutorial"),
    FLY_ANOTHER("Pick another craft"),
    LEAVE("Leave");

    companion object {
        /** The ones that would work now, going by the same rules as the flight menu. */
        fun of(hud: HudState): List<CrashAction> = entries.filter {
            when (it) {
                REVERT -> hud.revertReady
                LOAD -> hud.loadReady
                RESTART -> hud.canRestart
                FLY_ANOTHER -> hud.ownedCraft > 0
                LEAVE -> true
            }
        }
    }
}
