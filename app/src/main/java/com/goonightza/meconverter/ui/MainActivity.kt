package com.goonightza.meconverter.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.goonightza.meconverter.core.Prefs
import com.goonightza.meconverter.core.appScope
import com.goonightza.meconverter.core.launchSafe
import com.goonightza.meconverter.core.t
import com.goonightza.meconverter.engine.ConvertService
import com.goonightza.meconverter.engine.Jobs
import com.goonightza.meconverter.engine.Originals
import com.goonightza.meconverter.engine.Library

sealed class Scr {
    object Home : Scr(); object Queue : Scr(); object History : Scr(); object Settings : Scr()
    class Analysis(val uri: Uri) : Scr(); class Compare(val id: Long) : Scr(); class Full(val id: Long) : Scr(); object SpaceS : Scr(); object Dups : Scr(); object Diag : Scr()
}

/** Things screens ask of the activity: permissions, Android's trash dialog, pickers. */
class Act(
    val startQueue: () -> Unit,
    val trash: (List<Uri>, (Boolean) -> Unit) -> Unit,
    /** Runs one of Android's media requests (delete permanently); true when the user agreed. */
    val ask: (android.app.PendingIntent, (Boolean) -> Unit) -> Unit,
    /** Android's "restore from trash" request. */
    val restore: (List<Uri>, (Boolean) -> Unit) -> Unit,
    /** Opens Android's "Media management" permission page for this app. */
    val manageMedia: () -> Unit,
    val pickVideo: () -> Unit,
    val pickFolder: () -> Unit,
    val go: (Scr) -> Unit,
    val toast: (String) -> Unit,
    /** Opens Android's share sheet with a converted file. */
    val share: (Uri) -> Unit,
    /** The same with several files. */
    val shareAll: (List<Uri>) -> Unit,
    /** Plays a video in the phone's own video app. */
    val play: (Uri) -> Unit,
    /** Copies a converted file to a place the user picks (Android's own "save" screen): file, suggested name. */
    val saveTo: (Uri, String) -> Unit,
)

class MainActivity : ComponentActivity() {
    private var incoming by mutableStateOf<Uri?>(null)
    private var goTab by mutableStateOf("")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // (3.33: a video shared to the app is taken once: made anew by Android, the screen read the same request again)
        if (savedInstanceState == null) handle(intent)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = AC, background = BG, surface = BG)) {
                val d = LocalDensity.current
                CompositionLocalProvider(LocalDensity provides Density(d.density, d.fontScale.coerceAtMost(1.15f))) {
                    App(incoming, goTab, { incoming = null; goTab = "" })
                }
            }
        }
    }
    override fun onStart() { super.onStart(); Jobs.visible = true; com.goonightza.meconverter.engine.Care.moved() }
    override fun onStop() { super.onStop(); Jobs.visible = false; com.goonightza.meconverter.engine.Care.moved() }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handle(intent) }
    private fun handle(i: Intent?) {
        i?.getStringExtra("go")?.let { goTab = it }
        if (i?.action == Intent.ACTION_SEND) incoming = if (Build.VERSION.SDK_INT >= 33) i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java) else @Suppress("DEPRECATION") i.getParcelableExtra(Intent.EXTRA_STREAM)
    }
}

/** True when Android's battery saving leaves this app alone (long runs are not cut short). */
fun batteryFree(ctx: android.content.Context) = try { (ctx.getSystemService(android.content.Context.POWER_SERVICE) as android.os.PowerManager).isIgnoringBatteryOptimizations(ctx.packageName) } catch (_: Throwable) { true }
/** Android's own "let this app run in the background" question. */
@android.annotation.SuppressLint("BatteryLife")
fun askBattery(ctx: android.content.Context) { try { ctx.startActivity(Intent(android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + ctx.packageName))) }
    catch (_: Throwable) { try { ctx.startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) } catch (_: Throwable) {} } }
/** The app's info page (OnePlus: Battery usage → Allow background activity). */
fun appInfo(ctx: android.content.Context) { try { ctx.startActivity(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + ctx.packageName))) } catch (_: Throwable) {} }

fun videoPermission() = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_VIDEO else Manifest.permission.READ_EXTERNAL_STORAGE

@Composable
private fun App(incoming: Uri?, goTab: String, consumed: () -> Unit) {
    val ctx = LocalContext.current
    var scr by remember { mutableStateOf<Scr>(Scr.Home) }
    var tab by remember { mutableStateOf<Scr>(Scr.Home) }
    var toast by remember { mutableStateOf<String?>(null) }
    var granted by remember { mutableStateOf(ContextCompat.checkSelfPermission(ctx, videoPermission()) == PackageManager.PERMISSION_GRANTED) }
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> granted = ok; if (ok) appScope.launchSafe("scan") { Library.scan(ctx) } }
    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ConvertService.start(ctx) }
    var trashCb by remember { mutableStateOf<((Boolean) -> Unit)?>(null) }
    val trashLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r -> trashCb?.invoke(r.resultCode == android.app.Activity.RESULT_OK); trashCb = null }
    val pickLauncher = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { u -> if (u != null) scr = Scr.Analysis(u) }
    val treeLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { u ->
        if (u != null) {
            try { ctx.contentResolver.takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) } catch (_: Throwable) {}
            Prefs.set("tree", u.toString()); Prefs.set("treeName", Uri.decode(u.lastPathSegment ?: "").substringAfter(':').ifEmpty { u.lastPathSegment ?: "" }); Prefs.set("place", "custom")
        }
    }
    var saveFrom by remember { mutableStateOf<Uri?>(null) }
    val saveLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("video/mp4")) { to -> val from = saveFrom; saveFrom = null
        if (to != null && from != null) { toast = t("กำลังบันทึก…", "Saving…")
            appScope.launchSafe("save.to") {
                val ok = try { val n = ctx.contentResolver.openInputStream(from)!!.use { i -> ctx.contentResolver.openOutputStream(to)!!.use { o -> i.copyTo(o, 1 shl 20) } }
                    n > 0 && n == (ctx.contentResolver.openFileDescriptor(from, "r")?.use { it.statSize } ?: -1L) }
                    catch (e: Throwable) { com.goonightza.meconverter.core.CrashLog.record(e, "save.to"); false }
                // half a copy is worse than none
                if (!ok) try { android.provider.DocumentsContract.deleteDocument(ctx.contentResolver, to) } catch (_: Throwable) {}
                com.goonightza.meconverter.core.Diag.count(if (ok) "save.to" else "save.to_failed")
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { toast = if (ok) t("บันทึกสำเนาแล้ว", "Copy saved") else t("บันทึกไม่สำเร็จ (พื้นที่ไม่พอหรือโฟลเดอร์เขียนไม่ได้)", "Could not save (no space, or the folder cannot be written)") }
            } } }
    // 3.33: before originals can be replaced while the app is not on the screen, Android asks once for the videos in the queue
    var allowBusy by remember { mutableStateOf(false) }
    val allowLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r -> allowBusy = false; val ok = r.resultCode == android.app.Activity.RESULT_OK
        com.goonightza.meconverter.core.Diag.count(if (ok) "allow.yes" else "allow.no"); if (!ok) { Prefs.putLong("allowNoAt", System.currentTimeMillis()); toast = t("ไม่เป็นไร ต้นฉบับจะรอจนกว่าจะเปิดแอป", "Fine: the originals wait until the app is opened") } }
    fun askAllow() { appScope.launchSafe("allow") {
        if (allowBusy || System.currentTimeMillis() - Prefs.long("allowNoAt", 0) < 10 * 60_000) return@launchSafe
        val pi = Originals.allowRequest(ctx) ?: return@launchSafe
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { if (Jobs.visible && !allowBusy) { allowBusy = true; try { allowLauncher.launch(IntentSenderRequest.Builder(pi.intentSender).build()) } catch (e: Throwable) { allowBusy = false; com.goonightza.meconverter.core.CrashLog.record(e, "allow") } } } } }
    val act = remember {
        Act(
            startQueue = { askAllow()
                if (Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                    notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) else ConvertService.start(ctx)
                // once: ask to be left out of battery saving (some phones kill long work otherwise)
                if (!batteryFree(ctx) && !Prefs.bool("askedBattery", false)) { Prefs.putBool("askedBattery", true); askBattery(ctx) }
            },
            ask = { pi, cb -> trashCb = cb; trashLauncher.launch(IntentSenderRequest.Builder(pi.intentSender).build()) },
            trash = { uris, cb ->
                val pi = Library.trashRequest(ctx, uris)
                if (pi == null) { toast = t("Android เวอร์ชันนี้ย้ายไปถังขยะให้ไม่ได้ ลบเองในแกลเลอรี", "This Android version can't do this; delete them in your gallery"); cb(false) }
                else { trashCb = cb; trashLauncher.launch(IntentSenderRequest.Builder(pi.intentSender).build()) }
            },
            restore = { uris, cb ->
                val pi = Library.trashRequest(ctx, uris, trash = false)
                if (pi == null) cb(false) else { trashCb = cb; trashLauncher.launch(IntentSenderRequest.Builder(pi.intentSender).build()) }
            },
            manageMedia = {
                try { ctx.startActivity(Intent(android.provider.Settings.ACTION_REQUEST_MANAGE_MEDIA, Uri.parse("package:" + ctx.packageName))) }
                catch (_: Throwable) { toast = t("เปิดหน้าตั้งค่านี้ไม่ได้ ให้เปิด ตั้งค่า → แอป → สิทธิ์พิเศษ → จัดการสื่อ", "Open Settings → Apps → Special access → Media management") }
            },
            pickVideo = { pickLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)) },
            pickFolder = { treeLauncher.launch(null) },
            go = { s -> if (s is Scr.Home || s is Scr.Queue || s is Scr.History || s is Scr.Settings) tab = s; scr = s },
            toast = { toast = it },
            share = { u ->
                try { ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("video/mp4").putExtra(Intent.EXTRA_STREAM, u)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), t("ส่งวิดีโอที่บีบแล้ว", "Share the smaller video")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    com.goonightza.meconverter.core.Diag.count("share.sheet") }
                catch (_: Throwable) { toast = t("ไม่มีแอปให้ส่งต่อ", "No app to share with") }
            },
            shareAll = { l ->
                try { ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND_MULTIPLE).setType("video/mp4").putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(l))
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), t("ส่งวิดีโอที่บีบแล้ว", "Share the smaller videos")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                catch (_: Throwable) { toast = t("ไม่มีแอปให้ส่งต่อ", "No app to share with") }
            },
            play = { u ->
                try { ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(u, "video/*").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)); com.goonightza.meconverter.core.Diag.count("play.opened") }
                catch (_: Throwable) { toast = t("ไม่มีแอปเปิดวิดีโอ", "No app to play videos") }
            },
            saveTo = { u, name -> saveFrom = u; try { saveLauncher.launch(name) } catch (_: Throwable) { toast = t("เปิดหน้าเลือกที่บันทึกไม่ได้", "Could not open the save screen") } },
        )
    }
    // permission may be given in Android's settings while the app is in the background: check again on return
    val owner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e -> if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) granted = ContextCompat.checkSelfPermission(ctx, videoPermission()) == PackageManager.PERMISSION_GRANTED }
        owner.lifecycle.addObserver(obs); onDispose { owner.lifecycle.removeObserver(obs) }
    }
    // originals waiting to go to the trash (setting on): ask Android once for all of them while the app is open.
    // With "Media management" allowed, Android does it without a dialog.
    var resumes by remember { mutableIntStateOf(0) }
    DisposableEffect(owner) {
        val obs = androidx.lifecycle.LifecycleEventObserver { _, e -> if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) resumes++ }
        owner.lifecycle.addObserver(obs); onDispose { owner.lifecycle.removeObserver(obs) }
    }
    var trashBusy by remember { mutableStateOf(false) }
    LaunchedEffect(Jobs.tick, resumes, granted) {
        if (!granted || trashBusy || allowBusy || Build.VERSION.SDK_INT < 30) return@LaunchedEffect
        val (pend, del) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { Originals.refresh(ctx); Originals.safer()
            Originals.sure(ctx, com.goonightza.meconverter.core.Db.trashPending()) to Originals.sure(ctx, com.goonightza.meconverter.core.Db.replacePending()) }
        // "replace the original": Android's own "delete permanently?" question once for the whole batch (none with Media management)
        if (pend.isEmpty() && del.isNotEmpty()) {
            val pi = Library.deleteRequest(ctx, del.map { Uri.parse(it.uri) }) ?: return@LaunchedEffect
            trashBusy = true
            act.ask(pi) { ok ->
                appScope.launchSafe("delete.after") {
                    if (!ok) del.forEach { p -> com.goonightza.meconverter.core.Db.get(p.id)?.let { com.goonightza.meconverter.core.Db.save(it.copy(origTrashed = 0)) } }
                    Originals.refresh(ctx); com.goonightza.meconverter.core.Diag.count(if (ok) "delete.batch_ok" else "delete.batch_declined"); Jobs.tick++
                }
                if (!ok) toast = t("เก็บต้นฉบับไว้ ไม่ได้ลบ", "Originals kept, nothing deleted")
                trashBusy = false
            }
            return@LaunchedEffect
        }
        if (pend.isEmpty()) return@LaunchedEffect
        trashBusy = true
        act.trash(pend.map { Uri.parse(it.uri) }) { ok ->
            appScope.launchSafe("trash.after") {
                // declined: the originals stay and are not asked about again (they can be moved from History)
                if (!ok) pend.forEach { p -> com.goonightza.meconverter.core.Db.get(p.id)?.let { com.goonightza.meconverter.core.Db.save(it.copy(origTrashed = 0)) } }
                Originals.refresh(ctx); com.goonightza.meconverter.core.Diag.count(if (ok) "trash.batch_ok" else "trash.batch_declined"); Jobs.tick++
            }
            if (!ok) toast = t("เก็บต้นฉบับไว้ · ย้ายไปถังขยะเองได้ในหน้าประวัติ", "Originals kept · you can move them from History")
            trashBusy = false
        }
    }
    // scan at start and each time the queue finishes, so Home never offers what is already converted
    // (or has only quality left to measure, which may wait for a cool phone)
    LaunchedEffect(granted, Jobs.running) { if (granted && !Jobs.running) Library.scan(ctx) }
    // "convert and share": when its file is done while the app is open, the share sheet opens by itself
    val shared = remember { HashSet<Long>() }
    LaunchedEffect(Jobs.tick) {
        val ready = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            com.goonightza.meconverter.core.Db.recent(15).firstOrNull { it.status == "done" && it.outUri.isNotEmpty() && it.id !in shared && com.goonightza.meconverter.engine.Over.dec(it.over).share } }
        // no waiting between this check and opening the sheet, so a new tick cannot cancel it half-way
        if (ready != null && owner.lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)) {
            shared.add(ready.id)
            appScope.launchSafe("share.done") { com.goonightza.meconverter.core.Db.get(ready.id)?.let { r ->
                com.goonightza.meconverter.core.Db.save(r.copy(over = com.goonightza.meconverter.engine.Over.dec(r.over).copy(share = false).enc())) } }
            (ctx.getSystemService(android.app.NotificationManager::class.java)).cancel(4); act.share(Uri.parse(ready.outUri)) }
    }
    // a run the phone killed (not stopped by the user, not paused): carries on by itself
    LaunchedEffect(Unit) {
        val left = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { com.goonightza.meconverter.core.Db.queued().size }
        if (Jobs.running) return@LaunchedEffect
        if (Prefs.bool("queueActive", false) && !Jobs.paused && left > 0) {
            com.goonightza.meconverter.core.Diag.count("queue.auto_resume"); act.startQueue()
            toast = t("ทำต่อจากที่ค้างไว้ (ระบบของเครื่องปิดแอประหว่างบีบ)", "Carrying on where it stopped (the phone closed the app mid-run)")
        }
    }
    LaunchedEffect(incoming, goTab) {
        incoming?.let { u ->
            // shared from the gallery or another app: converted at once, then the share sheet opens
            val done = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val i = try { com.goonightza.meconverter.engine.Probe.read(ctx, u) } catch (_: Throwable) { null }
                (i?.mediaId?.takeIf { it > 0 }?.let { com.goonightza.meconverter.core.Db.byMedia(it) } ?: com.goonightza.meconverter.core.Db.byUri(u.toString()))
                    ?.takeIf { it.status == "done" && it.outUri.isNotEmpty() && it.size == i?.size } }
            if (done != null) act.share(Uri.parse(done.outUri))
            else {
                appScope.launchSafe("share.enqueue") {
                    Library.enqueueUri(ctx, u, com.goonightza.meconverter.engine.Over(share = true).enc(), prio = Long.MAX_VALUE / 2); Jobs.tick++
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) { act.startQueue() } }
                tab = Scr.Queue; scr = Scr.Queue
                toast = t("กำลังบีบด่วน เสร็จแล้วจะเปิดหน้าส่งต่อให้", "Converting now; the share sheet opens when it's done")
            }
        }
        when (goTab) { "queue" -> { tab = Scr.Queue; scr = Scr.Queue }; "history" -> { tab = Scr.History; scr = Scr.History }; "settings" -> { tab = Scr.Settings; scr = Scr.Settings } }
        if (incoming != null || goTab.isNotEmpty()) consumed()
    }
    LaunchedEffect(toast) { if (toast != null) { kotlinx.coroutines.delay(3500); toast = null } }
    BackHandler(scr != tab || tab != Scr.Home) { scr = if (scr != tab) (when (val c = scr) { is Scr.Diag -> Scr.Settings; is Scr.Full -> Scr.Compare(c.id); is Scr.Dups -> Scr.SpaceS; else -> tab }) else Scr.Home.also { tab = Scr.Home } }

    Box(Modifier.fillMaxSize().background(BG)) {
        Column(Modifier.fillMaxSize().systemBarsPadding()) {
            Box(Modifier.weight(1f)) {
                when (val s = scr) {
                    Scr.Home -> if (granted) HomeScreen(act) else PermissionScreen { permLauncher.launch(videoPermission()) }
                    Scr.Queue -> QueueScreen(act)
                    Scr.History -> HistoryScreen(act)
                    Scr.Settings -> SettingsScreen(act)
                    is Scr.Analysis -> AnalysisScreen(s.uri, act) { scr = tab }
                    is Scr.Compare -> CompareScreen(s.id, act) { scr = tab }
                    is Scr.Full -> FullCompareScreen(s.id) { scr = Scr.Compare(s.id) }
                    Scr.SpaceS -> SpaceScreen(act) { scr = Scr.Home }
                    Scr.Dups -> DupsScreen(act) { scr = Scr.SpaceS }
                    Scr.Diag -> DiagScreen { scr = Scr.Settings }
                }
            }
            if (scr == tab) BottomNav(tab) { s -> tab = s; scr = s }
        }
        toast?.let { Box(Modifier.align(Alignment.BottomCenter).systemBarsPadding().padding(bottom = 90.dp, start = 20.dp, end = 20.dp)
            .background(CARD, androidx.compose.foundation.shape.RoundedCornerShape(14.dp)).clickable { toast = null }.padding(horizontal = 16.dp, vertical = 12.dp)) { Txt(it, 14) } }
    }
}

@Composable
private fun BottomNav(cur: Scr, onGo: (Scr) -> Unit) {
    Row(Modifier.fillMaxWidth().height(68.dp).background(NAV)) {
        listOf(Triple(Scr.Home, Ic.home, t("หน้าหลัก", "Home")), Triple(Scr.Queue, Ic.list, t("คิวงาน", "Queue")),
            Triple(Scr.History, Ic.clock, t("ประวัติ", "History")), Triple(Scr.Settings, Ic.gear, t("ตั้งค่า", "Settings"))).forEach { (s, ic, label) ->
            val on = cur == s
            Column(Modifier.weight(1f).fillMaxHeight().clickable(role = Role.Tab) { onGo(s) }, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
                Ico(ic, 22.dp, if (on) AC else MUT); Spacer(Modifier.height(4.dp)); Txt(label, 11, if (on) AC else MUT)
            }
        }
    }
}

@Composable
private fun PermissionScreen(ask: () -> Unit) {
    Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically)) {
        Box(Modifier.size(64.dp).background(AC, androidx.compose.foundation.shape.RoundedCornerShape(18.dp)), contentAlignment = Alignment.Center) { Ico(Ic.logo, 34.dp, BG) }
        Txt("MeConverter", 26, w = androidx.compose.ui.text.font.FontWeight.Bold)
        Txt(t("ให้แอปอ่านวิดีโอในเครื่อง เพื่อหาไฟล์ที่ลดขนาดได้ ทุกอย่างทำในเครื่อง แอปไม่มีสิทธิ์ใช้อินเทอร์เน็ต วิดีโอจึงไม่ออกจากมือถือ",
            "Allow the app to read your videos to find what can be made smaller. Everything happens on the phone; the app has no internet permission, so videos never leave it."), 15, SUB)
        Primary(t("อนุญาตให้อ่านวิดีโอ", "Allow access to videos"), onClick = ask)
    }
}
