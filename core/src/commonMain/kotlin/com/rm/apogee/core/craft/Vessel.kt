package com.rm.apogee.core.craft

import com.rm.apogee.core.math.Quat
import com.rm.apogee.core.math.Vec3
import com.rm.apogee.core.part.Engine
import com.rm.apogee.core.part.PartDef
import com.rm.apogee.core.part.ResourceType
import com.rm.apogee.core.part.Tank
import com.rm.apogee.core.physics.RigidBody
import com.rm.apogee.core.math.Math
import kotlin.jvm.JvmInline

@JvmInline
value class VesselId(val raw: Long) {
    override fun toString(): String = "vessel#$raw"
}

/** What the pilot is asking for this tick. */
class ControlState {
    /** 0..1. */
    var throttle: Double = 0.0
        set(value) { field = value.coerceIn(0.0, 1.0) }

    /** -1..1 each. */
    var pitch: Double = 0.0
        set(value) { field = value.coerceIn(-1.0, 1.0) }
    var yaw: Double = 0.0
        set(value) { field = value.coerceIn(-1.0, 1.0) }
    var roll: Double = 0.0
        set(value) { field = value.coerceIn(-1.0, 1.0) }

    /**
     * Translation, -1..1 on each craft-local axis: right, up, forward. Kept apart from
     * [pitch]/[yaw]/[roll] so the UI decides which one the thumb drives.
     */
    var translateX: Double = 0.0
        set(value) { field = value.coerceIn(-1.0, 1.0) }
    var translateY: Double = 0.0
        set(value) { field = value.coerceIn(-1.0, 1.0) }
    var translateZ: Double = 0.0
        set(value) { field = value.coerceIn(-1.0, 1.0) }

    /** Whether the thrusters are switched on at all. */
    var rcsEnabled: Boolean = false

    /** The light switch: off, on, or on by itself after dark and deep in the sea. */
    var lights: com.rm.apogee.core.part.LightMode = com.rm.apogee.core.part.LightMode.OFF

    /**
     * Stability assist. In the air with the stick centred it holds the attitude you let go at;
     * otherwise it damps rotation. See [com.rm.apogee.core.world.StabilityAssist].
     */
    var sasEnabled: Boolean = false

    /** What stability assist holds the nose on, when it's on. */
    var sasMode: com.rm.apogee.core.world.SasMode = com.rm.apogee.core.world.SasMode.HOLD

    /** What the navball's markers, and so the held directions, are measured against. */
    var navFrame: com.rm.apogee.core.world.NavFrame = com.rm.apogee.core.world.NavFrame.AUTO

    /** Another craft to steer by, or -1 for none. */
    var target: Long = -1L

    /** A body to steer by, by id, or blank for none. A craft target wins. */
    var targetBody: String = ""

    /** Flying the next planned burn by itself. See `World.autoBurn`. */
    var autoBurn: Boolean = false

    /** Landing by itself onto its legs. See `World.autoLand`. */
    var autoLand: Boolean = false

    /**
     * Holding an aircraft's height and heading: [cruiseHeight] in metres above the datum,
     * [cruiseHeading] in degrees north of east.
     */
    var cruise: Boolean = false
    var cruiseHeight: Double = 0.0
    var cruiseHeading: Double = 0.0
    /** The nose-up over the flight path it needs to fly level, in degrees. Learned in flight. */
    var cruiseTrim: Double = 2.0

    /**
     * Holding station with a keeper core: the body-fixed point it holds (metres from the planet's
     * centre) and the learned hover collective, 0..1.
     */
    var keeping: Boolean = false
    val keepPoint: Vec3 = Vec3()
    var keepTrim: Double = 0.0

    /** Why the autopilot last gave up, or blank if there's no reason to show. */
    var autopilotNote: String = ""

    /**
     * Wheel brakes, as a mode like a parking brake. Rolling resistance alone lets a rover creep off
     * anything steeper than about three degrees.
     */
    var brakes: Boolean = false

    /** Wheels driven backwards, so the throttle runs them in reverse. */
    var reverse: Boolean = false

    /** Flaps down, on every wing that has them. */
    var flaps: Boolean = false

    /** Fold-out sun wings and dishes, out or folded away. */
    var deployed: Boolean = false

    /** Landing gear and legs down, or folded up. */
    var gear: Boolean = true

    /** Whether its drills are switched on. See `World`'s industry. */
    var drilling: Boolean = false

    /** Whether its converters (a craft's, or a base's refinery) are switched on. */
    var refining: Boolean = false

    /** Its ballast tanks: flooding (1), blowing (-1), or neither (0). */
    var ballast: Int = 0

    /** Holding a depth with the ballast, and the depth, in metres below the surface. */
    var holdDepth: Boolean = false
    var holdDepthAt: Double = 0.0

    /**
     * What stability assist is asking for, -1..1 on each axis. Only
     * [com.rm.apogee.core.world.StabilityAssist] writes it, every tick. Kept apart from
     * [pitch]/[yaw]/[roll] so we can still tell whether the stick is centred.
     */
    var assistPitch: Double = 0.0
    var assistYaw: Double = 0.0
    var assistRoll: Double = 0.0

    /** Whether the player is touching the attitude controls. */
    val hasAttitudeInput: Boolean get() = pitch != 0.0 || yaw != 0.0 || roll != 0.0

    /**
     * The stick tips the craft through the station keeper instead of turning it. The keeper sets
     * this every tick.
     */
    var stickTilts: Boolean = false

    /** Whether the stick is steering the craft itself, over stability assist. */
    val stickOverrides: Boolean get() = hasAttitudeInput && !stickTilts

    /**
     * The attitude command the craft acts on: the player's while they steer, otherwise the
     * assist's. Every surface, gimbal and reaction wheel reads these, so a hold has the same
     * authority as your thumb.
     */
    val commandPitch: Double get() = if (stickOverrides && !assistGuarding) pitch else assistPitch
    val commandYaw: Double get() = if (stickOverrides && !assistGuarding) yaw else assistYaw
    val commandRoll: Double get() = if (stickOverrides && !(assistLevelling && roll == 0.0)) roll else assistRoll

    /**
     * Stability assist keeping a boat level while you steer. The roll stays with the assist unless
     * you roll it yourself. Set by the assist every tick.
     */
    var assistLevelling: Boolean = false

    /**
     * Stability assist passing the stick's pitch and yaw on through [assistPitch] and [assistYaw],
     * held back so the craft can't turn faster than its wings can take. Set by the assist every tick.
     */
    var assistGuarding: Boolean = false

    fun reset() {
        throttle = 0.0; pitch = 0.0; yaw = 0.0; roll = 0.0
        translateX = 0.0; translateY = 0.0; translateZ = 0.0
        assistPitch = 0.0; assistYaw = 0.0; assistRoll = 0.0
    }
}

/**
 * A craft as it exists in the world: the blueprint plus everything that changes.
 *
 * Resources are kept per part, so the centre of mass moves as a stage drains and the handling
 * changes with it.
 */
class Vessel(
    val id: VesselId,
    design: CraftDesign,
    defs: List<PartDef>,
    /** Which celestial body this vessel's position is measured from. */
    var referenceBodyId: String,
) {
    var design: CraftDesign = design
        private set

    /**
     * Stability assist's memory: the held attitude, whether there is one, and the error integral.
     * Not saved; a reloaded craft takes its hold from where it is on the first tick.
     */
    val assistHeld = com.rm.apogee.core.math.Quat.identity()
    var assistHolding: Boolean = false
    val assistIntegral = Vec3()

    // --- moving parts ---------------------------------------------------------
    //
    // How each moving part is posed, one entry per part alongside [defs]. The world works it out
    // every tick and sends it to every client, so everyone sees the same pose.

    /** Control surfaces: deflection, -1..1 of their travel. */
    var surfaceDeflection = DoubleArray(design.parts.size)
        private set

    /** Steerable wheels: steering angle, in radians. */
    var wheelSteer = DoubleArray(design.parts.size)
        private set

    /** Wheels: how far the suspension is compressed, in metres. */
    var wheelCompression = DoubleArray(design.parts.size)
        private set

    /**
     * How far each part has sunk into soft ground, in metres. Kept between ticks, since ground
     * gives way over time. See GroundContact.
     */
    var sunk = DoubleArray(design.parts.size)
        private set

    /** Landing legs: deploy progress, from 0 stowed to 1 deployed. */
    var legDeploy = DoubleArray(design.parts.size)
        private set

    /** Gimballed engines: how far the nozzle is swung, -1..1 of its range, in pitch and yaw. */
    var gimbalPitch = DoubleArray(design.parts.size)
        private set
    var gimbalYaw = DoubleArray(design.parts.size)
        private set

    /**
     * Engines: actual output this tick, 0..1 of full thrust: throttle times whatever propellant
     * reached it. Zero when dry. The flame and sound follow it.
     */
    var engineOutput = DoubleArray(design.parts.size)

    /**
     * Rotors and propellers: actual speed, 0..1 of full. It spools toward the throttle over a
     * moment (longer when bigger), and lift goes with its square. Carried across staging and
     * docking, and saved.
     */
    var spool = DoubleArray(design.parts.size)

    /**
     * Rotors with cyclic: the direction of each one's lift this tick, in craft axes, for drawing
     * the tilted disc. Three values a part, zero for other parts.
     */
    var rotorTilt = DoubleArray(design.parts.size * 3)
        private set

    /** How far each wing's flaps are down, 0..1. They take a couple of seconds to run out. */
    var flapPosition = DoubleArray(design.parts.size)

    /**
     * Each sail's angle in radians around its mast (the part's +Y) from the part's -Z, and how full
     * it is, 0..1 (0 furled or flapping, 1 drawing hard). Set by the forces, drawn by everyone.
     */
    var sailAngle = DoubleArray(design.parts.size)
    var sailFill = DoubleArray(design.parts.size)
        private set

    /**
     * Thruster blocks: the push each one gives the craft this tick, three values a part in craft
     * axes, length 0..1 of its thrust. Covers sliding and turning. Zero at rest and for other
     * parts. The puffs and sound follow it.
     */
    var rcsFiring = DoubleArray(design.parts.size * 3)
        private set

    /** New pose arrays for a changed structure, keeping each leg's deploy. */
    private fun resetPose(deploy: DoubleArray, spun: DoubleArray = DoubleArray(deploy.size)) {
        surfaceDeflection = DoubleArray(deploy.size)
        wheelSteer = DoubleArray(deploy.size)
        wheelCompression = DoubleArray(deploy.size)
        sunk = DoubleArray(deploy.size)
        gimbalPitch = DoubleArray(deploy.size)
        gimbalYaw = DoubleArray(deploy.size)
        engineOutput = DoubleArray(deploy.size)
        spool = spun
        rotorTilt = DoubleArray(deploy.size * 3)
        rcsFiring = DoubleArray(deploy.size * 3)
        flapPosition = DoubleArray(deploy.size)
        sailAngle = DoubleArray(deploy.size)
        sailFill = DoubleArray(deploy.size)
        legDeploy = deploy
    }

    /**
     * Sets a leg's deploy progress, or a chute's (below 0 for cut away). For restoring a save,
     * mirroring the server, or a chute filling.
     */
    fun setLegDeploy(index: Int, progress: Double) {
        if (index in legDeploy.indices) legDeploy[index] = progress.coerceIn(-1.0, 1.0)
    }

    /** Resizes the pose arrays after the structure changes. */
    fun fitPose() {
        val n = defs.size
        if (surfaceDeflection.size == n) return
        surfaceDeflection = DoubleArray(n)
        wheelSteer = DoubleArray(n)
        wheelCompression = DoubleArray(n)
        sunk = DoubleArray(n)
        gimbalPitch = DoubleArray(n)
        gimbalYaw = DoubleArray(n)
        engineOutput = DoubleArray(n)
        spool = DoubleArray(n)
        rotorTilt = DoubleArray(n * 3)
        rcsFiring = DoubleArray(n * 3)
        flapPosition = DoubleArray(n)
        sailAngle = DoubleArray(n)
        sailFill = DoubleArray(n)
        // Gear starts as the switch is. A staged chute starts packed and opens by itself when it's safe.
        legDeploy = DoubleArray(n) {
            if (defs[it].fold != null) { if (gearDown(it)) 1.0 else 0.0 }
            else if (it < activated.size && isWorking(it) && defs[it].module<com.rm.apogee.core.part.Parachute>() == null) 1.0 else 0.0
        }
    }

    /** Whether any part of this craft touched the ground last tick. */
    var touchingGround: Boolean = false

    /**
     * How long it has been down, in seconds. Only resets after half a second off the ground, so
     * dragging or bouncing still counts as down. This cuts a chute away on landing.
     */
    var groundedSeconds: Double = 0.0
        private set
    private var liftedSeconds = 0.0

    /** Moves [groundedSeconds] on by [dt], depending on whether it touched this tick. */
    fun countGrounded(touching: Boolean, dt: Double) {
        if (touching) {
            groundedSeconds += dt
            liftedSeconds = 0.0
        } else {
            liftedSeconds += dt
            if (liftedSeconds > 0.5) groundedSeconds = 0.0
        }
    }

    /**
     * How many contact points touched last tick. The craft's weight shared between them sets how
     * far each foot or wheel sinks into soft ground.
     */
    var groundContacts: Int = 0

    /** Looked-up part definitions, alongside `design.parts`. */
    var defs: List<PartDef> = defs
        private set

    val body = RigidBody()
    val control = ControlState()

    /**
     * Set when it touches down with its gear down, so the gear folds up by itself once it's
     * climbed away. Not saved.
     */
    var gearRaiseArmed = false

    var name: String = design.name

    /**
     * Who owns this craft, or blank for debris and abandoned craft.
     *
     * It's a per-install id. Not a session, because the craft has to outlast closing the app, and
     * not a display name, because names aren't unique or stable.
     */
    var owner: String = ""

    /** The owner's name on screen. Cosmetic only; ownership uses [owner]. */
    var ownerName: String = ""

    /**
     * Resource amounts per part, indexed `[partIndex][ResourceType.ordinal]`. A flat array because
     * every engine reads it every tick.
     */
    private var resources: Array<DoubleArray> =
        Array(design.parts.size) { DoubleArray(RESOURCE_COUNT) }

    /** Parts whose stage has fired: engines lit, parachutes out, gear down. */
    var activated: BooleanArray = BooleanArray(design.parts.size)
        private set

    /**
     * How whole each part is, 0..1. Impacts, heat and strain wear it down. At zero the part is
     * destroyed and whatever hung from it comes away (see `World.failParts`).
     */
    var health: DoubleArray = DoubleArray(design.parts.size) { 1.0 }
        private set

    /**
     * How each part is dented, in its own axes: the direction of the hit, scaled by how bad. Three
     * floats a part, for drawing.
     */
    var crumple: FloatArray = FloatArray(design.parts.size * 3)
        private set

    /**
     * Each part's temperature, in K. Starts at a mild day's temperature. See
     * [com.rm.apogee.core.world.Heat].
     */
    var temperature: DoubleArray = DoubleArray(design.parts.size) { AMBIENT_TEMPERATURE }
        private set

    /**
     * Who sits in each part, by crew id. Carried with the parts through every change of structure,
     * like fuel and damage. See `World`'s crew.
     */
    var crew: Array<LongArray> = Array(design.parts.size) { NO_CREW }

    /** How many are aboard. */
    val crewAboard: Int get() = crew.sumOf { it.size }

    /** Someone on foot: the grip their feet found this tick, in N·s. See `World`'s walking. */
    var walkGrip: Double = 0.0

    /** Where someone walking is in their stride, in radians. Swings the legs. */
    var walkPhase: Double = 0.0

    /**
     * Which side of its body's ring plane it was on last check, or NaN before the first. See
     * `World`'s rings.
     */
    var ringSide: Double = Double.NaN

    /** Walking or jumping this tick, so don't hold it still like a parked craft. */
    var walking: Boolean = false

    /** On foot or on a ladder. The stick walks or climbs instead of turning them. */
    var onFeet: Boolean = false

    /** The world tick it was last moved in, for anything measuring against it mid-tick. */
    var movedTick: Long = -1L

    /** In the water off their feet: the stick swims, and DIVE and RISE go down and up. */
    var swimming: Boolean = false

    /**
     * How cold someone in the water is, 0..1. Climbs faster in colder sea, falls once out. At 1 it
     * kills them.
     */
    var chill: Double = 0.0

    /** The ladder being held (its craft's id and the part), or -1 for none. */
    var ladderVessel: Long = -1L
    var ladderPart: Int = -1

    /** Metres along the held ladder from its middle, or NaN before the first tick. */
    var ladderAlong: Double = Double.NaN

    /** Whether anyone is aboard a working part. */
    fun hasCrew(): Boolean = crew.indices.any { crew[it].isNotEmpty() && !broken[it] }

    /** Takes up to [units] of [type] from part [index] only, and returns what it got. */
    fun takeFromPart(index: Int, type: ResourceType, units: Double): Double {
        val row = resources[index]
        val taken = minOf(units, row[type.ordinal]).coerceAtLeast(0.0)
        row[type.ordinal] -= taken
        return taken
    }

    /**
     * This tick's thrust, air and water forces on each part, world axes, N, three values a part.
     * [com.rm.apogee.core.world.Stress] works the joints out from it. Cleared every tick.
     */
    var partForce: DoubleArray = DoubleArray(design.parts.size * 3)
        private set

    /** Its parts in the order [com.rm.apogee.core.world.Stress] goes through them. Null until first needed. */
    internal var jointOrder: com.rm.apogee.core.world.Stress.Order? = null

    fun recordForce(index: Int, force: Vec3) {
        partForce[index * 3] += force.x
        partForce[index * 3 + 1] += force.y
        partForce[index * 3 + 2] += force.z
    }

    fun clearForces() = partForce.fill(0.0)

    /**
     * The shaking ground's push on each part touching it last tick, world axes, N, three values a
     * part, while [shaken]. Set by GroundContact for [com.rm.apogee.core.world.Stress].
     */
    var groundShake: DoubleArray = DoubleArray(0)
    var shaken = false

    /**
     * Each part's recent water force, world axes, N, three values a part, so only what changes
     * loads its joints. NaN until it's first at the water. See
     * [com.rm.apogee.core.world.Hydrostatics].
     */
    var waterLoad: DoubleArray = DoubleArray(design.parts.size * 3) { Double.NaN }
        private set

    /** Seconds afloat, counting back down out of the water, up to a few. */
    var waterTime: Double = 0.0

    /**
     * Each part's slam from breaking water, smoothed over a few tenths of a second, world axes: the
     * force in N and its moment about the part's centre in N m, six values a part. See
     * [com.rm.apogee.core.world.Hydrostatics].
     */
    var slamLoad: DoubleArray = DoubleArray(design.parts.size * 6)
        private set

    /**
     * The torque the water put on the craft this tick that [com.rm.apogee.core.world.Stress] isn't
     * handed as part forces, world axes, N m.
     */
    val waterTorque = Vec3()

    /** Whether [slamLoad] holds anything. */
    var slamming: Boolean = false

    /** Forgets [slamLoad]. */
    fun resetSlam() {
        if (slamming) { slamLoad.fill(0.0); slamming = false }
    }

    /** Forgets [waterLoad], [waterTime] and [slamLoad], so the next time in the water starts afresh. */
    fun resetWaterLoad() {
        resetSlam()
        if (waterTime == 0.0 && (waterLoad.isEmpty() || waterLoad[0].isNaN())) return
        waterLoad.fill(Double.NaN)
        waterTime = 0.0
    }

    /**
     * How close the joint above each part is to its limit, as load over strength (1 is the limit).
     * For the HUD, sound and camera.
     */
    var jointLoad: FloatArray = FloatArray(design.parts.size)
        private set

    /**
     * Each wing and fin's air load this tick as a share of what it's built for, from the drag pass.
     * The stress pass hands it to [jointLoad] as is.
     */
    var surfaceLoad: FloatArray = FloatArray(design.parts.size)
        private set

    /**
     * The torque full stick gets from the control surfaces about the craft's own axes, pitch (X),
     * roll (Y) and yaw (Z), N m, refreshed before stability assist and again in the drag pass. Zero out of the air.
     */
    val surfaceAuthority = Vec3()

    /**
     * The torque full stick gets about the same axes from reaction wheels, gimbals at this
     * throttle and armed thruster blocks, N m, refreshed before stability assist.
     */
    val torqueAuthority = Vec3()

    /** Speed through the air as of the last refresh, m/s. Zero out of the air. */
    var airspeed: Double = 0.0

    /** Dynamic pressure as of the last refresh, Pa. Zero out of the air. */
    var dynamicPressure: Double = 0.0

    /** The air's density, kg/m³, as stability assist last read it. Zero out of the air. */
    var airDensity: Double = 0.0

    /**
     * Which parts had their centres under water last tick, to tell a part hitting the sea from one
     * already in it. Null until first checked.
     */
    var wet: BooleanArray? = null

    /** Whether the water held any of it up last tick. */
    var buoyed: Boolean = false

    /** Whether all of it, or near enough, was under water last tick, so it's diving. */
    var submerged: Boolean = false

    /**
     * How close the sea is to crushing it: the worst hollow part's water pressure over what it's
     * built for, as of last tick. Over 1 it's giving way. 0 out of the water.
     */
    var crushShare: Double = 0.0

    /**
     * Which faces of each part's volume cells meet the water, and the shape it was worked out for.
     * Hydrostatics redoes it whenever [design] changes.
     */
    var faceExposure: Array<ByteArray>? = null
    var faceExposureFor: CraftDesign? = null

    /**
     * Water inside each part, in kg, from a wave over an open hull or a hole. Carried as weight, so
     * a flooded boat sits lower and can sink.
     */
    var flooded: DoubleArray = DoubleArray(design.parts.size)

    /**
     * Air let into its gas cells' ballonets, 0..1: none lifts fully, full takes away the most lift.
     * See [com.rm.apogee.core.part.LiftGas].
     */
    var ballonet: Double = 0.0
        set(value) { field = value.coerceIn(0.0, 1.0) }

    /**
     * Height hold on gas: the extra it has learned it needs, in m/s², for pushes its sum doesn't
     * cover.
     */
    var heightIntegral: Double = 0.0

    /** What its gas cells lifted last tick, in newtons, for the HUD and for founding aloft. */
    var gasLift: Double = 0.0

    /**
     * Which way each rotor turns, by part: 1, -1, or 0 for non-rotors. An even number of lifting
     * rotors alternate round the craft so their twist cancels, whatever symmetry placed them.
     * Otherwise each turns its own way.
     */
    val rotorSpin: IntArray
        get() {
            val cached = rotorSpinCache
            if (cached != null && rotorSpinFor === defs) return cached
            val spins = rotorSpins(design, defs)
            rotorSpinCache = spins
            rotorSpinFor = defs
            return spins
        }
    private var rotorSpinCache: IntArray? = null
    private var rotorSpinFor: List<com.rm.apogee.core.part.PartDef>? = null

    /** The worst of [jointLoad], and which part's joint it is (-1 for none). */
    var stress: Double = 0.0
    var worstJoint: Int = -1

    /** The hottest part, as a share of what it can stand, and which one it is (-1 for none). */
    var hottest: Double = 0.0
    var hottestPart: Int = -1

    /**
     * Takes [amount] of health from [index], denting it toward [from] (body axes, any length) if
     * given. Returns true if that destroyed it.
     */
    fun damage(index: Int, amount: Double, from: Vec3? = null): Boolean {
        if (index !in health.indices || amount <= 0.0 || health[index] <= 0.0) return false
        health[index] = (health[index] - amount).coerceAtLeast(0.0)
        if (from != null && from.lengthSq > 1e-12) {
            // Into the part's own axes, so the dent turns with it.
            val local = design.parts[index].rotation.inverseRotate(from.normalized())
            val depth = amount.coerceAtMost(1.0).toFloat()
            crumple[index * 3] = (crumple[index * 3] + local.x.toFloat() * depth).coerceIn(-1f, 1f)
            crumple[index * 3 + 1] = (crumple[index * 3 + 1] + local.y.toFloat() * depth).coerceIn(-1f, 1f)
            crumple[index * 3 + 2] = (crumple[index * 3 + 2] + local.z.toFloat() * depth).coerceIn(-1f, 1f)
        }
        return health[index] <= 0.0
    }

    /**
     * Takes on [source]'s parts [indices] state (fuel, fired, failed, damage, deploy) as this
     * craft's parts in the same order. For a piece just off another craft, which would otherwise
     * start fresh.
     */
    fun inheritParts(source: Vessel, indices: List<Int>) {
        fitPose()
        indices.forEachIndexed { newIndex, oldIndex ->
            source.resources[oldIndex].copyInto(resources[newIndex])
            activated[newIndex] = source.activated[oldIndex]
            broken[newIndex] = source.broken[oldIndex]
            health[newIndex] = source.health.getOrElse(oldIndex) { 1.0 }
            temperature[newIndex] = source.temperature.getOrElse(oldIndex) { AMBIENT_TEMPERATURE }
            crew[newIndex] = source.crew.getOrElse(oldIndex) { NO_CREW }
            for (k in 0..2) crumple[newIndex * 3 + k] = source.crumple.getOrElse(oldIndex * 3 + k) { 0f }
            setLegDeploy(newIndex, source.legDeploy.getOrElse(oldIndex) { 0.0 })
        }
        recomputeMass(shiftBodyPosition = false)
    }

    /** Restores the condition from a save. */
    fun restoreCondition(savedHealth: List<Double>, savedCrumple: List<Float>, savedTemperature: List<Double> = emptyList()) {
        for (i in health.indices) health[i] = savedHealth.getOrElse(i) { 1.0 }.coerceIn(0.0, 1.0)
        for (i in crumple.indices) crumple[i] = savedCrumple.getOrElse(i) { 0f }
        for (i in temperature.indices) temperature[i] = savedTemperature.getOrElse(i) { AMBIENT_TEMPERATURE }
    }

    /**
     * Parts that have failed but are still attached, like a collapsed leg or a torn chute. They
     * keep their geometry and mass but stop working. Separate from [activated] so a torn chute
     * can't be staged again.
     */
    var broken: BooleanArray = BooleanArray(design.parts.size)
        private set

    init {
        // Made with its gear down, as the switch starts.
        for (i in defs.indices) if (defs[i].fold != null && i < legDeploy.size) legDeploy[i] = 1.0
    }

    /**
     * The air it's in this tick: wind, cloud, rain, roughness. Sampled before forces. Not saved,
     * since weather depends only on where and when.
     */
    val air = com.rm.apogee.core.weather.AirSample()

    /** When [air] was worked out, in world time, and where, body-fixed. NaN until it has been. */
    var airSampledAt = Double.NaN
    val airSampledWhere = Vec3()

    /** Burns planned for this craft, soonest first. See [com.rm.apogee.core.world.PlannedBurn]. */
    val plannedBurns = ArrayList<com.rm.apogee.core.world.PlannedBurn>()

    /**
     * The next burn, world axes, fixed when its window opens (see `Burns.WINDOW`). NaN until then.
     */
    val burnVector = Vec3(Double.NaN, 0.0, 0.0)

    /** Delta-v given toward it since then by anything but gravity, in m/s, world axes. */
    val burnApplied = Vec3()

    /**
     * The auto land's first tick has run and set up its spot and starting trims. Cleared when it's
     * off.
     */
    var landStarted: Boolean = false

    /**
     * Crew rolling it upright: start time in world time (NaN when not), and the pose from and to.
     * Not saved; a save caught halfway leaves it where it got to.
     */
    var rightingStart: Double = Double.NaN
    val rightingFrom = Quat()
    val rightingTo = Quat()

    /**
     * The craft its wheels, legs or feet are on as of last tick, or null. Not saved; the next tick
     * finds it again.
     */
    var standingOn: Vessel? = null

    /**
     * Hull length at the waterline in metres, and the parts it was worked out for. See
     * `Hydrostatics.hullLength`.
     */
    var hullLength: Double = 0.0
    var hullLengthOf: List<PartDef>? = null

    /** The auto-land has started braking. See `World.autoLand`. */
    var landBraking: Boolean = false

    /**
     * A plane landing itself: its speed when asked, which it keeps most of on the way down to have
     * enough to flare. 0 until the first tick.
     */
    var landSpeed: Double = 0.0

    /**
     * The sink in m/s a rotorcraft or airship landing itself is aiming for now. Builds up gently
     * from zero so a drone keeps enough throttle to steer.
     */
    var landSink: Double = 0.0

    /** How long, in seconds, a craft landing itself has been standing on the ground. */
    var landDownFor: Double = 0.0

    /**
     * Whether a craft landing itself has picked its spot, in its keep point. A rocket picks when it
     * starts braking, anything flying on the air as it starts.
     */
    var landSpotChosen: Boolean = false

    /** A rocket's search for level ground, while it's still looking. */
    internal var landGround: com.rm.apogee.core.world.ClearGround? = null

    /** Whether that spot moved, so it has to get over it first. */
    var landSpotMoved: Boolean = false

    /**
     * On a replica, the server's word on that spot and where it is, body-fixed, as
     * [com.rm.apogee.core.world.ServerMessage.CraftSystems.landSpot] has it. [landToldTaken] once the auto land has gone by it.
     */
    var landTold: Int = 0
        private set
    val landToldPoint = Vec3()
    internal var landToldTaken: Boolean = false

    /** The server's word on where a replica landing itself comes down. Taken once each time it changes. */
    fun tellLandSpot(spot: Int, point: Vec3) {
        if (spot == landTold && (spot == 0 || point.distanceTo(landToldPoint) == 0.0)) return
        landTold = spot
        landToldPoint.setTo(point)
        landToldTaken = false
    }

    /**
     * A plane landing itself with a runway or clear strip ([landStripSet]): the touchdown point
     * body-fixed at the ground, and the level unit direction it lands along, body-fixed.
     * [landFinal] is how far out in metres it joins the strip's line.
     */
    val landStripAt = com.rm.apogee.core.math.Vec3()
    val landStripAlong = com.rm.apogee.core.math.Vec3()
    var landStripSet: Boolean = false
    var landFinal: Double = 0.0

    /** The heading a plane landing itself is turning to, degrees north of east, or NaN before it has one. */
    var landHeading: Double = Double.NaN

    /** Going round: out alongside the strip's line, on its right (1) or left (-1). */
    var landOutbound: Boolean = false
    var landOutSide: Double = 1.0

    /** The angle in degrees a plane landing itself has learned the wind blows it off its nose. */
    var landCrab: Double = 0.0

    /** Pitch and roll stick a self-landing helicopter has learned to hold against a steady push. */
    var landStickPitch: Double = 0.0
    var landStickRoll: Double = 0.0

    /** Which way a plane landing itself turns on a long way round: 1 left, -1 right, 0 neither. */
    var landTurn: Double = 0.0

    /** Seconds the next burn takes at full throttle, as last worked out. 0 if none. */
    var burnDuration: Double = 0.0

    /**
     * Seconds before an auto burn it has to be off rails to turn onto it from where it points. See
     * [com.rm.apogee.core.world.BurnTurn]. Kept up to date while an auto burn waits.
     */
    var burnLead: Double = com.rm.apogee.core.world.Burns.WINDOW

    /**
     * Which parts ride inside a closed fairing, out of the air. See
     * [com.rm.apogee.core.craft.Fairings]. Redone when the structure changes or a fairing opens.
     */
    fun enclosed(): BooleanArray {
        var open = 0L
        for (i in defs.indices) if (activated[i] && defs[i].module<com.rm.apogee.core.part.Fairing>() != null) open = open * 31 + i + 1
        if (design !== enclosedDesign || open != enclosedOpen) {
            enclosedCache = Fairings.enclosed(design, defs) { activated.getOrElse(it) { false } }
            enclosedDesign = design
            enclosedOpen = open
        }
        return enclosedCache
    }

    private var enclosedCache = BooleanArray(0)
    private var enclosedDesign: CraftDesign? = null
    private var enclosedOpen = -1L

    /** Forgets any burn in progress, for a new plan or a finished one. */
    fun resetBurn() {
        burnVector.setTo(Double.NaN, 0.0, 0.0)
        burnApplied.setZero()
    }

    /** The next stage to fire. Equals `design.stages.size` when staging is used up. */
    var currentStage: Int = 0
        private set

    /**
     * Which fuel group each part is in. Parts connected without a decoupler between share one. This
     * is the crossfeed rule: without it a first stage would burn the upper stage's fuel.
     *
     * It's declared above `init` on purpose. Initialisers run in declaration order, so a field
     * declared lower down would have its `IntArray(0)` overwrite what init worked out.
     */
    private var fuelGroups: IntArray = IntArray(0)

    /** Each part's feed tier: see [FuelGroups.tiers]. Higher is drunk first. */
    private var fuelTiers: IntArray = IntArray(0)

    /** Centre of mass in design space, kept so [body]'s position can follow it. */
    private val centerOfMassLocal = Vec3()

    private val scratch = Vec3()
    private val scratchB = Vec3()

    init {
        computeFuelGroups()
        fillTanks()
        recomputeMass(shiftBodyPosition = false)
    }

    val partCount: Int get() = design.parts.size

    val stagesRemaining: Int get() = (design.stages.size - currentStage).coerceAtLeast(0)

    // --- resources ----------------------------------------------------------

    fun fillTanks() {
        for (i in defs.indices) {
            for (module in defs[i].modules) {
                if (module is Tank && module.resource.startsFull) resources[i][module.resource.ordinal] = module.capacity
                // A battery holds charge the same way a tank holds propellant.
                if (module is com.rm.apogee.core.part.Battery) resources[i][ResourceType.ELECTRIC_CHARGE.ordinal] = module.capacity
            }
        }
    }

    fun amountOf(type: ResourceType): Double {
        var total = 0.0
        for (i in resources.indices) total += resources[i][type.ordinal]
        return total
    }

    fun capacityOf(type: ResourceType): Double {
        var total = 0.0
        for (i in defs.indices) total += capacityInPart(i, type)
        return total
    }

    /** What part [index] can hold of [type]: its tanks, plus its batteries for charge. */
    fun capacityInPart(index: Int, type: ResourceType): Double {
        var total = 0.0
        for (module in defs[index].modules) {
            if (module is Tank && module.resource == type) total += module.capacity
            if (module is com.rm.apogee.core.part.Battery && type == ResourceType.ELECTRIC_CHARGE) total += module.capacity
        }
        return total
    }

    // --- a base's power -------------------------------------------------------

    /**
     * When its power was last settled up to, in universe seconds. NaN before the first. See
     * `World.settlePower`.
     */
    var powerSettledAt: Double = Double.NaN

    /**
     * Whether it has charge to run on. A base with none is dark: no lamps, pumping or launching.
     */
    var powered: Boolean = true

    /**
     * Until when, in universe seconds, lightning has its probe cores, stability assist and
     * reaction wheels out. 0 for never struck.
     */
    var stunnedUntil: Double = 0.0

    /** Whether lightning has its electrics out at [time]. See [stunnedUntil]. */
    fun stunned(time: Double): Boolean = time < stunnedUntil

    /** Charge in minus out, in units a second, as last worked out. A base's card shows it. */
    var powerNet: Double = 0.0

    /** Whether its fuel cells are running. See [com.rm.apogee.core.part.FuelCell]. */
    var fuelCellsOn: Boolean = false

    /** Reaction wheel torque used last tick, N·m over all axes, which the wheels drew power for. */
    var wheelWork: Double = 0.0

    /** Its link home, as last worked out. See [com.rm.apogee.core.world.Comms]. */
    var signal: com.rm.apogee.core.world.Signal = com.rm.apogee.core.world.Signal.NONE

    /** Craft its signal relays through home, by id, nearest first. Empty when direct or none. */
    var signalPath: List<Long> = emptyList()

    /** What it has done since it last left the ground, for a career's feats. Null outside a career. */
    var log: com.rm.apogee.core.career.FlightLog? = null

    /** What it's part way through, for its owner's logbook. Null until first looked at. */
    var trip: com.rm.apogee.core.career.TripLog? = null

    /** How its landing is going, for [com.rm.apogee.core.world.WorldEvent.SafeLanding]. Not saved. */
    var landing: com.rm.apogee.core.world.LandingWatch? = null

    /** World time when [signal] was last worked out, or NaN for never. */
    var signalAt: Double = Double.NaN

    /** What its drills are doing, as last worked out. */
    var drillState: com.rm.apogee.core.world.DrillState = com.rm.apogee.core.world.DrillState.OFF

    /** Charge its drills and converters last used, in units a second. Part of [powerNet]. */
    var industryDraw: Double = 0.0

    /** Charge a second its winch used this tick, winding in. */
    var winchDraw: Double = 0.0

    /** Its drills or converters have moved mass since its mass was last worked out. */
    var industryMoved: Boolean = false

    /**
     * Where its drill last bit, body-fixed, and how rich the ground was there in ore and water.
     * Redone once it has moved.
     */
    val drillSite = Vec3(Double.NaN, 0.0, 0.0)
    var drillOre: Double = 0.0
    var drillWater: Double = 0.0

    /** Seconds spent so far surveying [surveyBody] from a suitable orbit. */
    var surveyProgress: Double = 0.0
    var surveyBody: String = ""

    /** How much more of [type] the parts sharing part [partIndex]'s plumbing have room for. */
    fun roomInGroupOf(partIndex: Int, type: ResourceType): Double {
        val group = fuelGroups[partIndex]
        var total = 0.0
        for (i in resources.indices) if (fuelGroups[i] == group) total += (capacityInPart(i, type) - resources[i][type.ordinal]).coerceAtLeast(0.0)
        return total
    }

    /**
     * Puts up to [amount] of [type] into the parts sharing part [partIndex]'s plumbing. Returns how
     * much went in.
     */
    fun putIntoGroupOf(partIndex: Int, type: ResourceType, amount: Double): Double {
        val group = fuelGroups[partIndex]
        return putInto(resources.indices.filter { fuelGroups[it] == group }, type, amount)
    }

    /** How much of [type] parts [parts] hold between them. */
    fun amountIn(parts: Collection<Int>, type: ResourceType): Double = parts.sumOf { resources[it][type.ordinal] }

    /** How much more of [type] parts [parts] have room for. */
    fun roomIn(parts: Collection<Int>, type: ResourceType): Double =
        parts.sumOf { (capacityInPart(it, type) - resources[it][type.ordinal]).coerceAtLeast(0.0) }

    /** Takes up to [amount] of [type] out of [parts] in order. Returns how much came out. */
    fun takeFrom(parts: Collection<Int>, type: ResourceType, amount: Double): Double {
        var left = amount
        for (i in parts) {
            if (left <= 0.0) break
            val take = minOf(left, resources[i][type.ordinal])
            resources[i][type.ordinal] -= take
            left -= take
        }
        return amount - left
    }

    /**
     * Puts up to [amount] of [type] into [parts] as far as they'll hold. Returns how much went in.
     */
    fun putInto(parts: Collection<Int>, type: ResourceType, amount: Double): Double {
        var left = amount
        for (i in parts) {
            if (left <= 0.0) break
            val room = capacityInPart(i, type) - resources[i][type.ordinal]
            if (room <= 0.0) continue
            val put = minOf(room, left)
            resources[i][type.ordinal] += put
            left -= put
        }
        return amount - left
    }

    /**
     * Takes [amount] of charge from wherever it's held. Returns false and takes nothing if there
     * isn't that much.
     */
    fun drawCharge(amount: Double): Boolean {
        val slot = ResourceType.ELECTRIC_CHARGE.ordinal
        if (amountOf(ResourceType.ELECTRIC_CHARGE) < amount) return false
        var left = amount
        for (i in resources.indices) {
            val take = minOf(left, resources[i][slot])
            resources[i][slot] -= take
            left -= take
            if (left <= 0.0) break
        }
        return true
    }

    /**
     * Puts [amount] of charge into its batteries as far as they'll hold. Returns how much went in.
     */
    fun storeCharge(amount: Double): Double {
        val slot = ResourceType.ELECTRIC_CHARGE.ordinal
        var left = amount
        for (i in resources.indices) {
            if (left <= 0.0) break
            val room = capacityInPart(i, ResourceType.ELECTRIC_CHARGE) - resources[i][slot]
            if (room <= 0.0) continue
            val put = minOf(room, left)
            resources[i][slot] += put
            left -= put
        }
        return amount - left
    }

    fun amountInPart(partIndex: Int, type: ResourceType): Double =
        resources[partIndex][type.ordinal]

    /** The total of [type] that [partIndex] can reach through crossfeed. */
    fun amountInGroupOf(partIndex: Int, type: ResourceType): Double {
        val group = fuelGroups[partIndex]
        var total = 0.0
        for (i in resources.indices) {
            if (fuelGroups[i] == group) total += resources[i][type.ordinal]
        }
        return total
    }

    /**
     * Draws up to [amount] of [type] from the tanks [partIndex] can reach. Returns how much was
     * there. Draining evenly within a tier keeps the centre of mass sliding smoothly instead of
     * lurching as tanks empty one by one.
     */
    fun drainFromGroupOf(partIndex: Int, type: ResourceType, amount: Double): Double {
        if (amount <= 0.0) return 0.0
        val available = amountInGroupOf(partIndex, type)
        if (available <= 0.0) return 0.0

        val taken = minOf(amount, available)
        val slot = type.ordinal
        val group = fuelGroups[partIndex]
        // Outermost tier first; within a tier, evenly.
        var left = taken
        var tier = Int.MAX_VALUE
        while (left > 1e-12) {
            var top = -1
            for (i in resources.indices) {
                if (fuelGroups[i] == group && fuelTiers[i] < tier && resources[i][slot] > 0.0) top = maxOf(top, fuelTiers[i])
            }
            if (top < 0) break
            var inTier = 0.0
            for (i in resources.indices) if (fuelGroups[i] == group && fuelTiers[i] == top) inTier += resources[i][slot]
            val fromTier = minOf(left, inTier)
            val fraction = fromTier / inTier
            for (i in resources.indices) {
                if (fuelGroups[i] == group && fuelTiers[i] == top) resources[i][slot] -= resources[i][slot] * fraction
            }
            left -= fromTier
            tier = top
        }
        return taken
    }

    /**
     * Draws up to [amount] of [type] from part [partIndex] alone, as a solid motor burns its own
     * casing. Returns how much was there.
     */
    fun drainFromPart(partIndex: Int, type: ResourceType, amount: Double): Double {
        if (amount <= 0.0) return 0.0
        val slot = type.ordinal
        val taken = minOf(amount, resources[partIndex][slot])
        if (taken <= 0.0) return 0.0
        resources[partIndex][slot] -= taken
        return taken
    }

    /** Propellant that any engine that's lit right now can reach. */
    fun propellantAvailableToActiveEngines(type: ResourceType): Double {
        val counted = HashSet<Int>()
        var total = 0.0
        for (engineIndex in activeEngines()) {
            val group = fuelGroups[engineIndex]
            if (!counted.add(group)) continue
            total += amountInGroupOf(engineIndex, type)
        }
        return total
    }

    /**
     * Rebuilds the crossfeed groups. Uses [FuelGroups] so the builder's delta-v and the live
     * simulation share one rule. Only runs on a structure change, never per tick.
     */
    private fun computeFuelGroups() {
        fuelGroups = FuelGroups.compute(design, defs)
        fuelTiers = FuelGroups.tiers(design, defs)
    }

    /**
     * Resource levels part by part, for saving. Copied, since the engine loop writes the live
     * arrays every tick and a save mustn't see them half drained.
     */
    fun resourceSnapshot(): List<DoubleArray> = resources.map { it.copyOf() }

    /** Every part's levels in one flat list, for the network. See [restoreFlatResources]. */
    fun flatResources(): List<Float> {
        val out = ArrayList<Float>(resources.size * RESOURCE_COUNT)
        for (row in resources) for (value in row) out.add(value.toFloat())
        return out
    }

    /**
     * Restores levels from [flatResources]. Returns false and changes nothing if they don't fit.
     */
    fun restoreFlatResources(flat: List<Float>): Boolean {
        if (flat.size != resources.size * RESOURCE_COUNT) return false
        var k = 0
        for (row in resources) for (slot in row.indices) row[slot] = flat[k++].toDouble()
        recomputeMass(shiftBodyPosition = false)
        return true
    }

    /** Restores levels taken from [resourceSnapshot]. */
    fun restoreResources(saved: List<DoubleArray>) {
        for (i in resources.indices) {
            val row = saved.getOrNull(i) ?: continue
            row.copyInto(resources[i], endIndex = minOf(row.size, resources[i].size))
        }
        recomputeMass(shiftBodyPosition = false)
    }

    /**
     * The same parts, described again, for changes that don't move, add or remove anything (a
     * docking ring letting go, a craft getting its name back).
     */
    fun redesign(newDesign: CraftDesign) {
        require(newDesign.parts.size == design.parts.size) { "redesign keeps the same parts" }
        design = newDesign
    }

    /** Parts that have fired, and parts that have failed, by index. */
    fun activatedIndices(): List<Int> = activated.indices.filter { activated[it] }
    fun brokenIndices(): List<Int> = broken.indices.filter { broken[it] }

    /** Restores which parts are live and which have failed, after loading. */
    fun restoreStaging(
        stage: Int,
        activatedParts: List<Int>,
        brokenParts: List<Int> = emptyList(),
    ) {
        currentStage = stage.coerceIn(0, design.stages.size)
        activated.fill(false)
        for (index in activatedParts) {
            if (index in activated.indices) activated[index] = true
        }
        // Damage survives a reload, so a collapsed leg stays collapsed.
        broken.fill(false)
        for (index in brokenParts) {
            if (index in broken.indices) broken[index] = true
        }
    }

    // --- mass ---------------------------------------------------------------

    /** The current mass of one part, including whatever it's carrying. */
    fun massOfPart(index: Int): Double {
        var mass = defs[index].dryMass + flooded.getOrElse(index) { 0.0 }
        // A fairing's shell, while it's still on.
        defs[index].module<com.rm.apogee.core.part.Fairing>()?.let { if (!activated[index]) mass += 2.0 * it.shellMass }
        val amounts = resources[index]
        for (type in ResourceType.entries) {
            mass += amounts[type.ordinal] * type.densityPerUnit
        }
        return mass
    }

    /**
     * Rebuilds mass, centre of mass and inertia from the resource levels. When the centre of mass
     * moves in design space, [body]'s position shifts to match so the parts stay put.
     */
    fun recomputeMass(shiftBodyPosition: Boolean = true) {
        val masses = DoubleArray(partCount) { massOfPart(it) }
        val properties = MassProperties.compute(design, defs, masses)

        if (shiftBodyPosition) {
            scratch.setTo(properties.centerOfMass).subInPlace(centerOfMassLocal)
            if (scratch.lengthSq > 0.0) {
                body.orientation.rotate(scratch, scratchB)
                body.position.addInPlace(scratchB)
                // Asleep or founded, it's posed from where its centre of mass sleeps. That has to
                // move too, or the next tick jumps the craft by the shift.
                if (dormant) {
                    sleepOrientation.rotate(scratch, scratchB)
                    sleepPosition.addInPlace(scratchB)
                }
            }
        }

        centerOfMassLocal.setTo(properties.centerOfMass)
        recomputeContactRadius()
        body.mass = properties.mass
        body.setInertia(properties.inertia)
    }

    /**
     * [recomputeMass], but only once its load has changed its mass by more than [share]. Summing
     * parts is cheap; the inertia and centre aren't.
     */
    fun recomputeMassIfChanged(share: Double = MASS_CHANGE_SHARE) {
        var total = 0.0
        for (i in 0 until partCount) total += massOfPart(i)
        if (kotlin.math.abs(total - body.mass) > share * body.mass) recomputeMass()
    }

    /** Part [index]'s mass as it is now, dry plus what's in it, in kg. */
    fun partMass(index: Int): Double = massOfPart(index)

    /** Centre of mass in design space. */
    fun centerOfMass(out: Vec3 = Vec3()): Vec3 = out.setTo(centerOfMassLocal)

    // --- geometry -----------------------------------------------------------

    /**
     * The offset from the centre of mass, in world axes, of a point in part [index]'s local space.
     */
    fun partPointOffsetWorld(index: Int, local: Vec3, out: Vec3 = Vec3()): Vec3 {
        val placed = design.parts[index]
        placed.rotation.rotate(local, out)
        out.addInPlace(placed.position).subInPlace(centerOfMassLocal)
        return body.orientation.rotate(out, out)
    }

    /** The offset of part [index] from the centre of mass, in world axes. */
    fun partOffsetWorld(index: Int, out: Vec3 = Vec3()): Vec3 {
        out.setTo(design.parts[index].position).subInPlace(centerOfMassLocal)
        return body.orientation.rotate(out, out)
    }

    /**
     * Distance from the centre of mass to the furthest contact point, in metres. The contact solver
     * uses it to decide how finely to split a tick while spinning. Cached; it changes only with the
     * structure or the centre of mass.
     */
    var contactRadius: Double = 0.0
        private set

    private fun recomputeContactRadius() {
        var furthest = 0.0
        val point = Vec3()
        for (index in defs.indices) {
            val placed = design.parts[index]
            for (local in defs[index].contactPoints) {
                placed.rotation.rotate(local, point)
                point.addInPlace(placed.position).subInPlace(centerOfMassLocal)
                if (point.lengthSq > furthest) furthest = point.lengthSq
            }
        }
        contactRadius = kotlin.math.sqrt(furthest)
    }

    /**
     * Contact point [pointIndex] of part [index] in part space, as posed now. A leg's feet move as
     * it deploys, and the ground meets them wherever they are.
     */
    fun posedContactPoint(index: Int, pointIndex: Int, out: Vec3): Vec3 {
        out.setTo(defs[index].contactPoints[pointIndex])
        val fold = defs[index].fold ?: return out
        if (fold.stowedAngle == 0.0) return out
        val deploy = legDeploy.getOrElse(index) { 1.0 }
        if (deploy >= 1.0) return out
        val angle = Math.toRadians(fold.stowedAngle) * (1.0 - deploy)
        com.rm.apogee.core.math.Quat.fromAxisAngle(fold.axis, angle, poseFold)
        out.subInPlace(fold.hinge)
        poseFold.rotate(out, out)
        return out.addInPlace(fold.hinge)
    }

    private val poseFold = com.rm.apogee.core.math.Quat.identity()
    private val posePoint = Vec3()

    /** The world position of contact point [pointIndex] of part [index]. */
    fun contactPointWorld(index: Int, pointIndex: Int, out: Vec3 = Vec3()): Vec3 {
        val local = posedContactPoint(index, pointIndex, posePoint)
        val placed = design.parts[index]
        // Part-local to design space.
        placed.rotation.rotate(local, out)
        out.addInPlace(placed.position).subInPlace(centerOfMassLocal)
        // Design space to world.
        body.orientation.rotate(out, out)
        return out.addInPlace(body.position)
    }

    /** The offset of a contact point from the centre of mass, in world axes. */
    fun contactOffsetWorld(index: Int, pointIndex: Int, out: Vec3 = Vec3()): Vec3 {
        val local = posedContactPoint(index, pointIndex, posePoint)
        val placed = design.parts[index]
        placed.rotation.rotate(local, out)
        out.addInPlace(placed.position).subInPlace(centerOfMassLocal)
        return body.orientation.rotate(out, out)
    }

    /**
     * The reverse of [contactPointWorld]: a world point in part [index]'s local frame, into [out].
     * It lives here because it needs the centre of mass.
     */
    fun worldToPartLocal(index: Int, worldPoint: Vec3, out: Vec3 = Vec3()): Vec3 {
        val placed = design.parts[index]
        out.setTo(worldPoint).subInPlace(body.position)
        body.orientation.inverseRotate(out, out)
        out.addInPlace(centerOfMassLocal).subInPlace(placed.position)
        return placed.rotation.inverseRotate(out, out)
    }

    /**
     * A world point in this craft's design space, the frame `CraftDesign` positions use. Merging
     * two craft needs it. [worldToPartLocal] goes one step further into a part's frame.
     */
    fun worldToDesign(worldPoint: Vec3, out: Vec3 = Vec3()): Vec3 {
        out.setTo(worldPoint).subInPlace(body.position)
        body.orientation.inverseRotate(out, out)
        return out.addInPlace(centerOfMassLocal)
    }

    /** The world position of part [index], in the reference body's frame. */
    fun partPositionWorld(index: Int, out: Vec3 = Vec3()): Vec3 =
        partOffsetWorld(index, out).addInPlace(body.position)

    /** The craft's nose direction (+Y in design space) in world axes. */
    fun forward(out: Vec3 = Vec3()): Vec3 = body.orientation.rotate(Vec3.unitY(), out)

    // --- staging ------------------------------------------------------------

    fun isActivated(index: Int): Boolean = activated[index]

    /** Whether gear part [index] (see [com.rm.apogee.core.part.PartDef.fold]) should be down: the gear is, and it isn't broken. */
    fun gearDown(index: Int): Boolean = control.gear && !broken[index]

    /** Whether any part goes up and down with the gear. */
    val hasGear: Boolean get() = defs.any { it.fold != null }

    /** Whether any of its gear folds away, so the switch does something you'd see. */
    val gearFolds: Boolean get() = defs.any { (it.fold?.stowedAngle ?: 0.0) != 0.0 }

    /** Whether part [index] is working, meaning it's staged and hasn't failed since. */
    fun isWorking(index: Int): Boolean = activated[index] && !broken[index] && groupState(index) >= 0

    /**
     * Each action group's state, by group number (1 to 3): 0 follows the controls, 1 on, -1 off.
     */
    var groupStates = IntArray(GROUPS + 1)

    /** The state of the action group part [index] is in, or 0 if it's in none. */
    fun groupState(index: Int): Int {
        val group = design.parts.getOrNull(index)?.group ?: 0
        return if (group in 1..GROUPS) groupStates[group] else 0
    }

    /**
     * Whether part [index] runs, given it would by the craft's controls when [normal]. A group
     * switched on runs it anyway; one switched off stops it.
     */
    fun running(index: Int, normal: Boolean): Boolean = when (groupState(index)) {
        1 -> true
        -1 -> false
        else -> normal
    }

    /**
     * Whether lamp [index] is switched on, by the light switch (see
     * [com.rm.apogee.core.part.LightMode]) or its group, when it's [dark] where the craft is.
     */
    fun lampOn(index: Int, dark: Boolean): Boolean = running(
        index,
        when (control.lights) {
            com.rm.apogee.core.part.LightMode.OFF -> false
            com.rm.apogee.core.part.LightMode.ON -> true
            com.rm.apogee.core.part.LightMode.AUTO -> dark
        },
    )

    fun isBroken(index: Int): Boolean = broken[index]

    /** Records a part failure. Returns false if it had already failed. */
    fun breakPart(index: Int): Boolean {
        if (index !in broken.indices || broken[index]) return false
        broken[index] = true
        return true
    }

    /**
     * Fires the next stage and marks its parts active. Returns them so the caller can split off
     * decoupled parts, which only [com.rm.apogee.core.world.World] can do.
     */
    fun activateNextStage(): List<Int> {
        if (currentStage >= design.stages.size) return emptyList()
        val stage = design.stages[currentStage]
        currentStage++
        for (index in stage.activatedParts) {
            if (index in activated.indices) activated[index] = true
        }
        return stage.activatedParts
    }

    /** Engines that are lit and still have propellant to burn. A solid motor ignores its group. */
    fun activeEngines(): List<Int> {
        val result = ArrayList<Int>(4)
        for (i in defs.indices) {
            if (!activated[i]) continue
            val engine = defs[i].module<Engine>() ?: continue
            if (groupState(i) < 0 && !engine.solid) continue
            result.add(i)
        }
        return result
    }

    /** Whether a solid motor is lit with fuel left in it. */
    val solidLit: Boolean
        get() {
            if (!hasSolid) return false
            for (i in defs.indices) {
                if (!activated[i]) continue
                val engine = defs[i].module<Engine>() ?: continue
                if (engine.solid && resources[i][engine.propellant.ordinal] > 0.0) return true
            }
            return false
        }

    /** Whether any part is a solid motor, worked out again only when its parts change. */
    private val hasSolid: Boolean
        get() {
            val now = defs
            if (hasSolidFor !== now) {
                hasSolidCache = now.any { it.module<Engine>()?.solid == true }
                hasSolidFor = now
            }
            return hasSolidCache
        }
    private var hasSolidCache = false
    private var hasSolidFor: List<PartDef>? = null

    /** Whether the next stage lights a solid motor. */
    val solidNext: Boolean
        get() = design.stages.getOrNull(currentStage)?.activatedParts?.any { defs.getOrNull(it)?.module<Engine>()?.solid == true } == true

    /** Whether it's under power: throttle open, or a solid motor burning. */
    val burning: Boolean get() = control.throttle > 0.0 || solidLit

    /**
     * Replaces this vessel's structure and keeps its motion, as in decoupling. Surviving parts keep
     * their resource levels.
     */
    fun replaceStructure(
        newDesign: CraftDesign,
        newDefs: List<PartDef>,
        keptIndices: List<Int>,
    ) {
        val newResources = Array(newDesign.parts.size) { DoubleArray(RESOURCE_COUNT) }
        val newActivated = BooleanArray(newDesign.parts.size)
        val newBroken = BooleanArray(newDesign.parts.size)
        val newDeploy = DoubleArray(newDesign.parts.size)
        val newSpool = DoubleArray(newDesign.parts.size)
        val newHealth = DoubleArray(newDesign.parts.size) { 1.0 }
        val newCrumple = FloatArray(newDesign.parts.size * 3)
        val newTemperature = DoubleArray(newDesign.parts.size) { AMBIENT_TEMPERATURE }
        val newFlooded = DoubleArray(keptIndices.size)
        val newCrew = Array(newDesign.parts.size) { NO_CREW }
        keptIndices.forEachIndexed { newIndex, oldIndex ->
            newTemperature[newIndex] = temperature.getOrElse(oldIndex) { AMBIENT_TEMPERATURE }
            newCrew[newIndex] = crew.getOrElse(oldIndex) { NO_CREW }
            newFlooded[newIndex] = flooded.getOrElse(oldIndex) { 0.0 }
            resources[oldIndex].copyInto(newResources[newIndex])
            newActivated[newIndex] = activated[oldIndex]
            newBroken[newIndex] = broken[oldIndex]
            newDeploy[newIndex] = legDeploy.getOrElse(oldIndex) { 0.0 }
            newSpool[newIndex] = spool.getOrElse(oldIndex) { 0.0 }
            newHealth[newIndex] = health.getOrElse(oldIndex) { 1.0 }
            for (k in 0..2) newCrumple[newIndex * 3 + k] = crumple.getOrElse(oldIndex * 3 + k) { 0f }
        }

        design = newDesign
        defs = newDefs
        resources = newResources
        flooded = newFlooded
        activated = newActivated
        broken = newBroken
        health = newHealth
        crumple = newCrumple
        temperature = newTemperature
        crew = newCrew
        resetStress(newDesign.parts.size)
        resetPose(newDeploy, newSpool)
        name = newDesign.name
        computeFuelGroups()
        recomputeMass()
    }

    // --- dormancy -----------------------------------------------------------

    /**
     * Whether this craft is on rails against the ground. Dormant craft aren't stepped at all: no
     * forces, integration or terrain sampling.
     *
     * Dormant never means gone. It keeps its position, still collides, and wakes the moment
     * anything touches it.
     */
    var dormant: Boolean = false
        private set

    /**
     * Where it sleeps, in the body's rotating frame. The inertial state isn't frozen, because a
     * craft at rest is moving at the planet's spin speed; that's rebuilt from the body's rotation
     * each tick.
     */
    private val sleepPosition = Vec3()
    private val sleepOrientation = Quat.identity()

    /** Ticks spent within the stillness thresholds, so it doesn't flicker. */
    private var settledTicks: Int = 0

    /** The pose this craft had last tick, in the body's rotating frame. */
    private val lastRestPosition = Vec3()
    private val lastRestOrientation = Quat.identity()
    private var hasRestPose = false
    private val restScratch = Vec3()

    /** The pose it has kept near for [lingered] ticks, in the body's rotating frame. See [lingers]. */
    private val lingerPosition = Vec3()
    private val lingerOrientation = Quat.identity()
    private var lingered = 0
    private var lingerGap = 0

    /**
     * How far this craft has moved across the ground since the last call, in metres, counting
     * rotation at the rim. It measures distance because a craft on sprung legs ends every tick
     * holding the impulse that cancelled gravity (0.163 m/s), so its speed never reads zero.
     *
     * Returns a large number the first time, so nothing anchors on its first tick of contact.
     */
    /**
     * Moves every universe time it keeps by [shift] seconds: for a craft coming out of a warp
     * bubble onto the world's clock. One place, so nothing timed is left behind.
     */
    fun retime(shift: Double) {
        if (!powerSettledAt.isNaN()) powerSettledAt += shift
        if (!airSampledAt.isNaN()) airSampledAt += shift
        if (!rightingStart.isNaN()) rightingStart += shift
        if (!signalAt.isNaN()) signalAt += shift
        if (stunnedUntil > 0.0) stunnedUntil += shift
        trip?.retime(shift)
        landing?.retime(shift)
        log?.retime(shift)
        for (i in plannedBurns.indices) plannedBurns[i] = plannedBurns[i].copy(time = plannedBurns[i].time + shift)
    }

    fun groundMovementSince(position: Vec3, orientation: Quat): Double {
        if (!hasRestPose) {
            lastRestPosition.setTo(position)
            lastRestOrientation.setTo(orientation)
            hasRestPose = true
            return Double.MAX_VALUE
        }

        restScratch.setTo(position).subInPlace(lastRestPosition)
        val linear = restScratch.length

        val dot = kotlin.math.abs(lastRestOrientation dot orientation).coerceAtMost(1.0)
        val turned = 2.0 * kotlin.math.acos(dot)

        lastRestPosition.setTo(position)
        lastRestOrientation.setTo(orientation)
        return linear + turned * contactRadius
    }

    /**
     * Whether it has stayed within [reach] metres of one pose for [ticks] ticks, turning at the rim
     * counted. [on] false starts it over, and so does being off the ground for more than [gap]
     * ticks in a row. Called once a tick with its body-fixed pose.
     */
    fun lingers(on: Boolean, touching: Boolean, position: Vec3, orientation: Quat, reach: Double, ticks: Int, gap: Int): Boolean {
        lingerGap = if (touching) 0 else lingerGap + 1
        if (!on || lingerGap > gap) { lingered = 0; return false }
        if (lingered > 0) {
            val turned = 2.0 * kotlin.math.acos(kotlin.math.abs(lingerOrientation dot orientation).coerceAtMost(1.0))
            if (restScratch.setTo(position).subInPlace(lingerPosition).length + turned * contactRadius > reach) lingered = 0
        }
        if (lingered == 0) {
            lingerPosition.setTo(position)
            lingerOrientation.setTo(orientation)
        }
        lingered++
        return touching && lingered > ticks
    }

    /** Forgets the tracked pose, so a craft that has been moved starts fresh. */
    fun forgetRestPose() {
        hasRestPose = false
    }

    /** Puts the craft to sleep at its current pose, in the rotating frame of [bodyRotation]. */
    fun sleep(bodyRotation: Quat) {
        if (dormant) return
        bodyRotation.inverseRotate(body.position, sleepPosition)
        sleepOrientation.setTo(bodyRotation.conjugate().times(body.orientation))
        dormant = true
        shaken = false
        settledTicks = 0
    }

    /**
     * Where and how it sleeps, body-fixed: on the ground, aloft or still under water. Null when
     * awake, founded, riding the sea or on a deck. For saving.
     */
    fun sleepPose(): Pair<Vec3, Quat>? =
        if (dormant && !anchored && !afloat && ridingOn == null) sleepPosition.copy() to sleepOrientation.copy() else null

    /**
     * Asleep again at a saved body-fixed pose (see [sleepPose]), touching the ground and held up
     * by water as it was when saved.
     */
    fun sleepAt(position: Vec3, orientation: Quat, touching: Boolean, buoyed: Boolean, groundedSeconds: Double) {
        if (dormant) return
        sleepPosition.setTo(position)
        sleepOrientation.setTo(orientation)
        touchingGround = touching
        this.buoyed = buoyed
        this.groundedSeconds = groundedSeconds
        liftedSeconds = 0.0
        dormant = true
        shaken = false
        settledTicks = 0
    }

    /**
     * Retakes its sleeping turn from how it's turned now. For a craft set down at its balance
     * afloat after it went to sleep.
     */
    fun retakeTurn(bodyRotation: Quat) {
        sleepOrientation.setTo(bodyRotation.conjugate().times(body.orientation))
    }

    /**
     * Pinned to the ground as a founded base: asleep for good and riding the planet round, but
     * touching never wakes it. Its body is [com.rm.apogee.core.physics.RigidBody.fixed] so nothing
     * moves it, though its parts still take the blow.
     */
    var anchored: Boolean = false
        private set

    /** Anchors it where it is now, in the rotating frame [bodyRotation] describes. */
    fun anchor(bodyRotation: Quat) {
        if (dormant && !anchored) wake()
        anchored = false
        dormant = false
        sleep(bodyRotation)
        body.linearVelocity.setZero()
        body.angularVelocity.setZero()
        anchored = true
        body.fixed = true
    }

    /** Re-anchors where it is, after a structure change moved its centre of mass. */
    fun reanchor(bodyRotation: Quat) {
        if (!anchored) return
        anchored = false
        dormant = false
        body.fixed = false
        anchor(bodyRotation)
    }

    /** Lets go of the ground, so it's an ordinary craft again, awake. */
    fun unanchor() {
        if (!anchored) return
        anchored = false
        body.fixed = false
        wake()
    }

    /** Returns true if this call is what woke it. It never wakes one that's [anchored]. */
    fun wake(): Boolean {
        if (anchored) return false
        if (!dormant) {
            settledTicks = 0
            return false
        }
        dormant = false
        afloat = false
        ridingOn = null
        settledTicks = 0
        lingered = 0
        hasRestPose = false
        // Asleep it didn't feel the water, so what it carried then is out of date.
        resetWaterLoad()
        return true
    }

    /**
     * Rebuilds a sleeping craft's inertial pose from the body's rotation. Four rotations instead of
     * a full force and contact pass.
     */
    fun followRotation(bodyRotation: Quat, surfaceVelocity: Vec3, spin: Vec3) {
        bodyRotation.rotate(sleepPosition, body.position)
        // setTo then mulInPlace, since `a * b` allocates and this runs for every sleeping craft
        // every tick.
        body.orientation.setTo(bodyRotation).mulInPlace(sleepOrientation)
        body.linearVelocity.setTo(surfaceVelocity)
        body.angularVelocity.setTo(spin)
    }

    /**
     * Asleep afloat: riding the sea with the tide and waves instead of pinned to the ground. It
     * sits [draft] metres from the surface to its centre, tilted as the water was ([sleepNormal],
     * body-fixed) when it settled.
     */
    var afloat = false

    /**
     * Asleep on another craft's deck: which craft, and where it sits in that craft's frame, so it
     * goes where the deck goes. Null when not. Not saved; loaded, it wakes and settles on the deck
     * again.
     */
    var ridingOn: VesselId? = null
    private val rideOffset = Vec3()
    private val rideTurn = Quat()

    /** Goes to sleep on [deck], as it sits on it now. */
    fun ride(deck: Vessel) {
        if (dormant) return
        rideOffset.setTo(body.position).subInPlace(deck.body.position)
        deck.body.orientation.inverseRotate(rideOffset, rideOffset)
        rideTurn.setTo(deck.body.orientation.conjugate().times(body.orientation))
        dormant = true
        shaken = false
        ridingOn = deck.id
        settledTicks = 0
    }

    /** Posed where it sleeps on [deck], moving with it. */
    fun followRide(deck: Vessel) {
        deck.body.orientation.rotate(rideOffset, body.position).addInPlace(deck.body.position)
        body.orientation.setTo(deck.body.orientation).mulInPlace(rideTurn).normalizeInPlace()
        deck.body.velocityAtOffset(rideScratch.setTo(body.position).subInPlace(deck.body.position), body.linearVelocity)
        body.angularVelocity.setTo(deck.body.angularVelocity)
    }

    private val rideScratch = Vec3()
    var draft = 0.0
    val sleepNormal = Vec3()

    /** Where it went to sleep, body-fixed, unit length. */
    fun sleepDirection(out: Vec3): Vec3 = out.setTo(sleepPosition).normalizeInPlace()

    /**
     * The pose of a craft asleep afloat: out along where it went to sleep, [radius] from the
     * centre, tipped by [tilt] (body-fixed) and turned by [bodyRotation].
     */
    fun followSea(bodyRotation: Quat, radius: Double, tilt: Quat, velocity: Vec3, spin: Vec3) {
        seaScratch.setTo(sleepPosition).normalizeInPlace().mulInPlace(radius)
        bodyRotation.rotate(seaScratch, body.position)
        body.orientation.setTo(bodyRotation).mulInPlace(tilt).mulInPlace(sleepOrientation)
        body.linearVelocity.setTo(velocity)
        body.angularVelocity.setTo(spin)
    }

    private val seaScratch = Vec3()

    /**
     * Counts still ticks in a row and reports when it's been still long enough to sleep, so a craft
     * rocking on its gear doesn't flicker in and out of dormancy.
     */
    fun noteStillness(still: Boolean, requiredTicks: Int): Boolean {
        if (!still) {
            settledTicks = 0
            return false
        }
        settledTicks++
        return settledTicks >= requiredTicks
    }

    /**
     * Takes on [other]'s parts as well as its own, becoming [newDesign]. [replaceStructure] can
     * only describe part of one craft, so merging has its own path.
     *
     * [newDesign] must be this craft's parts in order followed by [other]'s, as
     * [com.rm.apogee.core.world.World]'s merge builds it. Per-part state is carried by position.
     */
    fun absorb(newDesign: CraftDesign, newDefs: List<PartDef>, other: Vessel) {
        val own = design.parts.size
        require(newDesign.parts.size == own + other.design.parts.size) {
            "merged design must be this craft's parts followed by the other's"
        }

        val newResources = Array(newDesign.parts.size) { DoubleArray(RESOURCE_COUNT) }
        val newActivated = BooleanArray(newDesign.parts.size)
        val newBroken = BooleanArray(newDesign.parts.size)

        val newDeploy = DoubleArray(newDesign.parts.size)
        val newSpool = DoubleArray(newDesign.parts.size)
        val newHealth = DoubleArray(newDesign.parts.size) { 1.0 }
        val newCrumple = FloatArray(newDesign.parts.size * 3)
        val newTemperature = DoubleArray(newDesign.parts.size)
        temperature.copyInto(newTemperature, 0, 0, own)
        other.temperature.copyInto(newTemperature, own)
        val newCrew = Array(newDesign.parts.size) { if (it < own) crew.getOrElse(it) { NO_CREW } else other.crew.getOrElse(it - own) { NO_CREW } }
        val newFlooded = DoubleArray(newDesign.parts.size)
        for (i in 0 until own) newFlooded[i] = flooded.getOrElse(i) { 0.0 }
        for (j in other.design.parts.indices) newFlooded[own + j] = other.flooded.getOrElse(j) { 0.0 }
        for (i in 0 until own) {
            resources[i].copyInto(newResources[i])
            newActivated[i] = activated[i]
            newBroken[i] = broken[i]
            newDeploy[i] = legDeploy.getOrElse(i) { 0.0 }
            newSpool[i] = spool.getOrElse(i) { 0.0 }
            newHealth[i] = health[i]
            crumple.copyInto(newCrumple, i * 3, i * 3, i * 3 + 3)
        }
        for (j in other.design.parts.indices) {
            other.resources[j].copyInto(newResources[own + j])
            newActivated[own + j] = other.activated[j]
            newBroken[own + j] = other.broken[j]
            newDeploy[own + j] = other.legDeploy.getOrElse(j) { 0.0 }
            newSpool[own + j] = other.spool.getOrElse(j) { 0.0 }
            newHealth[own + j] = other.health[j]
            other.crumple.copyInto(newCrumple, (own + j) * 3, j * 3, j * 3 + 3)
        }

        design = newDesign
        defs = newDefs
        resources = newResources
        flooded = newFlooded
        activated = newActivated
        broken = newBroken
        health = newHealth
        crumple = newCrumple
        temperature = newTemperature
        crew = newCrew
        resetStress(newDesign.parts.size)
        resetPose(newDeploy, newSpool)
        computeFuelGroups()
        recomputeMass()
    }

    private fun resetStress(parts: Int) {
        wet = null
        partForce = DoubleArray(parts * 3)
        waterLoad = DoubleArray(parts * 3) { Double.NaN }
        slamLoad = DoubleArray(parts * 6)
        slamming = false
        jointLoad = FloatArray(parts)
        surfaceLoad = FloatArray(parts)
        stress = 0.0
        worstJoint = -1
    }

    override fun toString(): String = "Vessel($id '$name', ${partCount}p, ${body.mass.toInt()}kg)"

    companion object {
        /** Share of its mass a craft can drift by before the full recompute runs again. */
        const val MASS_CHANGE_SHARE = 0.001

        /** Which way each rotor of [design] turns: see [rotorSpin]. The builder's stats use it too. */
        fun rotorSpins(design: CraftDesign, defs: List<com.rm.apogee.core.part.PartDef>): IntArray {
            val spins = IntArray(defs.size)
            val lifting = defs.indices.filter { defs[it].module<com.rm.apogee.core.part.Rotor>()?.tail == false }
            for (i in defs.indices) spins[i] = defs[i].module<com.rm.apogee.core.part.Rotor>()?.spin?.let { if (it < 0) -1 else 1 } ?: 0
            if (lifting.size >= 2 && lifting.size % 2 == 0) {
                // Round the craft's up axis, from the middle of the rotors.
                val up = design.orientation.up
                val middle = Vec3()
                for (i in lifting) middle.addInPlace(design.parts[i].position)
                middle.mulInPlace(1.0 / lifting.size)
                val across = (if (kotlin.math.abs(up.x) < 0.9) Vec3.unitX() else Vec3.unitY()).cross(up).normalizeInPlace()
                val other = up.cross(across)
                val order = lifting.sortedBy { i ->
                    val r = Vec3().setTo(design.parts[i].position).subInPlace(middle)
                    kotlin.math.atan2(r dot other, r dot across)
                }
                order.forEachIndexed { k, i -> spins[i] = if (k % 2 == 0) 1 else -1 }
            }
            return spins
        }

        /** How many action groups a craft can have. */
        const val GROUPS = 3

        private val RESOURCE_COUNT = ResourceType.entries.size

        /** A part nobody is in. */
        val NO_CREW = LongArray(0)

        /** Where every part's temperature starts, in K. */
        const val AMBIENT_TEMPERATURE = 288.0
    }
}
