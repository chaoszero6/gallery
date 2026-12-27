package app.gallery.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import app.gallery.data.model.MediaItem
import app.gallery.ui.components.GridEntry
import app.gallery.ui.components.SelectionState
import app.gallery.ui.components.dragSelect
import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A 4-column grid of 50 dp cells below 100 dp of padding and [headers] 50 dp header rows (1 dp = 1 px). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "w200dp-h600dp-mdpi", application = android.app.Application::class)
class DragSelectTest {
    @get:Rule val rule = createComposeRule()
    private val selection = SelectionState()
    private val state = LazyGridState()
    private var headers by mutableStateOf(1)
    private val entries = List(200) { i ->
        GridEntry.Cell(MediaItem("L:$i", i.toLong(), null, null, null, null, "$i", "image/jpeg", 1, 0, 0, 1, 1, false, 0, false, null, null, null, null), i)
    }

    private fun show() = rule.setContent {
        LazyVerticalGrid(
            GridCells.Fixed(4), Modifier.size(200.dp, 600.dp).testTag("grid").dragSelect(state, selection, entries, headers),
            state, PaddingValues(top = 100.dp),
        ) {
            items(headers, key = { "h$it" }, span = { GridItemSpan(maxLineSpan) }) { Box(Modifier.height(50.dp)) }
            for (e in entries) item(key = e.key) { Box(Modifier.height(50.dp).clickable { selection.toggle(e.key) }) }
        }
    }

    private fun cell(i: Int) = Offset(25f + 50 * (i % 4), 100f + 50 * headers + 25 + 50 * (i / 4))
    private fun selected() = selection.keys.map { it.removePrefix("L:").toInt() }.sorted()

    private fun press(from: Int, vararg via: Int) = rule.onNodeWithTag("grid").performTouchInput {
        down(cell(from)); advanceEventTime(1000)
        for (v in via) { moveTo(cell(v)); advanceEventTime(50) }
        up()
    }

    @Test fun `long press selects the photo under the finger`() {
        show(); press(5)
        rule.runOnIdle { assertThat(selected()).containsExactly(5) }
    }

    @Test fun `dragging selects exactly the photos passed over`() {
        show(); press(5, 6, 10)
        rule.runOnIdle {
            assertThat(selected()).isEqualTo((5..10).toList())
            assertThat(state.firstVisibleItemScrollOffset).isEqualTo(0) // the grid itself must not move
        }
    }

    @Test fun `dragging back shrinks the range, also above the start`() {
        show(); press(9, 14, 10, 4)
        rule.runOnIdle { assertThat(selected()).isEqualTo((4..9).toList()) }
    }

    @Test fun `still right after a header row disappears`() {
        headers = 2
        show()
        rule.runOnIdle { headers = 1 }
        rule.waitForIdle()
        rule.runOnIdle { state.requestScrollToItem(0) }
        press(5, 6, 10)
        rule.runOnIdle { assertThat(selected()).isEqualTo((5..10).toList()) }
    }
}
