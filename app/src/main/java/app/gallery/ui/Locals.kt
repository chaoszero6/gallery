package app.gallery.ui

import androidx.compose.animation.AnimatedVisibilityScope
import androidx.compose.animation.BoundsTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.ExperimentalSharedTransitionApi
import androidx.compose.animation.SharedTransitionScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import app.gallery.AppContainer

val LocalContainer = staticCompositionLocalOf<AppContainer> { error("No container") }

@OptIn(ExperimentalSharedTransitionApi::class)
val LocalSharedScope = compositionLocalOf<SharedTransitionScope?> { null }
val LocalAnimScope = compositionLocalOf<AnimatedVisibilityScope?> { null }

/** How long the photo takes to fly between its grid tile and the viewer. */
const val MediaFlightMs = 250

/** Starts quickly and eases into place, like Samsung Gallery's open and close. */
private val MediaFlight = BoundsTransform { _, _ -> tween(MediaFlightMs, easing = CubicBezierEasing(0.2f, 0f, 0f, 1f)) }

/**
 * Thumbnail <-> viewer transition, keyed by media key. The picture is laid out again at every
 * step (not just scaled), so with ContentScale.Crop on both sides the square tile opens out into
 * the whole photo and closes back into the tile. Both pictures fly together; the viewer's
 * ([front]) is drawn on top because it is the uncropped one.
 */
@OptIn(ExperimentalSharedTransitionApi::class)
@Composable
fun Modifier.sharedMedia(key: String, front: Boolean = false): Modifier {
    val shared = LocalSharedScope.current ?: return this
    val anim = LocalAnimScope.current ?: return this
    return with(shared) {
        this@sharedMedia.sharedBounds(
            sharedContentState = rememberSharedContentState("media-$key"),
            animatedVisibilityScope = anim,
            enter = EnterTransition.None,
            exit = ExitTransition.None,
            boundsTransform = MediaFlight,
            resizeMode = SharedTransitionScope.ResizeMode.RemeasureToBounds,
            zIndexInOverlay = if (front) 1f else 0f,
        )
    }
}

/**
 * True once the screen's enter transition has finished and while it is not exiting.
 * Surfaces that can't take part in the shared-element animation (video) wait for this.
 */
@Composable
fun transitionSettled(): Boolean {
    val anim = LocalAnimScope.current ?: return true
    val t = anim.transition
    return t.currentState == androidx.compose.animation.EnterExitState.Visible &&
        t.targetState == androidx.compose.animation.EnterExitState.Visible
}

/**
 * [sharedMedia] only for the item actually on screen. The viewer keeps neighbouring pages composed,
 * and linking those too made several thumbnails fly in and out together.
 */
@Composable
fun Modifier.sharedMediaIf(enabled: Boolean, key: String): Modifier = if (enabled) sharedMedia(key, front = true) else this

/** Key of the item the viewer is showing, so the grid underneath can scroll to it before the close animation. */
object ViewerFocus {
    var key by mutableStateOf<String?>(null)
}
