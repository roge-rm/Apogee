package com.rm.apogee.core.career

import com.rm.apogee.core.part.StockParts
import com.rm.apogee.core.weather.WeatherIntensity
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What a career is told to try next, and the one feat it can pin. */
class NextFeatsTest {
    private val tree = TechTree.stock

    private fun career(nodes: List<String> = emptyList(), feats: Map<Feat, Grade> = emptyMap()) =
        CareerState("p1", nodes = nodes, feats = feats.entries.associate { it.key.id to it.value.ordinal })

    private fun bronze(vararg feats: Feat) = feats.associateWith { Grade.BRONZE }
    private fun feats(state: CareerState) = NextFeats.pick(state).map { it.feat }

    @Test
    fun `every feat has one place in the order, after the ones it follows, with parts the tree gives`() {
        assertEquals(Feat.entries.toSet(), NextFeats.ORDER.map { it.feat }.toSet())
        assertEquals(Feat.entries.size, NextFeats.ORDER.size)
        val given = career(tree.nodes.map { it.id }).parts(tree)
        val seen = HashSet<Feat>()
        for (reach in NextFeats.ORDER) {
            assertTrue("${reach.feat} comes before ${reach.after - seen}", seen.containsAll(reach.after))
            for (part in reach.kits.flatMap { it.parts }) {
                assertTrue("no part $part", StockParts.catalog[part] != null)
                assertTrue("$part is never unlocked", part in given)
            }
            seen += reach.feat
        }
    }

    @Test
    fun `a new career starts on the rocket it can build`() {
        assertEquals(listOf(Feat.HOP, Feat.STAGING, Feat.SPACE), feats(career()))
        assertEquals("the pinned one is shown by itself", listOf(Feat.HOP, Feat.SPACE), NextFeats.pick(career(), besides = Feat.STAGING).map { it.feat })
    }

    @Test
    fun `midway it's one from each branch, easiest first, and none already earned`() {
        val state = career(
            listOf("tanks", "vacuum", "reentry", "flight", "rovers", "boats"),
            bronze(Feat.HOP, Feat.STAGING, Feat.SPACE, Feat.ORBIT, Feat.FIRST_FLIGHT, Feat.ROAD_TRIP),
        )
        val next = NextFeats.pick(state)
        assertEquals(listOf(Feat.SEAWORTHY, Feat.HOME_AGAIN, Feat.HIGH_FLYER), next.map { it.feat })
        assertTrue(next.all { it.grade == null })
        assertEquals("the same every time", next, NextFeats.pick(state))
    }

    @Test
    fun `nothing the unlocked parts can't do`() {
        // Space is done, but nothing here can reach orbit, so a medal fills in.
        val rockets = career(feats = bronze(Feat.HOP, Feat.STAGING, Feat.SPACE))
        assertEquals(listOf(NextFeat(Feat.STAGING, Grade.SILVER), NextFeat(Feat.SPACE, Grade.SILVER)), NextFeats.pick(rockets))
        assertTrue(Feat.ORBIT in feats(rockets.copy(nodes = listOf("tanks", "vacuum"))))
        // A boat's parts bring the harbour, and only the sea.
        assertTrue(feats(rockets.copy(nodes = listOf("boats"))).first() == Feat.SEAWORTHY)
        // The Moon wants legs and a bigger pad.
        val orbiter = career(listOf("tanks", "vacuum", "reentry"), bronze(Feat.HOP, Feat.STAGING, Feat.SPACE, Feat.ORBIT, Feat.HOME_AGAIN))
        assertTrue(Feat.TOUCHDOWN !in feats(orbiter))
        assertTrue(Feat.TOUCHDOWN !in feats(orbiter.copy(nodes = orbiter.nodes + "landing")))
        assertTrue(Feat.TOUCHDOWN in feats(orbiter.copy(nodes = orbiter.nodes + "landing" + "pad-2")))
    }

    @Test
    fun `an unlock is offered once the first rockets are done, and only while it's affordable`() {
        val rockets = career(feats = bronze(Feat.HOP, Feat.STAGING, Feat.SPACE))
        assertNull("nothing affordable", NextFeats.unlock(rockets.copy(insight = 9)))
        assertNull("three feats in reach already", NextFeats.unlock(career().copy(insight = 500)))
        // Balloons, planes, rovers and boats open one each. The easiest goes first.
        val next = NextFeats.unlock(rockets.copy(insight = 15))!!
        assertEquals("balloons", next.node.id)
        assertFalse(next.more)
        assertEquals(Feat.UP_AND_AWAY, next.feat)
        // Having that one, the next.
        val afloat = rockets.copy(insight = 15, nodes = listOf("balloons"), feats = rockets.feats + (Feat.UP_AND_AWAY.id to 0) + (Feat.LONG_FLOAT.id to 0))
        assertEquals("flight", NextFeats.unlock(afloat)!!.node.id)
    }

    @Test
    fun `the unlock opening the most feats wins, and one is always ready to buy`() {
        val state = career(
            listOf("tanks", "vacuum", "landing", "reentry"),
            bronze(Feat.HOP, Feat.STAGING, Feat.SPACE, Feat.ORBIT, Feat.HOME_AGAIN, Feat.AEROBRAKE),
        ).copy(insight = 60)
        val next = NextFeats.unlock(state)!!
        assertEquals("pad-2 opens two, balloons one", "pad-2", next.node.id)
        assertNull(state.blocker(tree, next.node))
    }

    @Test
    fun `with nothing opening a feat by itself it's the first step to one`() {
        // Ten insight and only the orbit left near: tanks, then an engine or a pad.
        val done = bronze(Feat.HOP, Feat.STAGING, Feat.SPACE, Feat.UP_AND_AWAY, Feat.LONG_FLOAT)
        val next = NextFeats.unlock(career(listOf("balloons"), done).copy(insight = 10))!!
        assertEquals("tanks", next.node.id)
        assertTrue("one of several", next.more)
        assertEquals(Feat.ORBIT, next.feat)
    }

    @Test
    fun `with one feat left the medals fill in, silver before gold`() {
        val all = tree.nodes.map { it.id }
        val done = Feat.entries.filter { it != Feat.CLOUD_CITY }.associateWith { Grade.GOLD } +
            mapOf(Feat.HOVER to Grade.SILVER, Feat.DIVE to Grade.BRONZE)
        assertEquals(
            listOf(NextFeat(Feat.CLOUD_CITY), NextFeat(Feat.HOVER, Grade.GOLD), NextFeat(Feat.DIVE, Grade.SILVER)),
            NextFeats.pick(career(all, done)),
        )
        val more = done + (Feat.UNDER_SAIL to Grade.BRONZE)
        assertEquals("the silvers first", listOf(Feat.CLOUD_CITY, Feat.UNDER_SAIL, Feat.DIVE), feats(career(all, more)))
    }

    @Test
    fun `a feat the weather setting never brings isn't offered`() {
        val done = Feat.entries.filter { it.weather == WeatherIntensity.CALM }.associateWith { Grade.GOLD }
        val state = career(tree.nodes.map { it.id }, done)
        fun offered(weather: WeatherIntensity) = NextFeats.pick(state, count = 10, weather = weather).map { it.feat }.toSet()
        assertEquals(emptySet<Feat>(), offered(WeatherIntensity.CALM))
        assertEquals(setOf(Feat.HAIL_RUN), offered(WeatherIntensity.NORMAL))
        // Dust storms, hurricanes, tsunamis and quakes do come on Wild, but seldom.
        assertEquals(setOf(Feat.HAIL_RUN), offered(WeatherIntensity.WILD))
        assertEquals(setOf(Feat.HAIL_RUN, Feat.DUST_DRIVE, Feat.STAND_FAST, Feat.RIDE_THE_WAVE, Feat.STORM_LANDING), offered(WeatherIntensity.EXTREME))
        // Nor its next medal.
        val bronze = state.copy(feats = Feat.entries.associate { it.id to 2 } + (Feat.STAND_FAST.id to 0))
        assertEquals(emptyList<NextFeat>(), NextFeats.pick(bronze, weather = WeatherIntensity.NORMAL))
        assertEquals(listOf(NextFeat(Feat.STAND_FAST, Grade.SILVER)), NextFeats.pick(bronze))
    }

    @Test
    fun `everything at gold leaves nothing to show`() {
        assertEquals(emptyList<NextFeat>(), NextFeats.pick(career(tree.nodes.map { it.id }, Feat.entries.associateWith { Grade.GOLD })))
    }

    @Test
    fun `everything earned in turn is reached with the whole tree`() {
        var state = career(tree.nodes.map { it.id })
        repeat(Feat.entries.size) {
            val next = NextFeats.pick(state).first()
            assertNull("stuck on medals with ${Feat.entries.count { f -> state.grade(f) == null }} left", next.grade)
            state = state.copy(feats = state.feats + (next.feat.id to 0))
        }
        assertTrue(Feat.entries.all { state.grade(it) != null })
    }

    @Test
    fun `a pin is kept for each career apart, and goes when it's earned`() {
        val pins = CareerPins.parse("").with("career", Feat.ORBIT).with("career-2", Feat.DIVE).with("10.0.0.5:4777", Feat.HOVER)
        val kept = CareerPins.parse(pins.toString())
        assertEquals(Feat.ORBIT, kept.pinned("career", career()))
        assertEquals(Feat.DIVE, kept.pinned("career-2", career()))
        assertEquals(Feat.HOVER, kept.pinned("10.0.0.5:4777", career()))
        assertNull(kept.pinned("career-3", career()))
        assertNull("earned", kept.pinned("career", career(feats = bronze(Feat.ORBIT))))
        val without = CareerPins.parse(kept.with("career", null).toString())
        assertNull(without.pinned("career", career()))
        assertEquals(Feat.DIVE, without.pinned("career-2", career()))
    }

    @Test
    fun `pins that make no sense are nothing pinned`() {
        for (text in listOf("", ",", "=", "career=", "=orbit", "career", "career=no-such-feat")) {
            assertNull(text, CareerPins.parse(text).pinned("career", career()))
        }
        // One from a later version isn't lost when another career changes its own.
        assertTrue("career=later" in CareerPins.parse("career=later").with("career-2", Feat.HOP).toString())
    }
}
