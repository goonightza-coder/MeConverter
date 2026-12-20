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
    val status: String = "queued", val reason: String = "", val mode: String = "auto", val over: String = "",
    val outUri: String = "", val outSize: Long = 0, val outFp: String = "", val crf: Int = 0, val vmaf: Double = 0.0,
    val outCodec: String = "", val outW: Int = 0, val outH: Int = 0, val srcW: Int = 0, val srcH: Int = 0, val srcCodec: String = "",
    val estSave: Long = 0, val nightDone: Int = 0, val origTrashed: Int = 0, val ts: Long = 0, val prio: Long = 0,
)

/**
 * The app's memory, on the phone only (files table, learn table, seen table).
 * A video is recognised by its fingerprint (size + hash of its first and last 64 KB), not its name,
 * so moving or renaming a video never makes the app convert it twice.
 */
object Db : SQLiteOpenHelper(appCtxOrNull(), "mc.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""CREATE TABLE files(id INTEGER PRIMARY KEY AUTOINCREMENT, media_id INTEGER, uri TEXT, path TEXT, name TEXT, rel_path TEXT,
            size INTEGER, dur_ms INTEGER, date_taken INTEGER, fp TEXT, status TEXT, reason TEXT, mode TEXT, over TEXT,
            out_uri TEXT, out_size INTEGER, out_fp TEXT, crf INTEGER, vmaf REAL, out_codec TEXT, out_w INTEGER, out_h INTEGER,
            src_w INTEGER, src_h INTEGER, src_codec TEXT, est_save INTEGER, night_done INTEGER DEFAULT 0, orig_trashed INTEGER DEFAULT 0,
            ts INTEGER, prio INTEGER)""")
        db.execSQL("CREATE INDEX i_fp ON files(fp)"); db.execSQL("CREATE INDEX i_st ON files(status)"); db.execSQL("CREATE INDEX i_mid ON files(media_id)")
        db.execSQL("CREATE INDEX i_ofp ON files(out_fp)")
        db.execSQL("CREATE TABLE learn(id INTEGER PRIMARY KEY AUTOINCREMENT, f TEXT, crf INTEGER, vmaf REAL, ts INTEGER)")
        db.execSQL("CREATE TABLE seen(media_id INTEGER PRIMARY KEY, size INTEGER, fp TEXT)")
    }
    override fun onUpgrade(db: SQLiteDatabase, o: Int, n: Int) {}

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
    fun nextQueued(): Item? = q("status='queued'", order = "prio DESC, id ASC", limit = "1").firstOrNull()
    fun queued(): List<Item> = q("status IN ('queued','running')", order = "prio DESC, id ASC")
    fun recent(n: Int = 30): List<Item> = q("status IN ('done','skipped','failed','dup')", order = "ts DESC", limit = "$n")
    fun done(): List<Item> = q("status='done'", order = "ts DESC")
    /** Converted while night mode is on: the original is still there and the smallest pass has not run yet. */
    fun nightPending(): List<Item> = q("status='done' AND night_done=0 AND orig_trashed=0 AND mode!='small'", order = "size DESC")
    fun count(status: String): Int = readableDatabase.rawQuery("SELECT COUNT(*) FROM files WHERE status=?", arrayOf(status)).use { it.moveToFirst(); it.getInt(0) }
    fun savedBytes(): Long = readableDatabase.rawQuery("SELECT SUM(size-out_size) FROM files WHERE status='done'", null).use { it.moveToFirst(); it.getLong(0) }
    /** Running entries left by a killed run go back into the queue. */
    @Synchronized fun requeueRunning() { writableDatabase.execSQL("UPDATE files SET status='queued' WHERE status='running'") }
    @Synchronized fun clearQueue() { writableDatabase.execSQL("DELETE FROM files WHERE status='queued'") }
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
