package com.rm.apogee.game

import org.junit.Assert.assertFalse
import org.junit.Test

class HudResetTest {
    @Test
    fun `nothing open carries over into the next flight`() {
        val hud = HudState()
        val opened: Map<String, HudState.() -> Unit> = mapOf(
            "chat" to { chatOpen = true },
            "craft list" to { craftListOpen = true },
            "flight menu" to { exitMenuOpen = true },
            "retire" to { retireAsked = true },
            "tour" to { tourOpen = true },
            "program" to { programOpen = true },
            "logbook" to { logbookOpen = true },
            "SAS list" to { sasPickerOpen = true },
            "warp list" to { warpPickerOpen = true },
            "light list" to { lightPickerOpen = true },
            "status" to { statusOpen = HudState.STATUS_CREW },
        )
        for ((name, open) in opened) {
            hud.open()
            hud.reset()
            assertFalse(name, hud.panelOpen || hud.chatOpen)
        }
    }
}
