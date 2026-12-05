package app.remotetv.android.ui

import kotlin.math.abs
import kotlin.math.hypot

/** Swipe-pad gestures in swipe mode (v4 3.2): one arrow per swipe, tap = OK, two-finger tap = Back. */
enum class PadGesture(val key: String?) {
    UP("up"), DOWN("down"), LEFT("left"), RIGHT("right"), OK("ok"), BACK("back"), NONE(null)
}

object SwipeClassifier {
    /**
     * @param dx,dy total finger travel in px (screen coordinates: +y is down)
     * @param maxFingers most fingers down at once during the gesture
     * @param durationMs finger-down to last finger-up
     * @param slopPx travel below which a gesture is a tap
     */
    fun classify(dx: Float, dy: Float, maxFingers: Int, durationMs: Long, slopPx: Float, tapTimeoutMs: Long = 350): PadGesture {
        val dist = hypot(dx, dy)
        if (dist < slopPx) {
            if (durationMs > LONG_PRESS_MS) return PadGesture.NONE
            return when {
                maxFingers >= 2 && durationMs <= tapTimeoutMs * 2 -> PadGesture.BACK
                maxFingers == 1 && durationMs <= tapTimeoutMs * 2 -> PadGesture.OK
                else -> PadGesture.NONE
            }
        }
        if (maxFingers >= 2) return PadGesture.NONE
        // Require a clear dominant axis so diagonal smudges do nothing rather than the wrong thing.
        val ax = abs(dx); val ay = abs(dy)
        if (ax < ay * AXIS_RATIO && ay < ax * AXIS_RATIO) return PadGesture.NONE
        return if (ax > ay) { if (dx > 0) PadGesture.RIGHT else PadGesture.LEFT }
        else { if (dy > 0) PadGesture.DOWN else PadGesture.UP }
    }

    private const val AXIS_RATIO = 1.3f
    private const val LONG_PRESS_MS = 900L
}
