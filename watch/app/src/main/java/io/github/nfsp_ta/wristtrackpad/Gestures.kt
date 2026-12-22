package io.github.nfsp_ta.wristtrackpad

import kotlin.math.hypot
import kotlin.math.min

/** A single one-shot timer; setting it replaces whatever was pending. */
interface OneShot {
    fun set(ms: Long, block: () -> Unit)
    fun cancel()
}

/**
 * Turns touches (positions in dp) into pointer actions:
 * tap = click, two-finger tap or long press = right click, tap then drag = drag.
 */
class Gestures(private val out: Output, private val timer: OneShot) {
    interface Output {
        fun move(dx: Float, dy: Float)
        fun click()
        fun rightClick()
        fun hold(down: Boolean)

        /** Lets the caller claim a tap, for the menu. */
        fun interceptTap(x: Float, y: Float): Boolean

        /** A tap was recognised; the click itself may follow a little later. */
        fun tapFeedback()
    }

    /** How long a tap waits for a second touch before it becomes a click. */
    var doubleTapMs = DOUBLE_TAP_MS

    private var startX = 0f
    private var startY = 0f
    private var startTime = 0L
    private var lastX = 0f
    private var lastY = 0f
    private var lastTime = 0L
    private var speed = 0f
    private var moving = false
    private var tappable = false
    private var twoFingers = false

    /** A tap is waiting to become a click, a double click or a drag. */
    private var pendingClick = false

    /** This touch came straight after a tap. */
    private var second = false
    private var dragging = false

    fun down(x: Float, y: Float, time: Long) {
        timer.cancel()
        second = pendingClick && hypot(x - startX, y - startY) < SECOND_TAP_DISTANCE
        if (pendingClick && !second) out.click()
        pendingClick = false
        startX = x; startY = y; startTime = time
        anchor(x, y, time)
        moving = false
        tappable = true
        twoFingers = false
        if (dragging) return // the finger was only repositioned
        if (second) {
            timer.set(TAP_MS) { startDrag() }
        } else {
            timer.set(LONG_PRESS_MS) {
                tappable = false
                out.rightClick()
            }
        }
    }

    fun secondFingerDown() {
        if (moving || dragging || !tappable) return
        timer.cancel()
        twoFingers = true
    }

    fun move(x: Float, y: Float, time: Long) {
        if (!moving) {
            // Ignore the wobble of a tap, so that clicking does not nudge the pointer.
            val slop = if (twoFingers) TWO_FINGER_SLOP else SLOP
            if (hypot(x - startX, y - startY) < slop) return
            timer.cancel()
            moving = true
            tappable = false
            twoFingers = false
            if (second && !dragging) startDrag()
            anchor(x, y, time)
            return
        }
        val dx = x - lastX
        val dy = y - lastY
        val dt = (time - lastTime).coerceAtLeast(1)
        speed += (hypot(dx, dy) / dt - speed) * 0.4f
        val gain = gain(speed)
        lastX = x; lastY = y; lastTime = time
        if (dx != 0f || dy != 0f) out.move(dx * gain, dy * gain)
    }

    /** The last finger was lifted. */
    fun up(time: Long) {
        timer.cancel()
        val held = time - startTime
        val tap = tappable && held <= TAP_MS
        when {
            dragging && tap -> endDrag()
            // Leave time to put the finger back down: a watch is too small for one long drag.
            dragging -> timer.set(DRAG_LINGER_MS) { endDrag() }
            twoFingers -> {
                if (second) out.click()
                if (held <= TWO_FINGER_MS) out.rightClick()
            }
            tap && !second && out.interceptTap(startX, startY) -> Unit
            tap -> {
                out.tapFeedback()
                if (second) {
                    out.click()
                    out.click()
                } else {
                    pendingClick = true
                    timer.set(doubleTapMs) {
                        pendingClick = false
                        out.click()
                    }
                }
            }
            second -> out.click()
        }
        tappable = false
        twoFingers = false
        second = false
    }

    fun cancel() {
        timer.cancel()
        if (dragging) endDrag()
        pendingClick = false
        tappable = false
        twoFingers = false
        second = false
    }

    private fun anchor(x: Float, y: Float, time: Long) {
        lastX = x; lastY = y; lastTime = time
        speed = 0f
    }

    private fun startDrag() {
        second = false
        tappable = false
        dragging = true
        out.hold(true)
    }

    private fun endDrag() {
        dragging = false
        out.hold(false)
    }

    companion object {
        const val SLOP = 4f
        const val TWO_FINGER_SLOP = 12f
        const val SECOND_TAP_DISTANCE = 48f
        const val TAP_MS = 250L
        const val TWO_FINGER_MS = 400L
        const val LONG_PRESS_MS = 450L

        const val DOUBLE_TAP_MS = 180L
        const val DRAG_LINGER_MS = 350L

        /** Pixels per dp: fine control when slow, most of a desktop per swipe when fast. */
        fun gain(dpPerMs: Float): Float {
            val t = min(dpPerMs / 1.2f, 1f)
            return 1f + 5f * t * t * (3 - 2 * t)
        }
    }
}
