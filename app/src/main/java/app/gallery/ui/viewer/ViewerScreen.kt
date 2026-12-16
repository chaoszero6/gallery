package app.gallery.ui.viewer

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
import androidx.compose.ui.layout.layout
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.geometry.Offset
import androidx.compose.runtime.derivedStateOf
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.rounded.Cloud
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Slideshow
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.isSpecified
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.ui.draw.alpha
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import app.gallery.data.model.MediaItem
import app.gallery.ui.LocalContainer
import app.gallery.ui.transitionSettled
import app.gallery.ui.NavArgs
import app.gallery.ui.ViewerArgs
import app.gallery.ui.ViewerFocus
import app.gallery.ui.actions.MediaActions
import app.gallery.ui.actions.rememberMediaActions
import app.gallery.ui.components.CircleBackButton
import app.gallery.ui.components.FloatingActionPill
import app.gallery.ui.components.PillAction
import app.gallery.ui.components.PillIcon
import app.gallery.ui.components.TopIconPill
import app.gallery.ui.sharedMediaIf
import app.gallery.ui.theme.G
import app.gallery.ui.theme.Sym
import coil3.compose.AsyncImage
import coil3.compose.AsyncImagePainter
import coil3.request.ImageRequest
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import me.saket.telephoto.zoomable.coil3.ZoomableAsyncImage
import me.saket.telephoto.zoomable.rememberZoomableImageState
import me.saket.telephoto.zoomable.rememberZoomableState
import kotlin.math.roundToInt

@Composable
fun ViewerScreen(nav: NavController, id: String?) {
    val args = NavArgs.get<ViewerArgs>(id) ?: run { LaunchedEffect(Unit) { nav.popBackStack() }; return }
    val c = LocalContainer.current
    val snapshot by c.media.snapshot.collectAsState()
    // Keep the list, but pick up changes (favourite, backup state) from the merged library.
    var removed by remember { mutableStateOf(emptySet<String>()) }
    val items = remember(snapshot, removed) {
        args.items.filter { it.key !in removed }.map { m -> snapshot.byKey[m.key] ?: m.remoteFileId?.let { snapshot.byRemoteId[it] } ?: m }
    }
    if (items.isEmpty()) { LaunchedEffect(Unit) { nav.popBackStack() }; return }
    val actions = rememberMediaActions { gone -> if (gone.isNotEmpty()) removed = removed + gone }
    val start = remember { args.items.indexOfFirst { it.key == args.startKey }.coerceAtLeast(0) }
    val pager = rememberPagerState(initialPage = start) { items.size }
    val ui by c.settings.ui.collectAsState(app.gallery.data.settings.UiSettings())
    ViewerContent(
        items = items, pager = pager, actions = actions, autoplay = ui.videoAutoplay,
        onBack = { nav.popBackStack() },
    )
}

@Composable
fun ViewerContent(
    items: List<MediaItem>,
    pager: androidx.compose.foundation.pager.PagerState,
    actions: MediaActions?,
    autoplay: Boolean,
    onBack: () -> Unit,
) {
    val c = LocalContainer.current
    val scope = rememberCoroutineScope()
    var chrome by remember { mutableStateOf(true) }
    var video by remember { mutableStateOf<VideoState?>(null) }
    /** The thumbnail strip is being dragged through the photos: videos passing by do not start. */
    var gliding by remember { mutableStateOf(false) }
    /** The playing video was tapped in the strip and is unrolled into its frames; a new item starts small again. */
    var stripExpanded by remember { mutableStateOf(false) }
    LaunchedEffect(pager.currentPage) { stripExpanded = false }
    val settled = transitionSettled()
    var details by remember { mutableStateOf(false) }
    var slideshow by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    val zoom = remember { mutableStateMapOf<Int, Float>() }
    val dragY = remember { Animatable(0f) }
    /**
     * How far the details are pulled up: 0 = photo fills the screen, 1 = details open. The photo's
     * height and the details sheet both follow this one value, during the drag and while it
     * settles, so they move together with the finger (it used to jump when the finger lifted).
     */
    val reveal = remember { Animatable(0f) }
    val revealSpring = remember { spring<Float>(dampingRatio = 0.9f, stiffness = 320f) }
    /** Speed of the finger when it let go, carried into the settle animation. */
    val releaseSpeed = remember { floatArrayOf(0f) }
    val density = LocalDensity.current
    val context = LocalContext.current
    val account by c.accounts.account.collectAsState()
    // The photo flies in first; the buttons fade in once it is on its way (as in Samsung Gallery).
    var entered by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { entered = true }
    val current = items.getOrNull(pager.currentPage.coerceIn(items.indices)) ?: return
    val bg by animateColorAsState(if (chrome && !details) G.colors.background else if (details) G.colors.background else Color.Black, label = "bg")

    BackHandler(details) { details = false }
    LaunchedEffect(details) {
        val v = releaseSpeed[0]
        releaseSpeed[0] = 0f
        reveal.animateTo(if (details) 1f else 0f, revealSpring, v)
    }
    val revealing by remember { derivedStateOf { reveal.value > 0.02f } }
    val sheetShown by remember { derivedStateOf { reveal.value > 0f } }
    BackHandler(slideshow) { slideshow = false; chrome = true }

    LaunchedEffect(pager.currentPage) { ViewerFocus.key = items.getOrNull(pager.currentPage)?.key }
    DisposableEffect(Unit) { onDispose { ViewerFocus.key = null } }

    LaunchedEffect(slideshow) {
        while (slideshow) {
            delay(3500)
            if (pager.currentPage < items.size - 1) pager.animateScrollToPage(pager.currentPage + 1) else slideshow = false
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize().background(bg)) {
        val h = maxHeight
        val dismissPx = with(density) { 160.dp.toPx() }
        val fullPx = constraints.maxHeight.toFloat()
        /** Height of the details sheet = how far the photo's bottom edge travels. */
        val sheetPx = fullPx * 0.58f

        HorizontalPager(
            state = pager,
            beyondViewportPageCount = 1,
            key = { items[it].key },
            modifier = Modifier
                .fillMaxWidth()
                // Height read while measuring, so following the finger does not recompose the page.
                .layout { measurable, c ->
                    val hh = (c.maxHeight - reveal.value * c.maxHeight * 0.58f).roundToInt()
                    val p = measurable.measure(c.copy(minHeight = hh, maxHeight = hh))
                    layout(p.width, hh) { p.place(0, 0) }
                }
                .offset { IntOffset(0, dragY.value.roundToInt()) }
                .pointerInput(details) {
                    // Vertical swipes on an unzoomed photo: down closes the viewer (or the details),
                    // up pulls the details sheet in under the photo.
                    val startedOpen = details
                    val tracker = VelocityTracker()
                    var pull = 0f
                    var travelled = 0f
                    detectVerticalDragGestures(
                        onDragStart = {
                            tracker.resetTracking()
                            travelled = 0f
                            pull = dragY.value - reveal.value * sheetPx
                        },
                        onDragEnd = {
                            val vy = tracker.calculateVelocity().y
                            val y = dragY.value
                            val r = reveal.value
                            scope.launch {
                                if (!startedOpen && r == 0f && y > dismissPx) { onBack(); return@launch }
                                launch { dragY.animateTo(0f) }
                                val open = when {
                                    vy < -900f -> r > 0f // flicked up
                                    vy > 900f -> false // flicked down
                                    startedOpen -> r > 0.8f
                                    else -> r > 0.2f
                                }
                                if (open != details) { releaseSpeed[0] = -vy / sheetPx; details = open }
                                else reveal.animateTo(if (open) 1f else 0f, revealSpring, -vy / sheetPx)
                            }
                        },
                        onDragCancel = {
                            scope.launch {
                                launch { dragY.animateTo(0f) }
                                reveal.animateTo(if (details) 1f else 0f, revealSpring)
                            }
                        },
                    ) { change, dy ->
                        if ((zoom[pager.currentPage] ?: 0f) > 0.01f) return@detectVerticalDragGestures
                        change.consume()
                        // The page moves under the finger, so speed is tracked from the distance dragged.
                        travelled += dy
                        tracker.addPosition(change.uptimeMillis, Offset(0f, travelled))
                        pull += dy
                        val p = pull
                        scope.launch {
                            if (p >= 0f) { reveal.snapTo(0f); dragY.snapTo(if (startedOpen) 0f else p) }
                            else { dragY.snapTo(0f); reveal.snapTo((-p / sheetPx).coerceIn(0f, 1f)) }
                        }
                    }
                },
        ) { page ->
            val m = items[page]
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                if (m.isVideo) {
                    val isCurrent = pager.currentPage == page && !pager.isScrollInProgress && !gliding
                    var started by remember(m.key) { mutableStateOf(autoplay) }
                    // The preview stays underneath as the shared element and as the "shutter" until the
                    // first video frame is drawn, so opening and closing animate like a photo.
                    val playingHere = isCurrent && started && settled
                    // Kept composed (just hidden) under the playing video so it is loaded and ready to fly back on close.
                    SharedPreview(m, 1024, shared = page == pager.currentPage, visible = !(playingHere && video?.revealed == true))
                    if (playingHere) {
                        VideoPlayer(m, playing = true, showControls = chrome, modifier = Modifier.fillMaxSize(), onState = { video = it }, onTap = { chrome = !chrome })
                    } else {
                        Box(Modifier.fillMaxSize().clickable(remember { MutableInteractionSource() }, indication = null) { chrome = !chrome })
                        Box(Modifier.size(64.dp).clip(RoundedCornerShape(32.dp)).background(Color(0x66000000)).clickable { started = true }, contentAlignment = Alignment.Center) {
                            Icon(Icons.Rounded.PlayArrow, "Play", Modifier.size(40.dp), tint = Color.White)
                        }
                    }
                } else {
                    PhotoPage(m, shared = page == pager.currentPage, onTap = { if (slideshow) { slideshow = false; chrome = true } else chrome = !chrome }, onZoom = { zoom[page] = it })
                }
            }
        }

        // Details sheet: rises from the bottom edge exactly as far as the photo has given way.
        if (sheetShown || details) {
            Column(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(h * 0.58f)
                    .offset { IntOffset(0, ((1f - reveal.value) * sheetPx).roundToInt()) }
                    .background(G.colors.background).verticalScroll(rememberScrollState()),
            ) {
                if (actions != null) DetailsPanel(current, actions)
            }
        }

        // Top chrome.
        AnimatedVisibility(entered && chrome && !slideshow, enter = fadeIn(tween(160, delayMillis = if (settled) 0 else 180)), exit = fadeOut(tween(120))) {
            Row(Modifier.fillMaxWidth().statusBarsPadding().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
                CircleBackButton { if (details) details = false else onBack() }
                Box(Modifier.weight(1f))
                TopIconPill {
                    if (current.isRemoteOnly) PillIcon(Sym.Cloud, "On Nextcloud", tint = G.colors.textSecondary) {}
                    PillIcon(Icons.Rounded.Slideshow, "Slideshow") { slideshow = true; chrome = false; details = false }
                    if (actions != null) Box {
                        PillIcon(Sym.MoreVert, "More options") { menu = true }
                        DropdownMenu(menu, { menu = false }) {
                            DropdownMenuItem({ Text("Details") }, { menu = false; details = true })
                            DropdownMenuItem({ Text("Add to album") }, { menu = false; actions.addToAlbum(listOf(current)) })
                            if (current.isRemote && account != null) DropdownMenuItem({ Text("Move to Archive") }, { menu = false; actions.archive(listOf(current)) })
                            if (current.isLocalOnly && account != null) DropdownMenuItem({ Text("Back up to Nextcloud") }, { menu = false; actions.backUp(listOf(current)) })
                            if (current.isRemoteOnly) DropdownMenuItem({ Text("Download to phone") }, { menu = false; actions.download(listOf(current)) })
                            DropdownMenuItem({ Text("Edit date and time") }, { menu = false; actions.editDate(listOf(current)) })
                            DropdownMenuItem({ Text("Edit location") }, { menu = false; actions.editLocation(listOf(current)) })
                            DropdownMenuItem({ Text("Copy to clipboard") }, { menu = false; actions.copyToClipboard(current) })
                            if (!current.isVideo) DropdownMenuItem({ Text("Set as wallpaper") }, { menu = false; actions.setWallpaper(current) })
                        }
                    }
                }
            }
        }

        // Filmstrip + bottom actions.
        AnimatedVisibility(
            entered && chrome && !details && !revealing && !slideshow,
            enter = fadeIn(tween(160, delayMillis = if (settled) 0 else 70)), exit = fadeOut(tween(120)),
            modifier = Modifier.align(Alignment.BottomCenter),
        ) {
            Column(Modifier.navigationBarsPadding().padding(bottom = 10.dp)) {
                val v = video?.takeIf { current.isVideo }
                if (v != null) VideoControls(
                    v,
                    onCapture = if (current.localUri != null && android.os.Build.VERSION.SDK_INT >= 29) {
                        {
                            val at = v.shownMs
                            scope.launch {
                                val ok = captureVideoFrame(context, current, at)
                                android.widget.Toast.makeText(context, if (ok) "Saved to Video captures" else "Couldn't capture this frame", android.widget.Toast.LENGTH_SHORT).show()
                            }
                        }
                    } else null,
                )
                Filmstrip(items, pager, v, expanded = stripExpanded, onExpand = { stripExpanded = it }, onGlide = { gliding = it })
                if (actions != null) FloatingActionPill(Modifier.padding(top = 10.dp)) {
                    PillAction(if (current.isFavorite) Sym.FavoriteFilled else Sym.Favorite, null, tint = if (current.isFavorite) Color(0xFFFF4D5E) else null) {
                        actions.setFavorite(listOf(current), !current.isFavorite)
                    }
                    PillAction(Sym.Edit, null) { actions.edit(current) }
                    PillAction(Sym.Info, null) { details = true }
                    PillAction(Sym.Share, null) { actions.share(listOf(current)) }
                    PillAction(Sym.Trash, null) { actions.delete(listOf(current)) }
                }
            }
        }

        if (current.liveId != null && current.remoteFileId != null && chrome && !details) {
            LiveBadge(current, Modifier.align(Alignment.TopStart).statusBarsPadding().padding(start = 76.dp, top = 22.dp))
        }
    }
}

/** Viewer preview that starts from the grid's cached thumbnail, so the open transition is never blank. */
@Composable
private fun previewRequest(m: MediaItem, size: Int): ImageRequest {
    val c = LocalContainer.current
    val context = LocalContext.current
    return remember(m.key, m.remoteEtag, size) {
        ImageRequest.Builder(context).data(c.images.preview(m, size))
            .placeholderMemoryCacheKey(c.images.thumbCacheKey(m))
            .build()
    }
}

@Composable
private fun PhotoPage(m: MediaItem, shared: Boolean, onTap: () -> Unit, onZoom: (Float) -> Unit) {
    val c = LocalContainer.current
    val zs = rememberZoomableState()
    LaunchedEffect(zs) { snapshotFlow { zs.zoomFraction ?: 0f }.collect(onZoom) }
    // While the open/close animation runs only the flying preview may be visible; showing the
    // full image in place at the same time looked like two photos moving.
    val settled = transitionSettled()
    Box(Modifier.fillMaxSize()) {
        // Low-res preview underneath so the image appears at once; full image loads on top.
        SharedPreview(m, 512, shared = shared, visible = true)
        ZoomableAsyncImage(
            model = c.images.full(m),
            contentDescription = m.name,
            state = rememberZoomableImageState(zs),
            contentScale = ContentScale.Fit,
            modifier = Modifier.fillMaxSize().alpha(if (settled || !shared) 1f else 0f),
            onClick = { onTap() },
        )
    }
}

/**
 * The image that flies between the grid and the viewer. Its box has the photo's own aspect ratio,
 * so the animation morphs the square grid tile into the photo's outline instead of into the whole
 * screen (which blew the cropped tile up to full screen on close).
 */
@Composable
private fun SharedPreview(m: MediaItem, size: Int, shared: Boolean, visible: Boolean) {
    var aspect by remember(m.key) {
        mutableFloatStateOf(if (m.width > 0 && m.height > 0) m.width.toFloat() / m.height else 0f)
    }
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        AsyncImage(
            // The box has the photo's own shape, so Crop shows all of it; while the box morphs from
            // the square grid tile during the open and close animation, Crop keeps it filled.
            previewRequest(m, size), m.name, contentScale = if (aspect > 0f) ContentScale.Crop else ContentScale.Fit,
            onState = { st ->
                // Decoded thumbnails are already rotated upright, so trust them over MediaStore sizes.
                val sz = st.painter?.intrinsicSize
                if (sz != null && sz.isSpecified && sz.width > 0f && sz.height > 0f) {
                    val shown = sz.width / sz.height
                    // The grid thumbnail shown while loading can be a square crop (Nextcloud): that one
                    // does not decide the shape, or the photo opened as a square and then jumped.
                    val squareStandIn = st !is AsyncImagePainter.State.Success && kotlin.math.abs(shown - 1f) < 0.03f
                    if (!squareStandIn || aspect == 0f) aspect = shown
                }
            },
            modifier = (if (aspect > 0f) Modifier.aspectRatio(aspect) else Modifier.fillMaxSize())
                .sharedMediaIf(shared, m.key)
                .alpha(if (visible) 1f else 0f),
        )
    }
}

@Composable
private fun LiveBadge(m: MediaItem, modifier: Modifier) {
    val c = LocalContainer.current
    var playing by remember(m.key) { mutableStateOf(false) }
    Text(
        "LIVE", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = G.colors.text,
        modifier = modifier.clip(RoundedCornerShape(12.dp)).background(G.colors.pill).clickable { playing = !playing }.padding(horizontal = 10.dp, vertical = 5.dp),
    )
    if (playing) {
        Box(Modifier.fillMaxSize().clickable { playing = false }) {
            VideoPlayer(m, playing = true, showControls = false, loop = true, overrideUrl = c.api.livePhotoUrl(m.remoteFileId!!, m.liveId!!), modifier = Modifier.fillMaxSize())
        }
    }
}

/** Viewer for a photo or video opened from another app. */
@Composable
fun ExternalViewer(uri: Uri, type: String?, onClose: () -> Unit) {
    val item = remember(uri) {
        MediaItem(
            key = "ext:$uri", localId = null, localUri = uri, remoteFileId = null, remoteEtag = null, remotePath = null,
            name = uri.lastPathSegment ?: "", mime = type ?: "image/*", size = 0, takenAtMs = System.currentTimeMillis(), dayId = 0,
            width = 0, height = 0, isVideo = type?.startsWith("video") == true, durationMs = 0, isFavorite = false, liveId = null,
            bucketId = null, bucketName = null, relativePath = null,
        )
    }
    val pager = rememberPagerState { 1 }
    ViewerContent(listOf(item), pager, actions = null, autoplay = true, onBack = onClose)
}
