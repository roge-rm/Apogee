package com.rm.apogee.core.career

import com.rm.apogee.core.craft.CraftDesign
import kotlinx.serialization.Serializable

/** A player's best Grand Tour: one crew member's trip from Terra, landing on other worlds, and home. */
@Serializable
data class GrandTour(
    /** The worlds landed on, by id, each once, in order. */
    val worlds: List<String> = emptyList(),
    /** How long it took, and when it ended, universe seconds. */
    val seconds: Double = 0.0,
    val at: Double = -1.0,
    /** Who went. */
    val crew: String = "",
    /** The craft that came home, and its design for a picture. Null for someone who came down in a suit. */
    val craft: String = "",
    val design: CraftDesign? = null,
) {
    val grade: Grade get() = Feat.GRAND_TOUR.gradeFor(worlds.size.toDouble())

    /** More worlds, or as many in less time. */
    fun beats(other: GrandTour?): Boolean =
        other == null || worlds.size > other.worlds.size || (worlds.size == other.worlds.size && seconds < other.seconds)

    companion object {
        /** Worlds it takes besides Terra. */
        const val LEAST = 3
    }
}

/**
 * The best Grand Tour medal whose page has been shown in each career, by the career's key, kept as
 * one line of text ("career=1"), by [Grade.ordinal].
 */
class ToursShown private constructor(private val shown: Map<String, Int>) {
    /** Whether [tour]'s page is still to be shown in [career]. */
    fun due(career: String, tour: GrandTour?): Boolean =
        tour != null && (shown[CareerPins.clean(career)] ?: -1) < tour.grade.ordinal

    /** These with [tour]'s page shown in [career]. */
    fun with(career: String, tour: GrandTour): ToursShown = ToursShown(shown + (CareerPins.clean(career) to tour.grade.ordinal))

    /** These with nothing past what [career] has now, since a revert can take a medal back. */
    fun within(career: String, tour: GrandTour?): ToursShown {
        val key = CareerPins.clean(career)
        val had = shown[key] ?: return this
        return when {
            tour == null -> ToursShown(shown - key)
            had > tour.grade.ordinal -> with(career, tour)
            else -> this
        }
    }

    override fun toString(): String = shown.entries.joinToString(",") { "${it.key}=${it.value}" }

    companion object {
        fun parse(text: String): ToursShown = ToursShown(
            text.split(',').mapNotNull { entry ->
                val at = entry.lastIndexOf('=')
                val grade = entry.substring(at + 1).toIntOrNull()
                if (at <= 0 || grade == null) null else entry.substring(0, at) to grade
            }.toMap(),
        )
    }
}
