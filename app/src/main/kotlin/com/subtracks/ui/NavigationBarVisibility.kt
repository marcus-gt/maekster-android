package com.subtracks.ui

import android.view.accessibility.AccessibilityManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

private val SCROLL_THRESHOLD = 16.dp

/** More than the bar takes from the content, so scrolling to the last rows it covers keeps it up. */
private val END_SLACK = 96.dp

/**
 * Whether the navigation bar is showing. Scrolling a screen towards its end hides the bar, and scrolling back
 * shows it again, so long lists get the bar's height while you browse.
 *
 * Only scrolling that actually moved the content hides the bar. Any drag back shows it, even on content that
 * cannot scroll, so the bar never gets stuck hidden on a screen too short to scroll.
 *
 * Reaching the end of the content brings the bar back too (#5): you are likely to move on from there, so the
 * end of a list is never a dead end. It then stays up while you scroll the last [endSlackPx] towards the end
 * (the rows it now covers), so it doesn't hide and come back in a loop at the bottom. If more content appears
 * (a list loading its next page), scrolling past that distance hides it as usual.
 */
@Stable
internal class NavigationBarVisibility(
    private val thresholdPx: Float,
    private val endSlackPx: Float = thresholdPx * (END_SLACK / SCROLL_THRESHOLD),
) {
    var visible by mutableStateOf(true)
        private set

    /** Distance moved in the current direction since the bar last changed or the direction flipped. */
    private var travel = 0f

    /** How much further towards the end the content may scroll, after reaching its end, before the bar can hide. */
    private var endSlack = 0f

    /**
     * One scroll step, in Compose's sign convention, where negative values move the content towards its end.
     * [consumedY] is how far the content scrolled; [unconsumedY] is what was left over at an edge.
     */
    fun onScroll(
        consumedY: Float,
        unconsumedY: Float,
    ) {
        if (unconsumedY < 0f) {
            reveal()
            endSlack = endSlackPx
            return
        }
        val delta = consumedY + unconsumedY
        if (delta == 0f) return
        if (delta < 0f && endSlack > 0f) {
            endSlack += delta
            if (endSlack > 0f) return
            endSlack = 0f
        }
        if (travel != 0f && (travel > 0f) != (delta > 0f)) travel = 0f
        travel += delta
        if (travel <= -thresholdPx) {
            visible = false
            travel = 0f
        } else if (travel >= thresholdPx) {
            show()
        }
    }

    fun show() {
        reveal()
        endSlack = 0f
    }

    private fun reveal() {
        visible = true
        travel = 0f
    }

    val nestedScrollConnection: NestedScrollConnection =
        object : NestedScrollConnection {
            override fun onPostScroll(
                consumed: Offset,
                available: Offset,
                source: NestedScrollSource,
            ): Offset {
                onScroll(consumed.y, available.y)
                return Offset.Zero
            }
        }
}

@Composable
internal fun rememberNavigationBarVisibility(): NavigationBarVisibility {
    val thresholdPx = with(LocalDensity.current) { SCROLL_THRESHOLD.toPx() }
    return remember(thresholdPx) { NavigationBarVisibility(thresholdPx) }
}

/**
 * Whether the navigation bar should be on screen. It goes while typing, so the keyboard sits right under the
 * field, and it never hides on scroll for screen reader users, who find controls by touch.
 */
internal fun navigationBarShown(
    scrolledAway: Boolean,
    keyboardUp: Boolean,
    screenReader: Boolean,
): Boolean = !keyboardUp && (!scrolledAway || screenReader)

/** Whether a screen reader is exploring the screen by touch (TalkBack), following changes while composed. */
@Composable
internal fun rememberTouchExplorationEnabled(): Boolean {
    val context = LocalContext.current
    val manager = remember(context) { context.getSystemService(AccessibilityManager::class.java) }
    var enabled by remember(manager) { mutableStateOf(manager?.isTouchExplorationEnabled == true) }
    DisposableEffect(manager) {
        val listener = AccessibilityManager.TouchExplorationStateChangeListener { enabled = it }
        manager?.addTouchExplorationStateChangeListener(listener)
        onDispose { manager?.removeTouchExplorationStateChangeListener(listener) }
    }
    return enabled
}

/**
 * Measures the content at its full height but takes up only [fraction] of it, clipping the rest at the bottom,
 * so the content seems to slide down out of view. [fraction] is read during layout, so animating it does not
 * recompose.
 */
internal fun Modifier.revealHeight(fraction: () -> Float): Modifier =
    clipToBounds().layout { measurable, constraints ->
        val placeable = measurable.measure(constraints.copy(minHeight = 0))
        val height = (placeable.height * fraction().coerceIn(0f, 1f)).roundToInt()
        layout(placeable.width, height) { placeable.place(0, 0) }
    }

/** An empty space [heightPx] tall, read during layout so animating it does not recompose. */
internal fun Modifier.layoutHeight(heightPx: () -> Int): Modifier =
    layout { _, constraints ->
        layout(constraints.maxWidth, heightPx().coerceAtLeast(0)) {}
    }
