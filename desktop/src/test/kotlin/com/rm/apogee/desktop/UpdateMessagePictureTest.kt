package com.rm.apogee.desktop

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.ImageComposeScene
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Density
import com.rm.apogee.core.world.Protocol
import com.rm.apogee.core.world.VersionCheck
import com.rm.apogee.game.DiscoveredServer
import com.rm.apogee.game.HudState
import com.rm.apogee.game.ServerBrowser
import com.rm.apogee.net.ServerBeacon
import com.rm.apogee.ui.screens.FlightScreen
import com.rm.apogee.ui.screens.JoinGameScreen
import com.rm.apogee.ui.theme.ApogeeTheme
import kotlinx.coroutines.CoroutineScope
import org.jetbrains.skia.EncodedImageFormat
import org.junit.Test
import java.io.File

/** What a player sees when the game and the server don't match, in the join list and on being turned away, to build/looks-review. */
@OptIn(ExperimentalComposeUiApi::class)
class UpdateMessagePictureTest {
    private val out = File("../build/looks-review").apply { mkdirs() }

    private object Found : ServerBrowser {
        private fun game(name: String, protocol: Int, parts: String, release: Int) =
            DiscoveredServer(ServerBeacon(name, 45678, 2, protocol, parts, hostId = name, release = release).also { it.address = "10.0.0.5" }, 0)
        override val servers = listOf(
            game("Ada's Game", Protocol.VERSION, "mine", Protocol.RELEASE),
            game("Milo's Game", Protocol.VERSION + 1, "newer", Protocol.RELEASE + 1),
            game("Old Server", Protocol.VERSION, "older", 0),
        )
        override val scanning = true
        override fun start(scope: CoroutineScope) {}
        override fun stop() {}
        override fun reasonFor(server: DiscoveredServer) = server.incompatibilityReason("mine")
    }

    private fun save(name: String, width: Int, height: Int, content: @Composable () -> Unit) {
        val scene = ImageComposeScene(width, height, Density(2.625f)) { ApogeeTheme { Box(Modifier.fillMaxSize().background(Color(0xFF030308))) { content() } } }
        scene.render()
        File(out, "looks-update-$name.png").writeBytes(scene.render(500_000_000L).encodeToData(EncodedImageFormat.PNG)!!.bytes)
        scene.close()
    }

    @Test fun pictures() {
        for ((shape, size) in mapOf("phone" to (2400 to 1080), "square" to (1240 to 1080), "upright" to (1080 to 2400))) {
            save("list-$shape", size.first, size.second) {
                JoinGameScreen(Found, null, null, "", {}, 45678, {}, {}, playerName = "Pilot")
            }
            for ((side, reason) in mapOf("game" to VersionCheck.UPDATE_GAME, "server" to VersionCheck.UPDATE_SERVER, "both" to VersionCheck.UPDATE_BOTH)) {
                save("refused-$side-$shape", size.first, size.second) {
                    FlightScreen(
                        hud = HudState().apply { connecting = false; connectionError = reason }, controlOpacity = 1f, showDebugOverlay = false, leftHandMode = false,
                        onThrottleChange = {}, onAttitude = { _, _ -> }, onRoll = {}, onStage = {}, onToggleSas = {},
                        onToggleBrakes = {}, onToggleMap = {}, onJoin = {}, onExit = {},
                    )
                }
            }
        }
    }
}
