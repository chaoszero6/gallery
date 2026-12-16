package app.gallery.ui.viewer

import android.content.ContentValues
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.compose.runtime.derivedStateOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import android.util.Log
import android.os.SystemClock
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import kotlin.math.PI
import kotlin.math.sin
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.MediaItem as ExoItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.compose.ContentFrame
import androidx.media3.ui.compose.SURFACE_TYPE_TEXTURE_VIEW
import app.gallery.data.model.MediaItem
import app.gallery.ui.LocalContainer
import app.gallery.ui.theme.G
import app.gallery.ui.theme.Sym
import kotlinx.coroutines.delay
import java.util.Locale

/** Playback state the viewer's bottom chrome (controls row and thumbnail strip) reads and drives. */
@Stable
class VideoState(val player: ExoPlayer) {
    var isPlaying by mutableStateOf(false)
    var positionMs by mutableLongStateOf(0L)
    var durationMs by mutableLongStateOf(0L)
    var muted by mutableStateOf(false)
    var firstFrame by mutableStateOf(false)
    /** First frame drawn and laid out at the video's real size; until then the preview image shows. */
    var revealed by mutableStateOf(false)
    var buffering by mutableStateOf(false)
    var playWhenReady by mutableStateOf(false)
    /** Seek while the finger moves (phone files); streamed videos seek once on release. */
    var liveScrub = false

    /** Where the finger has dragged the video to, while the strip is being scrubbed. */
    var scrubMs by mutableStateOf<Long?>(null)
        private set
    private var resumeAfterScrub = false
    private var lastScrubSeek = 0L

    /** The position to show: the scrub target while scrubbing, otherwise the playback position. */
    val shownMs: Long get() = scrubMs ?: positionMs

    /** The user asked for playback but no picture is moving yet: show the loader. */
    val loading: Boolean get() = playWhenReady && (buffering || !firstFrame)

    fun togglePlay() {
        if (player.isPlaying) player.pause()
        else {
            if (player.playbackState == Player.STATE_ENDED) player.seekTo(0)
            player.play()
        }
    }

    fun toggleMute() { muted = !muted; player.volume = if (muted) 0f else 1f }
    fun seekTo(ms: Long) { positionMs = ms; player.seekTo(ms) }

    /** Dragging the strip: playback pauses and the picture follows the finger. */
    @OptIn(UnstableApi::class)
    fun beginScrub() {
        if (scrubMs != null) return
        resumeAfterScrub = player.playWhenReady && player.playbackState != Player.STATE_ENDED
        player.pause()
        if (liveScrub) player.isScrubbingModeEnabled = true
        scrubMs = positionMs
    }

    fun scrubTo(ms: Long) {
        if (scrubMs == null) return
        val target = ms.coerceIn(0, durationMs.coerceAtLeast(0))
        scrubMs = target
        val now = SystemClock.uptimeMillis()
        if (liveScrub && now - lastScrubSeek > 40) { lastScrubSeek = now; player.seekTo(target) }
    }

    @OptIn(UnstableApi::class)
    fun endScrub(resume: Boolean = true) {
        val target = scrubMs ?: return
        if (liveScrub) player.isScrubbingModeEnabled = false
        positionMs = target
        player.seekTo(target)
        scrubMs = null
        if (resume && resumeAfterScrub) player.play()
    }
}

/**
 * Plays a phone video directly, or a Nextcloud video through Memories' HLS transcoder
 * (falling back to the original file stream if transcoding is off or fails).
 *
 * Draws only the picture (TextureView, so it moves with the pager and the swipe-to-close gesture)
 * plus a centre play/pause button; the seek bar lives in the viewer's bottom chrome via [onState].
 * The page's preview image stays visible underneath until the first frame is rendered.
 */
@OptIn(UnstableApi::class)
@Composable
fun VideoPlayer(
    item: MediaItem,
    playing: Boolean,
    showControls: Boolean,
    modifier: Modifier = Modifier,
    loop: Boolean = false,
    overrideUrl: String? = null,
    onState: (VideoState?) -> Unit = {},
    onTap: () -> Unit = {},
) {
    val c = LocalContainer.current
    val context = LocalContext.current
    val config by c.nextcloud.config.collectAsState()
    val transcoding = config?.transcoding == true
    var useHls by remember(item.key, transcoding) { mutableStateOf(overrideUrl == null && item.localUri == null && transcoding) }
    val player = remember {
        val ds = DefaultDataSource.Factory(context, OkHttpDataSource.Factory(c.http))
        ExoPlayer.Builder(context).setMediaSourceFactory(DefaultMediaSourceFactory(ds)).build()
    }
    val state = remember(player) { VideoState(player) }
    val reportState by rememberUpdatedState(onState)

    state.liveScrub = overrideUrl == null && item.localUri != null
    LaunchedEffect(item.key, useHls, overrideUrl) {
        val media = when {
            overrideUrl != null -> ExoItem.fromUri(overrideUrl)
            item.localUri != null -> ExoItem.fromUri(item.localUri)
            useHls -> ExoItem.Builder().setUri(Uri.parse(c.api.transcodeUrl(c.videoClientId, item.remoteFileId!!))).setMimeType(MimeTypes.APPLICATION_M3U8).build()
            else -> ExoItem.fromUri(c.api.streamUrl(item.remoteFileId!!))
        }
        player.setMediaItem(media)
        player.repeatMode = if (loop) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        player.prepare()
    }
    LaunchedEffect(playing) { player.playWhenReady = playing; if (!playing) player.pause() }

    // The first frame can be drawn before the frame is resized to the video's aspect ratio, which
    // showed one stretched frame; wait two frames after it before revealing the video.
    LaunchedEffect(state.firstFrame) {
        if (state.firstFrame) { withFrameNanos { }; withFrameNanos { }; state.revealed = true }
    }

    // Position for the time label and the thumbnail strip, read every frame so the strip moves smoothly.
    LaunchedEffect(state.isPlaying) {
        while (true) {
            state.positionMs = player.currentPosition.coerceAtLeast(0)
            if (!state.isPlaying) break
            withFrameNanos { }
        }
    }

    DisposableEffect(player) {
        val l = object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                Log.w("VideoPlayer", "playback error (hls=$useHls)", error)
                if (useHls) useHls = false // fall back to the original file
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) { state.isPlaying = isPlaying }
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) { state.playWhenReady = playWhenReady }
            override fun onPlaybackStateChanged(playbackState: Int) {
                state.buffering = playbackState == Player.STATE_BUFFERING
                if (playbackState == Player.STATE_ENDED) state.playWhenReady = false
                val d = player.duration
                if (d > 0) state.durationMs = d
                if (playbackState == Player.STATE_ENDED) state.positionMs = state.durationMs
            }
            override fun onRenderedFirstFrame() { state.firstFrame = true }
            // Streamed (HLS) videos can learn their length after playback starts.
            override fun onTimelineChanged(timeline: androidx.media3.common.Timeline, reason: Int) {
                val d = player.duration
                if (d > 0) state.durationMs = d
            }
        }
        player.addListener(l)
        reportState(state)
        onDispose { reportState(null); player.removeListener(l); player.release() }
    }

    Box(modifier.clickable(remember { MutableInteractionSource() }, indication = null) { onTap() }, contentAlignment = Alignment.Center) {
        ContentFrame(
            player = player,
            surfaceType = SURFACE_TYPE_TEXTURE_VIEW,
            contentScale = ContentScale.Fit,
            shutter = {}, // the preview image behind us acts as the shutter
            modifier = Modifier.fillMaxSize().alpha(if (state.revealed) 1f else 0f),
        )
        if (!loop) {
            // Loader once loading has taken a moment (phone videos start before it would flash).
            var showLoader by remember { mutableStateOf(false) }
            LaunchedEffect(state.loading) {
                if (state.loading) { delay(250); showLoader = true } else showLoader = false
            }
            // Play/pause lives in the controls row above the thumbnail strip, as in Samsung Gallery;
            // only the loader is drawn over the picture.
            AnimatedVisibility(showLoader, enter = fadeIn(), exit = fadeOut(), modifier = Modifier.align(Alignment.Center)) {
                Box(Modifier.size(64.dp).clip(CircleShape).background(Color(0x66000000)), contentAlignment = Alignment.Center) {
                    VideoLoader(Modifier.fillMaxSize())
                }
            }
        }
    }
}

/**
 * Controls row above the thumbnail strip while a video is open, as in Samsung Gallery: capture the
 * current frame, a play/pause pill with the position and length, and mute. Seeking is done by
 * dragging the video's frames in the strip below.
 */
@Composable
fun VideoControls(state: VideoState, modifier: Modifier = Modifier, onCapture: (() -> Unit)? = null) {
    val scrubbing = state.scrubMs != null
    // Whole seconds only, so the label is redrawn once a second and not on every frame.
    val seconds by remember(state) { derivedStateOf { state.shownMs / 1000 } }
    Row(modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(34.dp)) {
            if (onCapture != null) RoundControl(Sym.Capture, "Capture", enabled = !scrubbing, onClick = onCapture)
        }
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            Row(
                Modifier.clip(CircleShape).background(ControlFill).clickable { state.togglePlay() }
                    .height(34.dp).padding(start = 10.dp, end = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val playing = state.isPlaying && !scrubbing
                Icon(if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, if (playing) "Pause" else "Play", Modifier.size(24.dp), tint = Color.White)
                Text(formatTime(seconds * 1000), Modifier.padding(start = 6.dp), fontSize = 13.sp, color = Color.White, style = Tabular)
                Text(" / ", fontSize = 13.sp, color = Color.White.copy(alpha = 0.6f), style = Tabular)
                Text(formatTime(state.durationMs), fontSize = 13.sp, color = Color.White.copy(alpha = 0.6f), style = Tabular)
            }
        }
        RoundControl(if (state.muted) Sym.VolumeOff else Sym.VolumeUp, if (state.muted) "Unmute" else "Mute") { state.toggleMute() }
    }
}

private val ControlFill = Color(0x99262626)

@Composable
private fun RoundControl(icon: androidx.compose.ui.graphics.vector.ImageVector, label: String, enabled: Boolean = true, onClick: () -> Unit) {
    Box(
        Modifier.size(34.dp).clip(CircleShape).background(ControlFill).clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Icon(icon, label, Modifier.size(19.dp), tint = Color.White.copy(alpha = if (enabled) 1f else 0.4f)) }
}

/**
 * Saves the frame at [positionMs] of a video on the phone as a JPEG in "DCIM/Video captures"
 * (the album Samsung Gallery uses). Returns false when the frame could not be read or saved.
 */
suspend fun captureVideoFrame(context: android.content.Context, item: MediaItem, positionMs: Long): Boolean = withContext(Dispatchers.IO) {
    val uri = item.localUri ?: return@withContext false
    if (Build.VERSION.SDK_INT < 29) return@withContext false
    runCatching {
        val frame = MediaMetadataRetriever().use { r ->
            r.setDataSource(context, uri)
            r.getFrameAtTime(positionMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST)
        } ?: return@runCatching false
        val name = item.name.substringBeforeLast('.') + "_" + formatTime(positionMs).replace(":", "-") + "_" + System.currentTimeMillis() % 100000 + ".jpg"
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/Video captures")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val out = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return@runCatching false
        val written = resolver.openOutputStream(out)?.use { frame.compress(Bitmap.CompressFormat.JPEG, 95, it) } == true
        frame.recycle()
        if (written) resolver.update(out, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
        else resolver.delete(out, null, null)
        written
    }.onFailure { Log.w("VideoPlayer", "frame capture failed", it) }.getOrDefault(false)
}

/** Two arcs chasing each other round the centre button while a video loads. */
@Composable
private fun VideoLoader(modifier: Modifier = Modifier) {
    val t = rememberInfiniteTransition(label = "loader")
    val spin by t.animateFloat(0f, 360f, infiniteRepeatable(tween(1100, easing = LinearEasing)), label = "spin")
    val sweep by t.animateFloat(30f, 250f, infiniteRepeatable(tween(700, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "sweep")
    Canvas(modifier.padding(16.dp).semantics { contentDescription = "Loading video" }) {
        val st = Stroke(3.5.dp.toPx(), cap = StrokeCap.Round)
        drawArc(Color.White.copy(alpha = 0.25f), 0f, 360f, false, style = st)
        drawArc(Color.White, spin, sweep, false, style = st)
    }
}

private val Tabular = TextStyle(fontFamily = app.gallery.ui.theme.AppFont, fontFeatureSettings = "tnum")

/** "00:03", "01:23", "1:02:03", as Samsung Gallery writes video times. */
private fun formatTime(ms: Long): String {
    val s = (ms / 1000).coerceAtLeast(0)
    val h = s / 3600
    return if (h > 0) String.format(Locale.ROOT, "%d:%02d:%02d", h, (s / 60) % 60, s % 60) else String.format(Locale.ROOT, "%02d:%02d", s / 60, s % 60)
}
