package com.rm.apogee.game.tutorial

/**
 * Where you've got to in [tutorial]. Each look at the craft checks only the step you're on. When it
 * holds (for its [Step.holdFor]) the step gets a tick, and [TICK_SECONDS] later the next one comes.
 * A step can also send you back to an earlier one (see [Step.back]).
 */
class TutorialRun(val tutorial: Tutorial) {
    /** The step you're on, or the step count once it's all done. */
    var index = 0
        private set

    /** The first look in flight, and the look when this step began, for checks against them. */
    var first: TutorialView? = null
        private set
    var stepStart: TutorialView? = null
        private set

    private var heldSince = Double.NaN
    private var lostSince = Double.NaN
    private var tickedAt = Double.NaN

    /** The control to light up for the step you're on, or null for none. */
    private var pointing: Control? = null

    /** The same for a controller, where it isn't the same one. */
    private var padPointing: Control? = null

    /** What the step you're on says instead of its own words, or null. */
    private var instead: String? = null

    val finished: Boolean get() = index >= tutorial.steps.size

    /** What to show now. */
    val line: TutorialLine
        get() {
            val count = tutorial.steps.size
            if (finished) return TutorialLine(tutorial.title, count, count, ticked = true, finished = true)
            return TutorialLine(instead ?: tutorial.steps[index].text, index + 1, count, ticked = !tickedAt.isNaN(), finished = false, point = pointing,
                padText = if (instead == null) tutorial.steps[index].pad else null, padPoint = padPointing)
        }

    /** Takes a look at [view] at [now] seconds. Returns whether [line] changed. */
    fun tick(view: TutorialView, now: Double): Boolean {
        if (finished) return false
        if (view.builder == null && first == null) first = view
        // A new step, or out of the Vehicle Assembly into flight, starts its own measure.
        val began = stepStart
        if (began == null || (began.builder == null) != (view.builder == null)) stepStart = view
        if (!tickedAt.isNaN()) {
            if (now - tickedAt < TICK_SECONDS) return false
            index++
            tickedAt = Double.NaN
            heldSince = Double.NaN
            stepStart = view
            begin(view)
            return true
        }
        val step = tutorial.steps[index]
        if (!step.check(view, this)) {
            heldSince = Double.NaN
            val back = step.back(view)?.takeIf { it in 0 until index }
            if (back == null) lostSince = Double.NaN else if (lostSince.isNaN()) lostSince = now
            if (back == null || now - lostSince < step.backFor) return show(step, view)
            lostSince = Double.NaN
            index = back
            stepStart = view
            begin(view)
            return true
        }
        lostSince = Double.NaN
        if (heldSince.isNaN()) heldSince = now
        if (now - heldSince < step.holdFor) return show(step, view)
        tickedAt = now
        pointing = null
        padPointing = null
        return true
    }

    private fun begin(view: TutorialView) {
        pointing = null
        padPointing = null
        instead = null
        if (!finished) show(tutorial.steps[index], view)
    }

    /** Keeps up what [step] points at and says. True if either changed. */
    private fun show(step: Step, view: TutorialView): Boolean {
        val control = step.point(view)
        val words = step.instead(view)
        val padControl = step.padPoint(view)
        if (control == pointing && padControl == padPointing && words == instead) return false
        pointing = control
        padPointing = padControl
        instead = words
        return true
    }

    companion object {
        /** How long a tick shows before the next step. */
        const val TICK_SECONDS = 1.2
    }
}

/**
 * One line of a tutorial on screen: the step's [text], which of how many, whether it's done, and
 * the control to light up. [padText] and [padPoint] are for a controller, where they differ.
 */
data class TutorialLine(
    val text: String, val number: Int, val count: Int, val ticked: Boolean, val finished: Boolean, val point: Control? = null,
    val padText: String? = null, val padPoint: Control? = null,
)
