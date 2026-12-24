package com.goonightza.meconverter.ui

import android.app.Activity
import android.content.pm.ActivityInfo
import android.net.Uri
import android.view.LayoutInflater
import androidx.compose.foundation.background
import androidx.compose.runtime.mutableIntStateOf
import com.goonightza.meconverter.core.dur as clock
import androidx.compose.foundation.border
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
import androidx.compose.ui.layout.layout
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

/** What was cut off the original when this file was made (black bars), if anything. */
internal fun cropOf(i: Item): com.goonightza.meconverter.engine.Crop? { val x = com.goonightza.meconverter.core.Prefs.string("made_${i.id}", "").split(':')
    val c = if (x.size >= 4 && x[0].isNotEmpty()) try { com.goonightza.meconverter.engine.Crop(x[2].toInt(), x[3].toInt(), x[0].toInt(), x[1].toInt()) } catch (_: Throwable) { null } else null
    return c?.takeIf { i.srcW > 0 && i.srcH > 0 && it.w in 1..i.srcW && it.h in 1..i.srcH } }

/** One video in a TextureView (from the layout file), shown in Compose. */
@Composable private fun Video(p: ExoPlayer, m: Modifier) = AndroidView(factory = { c ->
    (LayoutInflater.from(c).inflate(R.layout.player_texture, null) as PlayerView).also { it.player = p } }, modifier = m)

/**
 * Before/after, full screen: the original and the new file play in step, one over the other. Left of the line is the
 * original, right is the new file. It plays by itself. Drag the line; hold a button to see the original alone; pinch to
 * zoom both at once (drag to move around, double tap to reset); a tap hides the buttons; the bar jumps anywhere; ‹ ›
 * step one frame; one button goes through the weakest places measured. Turns with the phone, so portrait and landscape videos fill the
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
    // playing before the bar was dragged: plays on from the new place (3.17; it stayed paused)
    var resume by remember { mutableStateOf(false) }
    var split by remember { mutableFloatStateOf(0.5f) }
    var scale by remember { mutableFloatStateOf(1f) }
    var off by remember { mutableStateOf(Offset.Zero) }
    var box by remember { mutableStateOf(IntSize(1, 1)) }
    var bars by remember { mutableStateOf(true) }        // a tap hides the buttons
    var hold by remember { mutableStateOf(false) }       // held down: the original over the whole picture
    // the sound comes from the new file (from the original if the new one has none)
    val muted = com.goonightza.meconverter.engine.Over.dec(it.over).o.mute
    var newSound by remember { mutableStateOf(!muted) }
    // places worth a look, weakest first (measured after converting, 3.23)
    val spots = remember { com.goonightza.meconverter.core.Prefs.string("spots_${it.id}", "").split(',').mapNotNull { s -> s.toLongOrNull() } }
    var spotAt by remember { mutableIntStateOf(-1) }
    LaunchedEffect(newSound) { a.volume = if (newSound) 0f else 1f; b.volume = if (newSound) 1f else 0f }
    DisposableEffect(it.id) {
        a.setMediaItem(MediaItem.fromUri(Uri.parse(it.uri))); b.setMediaItem(MediaItem.fromUri(Uri.parse(it.outUri)))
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
        a.setSeekParameters(sp); b.setSeekParameters(sp); a.setPlaybackSpeed(1f); a.seekTo(ms); b.seekTo(ms); pos = ms
    }
    // 3.26: neither starts before both have their picture (the loop below lets them go together)
    fun play(on: Boolean) { playing = on; if (on) { if (kotlin.math.abs(a.currentPosition - b.currentPosition) > 40) seek(b.currentPosition, true) } else { a.pause(); b.pause(); seek(b.currentPosition, true) } }
    fun step(d: Int) { play(false); seek((pos + d * frameMs).coerceIn(0, dur), true); Diag.count("compare.step") }
    /** To another place, carrying on as before (playing or paused). */
    fun jump(ms: Long) { a.pause(); b.pause(); seek(ms.coerceIn(0, (dur - 500).coerceAtLeast(0)), true) }
    // 3.23: plays by itself as soon as both are ready (6 s at most for the original: a file this phone reads slowly)
    LaunchedEffect(it.id) {
        var w = 0
        while (w < 60 && !(b.playbackState == Player.STATE_READY && a.playbackState == Player.STATE_READY)) { delay(100); w++ }
        if (!playing && !dragging) { play(true); Diag.count("compare.autoplay") }
    }
    // 3.33: the screen goes off or another app comes up: both stop (two players went on for the rest of the film, unseen)
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e -> if (e == androidx.lifecycle.Lifecycle.Event.ON_STOP && playing) { playing = false; a.pause(); b.pause(); Diag.count("compare.stopped_unseen") } }
        owner.lifecycle.addObserver(obs); onDispose { owner.lifecycle.removeObserver(obs) }
    }
    // the original's black bars were cut from the new file: the original is shown without them too, so both lie on each other
    val cutOff = remember { cropOf(it) }
    // keep the two in step while playing
    LaunchedEffect(Unit) {
        // 3.26: the original catches up or waits by playing a touch faster or slower. It used to jump, and a jump in a file
        // with a keyframe every 5 s takes so long that it was behind again at once: it stuttered all the way
        var speed = 1f; var jumped = 0L
        while (true) {
            if (!dragging) { pos = b.currentPosition; dur = b.duration.takeIf { it > 0 } ?: dur }
            if (playing && !dragging) {
                val ready = a.playbackState == Player.STATE_READY && b.playbackState == Player.STATE_READY
                val ended = a.playbackState == Player.STATE_ENDED || b.playbackState == Player.STATE_ENDED
                if (!ready && !ended) { if (a.playWhenReady || b.playWhenReady) { a.pause(); b.pause(); Diag.count("compare.waited") } }
                else if (!b.playWhenReady || !a.playWhenReady) { if (!ended) { a.play(); b.play() } }
                else { val gap = b.currentPosition - a.currentPosition
                    // far apart (the phone was busy): both stop, go to the same place, and start together
                    if (kotlin.math.abs(gap) > 700 && System.currentTimeMillis() - jumped > 4000) { jumped = System.currentTimeMillis(); Diag.count("compare.jumped"); speed = 1f; a.pause(); b.pause(); seek(b.currentPosition, true) }
                    else { val s = if (kotlin.math.abs(gap) < 12) 1f else (1f + gap / 1200f).coerceIn(0.85f, 1.15f)
                        if (kotlin.math.abs(s - speed) > 0.005f) { speed = s; a.setPlaybackSpeed(s) } } }
            }
            delay(100)
        }
    }
    val ar = if (it.outW > 0 && it.outH > 0) it.outW.toFloat() / it.outH else 16f / 9
    val cut = if (hold) 1f else split
    Box(Modifier.fillMaxSize().pointerInput(Unit) { detectTapGestures(onTap = { bars = !bars }) }, contentAlignment = Alignment.Center) {
        Box(Modifier.aspectRatio(ar).clipToBounds().onSizeChanged { box = it }
            .pointerInput(Unit) { detectTransformGestures { _, pan, zoom, _ ->
                scale = (scale * zoom).coerceIn(1f, 8f)
                val mx = box.width * (scale - 1) / 2; val my = box.height * (scale - 1) / 2
                off = if (scale <= 1.01f) Offset.Zero else Offset((off.x + pan.x).coerceIn(-mx, mx), (off.y + pan.y).coerceIn(-my, my))
                if (zoom != 1f) Diag.count("compare.zoom") } }
            .pointerInput(Unit) { detectTapGestures(onDoubleTap = { scale = 1f; off = Offset.Zero }, onTap = { bars = !bars }) }
            .semantics { contentDescription = t("วิดีโอเทียบ ต้นฉบับซ้าย ไฟล์ใหม่ขวา", "Compare: original left, new file right") }) {
            val zoomed = Modifier.fillMaxSize().graphicsLayer { scaleX = scale; scaleY = scale; translationX = off.x; translationY = off.y }
            Box(zoomed) { Video(b, Modifier.fillMaxSize()) }
            // the original, cut at the line (the cut is on the screen, not on the zoomed picture)
            Box(Modifier.fillMaxSize().drawWithContent { clipRect(right = size.width * cut) { this@drawWithContent.drawContent() } }) { Box(zoomed) { Video(a, if (cutOff == null) Modifier.fillMaxSize() else Modifier.layout { m, c ->
                val w = (c.maxWidth * it.srcW.toFloat() / cutOff.w).toInt(); val h = (c.maxHeight * it.srcH.toFloat() / cutOff.h).toInt(); val p = m.measure(androidx.compose.ui.unit.Constraints.fixed(w, h))
                layout(c.maxWidth, c.maxHeight) { p.place(-(cutOff.x * w / it.srcW), -(cutOff.y * h / it.srcH)) } }) } }
            // the line and its handle
            if (!hold) {
                val d = LocalDensity.current
                val x = with(d) { (box.width * split).toDp() }
                Box(Modifier.offset(x = x - 1.dp).width(2.dp).fillMaxHeight().background(INK))
                Box(Modifier.offset(x = x - 24.dp).width(48.dp).fillMaxHeight()
                    .pointerInput(Unit) { detectHorizontalDragGestures { ch, drag -> ch.consume(); split = (split + drag / box.width).coerceIn(0.02f, 0.98f) } }
                    .semantics { contentDescription = t("เส้นแบ่ง ลากซ้ายขวา", "Split line, drag left or right") }, contentAlignment = Alignment.Center) {
                    if (bars) Box(Modifier.size(34.dp).clip(CircleShape).background(INK), contentAlignment = Alignment.Center) { Txt("‹›", 15, BG, FontWeight.Bold) }
                }
            }
            if (bars || hold) Box(Modifier.padding(10.dp).clip(RoundedCornerShape(999.dp)).background(BG).padding(horizontal = 10.dp, vertical = 4.dp)) { Txt(t("ต้นฉบับ · ", "Original · ") + mb(it.size), 12) }
            if (bars && !hold) Box(Modifier.align(Alignment.TopEnd).padding(10.dp).clip(RoundedCornerShape(999.dp)).background(AC).padding(horizontal = 10.dp, vertical = 4.dp)) { Txt(t("ใหม่ · ", "New · ") + mb(it.outSize), 12, BG, FontWeight.SemiBold) }
            if (scale > 1.01f) Box(Modifier.align(Alignment.BottomEnd).padding(10.dp).clip(RoundedCornerShape(999.dp)).background(BG).padding(horizontal = 10.dp, vertical = 4.dp)) {
                Txt(String.format(Locale.US, "%.1f×", scale), 12) }
        }
        if (bars) Box(Modifier.align(Alignment.TopStart).padding(if (landscape) 10.dp else 16.dp).padding(top = if (landscape) 34.dp else 20.dp)) { IconBtn(Ic.close, t("ปิด", "Close"), onClick = onBack) }
        // controls: over the bottom of the video in landscape, under it in portrait
        if (bars) Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(Color(0x99000000)).pointerInput(Unit) { detectTapGestures { } }
            .padding(horizontal = 16.dp, vertical = if (landscape) 4.dp else 16.dp), verticalArrangement = Arrangement.spacedBy(if (landscape) 2.dp else 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Txt(clock(pos.coerceAtLeast(0)), 12, SUB)
                Slider(pos.toFloat().coerceIn(0f, dur.toFloat()), { v -> if (!dragging) resume = playing; dragging = true; if (playing) { a.pause(); b.pause(); playing = false }; seek(v.toLong(), false) }, Modifier.weight(1f), valueRange = 0f..dur.toFloat(),
                    onValueChangeFinished = { seek(pos, true); dragging = false; Diag.count("compare.seek"); if (resume) { resume = false; play(true); Diag.count("compare.seek_play_on") } },
                    colors = SliderDefaults.colors(thumbColor = AC, activeTrackColor = AC, inactiveTrackColor = LINE))
                Txt(clock(dur), 12, SUB)
            }
            val main: @Composable () -> Unit = {
                IconBtn(Ic.back, t("ถอยหนึ่งเฟรม", "Previous frame")) { step(-1) }
                TxtBtn("−10", t("ถอย 10 วินาที", "Back 10 seconds")) { jump(pos - 10_000) }
                Box(Modifier.size(52.dp).clip(CircleShape).background(AC).clickable(role = Role.Button) { play(!playing) }
                    .semantics { contentDescription = if (playing) t("หยุด", "Pause") else t("เล่น", "Play") }, contentAlignment = Alignment.Center) {
                    Ico(if (playing) Ic.pause else Ic.play, 24.dp, BG) }
                TxtBtn("+10", t("ข้าม 10 วินาที", "Forward 10 seconds")) { jump(pos + 10_000) }
                IconBtn(Ic.chev, t("เดินหน้าหนึ่งเฟรม", "Next frame")) { step(1) }
            }
            val extra: @Composable (Modifier) -> Unit = { m ->
                Box(m.height(44.dp).clip(RoundedCornerShape(999.dp)).background(if (hold) AC else CARD).border(1.dp, if (hold) AC else LINE, RoundedCornerShape(999.dp))
                    .pointerInput(Unit) { detectTapGestures(onPress = { hold = true; Diag.count("compare.hold"); tryAwaitRelease(); hold = false }) }.padding(horizontal = 12.dp), contentAlignment = Alignment.Center) {
                    Txt(t("กดค้างดูต้นฉบับ", "Hold: original"), 13, if (hold) BG else INK, maxLines = 1) }
                if (!muted) Pill(if (newSound) t("เสียง: ไฟล์ใหม่", "Sound: new") else t("เสียง: ต้นฉบับ", "Sound: original"), m) { newSound = !newSound }
            }
            val look: @Composable (Modifier) -> Unit = { m -> if (spots.isNotEmpty()) Pill(t("ไปจุดที่ควรดู", "Worth a look") + " (${spotAt.coerceAtLeast(0) + 1}/${spots.size})", m) {
                spotAt = (spotAt + 1) % spots.size; jump(spots[spotAt]); Diag.count("compare.spot") } }
            if (landscape) Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally), verticalAlignment = Alignment.CenterVertically) { main(); extra(Modifier); look(Modifier) }
            else {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) { main() }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) { extra(Modifier.weight(1f)) }
                look(Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable private fun Pill(text: String, m: Modifier, onClick: () -> Unit) =
    Box(m.height(44.dp).clip(RoundedCornerShape(999.dp)).background(CARD).border(1.dp, LINE, RoundedCornerShape(999.dp)).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 12.dp), contentAlignment = Alignment.Center) { Txt(text, 13, maxLines = 1) }

@Composable private fun TxtBtn(text: String, label: String, onClick: () -> Unit) =
    Box(Modifier.size(44.dp).clip(RoundedCornerShape(12.dp)).background(CARD).border(1.dp, LINE, RoundedCornerShape(12.dp)).clickable(role = Role.Button, onClick = onClick)
        .semantics { contentDescription = label }, contentAlignment = Alignment.Center) { Txt(text, 13, w = FontWeight.SemiBold) }
