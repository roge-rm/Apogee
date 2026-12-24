package com.rm.apogee.core.career

import com.rm.apogee.core.weather.WeatherIntensity

/** A feat to try next. [grade] is the medal to go for when it's been done already, otherwise null. */
data class NextFeat(val feat: Feat, val grade: Grade? = null)

/** An unlock worth getting next, and the easiest feat it leads to. [more] is whether that takes other unlocks too. */
data class NextUnlock(val node: TechNode, val feat: Feat, val more: Boolean = false)

/**
 * Picks the feats a career is ready for, easiest first. Only from what the career has done and
 * unlocked, so the same career always gets the same ones.
 */
object NextFeats {
    const val COUNT = 3

    /** Parts that can do a feat between them, and the facility levels a craft of them needs. */
    class Kit(val parts: List<String> = emptyList(), val pad: Int = 0, val hangar: Int = 0, val harbour: Int = 0)

    /** What makes [feat] reachable: every feat in [after] done, and any one of [kits]. */
    class Reach(val feat: Feat, val after: List<Feat>, val kits: List<Kit>)

    private fun kit(vararg parts: String, pad: Int = 0, hangar: Int = 0, harbour: Int = 0) = Kit(parts.toList(), pad, hangar, harbour)
    private fun reach(feat: Feat, vararg kits: Kit, after: List<Feat> = emptyList()) = Reach(feat, after, kits.toList())

    /** Every feat once, easiest first. */
    val ORDER: List<Reach> = listOf(
        reach(Feat.HOP, kit("engine-ember", "chute-canopy")),
        reach(Feat.STAGING, kit("engine-ember", "decoupler-ring")),
        reach(Feat.SPACE, kit("engine-ember", "decoupler-ring")),
        reach(Feat.UP_AND_AWAY, kit("balloon-small")),
        reach(Feat.FIRST_FLIGHT, kit("engine-zephyr", "wing-swept", "wheel-gear-main", hangar = 1)),
        reach(Feat.ROAD_TRIP, kit("wheel-small", "cab-open")),
        reach(Feat.SEAWORTHY, kit("hull-skiff", harbour = 1)),
        reach(Feat.ORBIT, kit("engine-vesper"), kit("tank-cask4", pad = 2), after = listOf(Feat.SPACE)),
        reach(Feat.HOME_AGAIN, kit("shield-halo"), after = listOf(Feat.ORBIT)),
        reach(Feat.HIGH_FLYER, kit("engine-zephyr", hangar = 1), after = listOf(Feat.FIRST_FLIGHT)),
        reach(Feat.LONG_HAUL, kit("engine-zephyr", hangar = 1), after = listOf(Feat.FIRST_FLIGHT)),
        reach(Feat.UNDER_SAIL, kit("sail-sloop", harbour = 1)),
        reach(Feat.HOVER, kit("rotor-main", hangar = 1)),
        reach(Feat.HAIL_RUN, kit("engine-zephyr", hangar = 1), after = listOf(Feat.FIRST_FLIGHT)),
        reach(Feat.LONG_FLOAT, kit("balloon-small"), after = listOf(Feat.UP_AND_AWAY)),
        reach(Feat.DIVE, kit("pod-pearl", "ballast-trim", harbour = 1)),
        reach(Feat.SEAFLOOR, kit("pod-pearl", "ballast-trim", harbour = 1), after = listOf(Feat.DIVE)),
        reach(Feat.BLUE_WATER, kit("hull-skiff", harbour = 1), after = listOf(Feat.SEAWORTHY)),
        reach(Feat.TOUCHDOWN, kit("leg-stilt", pad = 2), after = listOf(Feat.ORBIT)),
        reach(Feat.MOONWALK, kit(pad = 2), after = listOf(Feat.TOUCHDOWN)),
        reach(Feat.SUPERSONIC, kit("engine-zephyr", "engine-ember", hangar = 1), after = listOf(Feat.HIGH_FLYER)),
        reach(Feat.RENDEZVOUS, kit("rcs-nudge"), after = listOf(Feat.ORBIT)),
        reach(Feat.RESCUE, kit(), after = listOf(Feat.RENDEZVOUS)),
        reach(Feat.SURVEY, kit("scanner-survey"), after = listOf(Feat.ORBIT)),
        reach(Feat.AEROBRAKE, kit("shield-halo"), after = listOf(Feat.HOME_AGAIN)),
        reach(Feat.GRAVITY_ASSIST, kit(pad = 2), after = listOf(Feat.ORBIT)),
        reach(Feat.DOCK_ORBIT, kit("dock-port"), kit("dock-port-small"), after = listOf(Feat.RENDEZVOUS)),
        reach(Feat.PRECISION_LANDING, kit("leg-stilt", pad = 2), after = listOf(Feat.TOUCHDOWN)),
        reach(Feat.ROVER_OFF_WORLD, kit("wheel-small", pad = 2), after = listOf(Feat.TOUCHDOWN)),
        reach(Feat.OUTPOST, kit("base-core", pad = 2), after = listOf(Feat.TOUCHDOWN)),
        reach(Feat.STAND_FAST, kit(), after = listOf(Feat.ORBIT)),
        reach(Feat.RIDE_THE_WAVE, kit("hull-skiff", harbour = 1), after = listOf(Feat.SEAWORTHY)),
        reach(Feat.STORM_LANDING, kit("engine-zephyr", hangar = 1), after = listOf(Feat.LONG_HAUL)),
        reach(Feat.DUST_DRIVE, kit("wheel-small", pad = 3), after = listOf(Feat.TOUCHDOWN, Feat.ROAD_TRIP)),
        reach(Feat.SEA_STEAD, kit("deck-sea", "pontoon", harbour = 1)),
        reach(Feat.UNDER_TOW, kit("winch-tow", harbour = 2), after = listOf(Feat.SEAWORTHY)),
        reach(Feat.TALL_SHIP, kit("sail-schooner", harbour = 2), kit("sail-square", harbour = 2), after = listOf(Feat.UNDER_SAIL)),
        reach(Feat.RELAY, kit("dish-beacon", "probe-mote"), after = listOf(Feat.ORBIT)),
        reach(Feat.HEAVY_LIFT, kit("tank-broad4", "engine-forge", pad = 3), after = listOf(Feat.ORBIT)),
        reach(Feat.GLIDE_HOME, kit("wing-delta", "cockpit-kestrel", hangar = 1), after = listOf(Feat.SPACE, Feat.FIRST_FLIGHT)),
        reach(Feat.REFUEL_OFF_WORLD, kit("drill-auger", "converter-small", pad = 2), after = listOf(Feat.TOUCHDOWN)),
        reach(Feat.DECK_LANDING, kit("deck-flight", "wheel-gear-main", hangar = 1, harbour = 2), after = listOf(Feat.FIRST_FLIGHT)),
        reach(Feat.VENTS, kit("hull-nautilus", harbour = 1), after = listOf(Feat.SEAFLOOR)),
        reach(Feat.SEA_FLOOR_BASE, kit("base-footing-sea", harbour = 1), after = listOf(Feat.DIVE)),
        reach(Feat.ABYSS, kit("pod-abyss", harbour = 1), after = listOf(Feat.DIVE)),
        reach(Feat.ALIEN_SKIES, kit("balloon-small", pad = 3), kit("rotor-main", pad = 3), after = listOf(Feat.TOUCHDOWN)),
        reach(Feat.ALIEN_SEA, kit("hull-skiff", pad = 3), after = listOf(Feat.TOUCHDOWN)),
        reach(Feat.ALIEN_DEEP, kit("pod-pearl", "ballast-trim", pad = 3), after = listOf(Feat.TOUCHDOWN, Feat.DIVE)),
        reach(Feat.CLOUD_CITY, kit("deck-sky", pad = 3), after = listOf(Feat.TOUCHDOWN)),
        reach(Feat.GRAND_TOUR, kit(), after = listOf(Feat.TOUCHDOWN, Feat.HOME_AGAIN)),
    )

    /** Whether [feat] is listed in [state]'s career. All are but the Grand Tour, which waits for what it comes after. */
    fun listed(state: CareerState, feat: Feat): Boolean =
        feat != Feat.GRAND_TOUR || state.grade(feat) != null || ORDER.first { it.feat == feat }.after.all { state.grade(it) != null }

    /**
     * Up to [count] feats for [state] to try next: unearned ones in reach, one from each branch
     * before a second from any. With too few of those, medals still to be won fill in. [besides]
     * is left out, being shown already, and so are those [weather] seldom or never brings.
     */
    fun pick(state: CareerState, tree: TechTree = TechTree.stock, count: Int = COUNT, besides: Feat? = null, weather: WeatherIntensity = WeatherIntensity.EXTREME): List<NextFeat> {
        val fresh = fresh(state, tree, weather).filter { it != besides }.map { NextFeat(it) }
        // The next medal up, silvers before golds.
        val medals = ORDER.mapNotNull { reach ->
            val had = state.grade(reach.feat)
            if (!reach.feat.graded || reach.feat.oftenFrom > weather || had == null || had == Grade.GOLD) null else NextFeat(reach.feat, Grade.entries[had.ordinal + 1])
        }.sortedBy { it.grade }

        val picked = ArrayList<NextFeat>()
        for (from in listOf(fresh, medals)) {
            for (next in from) if (picked.size < count && picked.none { it.feat.branch == next.feat.branch }) picked += next
            for (next in from) if (picked.size < count && next !in picked) picked += next
        }
        // Easiest first again, medals after.
        return picked.sortedWith(compareBy({ it.grade != null }, { next -> ORDER.indexOfFirst { it.feat == next.feat } }))
    }

    /** Every unearned feat [state] can try with what it has, easiest first. */
    private fun fresh(state: CareerState, tree: TechTree, weather: WeatherIntensity): List<Feat> {
        val parts = state.parts(tree)
        val pad = state.padLevel(tree)
        val hangar = state.hangarLevel(tree)
        val harbour = state.harbourLevel(tree)
        return ORDER.filter { reach ->
            state.grade(reach.feat) == null && reach.feat.oftenFrom <= weather && reach.after.all { state.grade(it) != null } &&
                reach.kits.any { it.pad <= pad && it.hangar <= hangar && it.harbour <= harbour && parts.containsAll(it.parts) }
        }.map { it.feat }
    }

    /**
     * The one unlock [state] should get next, while it has fewer than [COUNT] feats in reach. Of
     * those it can afford, the one that opens the most new feats, then the easiest, then the
     * cheapest. If none opens one by itself, the first step to the feat that costs least to reach.
     */
    fun unlock(state: CareerState, tree: TechTree = TechTree.stock, weather: WeatherIntensity = WeatherIntensity.EXTREME): NextUnlock? {
        val now = fresh(state, tree, weather)
        if (now.size >= COUNT) return null
        val ready = tree.nodes.filter { state.blocker(tree, it) == null }
        if (ready.isEmpty()) return null
        fun place(feat: Feat) = ORDER.indexOfFirst { it.feat == feat }
        val opens = ready.map { node -> node to fresh(state.copy(nodes = state.nodes + node.id), tree, weather) - now.toSet() }
        opens.filter { it.second.isNotEmpty() }
            .minWithOrNull(compareBy({ -it.second.size }, { place(it.second.first()) }, { it.first.cost }))
            ?.let { (node, feats) -> return NextUnlock(node, feats.first()) }

        // Nodes waiting on a feat not done yet lead nowhere for now.
        val way = ORDER.filter { reach -> state.grade(reach.feat) == null && reach.feat.oftenFrom <= weather && reach.after.all { state.grade(it) != null } }
            .mapNotNull { reach -> reach.kits.mapNotNull { missing(it, state, tree) }.minByOrNull { nodes -> nodes.sumOf { it.cost } }?.let { reach.feat to it } }
            .filter { (_, nodes) -> nodes.any { it in ready } }
            .minWithOrNull(compareBy({ (_, nodes) -> nodes.sumOf { it.cost } }, { place(it.first) })) ?: return null
        return NextUnlock(way.second.filter { it in ready }.minBy { it.cost }, way.first, more = way.second.size > 1)
    }

    /** The nodes still to unlock for [kit], or null when one of them waits on a feat. */
    private fun missing(kit: Kit, state: CareerState, tree: TechTree): Set<TechNode>? {
        val need = LinkedHashSet<TechNode>()
        fun add(node: TechNode): Boolean {
            if (state.has(node.id) || node in need) return true
            if (node.needs?.let { it !in state.feats } == true) return false
            if (!node.requires.all { id -> tree.node(id)?.let(::add) ?: false }) return false
            need += node
            return true
        }
        fun first(of: (TechNode) -> Boolean) = tree.nodes.filter(of).minByOrNull { it.cost }?.let(::add) ?: false
        val had = state.parts(tree)
        for (part in kit.parts) if (part !in had && !first { part in it.parts }) return null
        if (kit.pad > state.padLevel(tree) && !first { it.pad >= kit.pad }) return null
        if (kit.hangar > state.hangarLevel(tree) && !first { it.hangar >= kit.hangar }) return null
        if (kit.harbour > state.harbourLevel(tree) && !first { it.harbour >= kit.harbour }) return null
        return need
    }
}

/**
 * The feat pinned in each career, by the career's key, kept as one line of text ("career=orbit").
 * A pin only counts until its feat is earned. Feats this version doesn't know are left alone.
 */
class CareerPins private constructor(private val pins: Map<String, String>) {
    /** The feat pinned in [career] by [state]'s player, or null for none or one already earned. */
    fun pinned(career: String, state: CareerState): Feat? =
        pins[clean(career)]?.let { Feat.byId(it) }?.takeIf { state.grade(it) == null }

    /** These pins with [feat] pinned in [career], or with nothing pinned there when null. */
    fun with(career: String, feat: Feat?): CareerPins =
        CareerPins(if (feat == null) pins - clean(career) else pins + (clean(career) to feat.id))

    override fun toString(): String = pins.entries.joinToString(",") { "${it.key}=${it.value}" }

    companion object {
        fun parse(text: String): CareerPins = CareerPins(
            text.split(',').mapNotNull { pin ->
                val at = pin.lastIndexOf('=')
                if (at <= 0 || at == pin.length - 1) null else pin.substring(0, at) to pin.substring(at + 1)
            }.toMap(),
        )

        internal fun clean(career: String) = career.replace(',', '_').replace('=', '_')
    }
}
