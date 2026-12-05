package app.remotetv.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * A remote button. Tap sends one key; holding past [holdAfterMs] switches to press-and-hold
 * (keyDown + refresh + keyUp, v4 4.8) when [onHold] is given.
 */
@Composable
fun RepeatKey(
    label: String,
    onTap: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    onHold: (() -> RemoteViewModel.HoldHandle)? = null,
    size: Dp = 56.dp,
    shape: androidx.compose.ui.graphics.Shape = CircleShape,
    holdAfterMs: Long = 400,
) {
    val tap by rememberUpdatedState(onTap)
    val hold by rememberUpdatedState(onHold)
    val haptics = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    var pressed by remember { mutableStateOf(false) }
    Box(
        modifier = modifier
            .size(size)
            .clip(shape)
            .background(if (pressed) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant)
            .semantics { contentDescription = label; role = Role.Button; onClick { tap(); true } }
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown()
                    pressed = true
                    haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    var handle: RemoteViewModel.HoldHandle? = null
                    val timer: Job = scope.launch {
                        delay(holdAfterMs)
                        handle = hold?.invoke()
                    }
                    // wait for all pointers up
                    do {
                        val ev = awaitPointerEvent()
                    } while (ev.changes.any { it.pressed })
                    pressed = false
                    timer.cancel()
                    val h = handle
                    if (h != null) h.release() else tap()
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        if (icon != null) Icon(icon, contentDescription = null) else Text(label, style = MaterialTheme.typography.labelLarge)
    }
}

@Composable
fun DPad(vm: RemoteViewModel, modifier: Modifier = Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        RepeatKey("Up", { vm.key("up") }, icon = Icons.Filled.KeyboardArrowUp, onHold = { vm.holdKey("up") })
        Row(verticalAlignment = Alignment.CenterVertically) {
            RepeatKey("Left", { vm.key("left") }, icon = Icons.AutoMirrored.Filled.KeyboardArrowLeft, onHold = { vm.holdKey("left") })
            RepeatKey("OK", { vm.key("ok") }, modifier = Modifier.padding(8.dp), size = 72.dp)
            RepeatKey("Right", { vm.key("right") }, icon = Icons.AutoMirrored.Filled.KeyboardArrowRight, onHold = { vm.holdKey("right") })
        }
        RepeatKey("Down", { vm.key("down") }, icon = Icons.Filled.KeyboardArrowDown, onHold = { vm.holdKey("down") })
    }
}

/**
 * Swipe pad (v4 3.2). Swipe mode: one arrow per swipe, tap = OK, two-finger tap = Back, haptic tick
 * per key. Pointer mode (gadget mouse): finger motion moves the TV cursor, tap clicks.
 */
@Composable
fun SwipePad(vm: RemoteViewModel, pointerMode: Boolean, modifier: Modifier = Modifier) {
    val haptics = LocalHapticFeedback.current
    val slop = LocalViewConfiguration.current.touchSlop * 2
    var lastGesture by remember { mutableStateOf("Swipe to move · tap for OK · two-finger tap for Back") }
    Box(
        modifier
            .fillMaxWidth()
            .height(200.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant, RoundedCornerShape(24.dp))
            .semantics { contentDescription = "Swipe pad" }
            .pointerInput(pointerMode) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val t0 = down.uptimeMillis
                    var t1 = t0
                    var dx = 0f
                    var dy = 0f
                    var fingers = 1
                    var pendX = 0f
                    var pendY = 0f
                    do {
                        val ev = awaitPointerEvent()
                        fingers = maxOf(fingers, ev.changes.count { it.pressed })
                        val primary = ev.changes.firstOrNull { it.id == down.id }
                        if (primary != null) {
                            val d = primary.positionChange()
                            dx += d.x; dy += d.y
                            if (pointerMode) {
                                pendX += d.x; pendY += d.y
                                if (kotlin.math.abs(pendX) + kotlin.math.abs(pendY) >= 6f) {
                                    vm.pointer((pendX * POINTER_GAIN).toInt(), (pendY * POINTER_GAIN).toInt())
                                    pendX = 0f; pendY = 0f
                                }
                            }
                            t1 = primary.uptimeMillis
                        }
                        ev.changes.forEach { it.consume() }
                    } while (ev.changes.any { it.pressed })
                    val g = SwipeClassifier.classify(dx, dy, fingers, t1 - t0, slop)
                    if (pointerMode) {
                        if (g == PadGesture.OK) vm.pointer(0, 0, click = true)
                        else if (g == PadGesture.BACK) vm.key("back")
                    } else {
                        g.key?.let { vm.key(it) }
                    }
                    if (g != PadGesture.NONE) {
                        haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        lastGesture = g.name.lowercase()
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            if (pointerMode) "Pointer mode · tap to click" else lastGesture,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

private const val POINTER_GAIN = 1.5f

@Composable
fun ButtonRow(content: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
        content()
    }
}
