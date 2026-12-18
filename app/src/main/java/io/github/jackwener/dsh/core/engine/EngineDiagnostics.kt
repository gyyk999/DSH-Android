package io.github.jackwener.dsh.core.engine

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Crash evidence for the `:engine` process (review §12):
 *  - `files/logs/engine.log` is Node's stderr for the current run; each start rotates the previous
 *    runs to `engine.log.1` … `engine.log.3` (oldest dropped), so the log of a crashed run survives.
 *  - On every `:main` start and after each unexpected engine exit, [collectExitInfo] reads
 *    ActivityManager#getHistoricalProcessExitReasons for `:engine` (Android 11+) and stores each new
 *    record as `exit-<time>.txt`; for REASON_CRASH_NATIVE the tombstone (protobuf, Android 12+) is
 *    saved raw as `tombstone-<time>.pb` (decode with `pbtombstone` / ndk-stack) and its readable
 *    strings (cause, abort message, frames) are appended to the text record. The last 3 are kept.
 * Doctor / About shows the latest record and the log tail.
 */
object EngineDiagnostics {
    private const val TAG = "EngineDiagnostics"
    private const val KEEP_LOGS = 3
    private const val KEEP_EXITS = 3

    fun logsDir(context: Context) = File(context.filesDir, "logs").apply { mkdirs() }
    fun currentLog(context: Context) = File(logsDir(context), "engine.log")

    /** Runs in `:engine` before Node starts: engine.log → .1 → .2 → .3. Returns the fresh log file. */
    fun rotateLogs(context: Context): File {
        val dir = logsDir(context)
        File(dir, "engine.log.$KEEP_LOGS").delete()
        for (i in KEEP_LOGS - 1 downTo 1) File(dir, "engine.log.$i").takeIf { it.exists() }?.renameTo(File(dir, "engine.log.${i + 1}"))
        currentLog(context).takeIf { it.exists() }?.renameTo(File(dir, "engine.log.1"))
        return currentLog(context)
    }

    /** Tail of the newest non-empty engine log (current run, else the previous one). */
    fun logTail(context: Context, chars: Int): String? = runCatching {
        listOf(currentLog(context), File(logsDir(context), "engine.log.1"))
            .firstOrNull { it.exists() && it.length() > 0 }?.readText()?.trim()?.takeLast(chars)?.takeIf { it.isNotBlank() }
    }.getOrNull()

    /** Called in `:engine` right before it kills itself after a normal Node exit. */
    fun markCleanExit(context: Context, pid: Int) {
        runCatching {
            val dir = logsDir(context)
            dir.listFiles { f -> f.name.startsWith(".clean-") }.orEmpty().sortedBy { it.lastModified() }.dropLast(8).forEach { it.delete() }
            File(dir, ".clean-$pid").writeText("")
        }
    }


    /**
     * Newest Node fatal-error report (--report-on-fatalerror, pinned to the
     * logs dir by EngineRuntimeEnv), reduced to the lines that name the
     * crash: event, JS message, top native frames. Null when none/recent
     * reports are pruned to the last [KEEP_EXITS].
     */
    fun fatalReportSummary(context: Context): String? = runCatching {
        val reports = logsDir(context).listFiles { f -> f.name.startsWith("report.") && f.name.endsWith(".json") }
            .orEmpty().sortedByDescending { it.lastModified() }
        reports.drop(KEEP_EXITS).forEach { it.delete() }
        val newest = reports.firstOrNull() ?: return null
        if (System.currentTimeMillis() - newest.lastModified() > 10 * 60_000) return null
        val text = newest.readText()
        fun field(name: String) = Regex("\"$name\"\\s*:\\s*\"([^\"]*)\"").find(text)?.groupValues?.get(1)
        val frames = Regex("\"nativeStack\"\\s*:\\s*\\[(.*?)\\]", RegexOption.DOT_MATCHES_ALL)
            .find(text)?.groupValues?.get(1)
            ?.let { Regex("\"([^\"]+)\"").findAll(it).map { m -> m.groupValues[1] }.take(8).toList() }
            .orEmpty()
        listOfNotNull(
            "fatal report ${newest.name}",
            field("event")?.let { "event: $it" },
            field("message")?.let { "message: $it" },
            frames.takeIf { it.isNotEmpty() }?.joinToString("\n", prefix = "nativeStack:\n"),
        ).joinToString("\n")
    }.getOrNull()

    /** Every [boot-stage] marker across kept logs, oldest first; the last one names where boot died. */
    fun bootStageLines(context: Context): List<String> = runCatching {
        listOf("engine.log.3", "engine.log.2", "engine.log.1", "engine.log")
            .map { File(logsDir(context), it) }.filter { it.exists() }
            .flatMap { f -> f.readLines().filter { it.contains("[boot-stage]") }.map { "${f.name}: $it" } }
    }.getOrDefault(emptyList())

    /**
     * Newest Node fatal-error report in full (round 3): --report-on-fatalerror
     * with --report-directory pinned to the logs dir (EngineService passes
     * [logsDir] to EngineRuntimeEnv.nodeArgv). environmentVariables is stripped
     * before export (it can carry provider keys under arbitrary env names);
     * everything else, nativeStack included, is verbatim. Null when no report
     * exists: a synchronous SIGSEGV runs no Node fatal-error handler, so its
     * absence is itself recorded by the caller, not silently omitted.
     */
    fun fatalReportFull(context: Context): Pair<String, String>? = runCatching {
        val newest = logsDir(context).listFiles { f -> f.name.startsWith("report.") && f.name.endsWith(".json") }
            .orEmpty().maxByOrNull { it.lastModified() } ?: return null
        val raw = newest.readText()
        val body = runCatching {
            val json = org.json.JSONObject(raw)
            json.remove("environmentVariables")
            json.toString(2)
        }.getOrDefault(raw)
        newest.name to body
    }.getOrNull()

    /**
     * Tombstone protobufs as base64, kept OUT of the redacted text: the
     * redactor's long-opaque-string rule would corrupt base64. Export appends
     * this section verbatim after redaction (tombstones carry no credentials).
     */
    fun tombstoneBase64Section(context: Context): String = buildString {
        val files = logsDir(context).listFiles { f -> f.name.startsWith("tombstone-") && f.name.endsWith(".pb") }
            .orEmpty().sortedByDescending { it.name }
        if (files.isEmpty()) {
            append("\n== tombstone .pb ==\n(none collected: REASON_SIGNALED carried no tombstone stream; see adb note above)\n")
        }
        files.forEach { f ->
            append("\n== ${f.name} base64 (protobuf; decode pbtombstone/ndk-stack) ==\n")
            append(android.util.Base64.encodeToString(f.readBytes(), android.util.Base64.NO_WRAP)).append("\n")
        }
    }

    /** Full crash evidence for export: exit records, fatal report, every kept engine log. Tombstone base64 is separate, see above. */
    fun fullCrashEvidence(context: Context): String = buildString {
        collectExitInfo(context)
        append("== boot-stage markers (last = where boot died) ==\n")
        append(bootStageLines(context).joinToString("\n").ifBlank { "(none)" }).append("\n\n")
        append("== engine exit records (full, incl. tombstone readable strings) ==\n")
        val exits = exitRecords(context)
        if (exits.isEmpty()) append("(none)\n")
        exits.forEach { append(runCatching { it.file.readText() }.getOrDefault("")).append("\n") }
        append("\n== tombstone / adb note ==\n")
        append("ApplicationExitInfo traceInputStream is collected for every :engine exit; a .pb appended at the end of the export is the system tombstone. ")
        append("REASON_SIGNALED often carries NO tombstone stream (system attaches it mainly to REASON_CRASH_NATIVE), and /data/tombstones is not readable by the app. ")
        append("With adb: adb shell dumpsys activity exit-info ${context.packageName} ; adb logcat -b crash -d ; adb bugreport (tombstones inside, needs device unlock).\n")
        append("\n== node fatal report (newest report.*.json, full; environmentVariables stripped) ==\n")
        val report = fatalReportFull(context)
        if (report == null) {
            append("(none in logs dir: --report-on-fatalerror + --report-directory=logs is pinned at argv, ")
            append("but a synchronous SIGSEGV runs no Node fatal-error handler, so no report is written for signal 11)\n")
        } else {
            append("file: ${report.first}\n").append(report.second).append("\n")
        }
        // One-tap full log: every kept run, newest first. The crashed run's
        // log rotates on the next start (rollback included), so the current
        // log alone can miss the crash. Each file capped at 1M chars with the
        // truncation stated, never silent.
        listOf("engine.log", "engine.log.1", "engine.log.2", "engine.log.3").forEach { name ->
            val f = File(logsDir(context), name)
            if (f.exists() && f.length() > 0) {
                val text = runCatching { f.readText() }.getOrDefault("(unreadable)")
                append("\n== $name (${f.length()} bytes${if (text.length > 1_000_000) ", last 1000000 chars" else ", full"}) ==\n")
                append(text.takeLast(1_000_000)).append("\n")
            }
        }
    }

    data class ExitRecord(val time: Long, val summary: String, val file: File)

    /** Newest saved exit records first. */
    fun exitRecords(context: Context): List<ExitRecord> =
        logsDir(context).listFiles { f -> f.name.startsWith("exit-") && f.name.endsWith(".txt") }.orEmpty()
            .sortedByDescending { it.name }
            .map { f -> ExitRecord(f.name.removePrefix("exit-").removeSuffix(".txt").toLongOrNull() ?: f.lastModified(), f.useLines { it.firstOrNull() } ?: "", f) }

    /** Imports `:engine` exit reasons recorded by the system since the last call. Safe to call from any thread. */
    @Synchronized fun collectExitInfo(context: Context) {
        if (Build.VERSION.SDK_INT < 30) return
        runCatching {
            val am = context.getSystemService(ActivityManager::class.java)
            val dir = logsDir(context)
            val marker = File(dir, ".exit-seen")
            val seen = marker.takeIf { it.exists() }?.readText()?.trim()?.toLongOrNull() ?: 0L
            val engine = context.packageName + ":engine"
            val fresh = am.getHistoricalProcessExitReasons(context.packageName, 0, 16)
                .filter { it.processName == engine && it.timestamp > seen }
                .sortedBy { it.timestamp }
            fresh.forEach { save(dir, it) }
            fresh.maxOfOrNull { it.timestamp }?.let { marker.writeText(it.toString()) }
            prune(dir)
        }.onFailure { Log.w(TAG, "exit info unavailable", it) }
    }

    @androidx.annotation.RequiresApi(30)
    private fun save(dir: File, info: ApplicationExitInfo) {
        val ts = info.timestamp
        val reason = reasonName(info.reason)
        // User/app-initiated exits (our own idle shutdown kills the process) are not crashes.
        if (info.reason == ApplicationExitInfo.REASON_EXIT_SELF && info.status == 0) return
        if (info.reason == ApplicationExitInfo.REASON_USER_REQUESTED) return
        // EngineService kills its own process after Node exits normally; it leaves this marker first.
        File(dir, ".clean-${info.pid}").let { if (it.exists()) { it.delete(); return } }
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(ts))
        val text = StringBuilder()
        text.append("$time  $reason").append(if (info.reason == ApplicationExitInfo.REASON_SIGNALED || info.reason == ApplicationExitInfo.REASON_CRASH_NATIVE) " (signal ${info.status})" else " (status ${info.status})")
        info.description?.let { text.append(" — ").append(it) }
        text.append('\n')
        text.append("pid=${info.pid} importance=${info.importance} pss=${info.pss}kB rss=${info.rss}kB\n")
        val trace = runCatching { info.traceInputStream?.use { it.readBytes() } }.getOrNull()
        if (trace == null || trace.isEmpty()) {
            // Round 3: say why there is no tombstone instead of leaving a blank.
            text.append(when (info.reason) {
                ApplicationExitInfo.REASON_SIGNALED ->
                    "trace: (empty — REASON_SIGNALED carried no tombstone stream; the app cannot read /data/tombstones. With adb: dumpsys activity exit-info, logcat -b crash, or bugreport)\n"
                ApplicationExitInfo.REASON_CRASH_NATIVE ->
                    "trace: (empty — CRASH_NATIVE without a readable tombstone stream)\n"
                else -> "trace: (empty)\n"
            })
        }
        if (trace != null && trace.isNotEmpty()) {
            // SIGNALED (signal 11) can carry the same protobuf tombstone as CRASH_NATIVE;
            // binary trace (non-text) is saved raw either way, never decoded as UTF-8.
            if (info.reason == ApplicationExitInfo.REASON_CRASH_NATIVE || trace.any { (it.toInt() and 0xff) !in 0x09..0x0d && (it.toInt() and 0xff) !in 0x20..0x7e }) {
                File(dir, "tombstone-$ts.pb").writeBytes(trace)
                text.append("\ntombstone-$ts.pb (protobuf; decode with pbtombstone or ndk-stack). Readable strings:\n")
                printableStrings(trace).forEach { text.append(it).append('\n') }
            } else {
                text.append('\n').append(String(trace, Charsets.UTF_8).take(64_000))
            }
        }
        File(dir, "exit-$ts.txt").writeText(text.toString())
        Log.w(TAG, "engine exit recorded: ${text.lineSequence().first()}")
    }

    private fun prune(dir: File) {
        listOf("exit-" to ".txt", "tombstone-" to ".pb").forEach { (prefix, suffix) ->
            dir.listFiles { f -> f.name.startsWith(prefix) && f.name.endsWith(suffix) }.orEmpty()
                .sortedByDescending { it.name }.drop(KEEP_EXITS).forEach { it.delete() }
        }
    }

    /** UTF-8 runs of printable characters (≥ 6), which in a tombstone carry cause, abort message and frame names. */
    internal fun printableStrings(bytes: ByteArray): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        fun flush() { if (cur.length >= 6) out += cur.toString(); cur.setLength(0) }
        for (b in bytes) {
            val c = b.toInt() and 0xff
            if (c in 0x20..0x7e) cur.append(c.toChar()) else flush()
        }
        flush()
        return out.distinct()
    }

    private fun reasonName(r: Int) = when (r) {
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_CRASH -> "CRASH (Java)"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
        ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
        ApplicationExitInfo.REASON_OTHER -> "OTHER"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
        ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
        ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
        else -> "reason $r"
    }
}
