package app.gallery.ui.viewer

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.layoutId
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import app.gallery.data.model.MediaItem
import app.gallery.ui.LocalContainer
import coil3.compose.AsyncImage
import coil3.request.ImageRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

private val TileW = 29.dp
private val TileGap = 2.dp
private val TileH = 36.dp
private val FocusH = 46.dp
/** Extra space on each side of the current item. */
private val FocusMargin = 5.dp
private val StripH = 56.dp
/** Length of a playing video in the strip. */
private val VideoPerSecond = 9.dp
private val VideoMax = 2400.dp
/** Thumbnails kept on each side of the current one (more than fit on screen). */
private const val Reach = 16

private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t

/** How the unrolled video last looked, kept so it can roll back up after its player has gone. */
private class Rolled {
    var index = -1
    var key = ""
    var durationMs = 0L
    var progress = 0f
}

/**
 * Thumbnail strip above the action bar, as in Samsung Gallery.
 *
 * The item under the centre of the screen is the current one and is drawn larger. The strip's
 * position comes straight from the pager, so it is in place from the first frame (it used to
 * start at the first photo and slide to the opened one) and it moves with a swipe on the photo.
 * Dragging the strip glides through the photos. A playing video is one thumbnail like the rest,
 * with a marker moving across it; tapping it ([expanded]) unrolls it into a row of its own frames
 * under a fixed white marker, and dragging that row scrubs the video.
 *
 * [onGlide] tells the viewer while the strip is being dragged through the photos.
 */
@Composable
fun Filmstrip(
    items: List<MediaItem>,
    pager: PagerState,
    video: VideoState?,
    modifier: Modifier = Modifier,
    expanded: Boolean = false,
    onExpand: (Boolean) -> Unit = {},
    onGlide: (Boolean) -> Unit = {},
) {
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()
    if (items.isEmpty()) return

    /** Where the strip is while it is dragged or gliding to a stop; null = follow the pager. */
    var manual by remember { mutableStateOf<Float?>(null) }
    var settleJob by remember { mutableStateOf<Job?>(null) }
    /** 0 = the video is one thumbnail like a photo, 1 = unrolled into frames. */
    val roll = video != null && expanded
    val unroll by animateFloatAsState(if (roll) 1f else 0f, tween(240), label = "unroll")
    val rolled = remember { Rolled() }
    // The gesture and layout code below is set up once and reads the latest values through these.
    val currentItems by rememberUpdatedState(items)
    val currentVideo by rememberUpdatedState(video)
    val currentRoll by rememberUpdatedState(roll)

    val gliding = manual != null
    val reportGlide by rememberUpdatedState(onGlide)
    DisposableEffect(gliding) {
        reportGlide(gliding)
        onDispose { if (gliding) reportGlide(false) }
    }
    // If the strip goes away in the middle of a scrub (the controls were hidden), finish the scrub.
    DisposableEffect(video) { onDispose { video?.endScrub() } }

    val tileW = with(density) { TileW.toPx() }
    val gap = with(density) { TileGap.toPx() }
    val tileH = with(density) { TileH.toPx() }
    val focusH = with(density) { FocusH.toPx() }
    val focusMargin = with(density) { FocusMargin.toPx() }
    val perSecond = with(density) { VideoPerSecond.toPx() }
    val videoMax = with(density) { VideoMax.toPx() }
    /** How far the strip moves, on average, from one photo to the next. */
    val pitch = (tileW + focusH + 2 * focusMargin) / 2 + gap

    fun lastIndex() = currentItems.lastIndex
    fun position(): Float = (manual ?: (pager.currentPage + pager.currentPageOffsetFraction)).coerceIn(0f, lastIndex().toFloat())
    fun singleWidth(m: MediaItem) = focusH * m.aspect.coerceIn(0.7f, 1.45f)

    /** Index of the item drawn as a video strip (also while it rolls back up), or -1. */
    fun rolledIndex(): Int {
        val list = currentItems
        if (currentRoll) {
            val i = pager.currentPage.coerceIn(0, list.lastIndex)
            rolled.index = i
            rolled.key = list[i].key
            return i
        }
        val i = rolled.index
        return if (unroll > 0f && i in list.indices && list[i].key == rolled.key) i else -1
    }
    fun videoMs(m: MediaItem): Long {
        val v = currentVideo
        if (v != null) rolled.durationMs = v.durationMs.takeIf { it > 0 } ?: m.durationMs
        return rolled.durationMs
    }
    /** Width of [m] as an unrolled video. */
    fun videoWidth(m: MediaItem) = (videoMs(m) / 1000f * perSecond).coerceIn(singleWidth(m), videoMax)
    fun progress(m: MediaItem): Float {
        val v = currentVideo
        if (v != null) rolled.progress = (v.shownMs.toFloat() / videoMs(m).coerceAtLeast(1)).coerceIn(0f, 1f)
        return rolled.progress
    }

    fun showPage(p: Float) {
        val page = p.roundToInt().coerceIn(0, lastIndex())
        if (page != pager.currentPage) pager.requestScrollToPage(page)
    }

    /** Glides from where the strip is to [target], taking the photo above along. */
    fun settle(target: Int, velocity: Float = 0f) {
        val from = position()
        manual = from
        settleJob?.cancel()
        settleJob = scope.launch {
            animate(from, target.toFloat(), velocity, spring(dampingRatio = 1f, stiffness = 170f)) { value, _ ->
                val p = value.coerceIn(0f, lastIndex().toFloat())
                manual = p
                showPage(p)
            }
            pager.scrollToPage(target.coerceIn(0, lastIndex()))
            manual = null
        }
    }

    val center by remember { derivedStateOf { position().roundToInt().coerceIn(0, lastIndex()) } }
    val rolledAt = when {
        roll -> pager.currentPage
        unroll > 0f && rolled.index in items.indices && items[rolled.index].key == rolled.key -> rolled.index
        else -> -1
    }

    Box(modifier.fillMaxWidth().height(StripH), contentAlignment = Alignment.Center) {
        Layout(
            content = {
                val from = (center - Reach).coerceAtLeast(0)
                val to = (center + Reach).coerceAtMost(items.lastIndex)
                for (i in from..to) {
                    val m = items[i]
                    key(m.key) {
                        StripTile(
                            item = m,
                            unroll = if (i == rolledAt) unroll else 0f,
                            durationMs = { videoMs(m) },
                            stripWidth = { videoWidth(m) },
                            progress = { progress(m) },
                            playing = video != null && i == pager.currentPage,
                            modifier = Modifier.layoutId(i)
                                .clickable(remember { MutableInteractionSource() }, indication = null) {
                                    if (i != pager.currentPage) settle(i) else if (video != null) onExpand(!expanded)
                                },
                        )
                    }
                }
            },
            modifier = Modifier.fillMaxSize().clipToBounds().pointerInput(Unit) {
                val tracker = VelocityTracker()
                var scrubbing = false
                var pastEnd = 0f
                fun end(velocityX: Float) {
                    if (scrubbing) currentVideo?.endScrub()
                    else manual?.let { from ->
                        // A flick carries on for a few photos; a slow drag stops on the nearest one.
                        settle((from - velocityX * 0.3f / pitch).roundToInt().coerceIn(0, lastIndex()), -velocityX / pitch)
                    }
                    scrubbing = false
                }
                detectHorizontalDragGestures(
                    onDragStart = {
                        tracker.resetTracking()
                        settleJob?.cancel(); settleJob = null
                        val v = currentVideo
                        val p = position()
                        pastEnd = 0f
                        // On an unrolled video the drag scrubs it; otherwise it moves through the photos.
                        scrubbing = v != null && currentRoll && manual == null && abs(p - p.roundToInt()) < 0.01f && v.durationMs > 0
                        if (scrubbing) v!!.beginScrub() else manual = p
                    },
                    onDragEnd = { end(tracker.calculateVelocity().x) },
                    onDragCancel = { end(0f) },
                ) { change, dx ->
                    tracker.addPosition(change.uptimeMillis, change.position)
                    change.consume()
                    val n = lastIndex()
                    val v = currentVideo
                    if (scrubbing && v != null) {
                        val m = currentItems[pager.currentPage.coerceIn(0, n)]
                        val wanted = v.shownMs - dx / videoWidth(m) * v.durationMs
                        v.scrubTo(wanted.toLong())
                        // Pulling well past either end of the video moves on to the next photo.
                        pastEnd = if (wanted < 0 || wanted > v.durationMs) pastEnd + abs(dx) else 0f
                        if (pastEnd > 28.dp.toPx()) {
                            v.endScrub(resume = false)
                            scrubbing = false
                            manual = pager.currentPage.toFloat()
                        }
                    } else if (!scrubbing) {
                        val p = ((manual ?: position()) - dx / pitch).coerceIn(0f, n.toFloat())
                        manual = p
                        showPage(p)
                    }
                }
            },
        ) { measurables, constraints ->
            val list = currentItems
            val n = list.lastIndex
            val p = position().coerceIn(0f, n.toFloat())
            val a = floor(p).toInt().coerceIn(0, n)
            val b = (a + 1).coerceAtMost(n)
            val t = p - a
            val rolledIndex = rolledIndex()

            fun focus(i: Int) = (1f - abs(i - p)).coerceIn(0f, 1f)
            fun width(i: Int): Float {
                val m = list[i]
                val focused = if (i == rolledIndex) lerp(singleWidth(m), videoWidth(m), unroll) else singleWidth(m)
                return lerp(tileW, focused, focus(i))
            }
            fun margin(i: Int) = gap / 2 + focusMargin * focus(i)
            fun total(i: Int) = width(i) + 2 * margin(i)
            /** The point of item [i] that sits under the centre of the screen when it is current. */
            fun anchor(i: Int): Float {
                val middle = total(i) / 2
                if (i != rolledIndex) return middle
                return lerp(middle, margin(i) + progress(list[i]) * width(i), unroll * focus(i))
            }

            val anchorX = if (b == a) anchor(a) else lerp(anchor(a), total(a) + anchor(b), t)
            val ids = measurables.map { (it.layoutId as Int).coerceIn(0, n) }
            val lo = minOf(a, ids.minOrNull() ?: a)
            val hi = maxOf(a, ids.maxOrNull() ?: a)
            val left = FloatArray(hi - lo + 1)
            left[a - lo] = constraints.maxWidth / 2f - anchorX
            for (i in a + 1..hi) left[i - lo] = left[i - 1 - lo] + total(i - 1)
            for (i in a - 1 downTo lo) left[i - lo] = left[i + 1 - lo] - total(i)

            val placed = measurables.mapIndexed { k, mm ->
                val i = ids[k]
                val w = width(i).roundToInt().coerceAtLeast(1)
                val h = lerp(tileH, focusH, focus(i)).roundToInt()
                Triple(mm.measure(Constraints.fixed(w, h)), (left[i - lo] + margin(i)).roundToInt(), (constraints.maxHeight - h) / 2)
            }
            layout(constraints.maxWidth, constraints.maxHeight) {
                placed.forEach { (pl, x, y) -> pl.place(x, y) }
            }
        }

        // Fixed marker: the video's frames move under it.
        Box(
            Modifier.graphicsLayer { alpha = unroll }.width(3.dp).fillMaxHeight()
                .shadow(2.dp, RoundedCornerShape(2.dp)).background(Color.White, RoundedCornerShape(2.dp)),
        )
    }
}

/**
 * One thumbnail of the strip. The [playing] video has a marker moving across it, and once tapped
 * ([unroll] > 0) becomes a row of frames taken along its length.
 */
@Composable
private fun StripTile(
    item: MediaItem,
    unroll: Float,
    durationMs: () -> Long,
    stripWidth: () -> Float,
    progress: () -> Float,
    playing: Boolean,
    modifier: Modifier = Modifier,
) {
    val c = LocalContainer.current
    val context = LocalContext.current
    val density = LocalDensity.current
    // Same request as the grid's tile, so the picture is already in memory when the viewer opens.
    val poster = remember(item.key, item.remoteEtag) {
        ImageRequest.Builder(context).data(c.images.thumb(item, 256)).memoryCacheKey(c.images.thumbCacheKey(item)).build()
    }
    Box(
        modifier.clip(RoundedCornerShape(3.dp)).background(Color(0x22888888)).drawWithContent {
            drawContent()
            // Marker of the video while it is still a single thumbnail; unrolled, the fixed one takes over.
            if (playing && unroll < 1f) {
                val w = 2.dp.toPx()
                drawRect(Color.Black, Offset(progress() * (size.width - w) - 0.5.dp.toPx(), 0f), Size(w + 1.dp.toPx(), size.height), alpha = 0.25f * (1f - unroll))
                drawRect(Color.White, Offset(progress() * (size.width - w), 0f), Size(w, size.height), alpha = 1f - unroll)
            }
        },
    ) {
        if (unroll <= 0f) {
            AsyncImage(poster, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            return@Box
        }
        val frameH = with(density) { FocusH.toPx() }
        val aspect = item.aspect.coerceIn(0.6f, 1.2f)
        val reach = with(density) { 240.dp.toPx() }
        val stripW = stripWidth()
        val count = ceil(stripW / (frameH * aspect)).toInt().coerceIn(1, 200)
        val each = stripW / count
        // Only the frames near the marker are on screen; a long video has far more than fit.
        val visible by remember(count, each) {
            derivedStateOf {
                val x = progress() * stripW
                floor((x - reach) / each).toInt().coerceIn(0, count - 1)..ceil((x + reach) / each).toInt().coerceIn(0, count - 1)
            }
        }
        val frames = remember(item.key, count) { mutableStateMapOf<Int, ImageBitmap>() }
        val uri = item.localUri
        val length = durationMs()
        // Frames come from the file on the phone, read one at a time, those nearest the marker
        // first. A video that is only on Nextcloud repeats its preview picture.
        if (uri != null && length > 0) LaunchedEffect(item.key, count, length) {
            readFrames(context, uri, length, count, (each * 1.2f).toInt(), (frameH * 1.2f).toInt(), item.aspect, { visible }, { progress() }, frames)
        }
        Box(Modifier.fillMaxSize()) {
            for (k in visible) key(k) {
                Box(Modifier.offset { IntOffset((k * each).roundToInt(), 0) }.width(with(density) { each.toDp() } + 1.dp).fillMaxHeight()) {
                    val frame = frames[k]
                    if (frame != null) Image(frame, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                    else AsyncImage(poster, null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
                }
            }
        }
    }
}

/**
 * Fills [into] with small frames of the video at [uri], one for each of [count] equal stretches.
 * Runs until cancelled, reading whichever missing frame is nearest the marker.
 */
private suspend fun readFrames(
    context: Context, uri: Uri, durationMs: Long, count: Int, slotW: Int, slotH: Int, aspect: Float,
    visible: () -> IntRange, progress: () -> Float, into: MutableMap<Int, ImageBitmap>,
) = withContext(Dispatchers.IO) {
    val retriever = MediaMetadataRetriever()
    try {
        retriever.setDataSource(context, uri)
        // Size that just covers a slot, in the video's own shape.
        val a = if (aspect > 0f) aspect else 16f / 9f
        val w = maxOf(slotW.toFloat(), slotH * a).toInt().coerceAtLeast(16)
        val h = maxOf(slotH.toFloat(), slotW / a).toInt().coerceAtLeast(16)
        val done = HashSet<Int>()
        while (isActive) {
            val at = progress() * count
            val next = visible().filter { it !in done }.minByOrNull { abs(it + 0.5f - at) }
            if (next == null) { delay(120); continue }
            done += next
            val us = ((next + 0.5f) / count * durationMs * 1000).toLong()
            val bmp = runCatching {
                if (Build.VERSION.SDK_INT >= 27) retriever.getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, w, h)
                else retriever.getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            }.getOrNull() ?: continue
            val image = bmp.asImageBitmap()
            withContext(Dispatchers.Main) { into[next] = image }
        }
    } catch (e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) throw e
        android.util.Log.w("Filmstrip", "could not read video frames", e)
    } finally {
        runCatching { retriever.release() }
    }
}
