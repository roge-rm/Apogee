package com.rm.apogee.render

import com.rm.apogee.core.terrain.Terrain
import com.rm.apogee.platform.synchronized

/**
 * The last few chunks' geometry, so the four children of a square work out their parent once, and
 * use its heights where their points fall on its own. Shared by the threads that build chunks.
 */
class RecentGround(private val capacity: Int = 64) {

    /** One square's geometry, never changed or uploaded, and its bordered heights. */
    internal class Kept(val chunk: ChunkData, val heights: DoubleArray)

    private val lock = Any()
    private var terrain: Terrain? = null
    /** Least recently used first. */
    private val kept = LinkedHashMap<ChunkKey, Kept>()
    private val idleTones = ArrayList<GroundTones>()

    internal fun get(terrain: Terrain, key: ChunkKey): Kept? = synchronized(lock) {
        if (this.terrain !== terrain) null
        else kept.remove(key)?.also { kept[key] = it }
    }

    internal fun put(terrain: Terrain, key: ChunkKey, ground: Kept) {
        synchronized(lock) {
            if (this.terrain !== terrain) {
                kept.clear()
                idleTones.clear()
                this.terrain = terrain
            }
            kept.remove(key)
            kept[key] = ground
            while (kept.size > capacity) kept.remove(kept.keys.first())
        }
    }

    /** Runs [block] with tones no other thread is using, which still hold the craters they last looked at. */
    internal inline fun <R> withTones(terrain: Terrain, block: (GroundTones) -> R): R {
        val tones = synchronized(lock) { if (this.terrain === terrain) idleTones.removeLastOrNull() else null } ?: GroundTones(terrain)
        val result = block(tones)
        synchronized(lock) { if (this.terrain === terrain && idleTones.size < 4) idleTones.add(tones) }
        return result
    }
}
