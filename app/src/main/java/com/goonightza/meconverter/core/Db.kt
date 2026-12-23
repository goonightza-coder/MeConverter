package com.goonightza.meconverter.core

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

/** One video the app has queued, converted, skipped or found as a duplicate. */
data class Item(
    val id: Long = 0, val mediaId: Long = 0, val uri: String = "", val path: String = "", val name: String = "", val relPath: String = "",
    val size: Long = 0, val durMs: Long = 0, val dateTaken: Long = 0, val fp: String = "",
    val status: String = "queued", val reason: String = "", val mode: String = "fast", val over: String = "",
    val outUri: String = "", val outSize: Long = 0, val outFp: String = "", val crf: Int = 0, val vmaf: Double = 0.0,
    val outCodec: String = "", val outW: Int = 0, val outH: Int = 0, val srcW: Int = 0, val srcH: Int = 0, val srcCodec: String = "",
    val estSave: Long = 0, val nightDone: Int = 0, val origTrashed: Int = 0, val ts: Long = 0, val prio: Long = 0,
)

/**
 * The app's memory, on the phone only (files table, learn table, seen table).
 * A video is recognised by its fingerprint (size + hash of its first and last 64 KB), not its name,
 * so moving or renaming a video never makes the app convert it twice.
 */
object Db : SQLiteOpenHelper(appCtxOrNull(), "mc.db", null, 4) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE files(id INTEGER PRIMARY KEY AUTOINCREMENT, media_id INTEGER, uri TEXT, path TEXT, name TEXT, rel_path TEXT,
            size INTEGER, dur_ms INTEGER, date_taken INTEGER, fp TEXT, status TEXT, reason TEXT, mode TEXT, over TEXT,
            out_uri TEXT, out_size INTEGER, out_fp TEXT, crf INTEGER, vmaf REAL, out_codec TEXT, out_w INTEGER, out_h INTEGER,
            src_w INTEGER, src_h INTEGER, src_codec TEXT, est_save INTEGER, night_done INTEGER DEFAULT 0, orig_trashed INTEGER DEFAULT 0,
            ts INTEGER, prio INTEGER, hidden INTEGER DEFAULT 0)""")
        db.execSQL("CREATE INDEX i_fp ON files(fp)"); db.execSQL("CREATE INDEX i_st ON files(status)"); db.execSQL("CREATE INDEX i_mid ON files(media_id)")
        db.execSQL("CREATE INDEX i_ofp ON files(out_fp)")
        db.execSQL("CREATE TABLE learn(id INTEGER PRIMARY KEY AUTOINCREMENT, f TEXT, crf INTEGER, vmaf REAL, ts INTEGER)")
        db.execSQL("CREATE TABLE seen(media_id INTEGER PRIMARY KEY, size INTEGER, fp TEXT)")
        createJobs(db); createQa(db)
    }
    private fun createJobs(db: SQLiteDatabase) = db.execSQL("""CREATE TABLE IF NOT EXISTS jobs(item_id INTEGER PRIMARY KEY, dir TEXT, plan TEXT, crf0 INTEGER, vmaf0 REAL,
        bounds TEXT, crfs TEXT, vmafs TEXT, done TEXT, pct REAL, ts INTEGER, mode TEXT, night INTEGER, fp TEXT)""")
    /** Finished files whose quality (VMAF) is still to be measured, with what is needed to measure it. */
    private fun createQa(db: SQLiteDatabase) = db.execSQL("CREATE TABLE IF NOT EXISTS qa(item_id INTEGER PRIMARY KEY, plan TEXT, src TEXT, out TEXT, tmp INTEGER, ts INTEGER)")
    override fun onUpgrade(db: SQLiteDatabase, o: Int, n: Int) { if (o < 2) createJobs(db); if (o < 3) createQa(db)
        if (o < 4) db.execSQL("ALTER TABLE files ADD COLUMN hidden INTEGER DEFAULT 0") }

    /**
     * Taken out of History (and the queue's recent list) only. The row stays, unseen: its fingerprints keep the app from
     * converting the same video or its own new file again, and the space freed still counts in the totals.
     */
    @Synchronized fun hide(ids: Collection<Long>) { if (ids.isEmpty()) return
        writableDatabase.execSQL("UPDATE files SET hidden=1 WHERE id IN (${ids.joinToString(",")})") }
    fun history(): List<Item> = q("status='done' AND hidden=0", order = "ts DESC")
    /** Everything finished, for History (3.14): converted, skipped and failed (the queue shows only work in hand). */
    // 3.22: not while its quality is still to be measured (it stays in the queue until then)
    fun finished(): List<Item> = q("status IN ('done','skipped','failed','dup') AND hidden=0 AND id NOT IN (SELECT item_id FROM qa)", order = "ts DESC")
    /**
     * Lets a video be converted again: its earlier entries keep their rows (and out_fp, so the app's own files are still
     * known) but lose the fingerprint match ("old:" in front). keep: an entry that keeps its fingerprint (the one queued again).
     */
    @Synchronized fun forget(fp: String, keep: Long = -1) { if (fp.isEmpty() || fp.startsWith("old:")) return
        writableDatabase.execSQL("UPDATE files SET fp='old:'||fp WHERE fp=? AND id<>? AND status IN ('done','skipped','dup')", arrayOf<Any>(fp, keep)) }
    @Synchronized fun forgetIds(ids: Collection<Long>) { if (ids.isEmpty()) return
        q("id IN (${ids.joinToString(",")})").map { it.fp }.filter { it.isNotEmpty() && !it.startsWith("old:") }.distinct().forEach { forget(it) }
        hide(ids) }
    /** Files made by an earlier run of a video that has since been converted again (the older copy can go). */
    fun superseded(): List<Item> = q("status='done' AND fp LIKE 'old:%' AND out_uri!='' AND EXISTS (SELECT 1 FROM files f2 WHERE f2.status='done' AND f2.fp=substr(files.fp,5))", order = "ts ASC")

    // ---- quality measured after the file is done (by the CPU while the encoder chip works on the next file)
    data class Qa(val itemId: Long, val plan: String, val src: String, val out: String, val tmp: Boolean)
    @Synchronized fun putQa(q: Qa) { writableDatabase.insertWithOnConflict("qa", null, ContentValues().apply {
        put("item_id", q.itemId); put("plan", q.plan); put("src", q.src); put("out", q.out); put("tmp", if (q.tmp) 1 else 0); put("ts", System.currentTimeMillis()) }, SQLiteDatabase.CONFLICT_REPLACE) }
    fun qaRows(): List<Qa> = readableDatabase.rawQuery("SELECT item_id,plan,src,out,tmp FROM qa ORDER BY ts ASC", null).use { c ->
        buildList { while (c.moveToNext()) add(Qa(c.getLong(0), c.getString(1) ?: "", c.getString(2) ?: "", c.getString(3) ?: "", c.getInt(4) == 1)) } }
    /** How far a file's checking has come (its place in the line stays). */
    @Synchronized fun setQaPlan(itemId: Long, plan: String) { writableDatabase.update("qa", ContentValues().apply { put("plan", plan) }, "item_id=?", arrayOf("$itemId")) }
    /** True while a file's quality (VMAF) is still to be measured; false when only pictures are left to check. */
    fun qaVmafLeft(): Boolean = qaRows().any { com.goonightza.meconverter.engine.Quality.QaState.dec(it.plan).vm.isEmpty() }
    /** Files whose quality is still to be measured, in the order they are taken (the Queue screen shows them). */
    fun qaItems(): List<Item> = q("id IN (SELECT item_id FROM qa)").let { l ->
        val order = readableDatabase.rawQuery("SELECT item_id FROM qa ORDER BY ts ASC", null).use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }
        l.sortedBy { order.indexOf(it.id) } }
    /** At app start: files marked "being measured" that are on no list any more (closed at a bad moment before 3.22). */
    @Synchronized fun unstickQa() = writableDatabase.execSQL("UPDATE files SET vmaf=-2 WHERE vmaf=-1 AND status='done' AND id NOT IN (SELECT item_id FROM qa)")
    fun qaCount(): Int = readableDatabase.rawQuery("SELECT COUNT(*) FROM qa", null).use { it.moveToFirst(); it.getInt(0) }
    @Synchronized fun deleteQa(itemId: Long) { writableDatabase.delete("qa", "item_id=?", arrayOf("$itemId")) }

    /** Takes the next waiting video and marks it running, in one step (two converters may ask at once). */
    @Synchronized fun claimNext(): Item? { val i = nextQueued() ?: return null; save(i.copy(status = "running")); return i.copy(status = "running") }

    // ---- unfinished work: one row per video being converted in pieces (see Convert)
    private fun jl(s: String?) = s.orEmpty().split(',').mapNotNull { it.toLongOrNull() }
    fun job(itemId: Long): Job? = readableDatabase.rawQuery("SELECT item_id,dir,plan,crf0,vmaf0,bounds,crfs,vmafs,done,pct,ts,mode,night,fp FROM jobs WHERE item_id=?", arrayOf("$itemId")).use { c ->
        if (!c.moveToFirst()) null else jobRow(c) }
    fun jobs(): List<Job> = readableDatabase.rawQuery("SELECT item_id,dir,plan,crf0,vmaf0,bounds,crfs,vmafs,done,pct,ts,mode,night,fp FROM jobs ORDER BY ts DESC", null).use { c ->
        buildList { while (c.moveToNext()) add(jobRow(c)) } }
    private fun jobRow(c: Cursor) = Job(c.getLong(0), c.getString(1) ?: "", c.getString(2) ?: "", c.getInt(3), c.getDouble(4), jl(c.getString(5)),
        jl(c.getString(6)).map { it.toInt() }, c.getString(7).orEmpty().split(',').mapNotNull { it.toDoubleOrNull() }, jl(c.getString(8)).map { it.toInt() }.toSet(),
        c.getFloat(9), c.getLong(10), c.getString(11) ?: "", c.getInt(12), c.getString(13) ?: "")
    @Synchronized fun saveJob(j: Job) {
        writableDatabase.insertWithOnConflict("jobs", null, ContentValues().apply {
            put("item_id", j.itemId); put("dir", j.dir); put("plan", j.plan); put("crf0", j.crf0); put("vmaf0", j.vmaf0); put("bounds", j.bounds.joinToString(","))
            put("crfs", j.crfs.joinToString(",")); put("vmafs", j.vmafs.joinToString(",")); put("done", j.done.sorted().joinToString(",")); put("pct", j.pct)
            put("ts", j.ts); put("mode", j.mode); put("night", j.night); put("fp", j.fp) }, SQLiteDatabase.CONFLICT_REPLACE)
    }
    @Synchronized fun deleteJob(itemId: Long) { writableDatabase.delete("jobs", "item_id=?", arrayOf("$itemId")) }
    /** Converted files whose original waits to go to the trash (orig_trashed = 2). */
    fun trashPending(): List<Item> = q("status='done' AND orig_trashed=2", order = "ts ASC")
    fun trashed(): List<Item> = q("status='done' AND orig_trashed=1", order = "ts DESC")
    /** Converted files whose original waits to be deleted for good and replaced by the new file (orig_trashed = 3; done = 4). */
    fun replacePending(): List<Item> = q("status='done' AND orig_trashed=3", order = "ts ASC")

    private fun row(c: Cursor) = Item(
        c.getLong(0), c.getLong(1), c.getString(2) ?: "", c.getString(3) ?: "", c.getString(4) ?: "", c.getString(5) ?: "",
        c.getLong(6), c.getLong(7), c.getLong(8), c.getString(9) ?: "", c.getString(10) ?: "", c.getString(11) ?: "", c.getString(12) ?: "", c.getString(13) ?: "",
        c.getString(14) ?: "", c.getLong(15), c.getString(16) ?: "", c.getInt(17), c.getDouble(18), c.getString(19) ?: "", c.getInt(20), c.getInt(21),
        c.getInt(22), c.getInt(23), c.getString(24) ?: "", c.getLong(25), c.getInt(26), c.getInt(27), c.getLong(28), c.getLong(29))
    private const val COLS = "id,media_id,uri,path,name,rel_path,size,dur_ms,date_taken,fp,status,reason,mode,over,out_uri,out_size,out_fp,crf,vmaf,out_codec,out_w,out_h,src_w,src_h,src_codec,est_save,night_done,orig_trashed,ts,prio"

    private fun cv(i: Item) = ContentValues().apply {
        put("media_id", i.mediaId); put("uri", i.uri); put("path", i.path); put("name", i.name); put("rel_path", i.relPath)
        put("size", i.size); put("dur_ms", i.durMs); put("date_taken", i.dateTaken); put("fp", i.fp); put("status", i.status); put("reason", i.reason)
        put("mode", i.mode); put("over", i.over); put("out_uri", i.outUri); put("out_size", i.outSize); put("out_fp", i.outFp); put("crf", i.crf); put("vmaf", i.vmaf)
        put("out_codec", i.outCodec); put("out_w", i.outW); put("out_h", i.outH); put("src_w", i.srcW); put("src_h", i.srcH); put("src_codec", i.srcCodec)
        put("est_save", i.estSave); put("night_done", i.nightDone); put("orig_trashed", i.origTrashed); put("ts", i.ts); put("prio", i.prio)
        if (i.status == "queued") put("hidden", 0)   // a video queued again shows in History again when done
    }
    private fun q(where: String, args: Array<String> = emptyArray(), order: String = "id DESC", limit: String? = null): List<Item> =
        readableDatabase.query("files", COLS.split(',').toTypedArray(), where, args, null, null, order, limit).use { c -> buildList { while (c.moveToNext()) add(row(c)) } }

    @Synchronized fun save(i: Item): Long = if (i.id == 0L) writableDatabase.insert("files", null, cv(i)) else { writableDatabase.update("files", cv(i), "id=?", arrayOf("${i.id}")); i.id }
    fun get(id: Long): Item? = q("id=?", arrayOf("$id")).firstOrNull()
    fun byMedia(mediaId: Long): Item? = if (mediaId <= 0) null else q("media_id=?", arrayOf("$mediaId"), "id DESC", "1").firstOrNull()
    fun byUri(uri: String): Item? = q("uri=?", arrayOf(uri), "id DESC", "1").firstOrNull()
    /** A finished (or deliberately skipped) entry for this content, wherever the file now lives. */
    fun doneFor(fp: String): Item? = if (fp.isEmpty()) null else q("fp=? AND status IN ('done','skipped')", arrayOf(fp), "id DESC", "1").firstOrNull()
    /** True if this content is one of the app's own outputs. */
    fun isOutput(fp: String): Boolean = fp.isNotEmpty() && q("out_fp=?", arrayOf(fp), "id DESC", "1").isNotEmpty()
    fun outputUris(): Set<String> = q("out_uri != ''").map { it.outUri }.toSet()
    /** Goes next: ahead of every other waiting file. */
    @Synchronized fun first(id: Long) { val top = queued().filter { it.id != id }.maxOfOrNull { it.prio } ?: 0L
        writableDatabase.execSQL("UPDATE files SET prio=? WHERE id=?", arrayOf<Any>(top.coerceAtMost(Long.MAX_VALUE - 10) + 1, id)) }
    fun nextQueued(): Item? = q("status='queued'", order = "prio DESC, id ASC", limit = "1").firstOrNull()
    fun queued(): List<Item> = q("status IN ('queued','running')", order = "prio DESC, id ASC")
    fun recent(n: Int = 30): List<Item> = q("status IN ('done','skipped','failed','dup') AND hidden=0", order = "ts DESC", limit = "$n")
    fun done(): List<Item> = q("status='done'", order = "ts DESC")
    // an older copy deleted after the video was converted again no longer counts (the new entry does)
    private const val GONE = "NOT (fp LIKE 'old:%' AND out_uri='')"
    fun count(status: String): Int = readableDatabase.rawQuery("SELECT COUNT(*) FROM files WHERE status=? AND $GONE", arrayOf(status)).use { it.moveToFirst(); it.getInt(0) }
    fun savedBytes(): Long = readableDatabase.rawQuery("SELECT SUM(size-out_size) FROM files WHERE status='done' AND $GONE", null).use { it.moveToFirst(); it.getLong(0) }
    /** Running entries left by a killed run go back into the queue. */
    @Synchronized fun requeueRunning() { writableDatabase.execSQL("UPDATE files SET status='queued' WHERE status='running'") }
    /** Removes waiting entries; entries with unfinished work are kept unless dropWork. */
    @Synchronized fun clearQueue(dropWork: Boolean) {
        if (dropWork) writableDatabase.execSQL("DELETE FROM files WHERE status='queued'")
        else writableDatabase.execSQL("DELETE FROM files WHERE status='queued' AND id NOT IN (SELECT item_id FROM jobs)")
    }
    @Synchronized fun delete(id: Long) { writableDatabase.delete("files", "id=?", arrayOf("$id")) }

    @Volatile private var learnedCache: List<Pair<DoubleArray, Int>>? = null
    @Synchronized fun learn(f: DoubleArray, crf: Int, vmaf: Double) {
        learnedCache = null
        writableDatabase.insert("learn", null, ContentValues().apply { put("f", f.joinToString(",")); put("crf", crf); put("vmaf", vmaf); put("ts", System.currentTimeMillis()) })
    }
    fun learned(): List<Pair<DoubleArray, Int>> = learnedCache ?: readLearned().also { learnedCache = it }
    private fun readLearned(): List<Pair<DoubleArray, Int>> = readableDatabase.rawQuery("SELECT f,crf FROM learn ORDER BY id DESC LIMIT 400", null).use { c ->
        buildList { while (c.moveToNext()) { val f = c.getString(0).split(',').mapNotNull { it.toDoubleOrNull() }.toDoubleArray(); add(f to c.getInt(1)) } } }

    fun seen(mediaId: Long, size: Long): String? = readableDatabase.rawQuery("SELECT fp FROM seen WHERE media_id=? AND size=?", arrayOf("$mediaId", "$size")).use { if (it.moveToFirst()) it.getString(0) else null }
    @Synchronized fun putSeen(mediaId: Long, size: Long, fp: String) {
        writableDatabase.insertWithOnConflict("seen", null, ContentValues().apply { put("media_id", mediaId); put("size", size); put("fp", fp) }, SQLiteDatabase.CONFLICT_REPLACE)
    }
}

private fun appCtxOrNull(): Context = appCtx

/**
 * A video being converted in pieces. bounds: piece edges in microseconds (n pieces = n edges, the last piece runs to
 * the end); crfs/vmafs: per piece, -1 / 0 until tested; done: finished pieces.
 */
data class Job(val itemId: Long, val dir: String, val plan: String, val crf0: Int, val vmaf0: Double, val bounds: List<Long>, val crfs: List<Int>,
               val vmafs: List<Double>, val done: Set<Int>, val pct: Float, val ts: Long, val mode: String, val night: Int, val fp: String)
