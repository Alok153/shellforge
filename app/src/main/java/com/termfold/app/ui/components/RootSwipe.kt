package com.termfold.app.ui.components

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import com.termfold.app.ui.screens.SettingsPage
import kotlin.math.abs

/** What a horizontal drag on a top-level tab should do. */
enum class RootSwipeAction { NONE, OPEN_DRAWER, PREVIOUS_TAB, NEXT_TAB }

/**
 * Root-tab swipes belong to the four top-level pages only. Pushed Settings sub-screens such as
 * Local Models have their own horizontal controls (filter chips, Context slider, card pill rows),
 * so the root gesture must stay disabled there and let those controls consume every drag.
 */
fun rootTabSwipesEnabled(tab: NavTab, settingsPage: SettingsPage): Boolean =
    tab != NavTab.SETTINGS || settingsPage == SettingsPage.Main

/**
 * Deterministic touch-start routing for the four root tabs.
 *
 * A left-to-right drag that starts in the left third opens the command drawer. A left-to-right
 * drag that starts anywhere else moves to the previous tab, and a right-to-left drag moves to the
 * next one. Vertical drags and short drags are left to the list underneath, so scrolling never
 * turns into navigation.
 *
 * Pure functions: the Compose gesture only measures the drag and calls [route].
 */
object RootSwipeRouter {
    /** The left-edge zone that opens the drawer instead of changing tabs. */
    const val EDGE_FRACTION = 0.33f

    /** A drag must be this much more horizontal than vertical before it counts. */
    const val HORIZONTAL_BIAS = 1.35f

    fun route(
        startX: Float,
        width: Float,
        dx: Float,
        dy: Float,
        minDistance: Float,
    ): RootSwipeAction {
        if (width <= 0f || minDistance <= 0f) return RootSwipeAction.NONE
        if (abs(dx) < minDistance) return RootSwipeAction.NONE
        // Equal bias is a vertical gesture: leave it to the scroll container.
        if (abs(dx) <= abs(dy) * HORIZONTAL_BIAS) return RootSwipeAction.NONE
        if (dx < 0f) return RootSwipeAction.NEXT_TAB
        return if (startX <= width * EDGE_FRACTION) {
            RootSwipeAction.OPEN_DRAWER
        } else {
            RootSwipeAction.PREVIOUS_TAB
        }
    }

    /** Previous root tab in `Settings -> Apps -> Files -> Projects` order, or null at the edge. */
    fun previous(tab: NavTab): NavTab? = NavTab.entries.getOrNull(tab.ordinal - 1)

    /** Next root tab in `Projects -> Files -> Apps -> Settings` order, or null at the edge. */
    fun next(tab: NavTab): NavTab? = NavTab.entries.getOrNull(tab.ordinal + 1)
}

/**
 * Adds root-tab swipe navigation to a composable.
 *
 * It listens in the Main pass so a horizontally scrollable child (category chips, a code view)
 * gets the first chance to consume the drag. Vertical list scrolling is likewise never stolen:
 * the gesture only fires once the movement is clearly horizontal and longer than [MIN_DRAG_DP].
 */
fun Modifier.rootTabSwipes(
    enabled: Boolean,
    onOpenDrawer: () -> Unit,
    onPreviousTab: () -> Unit,
    onNextTab: () -> Unit,
): Modifier {
    if (!enabled) return this
    return pointerInput(onOpenDrawer, onPreviousTab, onNextTab) {
        val minDistance = MIN_DRAG_DP.dp.toPx()
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Main)
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Main)
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                // A child (horizontal pager, chip row) took the gesture; do not fight it.
                if (change.isConsumed) break
                val dx = change.position.x - down.position.x
                val dy = change.position.y - down.position.y
                val action = RootSwipeRouter.route(
                    startX = down.position.x,
                    width = size.width.toFloat(),
                    dx = dx,
                    dy = dy,
                    minDistance = minDistance,
                )
                if (action != RootSwipeAction.NONE) {
                    event.changes.forEach { it.consume() }
                    when (action) {
                        RootSwipeAction.OPEN_DRAWER -> onOpenDrawer()
                        RootSwipeAction.PREVIOUS_TAB -> onPreviousTab()
                        RootSwipeAction.NEXT_TAB -> onNextTab()
                        RootSwipeAction.NONE -> Unit
                    }
                    break
                }
                if (!change.pressed) break
            }
        }
    }
}

/** Minimum horizontal travel before a swipe is treated as navigation. */
private const val MIN_DRAG_DP = 56
