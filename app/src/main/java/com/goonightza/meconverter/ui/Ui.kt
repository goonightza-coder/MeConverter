package com.goonightza.meconverter.ui

import android.net.Uri
import android.util.LruCache
import android.util.Size
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import com.goonightza.meconverter.core.Prefs
import com.goonightza.meconverter.core.t
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathParser
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

// Colours from the mockup
val BG = Color(0xFF0E1116); val CARD = Color(0xFF171B22); val LINE = Color(0xFF262D38); val DIV = Color(0xFF1F252E); val NAV = Color(0xFF11151B)
val INK = Color(0xFFF2F4F7); val MUT = Color(0xFFA3ADBB); val SUB = Color(0xFFC3CAD4); val AC = Color(0xFFC6F24E); val ACBG = Color(0xFF1D2414)
val ACINK = Color(0xFFD6EFA0); val ACLINE = Color(0xFF3E4F22); val WARN = Color(0xFFFF9F5A); val WARNBG = Color(0xFF2A2114); val WARNINK = Color(0xFFFFC08F)
val GREY = Color(0xFF3A4350); val BLUE = Color(0xFF7FB2FF); val RED = Color(0xFFFF7A7A)

/** Stroke icons from 24×24 path data (the same drawings as the mockup). */
object Ic {
    private val cache = HashMap<String, ImageVector>()
    fun v(d: String): ImageVector = cache.getOrPut(d) {
        ImageVector.Builder(defaultWidth = 24.dp, defaultHeight = 24.dp, viewportWidth = 24f, viewportHeight = 24f)
            .addPath(PathParser().parsePathString(d).toNodes(), stroke = SolidColor(Color.White), strokeLineWidth = 2f, strokeLineCap = StrokeCap.Round, strokeLineJoin = StrokeJoin.Round).build()
    }
    private fun c(cx: Float, cy: Float, r: Float) = "M${cx - r} ${cy}a$r $r 0 1 0 ${2 * r} 0a$r $r 0 1 0 ${-2 * r} 0z"
    val logo = "M4 9l4-4 4 4M20 15l-4 4-4-4M8 5v14M16 19V5"
    val home = "M3 10l9-7 9 7v10a1 1 0 0 1-1 1h-5v-6H9v6H4a1 1 0 0 1-1-1z"
    val list = "M4 6h16M4 12h16M4 18h10"
    val clock = c(12f, 12f, 9f) + "M12 7v5l3 2"
    val gear = c(12f, 12f, 3f) + "M12 2v3M12 19v3M4.2 4.2l2.1 2.1M17.7 17.7l2.1 2.1M2 12h3M19 12h3M4.2 19.8l2.1-2.1M17.7 6.3l2.1-2.1"
    val back = "M15 18l-6-6 6-6"; val chev = "M9 6l6 6-6 6"
    val refresh = "M21 12a9 9 0 1 1-3-6.7M21 4v5h-5"
    val bolt = "M13 2L4 14h7l-1 8 9-12h-7z"
    val play = "M8 5v14l11-7z"; val pause = "M8 5v14M16 5v14"; val stop = "M6 6h12v12H6z"
    val moon = "M21 12.8A9 9 0 1 1 11.2 3a7 7 0 0 0 9.8 9.8z"
    val folder = "M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2z"
    val check = "M20 6L9 17l-5-5"; val info = c(12f, 12f, 9f) + "M12 11v5M12 8h.01"
    val copy = "M9 9h11v11H9zM5 15H4V4h11v1"; val trash = "M4 7h16M10 11v6M14 11v6M6 7l1 13h10l1-13M9 7V4h6v3"
    val dup = "M8 8h12v12H8zM4 16V4h12"; val plus = "M12 5v14M5 12h14"; val film = "M4 5h16v14H4zM4 9h16M4 15h16M8 5v4M16 5v4M8 15v4M16 15v4"
    val warn = "M12 3l10 18H2zM12 10v5M12 18h.01"
    val sort = "M8 20V5M4 9l4-4 4 4M16 4v15M12 15l4 4 4-4"; val temp = "M14 14.8V5a2 2 0 0 0-4 0v9.8a4 4 0 1 0 4 0z"
    val down = "M6 9l6 6 6-6"; val up = "M6 15l6-6 6 6"; val minus = "M5 12h14"; val toTop = "M5 4h14M12 20V9M7 14l5-5 5 5"
    val shield = "M12 3l8 3v6c0 5-3.5 8-8 9-4.5-1-8-4-8-9V6z"
    val close = "M6 6l12 12M18 6L6 18"; val expand = "M4 9V4h5M20 15v5h-5M15 4h5v5M9 20H4v-5"
    val share = c(18f, 5f, 3f) + c(6f, 12f, 3f) + c(18f, 19f, 3f) + "M8.6 13.5l6.8 4M15.4 6.5l-6.8 4"
}

@Composable fun Ico(d: String, size: Dp = 22.dp, tint: Color = INK, modifier: Modifier = Modifier) = Icon(Ic.v(d), null, modifier.size(size), tint = tint)

@Composable fun Txt(s: String, size: Int = 14, color: Color = INK, w: FontWeight = FontWeight.Normal, modifier: Modifier = Modifier, maxLines: Int = Int.MAX_VALUE) =
    Text(s, modifier, color = color, style = TextStyle(fontSize = size.sp, fontWeight = w, lineHeight = (size * 1.45f).sp), maxLines = maxLines, overflow = TextOverflow.Ellipsis)

@Composable fun Card(modifier: Modifier = Modifier, pad: Dp = 18.dp, bg: Color = CARD, line: Color = LINE, content: @Composable ColumnScope.() -> Unit) =
    Column(modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(bg).border(1.dp, line, RoundedCornerShape(20.dp)).padding(pad), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)

@Composable fun Primary(text: String, icon: String? = null, enabled: Boolean = true, modifier: Modifier = Modifier, onClick: () -> Unit) =
    Row(modifier.fillMaxWidth().height(52.dp).clip(RoundedCornerShape(14.dp)).background(if (enabled) AC else GREY).clickable(enabled = enabled, role = Role.Button, onClick = onClick),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        icon?.let { Ico(it, 18.dp, BG); Spacer(Modifier.width(8.dp)) }
        Txt(text, 16, if (enabled) BG else MUT, FontWeight.Bold)
    }

@Composable fun Ghost(text: String, icon: String? = null, color: Color = INK, modifier: Modifier = Modifier, onClick: () -> Unit) =
    Row(modifier.height(48.dp).clip(RoundedCornerShape(14.dp)).border(1.dp, LINE, RoundedCornerShape(14.dp)).clickable(role = Role.Button, onClick = onClick).padding(horizontal = 16.dp),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        icon?.let { Ico(it, 18.dp, color); Spacer(Modifier.width(8.dp)) }
        Txt(text, 14, color)
    }

@Composable fun IconBtn(d: String, label: String, tint: Color = INK, onClick: () -> Unit) =
    Box(Modifier.size(44.dp).clip(RoundedCornerShape(12.dp)).background(CARD).border(1.dp, LINE, RoundedCornerShape(12.dp)).clickable(role = Role.Button, onClick = onClick)
        .semantics { contentDescription = label }, contentAlignment = Alignment.Center) { Ico(d, 20.dp, tint) }

@Composable fun Header(title: String, sub: String? = null, onBack: (() -> Unit)? = null, right: @Composable RowScope.() -> Unit = {}) =
    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        onBack?.let { IconBtn(Ic.back, "Back", onClick = it) }
        Column(Modifier.weight(1f)) { Txt(title, if (onBack != null) 18 else 22, w = FontWeight.Bold, maxLines = 1); sub?.let { Txt(it, 12, MUT, maxLines = 1) } }
        right()
    }

@Composable fun Switch(on: Boolean, label: String, onChange: (Boolean) -> Unit) =
    Box(Modifier.size(52.dp, 44.dp).toggleable(on, role = Role.Switch, onValueChange = onChange).semantics { contentDescription = label }, contentAlignment = Alignment.Center) {
        Box(Modifier.size(44.dp, 26.dp).clip(RoundedCornerShape(13.dp)).background(if (on) AC else GREY)) {
            Box(Modifier.padding(start = if (on) 21.dp else 3.dp, top = 3.dp).size(20.dp).clip(CircleShape).background(if (on) BG else SUB))
        }
    }

@Composable fun SwitchRow(title: String, sub: String, on: Boolean, right: String? = null, rightColor: Color = AC, onChange: (Boolean) -> Unit) =
    Row(Modifier.fillMaxWidth().heightIn(min = 54.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Column(Modifier.weight(1f)) { Txt(title, 14, w = FontWeight.Medium); if (sub.isNotEmpty()) Txt(sub, 12, MUT) }
        right?.let { Txt(it, 13, if (on) rightColor else MUT, FontWeight.SemiBold) }
        Switch(on, title, onChange)
    }

@Composable fun RadioRow(title: String, sub: String, selected: Boolean, danger: Boolean = false, onClick: () -> Unit) =
    Row(Modifier.fillMaxWidth().heightIn(min = 54.dp).selectable(selected, role = Role.RadioButton, onClick = onClick), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Box(Modifier.size(22.dp).clip(CircleShape).border(2.dp, if (selected) AC else Color(0xFF5A6575), CircleShape), contentAlignment = Alignment.Center) {
            if (selected) Box(Modifier.size(10.dp).clip(CircleShape).background(AC)) }
        Column(Modifier.weight(1f)) { Txt(title, 14, if (danger) WARNINK else INK, w = FontWeight.Medium); if (sub.isNotEmpty()) Txt(sub, 12, MUT) }
    }

@Composable fun Bar(p: Float, h: Dp = 8.dp, color: Color = AC, modifier: Modifier = Modifier) =
    Box(modifier.fillMaxWidth().height(h).clip(RoundedCornerShape(h / 2)).background(LINE)) {
        Box(Modifier.fillMaxWidth(p.coerceIn(0f, 1f)).fillMaxHeight().background(color)) }

@Composable fun Chip(text: String, bg: Color = CARD, fg: Color = SUB, line: Color = LINE, icon: String? = null, onClick: (() -> Unit)? = null) =
    Row(Modifier.heightIn(min = 34.dp).clip(RoundedCornerShape(999.dp)).background(bg).border(1.dp, line, RoundedCornerShape(999.dp))
        .then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier).padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        icon?.let { Ico(it, 14.dp, fg) }; Txt(text, 12, fg)
    }

@Composable fun Tag(text: String, bg: Color = CARD, fg: Color = INK, line: Color = LINE) =
    Box(Modifier.clip(RoundedCornerShape(8.dp)).background(bg).border(1.dp, line, RoundedCornerShape(8.dp)).padding(horizontal = 10.dp, vertical = 5.dp)) { Txt(text, 12, fg) }

/** A small choice among a few (settings, resolution): lies flat, wraps to the next line. */
@Composable fun Opt(text: String, on: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) =
    Box(modifier.heightIn(min = 40.dp).clip(RoundedCornerShape(10.dp)).background(if (on) ACBG else CARD).border(1.dp, if (on) AC else LINE, RoundedCornerShape(10.dp))
        .selectable(on, role = Role.RadioButton, onClick = onClick).padding(horizontal = 12.dp), contentAlignment = Alignment.Center) { Txt(text, 13, if (on) AC else SUB, if (on) FontWeight.SemiBold else FontWeight.Normal, maxLines = 1) }

/** The same with a small second line (the size it comes to, or "original"). */
@Composable fun Opt2(text: String, sub: String, on: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) =
    Column(modifier.heightIn(min = 54.dp).clip(RoundedCornerShape(10.dp)).background(if (on) ACBG else CARD).border(1.dp, if (on) AC else LINE, RoundedCornerShape(10.dp))
        .selectable(on, role = Role.RadioButton, onClick = onClick).padding(horizontal = 4.dp, vertical = 6.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        Txt(text, 14, if (on) AC else INK, if (on) FontWeight.SemiBold else FontWeight.Medium, maxLines = 1); Txt(sub, 11, if (on) ACINK else MUT, maxLines = 1) }

/** A video's picture with a small play mark in its corner (Home): the whole picture is the button. */
@Composable fun PlayThumb(uri: Uri?, modifier: Modifier, mark: Boolean, onClick: () -> Unit) =
    Box(modifier.clip(RoundedCornerShape(10.dp)).clickable(role = Role.Button, onClick = onClick).semantics { contentDescription = t("เล่นวิดีโอ", "Play the video") }) {
        Thumb(uri, Modifier.fillMaxSize())
        if (mark) Box(Modifier.align(Alignment.BottomEnd).padding(3.dp).size(17.dp).clip(CircleShape).background(Color(0xCC0E1116)), contentAlignment = Alignment.Center) { Ico(Ic.play, 10.dp, INK) }
    }

/** A line that opens something: title, small text under it, value and arrow on the right. */
@Composable fun GoRow(title: String, sub: String = "", icon: String? = null, right: String = "", arrow: String? = Ic.chev, onClick: () -> Unit) =
    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).clickable(role = Role.Button, onClick = onClick), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        icon?.let { Ico(it, 18.dp, AC) }
        Column(Modifier.weight(1f)) { Txt(title, 14, w = FontWeight.Medium); if (sub.isNotEmpty()) Txt(sub, 12, MUT) }
        if (right.isNotEmpty()) Txt(right, 13, SUB)
        arrow?.let { Ico(it, 16.dp, MUT) }
    }

/** The outlined box a [GoRow] sits in on its own (Home). */
@Composable fun Boxed(modifier: Modifier = Modifier, content: @Composable () -> Unit) =
    Box(modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(CARD).border(1.dp, LINE, RoundedCornerShape(14.dp)).padding(horizontal = 14.dp)) { content() }

@Composable fun Divider1() = Box(Modifier.fillMaxWidth().height(1.dp).background(DIV))

const val Q_MIN = 85; const val Q_MAX = 97
fun qualityName(q: Int) = when {
    q >= 95 -> t("สูง · แทบแยกไม่ออก ไฟล์ใหญ่ขึ้น", "High · hard to tell apart, bigger files")
    q >= 94 -> t("ค่อนข้างสูง", "Fairly high")
    q >= 91 -> t("สมดุล · แนะนำ 92", "Balanced · 92 recommended")
    q >= 89 -> t("ประหยัด · บางฉากนุ่มลงเล็กน้อย", "Saver · some scenes a little softer")
    else -> t("เล็กมาก · เห็นความต่างได้", "Very small · the difference can be seen") }

/** Quality target as a number: slider and − / + (3.23). */
@Composable fun QualityPicker(q: Int, onChange: (Int) -> Unit) = Column {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Txt(t("คุณภาพ", "Quality"), 14, w = FontWeight.Medium, modifier = Modifier.weight(1f)); Txt("$q", 24, AC, FontWeight.Bold) }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        IconBtn(Ic.minus, t("ลดคุณภาพ", "Lower quality")) { if (q > Q_MIN) onChange(q - 1) }
        androidx.compose.material3.Slider(q.toFloat().coerceIn(Q_MIN.toFloat(), Q_MAX.toFloat()), { v -> val n = Math.round(v); if (n != q) onChange(n) },
            Modifier.weight(1f).semantics { contentDescription = t("คุณภาพ", "Quality") }, valueRange = Q_MIN.toFloat()..Q_MAX.toFloat(),
            colors = androidx.compose.material3.SliderDefaults.colors(thumbColor = AC, activeTrackColor = AC, inactiveTrackColor = LINE))
        IconBtn(Ic.plus, t("เพิ่มคุณภาพ", "Higher quality")) { if (q < Q_MAX) onChange(q + 1) }
    }
    Txt(qualityName(q), 12, MUT)
}

/** Round tick of a row that can be picked. */
@Composable fun Tick(on: Boolean) = Box(Modifier.size(22.dp).clip(CircleShape).background(if (on) AC else Color.Transparent).border(2.dp, if (on) AC else Color(0xFF5A6575), CircleShape),
    contentAlignment = Alignment.Center) { if (on) Ico(Ic.check, 14.dp, BG) }

/** The bar that stays at the bottom of a screen with its main button. */
@Composable fun BottomBar(content: @Composable ColumnScope.() -> Unit) = Column(Modifier.fillMaxWidth().background(NAV)) {
    Box(Modifier.fillMaxWidth().height(1.dp).background(LINE))
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content) }

private val thumbs = LruCache<String, ImageBitmap>(80)
/** Android's own thumbnail for a video (cached). */
@Composable fun Thumb(uri: Uri?, modifier: Modifier, tint: Color = Color(0xFF24324A), w: Int = 192, h: Int = 144) {
    val ctx = LocalContext.current
    // (3.33: kept per video: the queue's card went on showing the picture of the file before)
    var img by remember(uri, w) { mutableStateOf(uri?.let { thumbs.get("$it/$w") }) }
    LaunchedEffect(uri, w) {
        if (uri == null || img != null) return@LaunchedEffect
        img = withContext(Dispatchers.IO) { try { ctx.contentResolver.loadThumbnail(uri, Size(w, h), null).asImageBitmap().also { thumbs.put("$uri/$w", it) } } catch (_: Throwable) { null } }
    }
    Box(modifier.clip(RoundedCornerShape(10.dp)).background(tint), contentAlignment = Alignment.Center) {
        img?.let { Image(it, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) } ?: Ico(Ic.play, 18.dp, INK)
    }
}


/**
 * What happens when a file is done (Settings, and per file on the analysis screen). [muted]: picture-only, so the two
 * "replace" choices are off (the original is the only copy of the sound).
 */
@Composable fun DestPicker(sel: Int, muted: Boolean, all: Boolean = false, onFolder: () -> Unit, onPick: (Int, Boolean) -> Unit) {
    val D = com.goonightza.meconverter.engine.Dest
    // without sound the original is the only copy of it: replacing it is allowed after a plain warning (3.10)
    var askMute by androidx.compose.runtime.remember { androidx.compose.runtime.mutableIntStateOf(-1) }
    fun pick(d: Int) { if (muted && d >= D.REPLACE_TRASH && sel != d) askMute = d else onPick(d, false) }
    RadioRow(t("เก็บทั้งคู่ · โฟลเดอร์ MeConverter", "Keep both · MeConverter folder"), t("ไฟล์ใหม่ไปที่ Movies/MeConverter · ต้นฉบับอยู่ที่เดิม", "New file in Movies/MeConverter · the original stays"), sel == D.MC) { pick(D.MC) }
    RadioRow(t("เก็บทั้งคู่ · เลือกโฟลเดอร์เอง", "Keep both · a folder you choose"), t("ไฟล์ใหม่ไปโฟลเดอร์ที่เลือก (รวม SD card) · ต้นฉบับอยู่ที่เดิม", "New file in the folder you chose (SD card too) · the original stays"), sel == D.FOLDER) { pick(D.FOLDER) }
    if (sel == D.FOLDER) Row(Modifier.padding(start = 34.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Ico(Ic.folder, 16.dp, AC); Txt(Prefs.treeName.ifEmpty { t("ยังไม่ได้เลือก", "not chosen yet") }, 12, ACINK, modifier = Modifier.weight(1f), maxLines = 1)
        Ghost(t("เปลี่ยน", "Change"), color = AC) { onFolder() }
    }
    val noSound = if (muted) t(" · ไฟล์ใหม่ไม่มีเสียง เสียงจะหายถาวร", " · the new file has no sound: the sound is gone for good") else ""
    RadioRow(t("แทนที่ต้นฉบับ · เก็บต้นฉบับในถังขยะ", "Replace the original · keep it in the trash"), t("ไฟล์ใหม่อยู่ที่เดิม ชื่อเดิม · กู้ต้นฉบับคืนได้ใน 30 วัน (ยังกินพื้นที่จนกว่าจะล้างถังขยะ)", "New file in the same place, same name · original restorable for 30 days (takes space until the trash is emptied)") + noSound, sel == D.REPLACE_TRASH, danger = muted) { pick(D.REPLACE_TRASH) }
    RadioRow(t("แทนที่ต้นฉบับ · ลบถาวร", "Replace the original · delete for good"), t("ไฟล์ใหม่อยู่ที่เดิม ชื่อเดิม · ได้พื้นที่คืนทันที · กู้คืนไม่ได้ · ถ้าวัดความชัดไม่ได้จะไปถังขยะแทน", "New file in the same place, same name · space back at once · no undo · if its quality cannot be measured, the trash instead") + noSound, sel == D.REPLACE_DELETE, danger = true) { pick(D.REPLACE_DELETE) }
    if (askMute >= 0) androidx.compose.material3.AlertDialog(onDismissRequest = { askMute = -1 }, containerColor = CARD,
        title = { Txt(t("แทนที่ต้นฉบับทั้งที่ตัดเสียง?", "Replace the original without sound?"), 17, w = FontWeight.SemiBold) },
        text = { Txt(t("ไฟล์ใหม่ไม่มีเสียง ต้นฉบับจะถูก" + (if (askMute == D.REPLACE_DELETE) "ลบถาวร" else "ย้ายไปถังขยะ (กู้คืนได้ 30 วัน)") + " เมื่อไฟล์ใหม่ผ่านการตรวจแล้ว · " + (if (all) "คุณตั้งให้ตัดเสียงทุกไฟล์ เสียงของทุกวิดีโอที่บีบจะหายถาวร" else "เสียงของวิดีโอนี้จะหายถาวร") + (if (askMute == D.REPLACE_DELETE) " กู้คืนไม่ได้" else " หลังล้างถังขยะ"),
            "The new file has no sound. The original is " + (if (askMute == D.REPLACE_DELETE) "deleted for good" else "moved to the trash (restorable for 30 days)") + " once the new file passed every check · " + (if (all) "the sound is left out of every file, so the sound of every video converted will be gone" else "this video's sound will be gone") + (if (askMute == D.REPLACE_DELETE) " for good" else " once the trash is emptied")), 14, SUB) },
        confirmButton = { Ghost(t("ยืนยัน · ไม่เอาเสียง", "Yes · no sound"), color = WARNINK) { val d = askMute; askMute = -1; onPick(d, true) } },
        dismissButton = { Ghost(t("ยกเลิก", "Cancel")) { askMute = -1 } })
}