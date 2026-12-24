package com.rm.apogee.game

import com.rm.apogee.BuildInfo
import com.rm.apogee.core.world.Protocol
import com.rm.apogee.core.world.VersionCheck
import com.rm.apogee.net.ServerBeacon
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DiscoveredServerTest {
    private fun beacon(address: String, id: String = "abc", port: Int = 45678) =
        ServerBeacon("Pilot's Game", port, 1, 1, "hash", hostId = id).also { it.address = address }

    @Test
    fun oneGameOnTwoNetworksIsOneEntry() {
        assertEquals(DiscoveredServer(beacon("127.0.0.1"), 0).key, DiscoveredServer(beacon("10.0.0.5"), 0).key)
    }

    @Test
    fun twoGamesOfTheSameNameStayApart() {
        assertNotEquals(DiscoveredServer(beacon("10.0.0.5", "abc"), 0).key, DiscoveredServer(beacon("10.0.0.6", "def"), 0).key)
    }

    @Test
    fun keepsTheAddressOthersCanReach() {
        val lan = DiscoveredServer.heard(null, beacon("10.0.0.5"), 1)
        assertEquals("10.0.0.5", DiscoveredServer.heard(lan, beacon("127.0.0.1"), 2).beacon.address)
        val loop = DiscoveredServer.heard(null, beacon("127.0.0.1"), 1)
        assertEquals("10.0.0.5", DiscoveredServer.heard(loop, beacon("10.0.0.5"), 2).beacon.address)
    }

    @Test
    fun anOlderHostIsKnownByItsAddress() {
        assertNotEquals(DiscoveredServer(beacon("10.0.0.5", ""), 0).key, DiscoveredServer(beacon("10.0.0.6", ""), 0).key)
    }

    @Test
    fun aGameThatDoesntMatchSaysWhichSideToUpdate() {
        val version = Protocol.VERSION
        val release = Protocol.RELEASE
        fun told(protocol: Int, parts: String, release: Int) =
            DiscoveredServer(ServerBeacon("Pilot's Game", 1, 1, protocol, parts, release = release), 0).incompatibilityReason("mine")
        assertNull(told(version, "mine", release))
        assertNull("0.11.0 with the same parts", told(version, "mine", 0))
        assertEquals(VersionCheck.UPDATE_GAME, told(version + 1, "mine", 0))
        assertEquals(VersionCheck.UPDATE_SERVER, told(version - 1, "mine", 0))
        assertEquals(VersionCheck.UPDATE_SERVER, told(version, "other", 0))
        assertEquals(VersionCheck.UPDATE_GAME, told(version, "other", release + 1))
        assertEquals(VersionCheck.UPDATE_BOTH, told(version, "other", release))
    }

    @Test
    fun whatAnOldServerSaysIsPutPlainly() {
        assertEquals(VersionCheck.UPDATE_GAME, VersionCheck.plain("Protocol mismatch: server speaks ${Protocol.VERSION + 1}, client speaks ${Protocol.VERSION}"))
        assertEquals(VersionCheck.UPDATE_SERVER, VersionCheck.plain("Protocol mismatch: server speaks ${Protocol.VERSION - 1}, client speaks ${Protocol.VERSION}"))
        assertEquals(VersionCheck.UPDATE_SERVER, VersionCheck.plain("Part catalogue mismatch: server has a1, client has b2"))
        assertEquals("Wrong password", VersionCheck.plain("Wrong password"))
    }

    @Test
    fun theReleaseMatchesTheApps() = assertEquals(BuildInfo.VERSION_CODE / 10, Protocol.RELEASE)
}
