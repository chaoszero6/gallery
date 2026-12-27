package app.gallery.ui.components

import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.awaitLongPressOrCancellation
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.round
import androidx.compose.ui.unit.toIntRect
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/**
 * Index of the grid item under [pos], a touch position measured from the grid's top edge.
 * Item offsets are measured from below the top content padding (viewportStartOffset is minus that
 * padding), so the two must be brought together: without it every touch landed a row too low.
 */
internal fun LazyGridState.itemIndexAt(pos: Offset): Int? {
    val p = pos.round() + IntOffset(0, layoutInfo.viewportStartOffset)
    return layoutInfo.visibleItemsInfo.firstOrNull { it.size.toIntRect().contains(p - it.offset) }?.index
}

/** One long-press + drag: selects everything between the pressed photo and the one under the finger. */
private class DragRange(private val anchorKey: String, private var entries: List<GridEntry>, private var anchor: Int, private val base: Set<String>) {
    private var last = anchor
    /** The finger has reached another photo; until then this is a plain long-press. */
    var moved = false
        private set

    fun extendTo(index: Int, now: List<GridEntry>, selection: SelectionState) {
        if (now !== entries) { // the library was refreshed during the drag
            entries = now
            anchor = now.indexOfFirst { it.key == anchorKey }.takeIf { it >= 0 } ?: anchor
            last = -1
        }
        if (index == last || (index == anchor && !moved)) return
        last = index
        moved = true
        val keys = HashSet(base)
        for (i in minOf(anchor, index)..maxOf(anchor, index)) (now.getOrNull(i) as? GridEntry.Cell)?.let { keys += it.key }
        selection.set(keys)
    }
}

/** Long-press a photo to select it; keep holding and drag to select a range. Scrolls near the edges. */
@Composable
internal fun Modifier.dragSelect(state: LazyGridState, selection: SelectionState, entries: List<GridEntry>, headerCount: Int): Modifier {
    // The gesture outlives recompositions, so it must read these through State, never capture them.
    val currentEntries by rememberUpdatedState(entries)
    val currentHeaders by rememberUpdatedState(headerCount)
    val haptics = LocalHapticFeedback.current
    var autoScroll by remember { mutableFloatStateOf(0f) }
    val drag = remember { object { var range: DragRange? = null; var pos = Offset.Zero } }

    fun extend() {
        val i = state.itemIndexAt(drag.pos)?.minus(currentHeaders) ?: return
        drag.range?.extendTo(i.coerceAtLeast(0), currentEntries, selection)
    }

    LaunchedEffect(autoScroll) {
        // Photos keep moving under a finger resting at the edge, so the range grows with the scroll.
        if (autoScroll != 0f) while (isActive) { state.scrollBy(autoScroll); extend(); delay(10) }
    }

    return pointerInput(state, selection) {
        val edge = 80.dp.toPx()
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val press = awaitLongPressOrCancellation(down.id) ?: return@awaitEachGesture
            val i = state.itemIndexAt(press.position)?.minus(currentHeaders) ?: return@awaitEachGesture
            val cell = currentEntries.getOrNull(i) as? GridEntry.Cell ?: return@awaitEachGesture
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
            if (!selection.active) selection.start(cell.key) else selection.toggle(cell.key)
            val range = DragRange(cell.key, currentEntries, i, selection.keys)
            drag.range = range
            try {
                while (true) {
                    // Initial pass: taken before the grid can scroll or the photo can see a click on release.
                    val change = awaitPointerEvent(PointerEventPass.Initial).changes.firstOrNull { it.id == press.id } ?: break
                    change.consume()
                    if (!change.pressed) break
                    drag.pos = change.position
                    extend()
                    autoScroll = when {
                        !range.moved -> 0f
                        change.position.y < edge -> -12f
                        change.position.y > size.height - edge -> 12f
                        else -> 0f
                    }
                }
            } finally {
                autoScroll = 0f
                drag.range = null
            }
        }
    }
}
