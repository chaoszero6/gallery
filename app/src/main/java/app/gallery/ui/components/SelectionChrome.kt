package app.gallery.ui.components

import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AddPhotoAlternate
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.gallery.data.model.MediaItem
import app.gallery.ui.actions.MediaActions
import app.gallery.ui.theme.G
import app.gallery.ui.theme.Sym

/** Fade used when the page's own buttons and the selection bars swap places. */
val ChromeFadeIn = fadeIn(tween(180))
val ChromeFadeOut = fadeOut(tween(140))

/** [value] while [live]; afterwards the last value it had, so a bar that is fading out keeps its content. */
@Composable
fun <T> heldWhile(live: Boolean, value: T): T {
    val held = remember { mutableListOf(value) }
    if (live) held[0] = value
    return held[0]
}

/** Top of selection mode: "○ 3" pill (tap = select all) and a "Cancel" pill. */
@Composable
fun SelectionTopBar(selection: SelectionState, allKeys: List<String>, modifier: Modifier = Modifier) {
    val all = allKeys.isNotEmpty() && selection.keys.size == allKeys.size
    val count = heldWhile(selection.active, selection.keys.size)
    Row(modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier.shadow(8.dp, RoundedCornerShape(30.dp), ambientColor = Color(0x18000000), spotColor = Color(0x22000000))
                .clip(RoundedCornerShape(30.dp)).background(G.colors.pill)
                .clickable(enabled = selection.active) { selection.set(if (all) emptySet() else allKeys.toSet()) }
                .height(52.dp).padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SelectMark(all, dark = true)
            HGap(12)
            Text(if (count == 0) "Select items" else "$count", fontSize = 17.sp, fontWeight = FontWeight.SemiBold, color = G.colors.text)
        }
        Box(Modifier.weight(1f))
        TextPill("Cancel") { selection.clear() }
    }
}

/** Bottom of selection mode: Share · Delete · Album · More. */
@Composable
fun SelectionBottomBar(selected: List<MediaItem>, actions: MediaActions, modifier: Modifier = Modifier, active: Boolean = true) {
    val any = heldWhile(active, selected.isNotEmpty())
    FloatingActionPill(modifier) {
        PillAction(Sym.Share, "Share", any) { actions.share(selected) }
        PillAction(Sym.Trash, "Delete", any) { actions.delete(selected) }
        PillAction(Sym.AddPhoto, "Album", any) { actions.addToAlbum(selected) }
        PillAction(Sym.MoreVert, "More", any) { actions.more(selected) }
    }
}
