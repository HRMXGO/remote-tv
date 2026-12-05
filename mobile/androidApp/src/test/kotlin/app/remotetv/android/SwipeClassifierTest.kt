package app.remotetv.android

import app.remotetv.android.ui.PadGesture
import app.remotetv.android.ui.SwipeClassifier
import kotlin.test.Test
import kotlin.test.assertEquals

class SwipeClassifierTest {
    private val slop = 20f

    @Test fun tapIsOk() = assertEquals(PadGesture.OK, SwipeClassifier.classify(3f, -2f, 1, 120, slop))
    @Test fun twoFingerTapIsBack() = assertEquals(PadGesture.BACK, SwipeClassifier.classify(4f, 4f, 2, 150, slop))
    @Test fun longPressDoesNothing() = assertEquals(PadGesture.NONE, SwipeClassifier.classify(1f, 1f, 1, 1500, slop))
    @Test fun swipeRight() = assertEquals(PadGesture.RIGHT, SwipeClassifier.classify(120f, 10f, 1, 200, slop))
    @Test fun swipeLeft() = assertEquals(PadGesture.LEFT, SwipeClassifier.classify(-90f, -20f, 1, 200, slop))
    @Test fun swipeUpIsNegativeY() = assertEquals(PadGesture.UP, SwipeClassifier.classify(5f, -100f, 1, 200, slop))
    @Test fun swipeDown() = assertEquals(PadGesture.DOWN, SwipeClassifier.classify(-15f, 140f, 1, 200, slop))
    @Test fun diagonalIsIgnored() = assertEquals(PadGesture.NONE, SwipeClassifier.classify(80f, 75f, 1, 200, slop))
    @Test fun twoFingerSwipeIsIgnored() = assertEquals(PadGesture.NONE, SwipeClassifier.classify(150f, 0f, 2, 200, slop))
    @Test fun keysMapToLogicalNames() {
        assertEquals("ok", PadGesture.OK.key)
        assertEquals("back", PadGesture.BACK.key)
        assertEquals("up", PadGesture.UP.key)
    }
}
