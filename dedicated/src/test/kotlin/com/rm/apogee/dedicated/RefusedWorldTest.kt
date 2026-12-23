package com.rm.apogee.dedicated

import com.rm.apogee.core.FileFolder
import com.rm.apogee.core.Folder
import com.rm.apogee.core.craft.StockCraft
import com.rm.apogee.core.part.StockParts
import com.rm.apogee.core.world.World
import com.rm.apogee.core.world.WorldSave
import com.rm.apogee.core.world.WorldStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.util.concurrent.TimeUnit

/** A world the server won't play: left as it was, with the control channel saying why. */
class RefusedWorldTest {
    @get:Rule
    val folder = TemporaryFolder()

    private val catalog = StockParts.catalog

    @Test
    fun `craft with unknown parts and no copy of them refuses the world`() {
        val files = FileFolder(folder.newFolder("state"))
        val world = World.default(catalog)
        world.spawnAtSite(StockCraft.wayfarer(catalog), World.launchSites.first())
        WorldStore(files, "world.json").save(world.save()).getOrThrow()
        files.write("world.json", files.read("world.json")!!.replace("\"${world.vessels.first().design.parts.first().partId}\"", "\"no-such-part\""))
        val before = files.read("world.json")

        val full = object : Folder by files {
            override fun write(name: String, text: String): Unit = throw java.io.IOException("No room")
        }
        val why = openWorld(WorldStore(full, "world.json"), World.default(catalog), LogRing())
        assertNotNull(why)
        assertTrue(why!!, "couldn't be kept" in why)
        assertEquals(before, files.read("world.json"))

        // With room for the copy it's played.
        assertNull(openWorld(WorldStore(files, "world.json"), World.default(catalog), LogRing()))
        assertEquals(before, files.read("world.json.kept"))
    }

    @Test
    fun `a refused server says why, plays nothing, isn't ready, and stops when told`() {
        val state = folder.newFolder("state")
        val newer = """{ "formatVersion": ${WorldSave.FORMAT_VERSION + 1}, "universeTime": 5.0 }"""
        File(state, "world.json").writeText(newer)
        val run = folder.newFolder("run")
        // As a crash leaves it.
        File(run, "ready").writeText("")
        serve(state, run) { server, socket ->
            val status = call(socket, "status")
            assertTrue(status["ok"]!!.jsonPrimitive.boolean)
            assertFalse(status["running"]!!.jsonPrimitive.boolean)
            assertTrue("newer version" in status["reason"]!!.jsonPrimitive.content)
            for (command in listOf(arrayOf("save"), arrayOf("chat", "hello"), arrayOf("kick", "Alice"))) {
                val reply = call(socket, *command)
                assertFalse(command[0], reply["ok"]!!.jsonPrimitive.boolean)
                assertTrue("newer version" in reply["error"]!!.jsonPrimitive.content)
            }
            assertTrue("newer version" in call(socket, "log", "50")["lines"].toString())
            assertFalse("would look healthy", File(run, "ready").exists())

            assertTrue(call(socket, "stop")["ok"]!!.jsonPrimitive.boolean)
            assertTrue("still running", server.waitFor(20, TimeUnit.SECONDS))
            assertEquals(0, server.exitValue())
        }
        assertEquals(newer, File(state, "world.json").readText())
        assertEquals(listOf("world.json"), state.list()!!.toList())
    }

    @Test
    fun `a server playing its world is ready until it stops`() {
        val run = folder.newFolder("run")
        serve(folder.newFolder("state"), run) { server, socket ->
            val ready = File(run, "ready")
            val until = System.nanoTime() + 20_000_000_000L
            while (!ready.exists() && System.nanoTime() < until) Thread.sleep(20)
            assertTrue(ready.exists())
            assertTrue(call(socket, "status")["running"]!!.jsonPrimitive.boolean)
            call(socket, "stop")
            assertTrue("still running", server.waitFor(20, TimeUnit.SECONDS))
            assertFalse(ready.exists())
        }
    }

    /** The real server in a process of its own, on a free port, once its control socket answers. */
    private fun serve(state: File, run: File, test: (Process, File) -> Unit) {
        val socket = File(run, "control.sock")
        val port = java.net.ServerSocket(0).use { it.localPort }
        val output = File(folder.root, "server.log")
        val server = ProcessBuilder(
            File(System.getProperty("java.home"), "bin/java").path, "-cp", System.getProperty("java.class.path"), "com.rm.apogee.dedicated.MainKt",
        ).apply {
            environment() += mapOf(
                "APOGEE_STATE_DIR" to state.path, "APOGEE_CONTROL_SOCKET" to socket.path,
                "APOGEE_PORT" to "$port", "APOGEE_LAN_DISCOVERY" to "0",
            )
        }.redirectErrorStream(true).redirectOutput(output).start()
        try {
            val until = System.nanoTime() + 30_000_000_000L
            while (runCatching { call(socket, "status") }.isFailure) {
                assertTrue("no control socket:\n${output.readText()}", server.isAlive && System.nanoTime() < until)
                Thread.sleep(50)
            }
            test(server, socket)
        } finally {
            server.destroyForcibly().waitFor()
        }
    }

    private fun call(socket: File, vararg args: String): JsonObject =
        SocketChannel.open(StandardProtocolFamily.UNIX).use {
            it.connect(UnixDomainSocketAddress.of(socket.toPath()))
            Channels.newWriter(it, Charsets.UTF_8).apply { write(args.joinToString("\t") + "\n"); flush() }
            Json.parseToJsonElement(Channels.newReader(it, Charsets.UTF_8).buffered().readLine()) as JsonObject
        }
}
