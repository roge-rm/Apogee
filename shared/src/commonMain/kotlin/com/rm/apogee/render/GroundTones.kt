package com.rm.apogee.render

import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.terrain.GroundLook
import com.rm.apogee.core.terrain.Noise
import com.rm.apogee.core.terrain.SurfaceMaterial
import com.rm.apogee.core.terrain.Terrain

/**
 * Colours for ground whose world has its own [GroundLook], Luna and Rubra: tones that follow the
 * craters, slopes, dunes and layers. One colour for a triangle, as [TerrainPalette] gives, and its
 * detail stops at what the drawn points can hold, so nothing shows as single dark cells from far
 * off. Not for sharing between threads.
 */
class GroundTones(private val terrain: Terrain) {
    val look = GroundLook()

    private var r = 0.0
    private var g = 0.0
    private var b = 0.0

    /**
     * Writes the colour at [direction] into [out] at [offset], for points [cell] metres apart. False,
     * and nothing written, where the world takes [TerrainPalette]'s.
     */
    fun colour(direction: Vec3, elevation: Double, slope: Double, cell: Double, jitterKey: Int, out: FloatArray, offset: Int): Boolean {
        if (!terrain.look(direction, elevation, slope, cell, look)) return false
        val x = direction.x * terrain.bodyRadius; val y = direction.y * terrain.bodyRadius; val z = direction.z * terrain.bodyRadius
        if (terrain.world == "luna") luna(x, y, z, cell) else rubra(x, y, z, elevation, slope, cell, jitterKey)
        val jitter = TerrainPalette.jitter(jitterKey)
        out[offset] = r.toFloat() * jitter
        out[offset + 1] = g.toFloat() * jitter
        out[offset + 2] = b.toFloat() * jitter
        return true
    }

    private fun luna(x: Double, y: Double, z: Double, cell: Double) {
        val wide = patches(1, x, y, z, 26_000.0, cell)
        val mid = patches(2, x, y, z, 3_200.0, cell)
        val near = patches(3, x, y, z, 260.0, cell)
        val fine = patches(4, x, y, z, 38.0, cell)
        when (look.material) {
            SurfaceMaterial.ICE -> { set(0.78, 0.87, 0.95); shade(1.0 + 0.05 * near); return }
            SurfaceMaterial.FROST -> { set(0.80, 0.82, 0.86); shade(1.0 + 0.06 * near); return }
            else -> {}
        }
        // Pale, slightly warm highlands, and maria of older brown and younger blue-grey flows.
        set(0.61, 0.595, 0.57)
        shade(1.0 + 0.09 * wide + 0.10 * mid + 0.10 * near + 0.08 * fine)
        val flow = 0.5 + 0.5 * wide
        val lava = 1.0 + 0.16 * mid + 0.08 * near + 0.05 * fine
        val dark = look.dark
        toward((0.285 - 0.035 * flow) * lava, (0.27 - 0.015 * flow) * lava, (0.26 + 0.01 * flow) * lava, dark)
        // Old dust lies dark in the floors, rims are worn bright, and young craters stand in pale rubble.
        shade(1.0 - 0.26 * look.floor)
        toward(0.70 - 0.24 * dark, 0.685 - 0.235 * dark, 0.655 - 0.215 * dark, 0.75 * look.rim)
        toward(0.76 - 0.18 * dark, 0.75 - 0.18 * dark, 0.725 - 0.17 * dark, 0.45 * look.rubble * (0.75 + 0.35 * near))
        toward(0.77, 0.76, 0.735, 0.7 * look.ray)
        // Bare rock where it's too steep to hold dust, in broken patches.
        val rock = (look.rock * (1.0 + 0.5 * near + 0.5 * fine)).coerceIn(0.0, 1.0)
        toward(0.40 - 0.10 * dark, 0.375 - 0.08 * dark, 0.35 - 0.055 * dark, 0.85 * rock)
    }

    private fun rubra(x: Double, y: Double, z: Double, elevation: Double, slope: Double, cell: Double, jitterKey: Int) {
        val wide = patches(1, x, y, z, 70_000.0, cell)
        val mid = patches(2, x, y, z, 6_000.0, cell)
        // The wind blows along the parallels, and draws the dust out that way.
        val streak = drawnOut(3, x, y, z, 1_500.0, 260.0, cell)
        val fine = drawnOut(4, x, y, z, 160.0, 34.0, cell)
        if (look.material == SurfaceMaterial.ICE) {
            // Dust lies between the caps' layers.
            set(0.88, 0.86, 0.84)
            toward(0.70, 0.52, 0.42, 0.45 * smooth((mid + 0.5 * streak - 0.1) / 0.6))
            return
        }
        // Ochre dust on the plains, deeper red in the old highlands, with darker country swept bare.
        set(0.66, 0.37, 0.205)
        toward(0.57, 0.285, 0.15, look.high)
        toward(0.46, 0.255, 0.165, 0.55 * smooth((wide + 0.35 * mid + 0.05) / 0.6))
        shade(1.0 + 0.08 * mid + 0.10 * streak + 0.06 * fine)
        toward(0.47, 0.27, 0.18, 0.55 * look.rim)
        toward(0.40, 0.25, 0.185, 0.40 * look.floor * (0.7 + 0.5 * mid))
        toward(0.62, 0.40, 0.27, 0.45 * look.rubble * (0.6 + 0.6 * fine))
        toward(0.33, 0.215, 0.165, look.flank * (0.72 + 0.35 * mid + 0.2 * streak).coerceIn(0.0, 1.0))
        toward(0.78, 0.68, 0.58, 0.85 * look.salt)
        // Dark dunes, lighter and dustier up to the crest.
        toward(0.25 + 0.21 * look.crest, 0.165 + 0.10 * look.crest, 0.135 + 0.045 * look.crest, 0.9 * look.dark)
        toward(0.36, 0.215, 0.155, 0.75 * look.track)
        // Rock on the slopes, with its layers showing where a cell is shorter than a band.
        val rock = (look.rock * (1.0 + 0.4 * fine)).coerceIn(0.0, 1.0) * (1.0 - look.dark)
        val bands = rock.coerceAtLeast(look.layers)
        if (bands > 0.0) {
            val climb = cell * kotlin.math.sqrt(2.0 * slope)
            band(elevation, GroundLook.shows(BAND_METRES * 2.5, climb), look.layers)
            toward(bandR, bandG, bandB, 0.9 * bands)
        }
        // Frost feathers out round the caps.
        val polar = kotlin.math.abs(y) / terrain.bodyRadius
        if (polar > 0.93) toward(0.86, 0.80, 0.76, 0.8 * smooth((polar - 0.955 + 0.012 * mid + 0.008 * streak) / 0.012 + 0.4))
    }

    private var bandR = 0.0
    private var bandG = 0.0
    private var bandB = 0.0

    /** The rock layer at [elevation]. [sharp] is how much its own tone shows over the average, [strong] how much they differ. */
    private fun band(elevation: Double, sharp: Double, strong: Double) {
        val n = kotlin.math.floor(elevation / BAND_METRES).toInt()
        val t = LAYERS[(Noise.hashInt(SEED + 9, n, 0, 0) ushr 4) % LAYERS.size]
        val k = sharp * (0.4 + 0.6 * strong)
        bandR = 0.50 + (t[0] - 0.50) * k; bandG = 0.29 + (t[1] - 0.29) * k; bandB = 0.19 + (t[2] - 0.19) * k
    }

    /** Noise -1 to 1 in patches [size] metres across, fading out where points [cell] apart can't hold them. */
    private fun patches(k: Int, x: Double, y: Double, z: Double, size: Double, cell: Double): Double {
        val seen = GroundLook.shows(size * 0.5, cell)
        return if (seen <= 0.0) 0.0 else seen * Noise.simplex(SEED + k, x / size, y / size, z / size)
    }

    /** As [patches], [long] metres along the parallels and [wide] across them. */
    private fun drawnOut(k: Int, x: Double, y: Double, z: Double, long: Double, wide: Double, cell: Double): Double {
        val seen = GroundLook.shows(wide * 0.5, cell)
        return if (seen <= 0.0) 0.0 else seen * Noise.simplex(SEED + k, x / long, y / wide, z / long)
    }

    private fun set(red: Double, green: Double, blue: Double) { r = red; g = green; b = blue }
    private fun shade(by: Double) { r *= by; g *= by; b *= by }
    private fun toward(red: Double, green: Double, blue: Double, share: Double) {
        val t = share.coerceIn(0.0, 1.0)
        r += (red - r) * t; g += (green - g) * t; b += (blue - b) * t
    }
    private fun smooth(t: Double) = Noise.smoothstep(t.coerceIn(0.0, 1.0))

    private companion object {
        const val SEED = 0x70AE5
        /** How tall each layer of Rubra's rock is, in metres. */
        const val BAND_METRES = 22.0
        val LAYERS = arrayOf(
            doubleArrayOf(0.56, 0.31, 0.19), doubleArrayOf(0.40, 0.215, 0.14), doubleArrayOf(0.68, 0.45, 0.31),
            doubleArrayOf(0.47, 0.30, 0.215), doubleArrayOf(0.60, 0.36, 0.22),
        )
    }
}
