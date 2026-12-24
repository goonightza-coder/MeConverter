package com.goonightza.meconverter.engine

import com.goonightza.meconverter.core.CrashLog
import com.goonightza.meconverter.core.Diag
import com.goonightza.meconverter.core.NativeStep
import com.goonightza.meconverter.core.appCtx
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.job
import kotlinx.coroutines.withContext
import java.io.File

/**
 * The FFmpeg program (SVT-AV1, Opus, dav1d, libvmaf), packed in the APK as libffmpeg.so and run as a child process.
 * A crash inside FFmpeg ends only that process, never the app.
 */
object Ff {
    val bin: File get() = File(appCtx.applicationInfo.nativeLibraryDir, "libffmpeg.so")
    class Res(val code: Int, val tail: String, val vmaf: Double?) { val ok get() = code == 0 }

    private var caps: Set<String>? = null
    /** Names of the filters and encoders this FFmpeg build has (asked once). */
    suspend fun has(name: String): Boolean {
        val c = caps ?: run {
            val s = HashSet<String>()
            for (what in listOf("-filters", "-encoders", "-decoders")) {
                val r = run(listOf("-hide_banner", what), "ff_list", keepLines = 2000)
                r.tail.lines().forEach { l -> val p = l.trim().split(Regex("\\s+")); if (p.size >= 2) s.add(p[1]) }
            }
            if (s.isNotEmpty()) caps = s; s
        }
        return name in c
    }
    fun available(): Boolean = bin.exists()

    /** Running FFmpeg processes (normally one). Pause freezes them in place; resume lets them carry on from the same frame. */
    private val live = java.util.Collections.synchronizedSet(HashSet<Process>())
    @Volatile var frozen = false; private set
    private fun pid(p: Process): Int? {
        try { return (Process::class.java.getMethod("pid").invoke(p) as Number).toInt() } catch (_: Throwable) {}
        try { var c: Class<*>? = p.javaClass; while (c != null) { try { val f = c.getDeclaredField("pid"); f.isAccessible = true; return f.getInt(p) } catch (_: NoSuchFieldException) { c = c.superclass } } } catch (_: Throwable) {}
        return Regex("pid=(\\d+)").find(p.toString())?.groupValues?.get(1)?.toIntOrNull()
    }
    private fun signal(sig: Int): Int { var n = 0; synchronized(live) { live.forEach { p -> pid(p)?.let { android.os.Process.sendSignal(it, sig); n++ } } }; return n }
    /** SIGSTOP: the process stops using the CPU but keeps everything it has done. */
    fun freeze() { frozen = true; val n = signal(19); Diag.count(if (n > 0) "pause.frozen" else "pause.nothing_to_freeze") }
    /** SIGCONT */
    fun thaw() { frozen = false; signal(18) }
    fun version(): String = try { appCtx.assets.open("ffmpeg-versions.txt").bufferedReader().readText().trim() } catch (_: Throwable) { "?" }

    /**
     * Runs ffmpeg. Progress comes from "-progress pipe:1" (out_time_us). Cancelling the coroutine kills the process.
     * stderr is read on its own thread so the process can never block on a full pipe.
     */
    suspend fun run(args: List<String>, step: String, durUs: Long = 0, keepLines: Int = 60, onProgress: (Float) -> Unit = {}): Res = withContext(Dispatchers.IO) {
        NativeStep.run(step) {
            val t0 = System.currentTimeMillis()
            val p = ProcessBuilder(listOf(bin.path) + args).start()
            live.add(p); if (frozen) pid(p)?.let { android.os.Process.sendSignal(it, 19) }
            // a frozen process must be woken before it can be stopped
            // stopped at once when the caller gives up (time limit, pause, stop): the reading below blocks a thread and
            // would otherwise wait for FFmpeg to finish on its own (2.7 on the OnePlus 10T: an 8 s limit took 15 s)
            val kill = kotlinx.coroutines.CoroutineScope(currentCoroutineContext().job + Dispatchers.Default).launch {
                try { kotlinx.coroutines.awaitCancellation() } finally { if (p.isAlive) { pid(p)?.let { id -> android.os.Process.sendSignal(id, 18) }; p.destroy() } } }
            val tail = ArrayDeque<String>(); var vmaf: Double? = null
            val err = Thread {
                try { p.errorStream.bufferedReader().forEachLine { l ->
                    if (l.contains("VMAF score")) vmaf = Regex("VMAF score[:=]\\s*([0-9.]+)").find(l)?.groupValues?.get(1)?.toDoubleOrNull()
                    synchronized(tail) { tail.addLast(l); while (tail.size > keepLines) tail.removeFirst() } } } catch (_: Throwable) {}
            }.apply { isDaemon = true; start() }
            try {
                p.inputStream.bufferedReader().forEachLine { l ->
                    if (durUs > 0 && l.startsWith("out_time_us=")) l.substringAfter('=').toLongOrNull()?.let { if (it > 0) onProgress((it.toFloat() / durUs).coerceIn(0f, 1f)) }
                    else if (keepLines > 200) synchronized(tail) { tail.addLast(l); while (tail.size > keepLines) tail.removeFirst() }
                }
                val code = p.waitFor(); err.join(2000)
                currentCoroutineContext().ensureActive()
                val text = synchronized(tail) { tail.joinToString("\n") }
                Diag.time("ff.$step", System.currentTimeMillis() - t0)
                if (code != 0) { Diag.count("ff.$step.fail"); CrashLog.note("ffmpeg $step exit $code", (args.filter { !it.startsWith("/") }.joinToString(" ").take(600) + "\n" + text.takeLast(3000))) }
                Res(code, text, vmaf)
            } catch (e: java.io.IOException) {
                // 3.33: given up in the middle of reading (a time limit, a stop): that is the reason, not a fault of the file
                currentCoroutineContext().ensureActive(); throw e
            } finally { kill.cancel(); live.remove(p); if (p.isAlive) { pid(p)?.let { android.os.Process.sendSignal(it, 18) }; p.destroy() } }
        }
    }
}
