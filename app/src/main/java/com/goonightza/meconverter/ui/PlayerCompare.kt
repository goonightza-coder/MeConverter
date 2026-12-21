package com.goonightza.meconverter.ui

import android.app.Activity
import android.content.pm.ActivityInfo
import android.net.Uri
import android.view.LayoutInflater
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.SeekParameters
import androidx.media3.ui.PlayerView
import com.goonightza.meconverter.R
import com.goonightza.meconverter.core.Db
import com.goonightza.meconverter.core.Diag
import com.goonightza.meconverter.core.Item
import com.goonightza.meconverter.core.mb
import com.goonightza.meconverter.core.t
import com.goonightza.meconverter.engine.Probe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Locale

private fun clock(ms: Long): String { val s = (ms / 1000).coerceAtLeast(0); return String.format(Locale.US, "%d:%02d", s / 60, s % 60) }

/** One video in a TextureView (from the layout file), shown in Compose. */
@Composable private fun Video(p: ExoPlayer, m: Modifier) = AndroidView(factory = { c ->
    (LayoutInflater.from(c).inflate(R.layout.player_texture, null) as PlayerView).also { it.player = p } }, modifier = m)

/**
 * Before/after, full screen: the original and the new file play in step, one over the other. Left of the line is the
 * original, right is the new file. Drag the line; pinch to zoom both at once (drag to move around, double tap to
 * reset); the bar jumps anywhere; ‹ › step one frame. Turns with the phone, so portrait and landscape videos fill the
 * screen.
 */
@Composable
fun FullCompareScreen(id: Long, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val activity = ctx as? Activity
    var item by remember { mutableStateOf<Item?>(null) }
    var frameMs by remember { mutableLongStateOf(33L) }
    LaunchedEffect(id) {
        item = withContext(Dispatchers.IO) { Db.get(id) }
        item?.let { i -> frameMs = withContext(Dispatchers.IO) { try { (1000 / Probe.read(ctx, Uri.parse(i.outUri)).fps.coerceIn(5f, 240f)).toLong() } catch (_: Throwable) { 33L } } }
    }
    // this screen follows the phone's turning and hides the system bars; the rest of the app stays upright
    DisposableEffect(Unit) {
        val w = activity?.window
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_FULL_USER
        val ctl = w?.let { WindowCompat.getInsetsController(it, it.decorView) }
        ctl?.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        ctl?.hide(WindowInsetsCompat.Type.systemBars())
        Diag.count("compare.full_open")
        onDispose { ctl?.show(WindowInsetsCompat.Type.systemBars()); activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT }
    }
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        val it = item
        if (it == null) return@Box
        if (it.origTrashed != 0 || it.outUri.isEmpty()) {
            Column(Modifier.align(Alignment.Center).padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Txt(if (it.origTrashed >= 3) t("ต้นฉบับถูกแทนที่แล้ว จึงเทียบไม่ได้", "The original was replaced, so there is nothing to compare")
                    else t("ต้นฉบับอยู่ในถังขยะ กู้คืนก่อนแล้วจึงเทียบได้", "The original is in the trash: restore it to compare"), 15, SUB)
                Ghost(t("กลับ", "Back"), Ic.back, modifier = Modifier.fillMaxWidth(), onClick = onBack)
            }
            return@Box
        }
        ComparePlayer(it, frameMs, onBack)
    }
}

@Composable
private fun ComparePlayer(it: Item, frameMs: Long, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val landscape = LocalConfiguration.current.screenWidthDp > LocalConfiguration.current.screenHeightDp
    val a = remember { ExoPlayer.Builder(ctx).build() }   // original
    val b = remember { ExoPlayer.Builder(ctx).build() }   // new file (leads; the original follows it)
    var playing by remember { mutableStateOf(false) }
    var pos by remember { mutableLongStateOf(0L) }
    var dur by remember { mutableLongStateOf(1L) }
    var dragging by remember { mutableStateOf(false) }
    var split by remember { mutableFloatStateOf(0.5f) }
    var scale by remember { mutableFloatStateOf(1f) }
    var off by remember { mutableStateOf(Offset.Zero) }
    var box by remember { mutableStateOf(IntSize(1, 1)) }
    DisposableEffect(it.id) {
        a.setMediaItem(MediaItem.fromUri(Uri.parse(it.uri))); b.setMediaItem(MediaItem.fromUri(Uri.parse(it.outUri)))
        // the sound comes from the new file (from the original if the new one has none)
        val muted = com.goonightza.meconverter.engine.Over.dec(it.over).o.mute
        a.volume = if (muted) 1f else 0f; b.volume = if (muted) 0f else 1f
        a.prepare(); b.prepare()
        val l = object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) { if (isPlaying) Diag.count("compare.playing") }
            override fun onPlaybackStateChanged(state: Int) { if (state == Player.STATE_ENDED) { a.pause(); b.pause(); playing = false; a.seekTo(0); b.seekTo(0) } }
        }
        b.addListener(l)
        onDispose { b.removeListener(l); a.release(); b.release() }
    }
    fun seek(ms: Long, exact: Boolean) {
        val sp = if (exact) SeekParameters.EXACT else SeekParameters.CLOSEST_SYNC
        a.setSeekParameters(sp); b.setSeekParameters(sp); a.seekTo(ms); b.seekTo(ms); pos = ms
    }
    fun play(on: Boolean) { playing = on; if (on) { a.seekTo(b.currentPosition); a.play(); b.play() } else { a.pause(); b.pause(); seek(b.currentPosition, true) } }
    fun step(d: Int) { play(false); seek((pos + d * frameMs).coerceIn(0, dur), true); Diag.count("compare.step") }
    // keep the two in step while playing
    LaunchedEffect(Unit) {
        while (true) {
            if (!dragging) { pos = b.currentPosition; dur = b.duration.takeIf { it > 0 } ?: dur }
            if (playing && kotlin.math.abs(a.currentPosition - b.currentPosition) > 120) a.seekTo(b.currentPosition)
            delay(100)
        }
    }
    val ar = if (it.outW > 0 && it.outH > 0) it.outW.toFloat() / it.outH else 16f / 9
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Box(Modifier.aspectRatio(ar).clipToBounds().onSizeChanged { box = it }
            .pointerInput(Unit) { detectTransformGestures { _, pan, zoom, _ ->
                scale = (scale * zoom).coerceIn(1f, 8f)
                val mx = box.width * (scale - 1) / 2; val my = box.height * (scale - 1) / 2
                off = if (scale <= 1.01f) Offset.Zero else Offset((off.x + pan.x).coerceIn(-mx, mx), (off.y + pan.y).coerceIn(-my, my))
                if (zoom != 1f) Diag.count("compare.zoom") } }
            .pointerInput(Unit) { detectTapGestures(onDoubleTap = { scale = 1f; off = Offset.Zero }, onTap = { p -> split = (p.x / box.width).coerceIn(0.02f, 0.98f) }) }
            .semantics { contentDescription = t("วิดีโอเทียบ ต้นฉบับซ้าย ไฟล์ใหม่ขวา", "Compare: original left, new file right") }) {
            val zoomed = Modifier.fillMaxSize().graphicsLayer { scaleX = scale; scaleY = scale; translationX = off.x; translationY = off.y }
            Box(zoomed) { Video(b, Modifier.fillMaxSize()) }
            // the original, cut at the line (the cut is on the screen, not on the zoomed picture)
            Box(Modifier.fillMaxSize().drawWithContent { clipRect(right = size.width * split) { this@drawWithContent.drawContent() } }) { Box(zoomed) { Video(a, Modifier.fillMaxSize()) } }
            // the line and its handle
            val d = LocalDensity.current
            val x = with(d) { (box.width * split).toDp() }
            Box(Modifier.offset(x = x - 1.dp).width(2.dp).fillMaxHeight().background(INK))
            Box(Modifier.offset(x = x - 24.dp).width(48.dp).fillMaxHeight()
                .pointerInput(Unit) { detectHorizontalDragGestures { ch, drag -> ch.consume(); split = (split + drag / box.width).coerceIn(0.02f, 0.98f) } }
                .semantics { contentDescription = t("เส้นแบ่ง ลากซ้ายขวา", "Split line, drag left or right") }, contentAlignment = Alignment.Center) {
                Box(Modifier.size(34.dp).clip(CircleShape).background(INK), contentAlignment = Alignment.Center) { Txt("‹›", 15, BG, FontWeight.Bold) }
            }
            Box(Modifier.padding(10.dp).clip(RoundedCornerShape(999.dp)).background(BG).padding(horizontal = 10.dp, vertical = 4.dp)) { Txt(t("ต้นฉบับ · ", "Original · ") + mb(it.size), 12) }
            Box(Modifier.align(Alignment.TopEnd).padding(10.dp).clip(RoundedCornerShape(999.dp)).background(AC).padding(horizontal = 10.dp, vertical = 4.dp)) { Txt(t("ใหม่ · ", "New · ") + mb(it.outSize), 12, BG, FontWeight.SemiBold) }
            if (scale > 1.01f) Box(Modifier.align(Alignment.BottomEnd).padding(10.dp).clip(RoundedCornerShape(999.dp)).background(BG).padding(horizontal = 10.dp, vertical = 4.dp)) {
                Txt(String.format(Locale.US, "%.1f×", scale), 12) }
        }
        // controls: over the bottom of the video in landscape, under it in portrait
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Color(0x99000000))
            .padding(horizontal = 16.dp, vertical = if (landscape) 4.dp else 16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Txt(clock(pos), 12, SUB)
                Slider(pos.toFloat().coerceIn(0f, dur.toFloat()), { v -> dragging = true; if (playing) { a.pause(); b.pause(); playing = false }; seek(v.toLong(), false) }, Modifier.weight(1f), valueRange = 0f..dur.toFloat().coerceAtLeast(1f),
                    onValueChangeFinished = { seek(pos, true); dragging = false; Diag.count("compare.seek") },
                    colors = SliderDefaults.colors(thumbColor = AC, activeTrackColor = AC, inactiveTrackColor = LINE))
                Txt(clock(dur), 12, SUB)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                IconBtn(Ic.close, t("ปิด", "Close"), onClick = onBack)
                IconBtn(Ic.back, t("ถอยหนึ่งเฟรม", "Previous frame")) { step(-1) }
                Box(Modifier.size(52.dp).clip(CircleShape).background(AC).clickable(role = Role.Button) { play(!playing) }
                    .semantics { contentDescription = if (playing) t("หยุด", "Pause") else t("เล่น", "Play") }, contentAlignment = Alignment.Center) {
                    Ico(if (playing) Ic.pause else Ic.play, 24.dp, BG) }
                IconBtn(Ic.chev, t("เดินหน้าหนึ่งเฟรม", "Next frame")) { step(1) }
                IconBtn(Ic.refresh, t("ขนาดปกติ", "Reset zoom")) { scale = 1f; off = Offset.Zero }
            }
            if (!landscape) Txt(t("ลากเส้นกลาง · ถ่างสองนิ้วเพื่อซูม · แตะสองครั้งกลับขนาดปกติ · หมุนจอได้", "Drag the line · pinch to zoom · double tap to reset · turn the phone for landscape"), 12, MUT,
                modifier = Modifier.align(Alignment.CenterHorizontally))
        }
    }
}
