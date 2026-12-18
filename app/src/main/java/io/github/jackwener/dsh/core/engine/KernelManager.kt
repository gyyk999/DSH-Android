package io.github.jackwener.dsh.core.engine

import android.content.Context
import android.os.Build
import android.system.Os
import android.util.Log
import io.github.jackwener.dsh.BuildConfig
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Properties
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/** One installed engine ("kernel") slot. The bundled slot always exists as the fallback. */
data class KernelSlot(
    val id: String,
    val version: String,
    val sha256: String,
    val bundled: Boolean,
    val installed: Boolean,
    val installedAt: Long,
    val minAppVersionCode: Int,
    val abi: String,
    val sizeBytes: Long,
) {
    val compatible: Boolean
        get() = bundled || (minAppVersionCode <= BuildConfig.VERSION_CODE &&
            (abi.isBlank() || abi in Build.SUPPORTED_ABIS.toList()))
}

/** A downloadable engine release on GitHub (tag `engine-<version>`). */
data class KernelRelease(
    val version: String,
    val tag: String,
    val zipUrl: String,
    val shaUrl: String,
    val manifestUrl: String,
    val sizeBytes: Long,
    val publishedAt: String,
)

/**
 * Kernel (engine) slots, borrowed from the Tauri desktop shell's design:
 * prebuilt engine packages published to GitHub Releases, one slot directory per
 * version, an active-pointer file, SHA-256 fail-closed downloads, a compat gate,
 * and rollback by pointing back at the previous slot.
 *
 * Layout under filesDir:
 *   engine-slots/<slotId>/   unpacked engine + slot.meta
 *   engine-active            active slot id (absent = bundled)
 *   engine-pending           "trialId\npreviousId" while a switch is unconfirmed
 *   engine-trial-started     trial slot id once the engine process picked it up
 *   kernel-backups/          latest pre-switch backup of dsh-home (zip)
 *
 * A switch is confirmed only when the new engine reaches Ready
 * ([confirmSwitch], called by EngineManager). If the engine process starts a
 * trial and the next install still sees it unconfirmed, the trial is rolled
 * back automatically — a kernel that cannot boot cannot brick the app.
 */
object KernelManager {
    private const val TAG = "KernelManager"
    private const val REPO = "gyyk999/DSH-Android"

    private fun slotsRoot(context: Context) = File(context.filesDir, "engine-slots").apply { mkdirs() }
    private fun activeFile(context: Context) = File(context.filesDir, "engine-active")
    private fun pendingFile(context: Context) = File(context.filesDir, "engine-pending")
    private fun trialFile(context: Context) = File(context.filesDir, "engine-trial-started")
    private fun bootedFile(context: Context) = File(context.filesDir, "engine-booted")
    private fun bundledSeenFile(context: Context) = File(context.filesDir, "engine-bundled-seen")

    // ---- bundled slot -------------------------------------------------------

    private fun bundledSha(context: Context): String =
        runCatching { context.assets.open("engine.sha256").bufferedReader().readText().trim().split(Regex("\\s+")).first() }
            .getOrDefault("unknown")

    private fun bundledVersion(context: Context): String =
        runCatching { context.assets.open("engine-version.txt").bufferedReader().readText().trim() }
            .getOrDefault("bundled")

    fun bundledSlot(context: Context): KernelSlot {
        val sha = bundledSha(context)
        val id = "bundled-" + sha.take(16)
        val dir = File(slotsRoot(context), id)
        return KernelSlot(id, bundledVersion(context), sha, bundled = true,
            installed = File(dir, ".installed").exists(), installedAt = 0L,
            minAppVersionCode = 0, abi = "", sizeBytes = if (dir.exists()) dir.walkTopDown().sumOf { it.length() } else 0L)
    }

    /** A slot is only trusted when its marker, entry point and version all agree. */
    private fun slotIntact(dir: File, version: String): Boolean =
        File(dir, ".installed").exists() &&
            File(dir, "node_modules/@dsh-android/bundle-android/main.mjs").exists() &&
            runCatching { File(dir, "engine-version.txt").readText().trim() }.getOrNull() == version

    private fun ensureBundled(context: Context): File {
        val slot = bundledSlot(context)
        val dir = File(slotsRoot(context), slot.id)
        // Self-heal: a half-unpacked or corrupted bundled slot is re-unpacked
        // instead of failing every boot with the same dead engine.
        if (slotIntact(dir, slot.version) &&
            runCatching { File(dir, ".installed").readText().trim() }.getOrNull()?.let { it == slot.sha256 || it == slot.sha256.take(16) } == true) return dir
        Log.w(TAG, "bundled kernel slot missing/corrupt; re-unpacking ${slot.version}")
        // Migrate the pre-slot layout (files/engine/<sha16>) instead of re-unpacking ~40MB.
        val legacy = File(context.filesDir, "engine/" + slot.sha256.take(16))
        dir.deleteRecursively()
        if (File(legacy, ".installed").exists() && legacy.renameTo(dir)) {
            Log.i(TAG, "migrated legacy engine dir to slot ${slot.id}")
        } else {
            dir.mkdirs()
            unzip(context.assets.open("engine.zip").buffered(), dir)
            File(dir, ".installed").writeText(slot.sha256)
        }
        writeMeta(dir, slot)
        return dir
    }

    // ---- slots --------------------------------------------------------------

    private fun writeMeta(dir: File, slot: KernelSlot) {
        val p = Properties()
        p.setProperty("id", slot.id); p.setProperty("version", slot.version)
        p.setProperty("sha256", slot.sha256); p.setProperty("bundled", slot.bundled.toString())
        p.setProperty("installedAt", slot.installedAt.toString())
        p.setProperty("minAppVersionCode", slot.minAppVersionCode.toString())
        p.setProperty("abi", slot.abi)
        File(dir, "slot.meta").outputStream().use { p.store(it, "dsh kernel slot") }
    }

    private fun readMeta(context: Context, dir: File): KernelSlot? {
        val f = File(dir, "slot.meta")
        if (!f.exists()) return null
        val p = Properties().apply { runCatching { f.inputStream().use { load(it) } } }
        val id = p.getProperty("id") ?: return null
        return KernelSlot(
            id = id,
            version = p.getProperty("version") ?: id,
            sha256 = p.getProperty("sha256") ?: "",
            // Only the CURRENT apk's bundled slot is "bundled". A previous
            // apk's bundled slot left on disk is a normal old kernel:
            // switchable and deletable like any downloaded one. Treating it
            // as bundled made install() boot the new engine no matter what
            // the active pointer said, so switching/rollback to it was fake.
            bundled = id == bundledSlot(context).id,
            installed = File(dir, ".installed").exists(),
            installedAt = p.getProperty("installedAt")?.toLongOrNull() ?: 0L,
            minAppVersionCode = p.getProperty("minAppVersionCode")?.toIntOrNull() ?: 0,
            abi = p.getProperty("abi") ?: "",
            sizeBytes = dir.walkTopDown().sumOf { it.length() },
        )
    }

    /**
     * The version as users see it: "0.3.0-rc.3", never the build-hash suffix
     * ("0.3.0-rc.3-acb0bbc580a"). The hash only distinguishes engine builds
     * internally (slot ids, release tags); two builds of one version are
     * ONE kernel in the UI and in the slot list.
     */
    fun displayVersion(version: String): String =
        version.replace(Regex("-[a-z][0-9a-f]{8,}$"), "")

    /** One slot per display version: active wins, then bundled, then newest. */
    private fun dedupe(context: Context, slots: List<KernelSlot>): List<KernelSlot> {
        val active = activeSlotId(context)
        return slots.groupBy { displayVersion(it.version) }.values.map { group ->
            group.firstOrNull { it.id == active }
                ?: group.firstOrNull { it.bundled }
                ?: group.maxByOrNull { it.installedAt }!!
        }
    }

    /** Bundled first, then downloaded newest-first; one row per version. */
    fun listSlots(context: Context): List<KernelSlot> {
        val bundled = bundledSlot(context)
        val downloaded = slotsRoot(context).listFiles()
            ?.filter { it.isDirectory && it.name != bundled.id && !it.name.startsWith(".") }
            ?.mapNotNull { readMeta(context, it) }
            ?.sortedByDescending { it.installedAt } ?: emptyList()
        return dedupe(context, listOf(bundled) + downloaded)
    }

    /** Every slot on disk, duplicates included (for cleanup only). */
    private fun allSlots(context: Context): List<KernelSlot> {
        val bundled = bundledSlot(context)
        val rest = slotsRoot(context).listFiles()
            ?.filter { it.isDirectory && it.name != bundled.id && !it.name.startsWith(".") }
            ?.mapNotNull { readMeta(context, it) } ?: emptyList()
        return listOf(bundled) + rest
    }

    fun activeSlotId(context: Context): String =
        runCatching { activeFile(context).readText().trim() }.getOrNull()
            ?.takeIf { it.isNotEmpty() } ?: bundledSlot(context).id

    fun activeSlot(context: Context): KernelSlot =
        listSlots(context).firstOrNull { it.id == activeSlotId(context) } ?: bundledSlot(context)

    fun deleteSlot(context: Context, slotId: String) {
        require(slotId != activeSlotId(context)) { "cannot delete the active kernel" }
        val slot = listSlots(context).firstOrNull { it.id == slotId } ?: return
        require(!slot.bundled) { "cannot delete the bundled kernel" }
        File(slotsRoot(context), slotId).deleteRecursively()
    }

    /**
     * Downloaded slots are never auto-deleted — the user switches/deletes
     * them by hand. Two cleanups only: the legacy pre-slot engine dir, and
     * duplicate slots of the SAME version differing only by build hash
     * (keeps the active/bundled/newest one; a deleted bundled slot simply
     * re-unpacks from the APK when next selected). Trial/rollback slots of
     * a pending switch are never touched.
     */
    private fun prune(context: Context) {
        File(context.filesDir, "engine").deleteRecursively()
        val all = allSlots(context)
        val keep = dedupe(context, all).map { it.id }.toSet()
        val pending = runCatching { pendingFile(context).readLines() }.getOrNull()
            ?.map { it.trim() }?.toSet() ?: emptySet()
        // Never delete the active slot or the slot the running engine booted
        // from: confirmSwitch prunes from :main while the engine runs, and
        // deleting its directory breaks lazy module loads mid-session.
        val booted = runCatching { bootedFile(context).readText().trim() }.getOrNull()
        val protect = pending + activeSlotId(context) + listOfNotNull(booted)
        all.filter { it.id !in keep && it.id !in protect }.forEach {
            Log.i(TAG, "merging duplicate kernel slot ${it.id} (${displayVersion(it.version)})")
            File(slotsRoot(context), it.id).deleteRecursively()
        }
    }

    // ---- install / switch ---------------------------------------------------

    /**
     * The engine directory the :engine process should boot. Resolves an
     * unconfirmed trial: first boot of the trial proceeds, a second install
     * with the trial still unconfirmed means it never reached Ready -> roll back.
     */

    /**
     * Bundled-kernel downgrade rescue, once per bundled build: if this APK
     * bundles an OLDER kernel than the active slot (the 0.3.0-rc.3 engine
     * segfaulted at boot on device, so the branch re-bundled 0.2.1-rc.5),
     * the active pointer still names the old bundled slot and every boot
     * would crash again. Back up dsh-home first (data a newer kernel wrote
     * may not read back), then point at the bundled kernel. Recorded in
     * engine-bundled-seen so a later manual switch to the newer kernel
     * sticks. Upgrades and same-version rebuilds never touch the pointer.
     */
    private fun rescueBundledDowngrade(context: Context) {
        val bundled = bundledSlot(context)
        val seen = runCatching { bundledSeenFile(context).readText().trim() }.getOrNull()
        if (seen == bundled.id) return
        val activeId = runCatching { activeFile(context).readText().trim() }.getOrNull()
        if (!activeId.isNullOrEmpty() && activeId != bundled.id) {
            val active = allSlots(context).firstOrNull { it.id == activeId }
            if (active != null &&
                compareVersions(displayVersion(active.version), displayVersion(bundled.version)) > 0) {
                Log.w(TAG, "bundled kernel downgrade ${active.version} -> ${bundled.version}; backing up data and resetting active pointer")
                runCatching { backupData(context) }
                    .onFailure { Log.w(TAG, "pre-downgrade backup failed", it) }
                activeFile(context).delete(); pendingFile(context).delete(); trialFile(context).delete()
            }
        }
        runCatching { bundledSeenFile(context).writeText(bundled.id) }
    }

    fun install(context: Context): File {
        rescueBundledDowngrade(context)
        val pending = runCatching { pendingFile(context).readLines() }.getOrNull()
        if (pending != null && pending.size >= 2) {
            val (trial, previous) = pending[0].trim() to pending[1].trim()
            val started = runCatching { trialFile(context).readText().trim() }.getOrNull()
            if (started == trial) {
                Log.w(TAG, "kernel trial $trial never confirmed; rolling back to $previous")
                activeFile(context).writeText(previous)
                pendingFile(context).delete(); trialFile(context).delete()
            } else {
                trialFile(context).writeText(trial)
            }
        }
        val active = activeSlot(context)
        val dir = if (active.bundled) ensureBundled(context) else File(slotsRoot(context), active.id)
        if (!active.bundled && (!slotIntact(dir, active.version) || !active.compatible)) {
            Log.w(TAG, "active kernel ${active.id} missing/corrupt; falling back to bundled")
            activeFile(context).delete(); pendingFile(context).delete(); trialFile(context).delete()
            val bundled = ensureBundled(context)
            bootedFile(context).writeText(bundledSlot(context).id)
            linkTools(context); prune(context)
            return bundled
        }
        bootedFile(context).writeText(active.id)
        linkTools(context)
        prune(context)
        return dir
    }

    /** Back up user data, then point at [slotId] as an unconfirmed trial. Caller restarts the engine. */
    fun beginSwitch(context: Context, slotId: String, backup: Boolean = true) {
        val slot = listSlots(context).firstOrNull { it.id == slotId }
            ?: throw IllegalArgumentException("unknown kernel slot $slotId")
        require(slot.compatible) {
            "kernel ${slot.version} needs app versionCode >= ${slot.minAppVersionCode} / abi ${slot.abi}; this app is ${BuildConfig.VERSION_CODE} / ${Build.SUPPORTED_ABIS.joinToString()}"
        }
        require(slot.bundled || slot.installed) { "kernel ${slot.version} is not installed" }
        if (backup) backupData(context)
        val previous = activeSlotId(context)
        pendingFile(context).writeText("$slotId\n$previous\n")
        trialFile(context).delete()
        activeFile(context).writeText(slotId)
        Log.i(TAG, "kernel switch trial: $previous -> $slotId (${slot.version})")
    }

    /** The trial engine reached Ready: keep it — but only if the slot that
     *  actually booted is the trial slot (never confirm a fake switch). */
    fun confirmSwitch(context: Context) {
        val pending = runCatching { pendingFile(context).readLines() }.getOrNull()
        if (pending != null && pending.size >= 2) {
            val trial = pending[0].trim()
            val booted = runCatching { bootedFile(context).readText().trim() }.getOrNull()
            if (booted != trial) {
                Log.w(TAG, "kernel trial $trial did not boot (booted $booted); restoring ${pending[1].trim()}")
                activeFile(context).writeText(pending[1].trim())
            } else Log.i(TAG, "kernel switch confirmed: $trial")
        }
        pendingFile(context).delete(); trialFile(context).delete()
        prune(context)
    }

    /** Version order for display/up-to-date checks: >0 when [a] is newer than [b]. */
    fun compareVersions(a: String, b: String): Int {
        val (ka, kb) = versionKey(a) to versionKey(b)
        for (i in 0 until maxOf(ka.size, kb.size)) {
            val cmp = ka.getOrElse(i) { 0 }.compareTo(kb.getOrElse(i) { 0 })
            if (cmp != 0) return cmp
        }
        return 0
    }

    /** Point back at the pre-trial kernel (or bundled). Caller restarts the engine. */
    fun rollbackSwitch(context: Context): String {
        val previous = runCatching { pendingFile(context).readLines().getOrNull(1)?.trim() }.getOrNull()
            ?.takeIf { it.isNotEmpty() } ?: bundledSlot(context).id
        activeFile(context).writeText(previous)
        pendingFile(context).delete(); trialFile(context).delete()
        Log.w(TAG, "kernel switch rolled back to $previous")
        return previous
    }

    val hasPendingSwitch: (Context) -> Boolean = { pendingFile(it).exists() }

    /** Zip files/dsh-home into kernel-backups/, keeping only the latest backup. */
    fun backupData(context: Context): File? {
        val home = File(context.filesDir, "dsh-home")
        if (!home.exists()) return null
        val dir = File(context.filesDir, "kernel-backups").apply { mkdirs() }
        val tmp = File(dir, "backup-${System.currentTimeMillis()}.zip.tmp")
        val out = File(dir, tmp.name.removeSuffix(".tmp"))
        ZipOutputStream(tmp.outputStream().buffered()).use { zip ->
            home.walkTopDown().filter { it.isFile }.forEach { f ->
                zip.putNextEntry(ZipEntry(f.relativeTo(home).path))
                f.inputStream().use { it.copyTo(zip) }
                zip.closeEntry()
            }
        }
        check(tmp.renameTo(out)) { "could not store kernel backup" }
        dir.listFiles()?.filter { it != out }?.forEach { it.delete() }
        Log.i(TAG, "pre-switch data backup: ${out.name} (${out.length()} bytes)")
        return out
    }

    /** Numeric version parts for ordering (0.3.0-rc.3 > 0.2.1-rc.5; a release
     *  beats its rc's; the build-hash suffix is ignored). */
    private fun versionKey(version: String): List<Int> {
        val base = version.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        val rc = Regex("-rc\\.(\\d+)").find(version)?.groupValues?.get(1)?.toIntOrNull()
        return base + (rc ?: 999)
    }

    // ---- download -----------------------------------------------------------

    fun fetchReleases(): List<KernelRelease> {
        val json = httpGetText("https://api.github.com/repos/$REPO/releases?per_page=30")
        val releases = JSONArray(json)
        val out = mutableListOf<KernelRelease>()
        for (i in 0 until releases.length()) {
            val r = releases.getJSONObject(i)
            val tag = r.optString("tag_name")
            if (!tag.startsWith("engine-")) continue
            val version = tag.removePrefix("engine-")
            var zip = ""; var sha = ""; var manifest = ""; var size = 0L
            val assets = r.optJSONArray("assets") ?: continue
            for (j in 0 until assets.length()) {
                val a = assets.getJSONObject(j)
                val name = a.optString("name")
                val url = a.optString("browser_download_url")
                when {
                    name.endsWith(".zip") -> { zip = url; size = a.optLong("size") }
                    name.endsWith(".sha256") -> sha = url
                    name.endsWith(".manifest.json") -> manifest = url
                }
            }
            if (zip.isNotEmpty() && sha.isNotEmpty()) {
                out += KernelRelease(version, tag, zip, sha, manifest, size, r.optString("published_at"))
            }
        }
        // Newest version first, not newest published: an old kernel published
        // later (the 0.2.1 mainline) must not read as "latest".
        // One row per version: same-version builds differing only by hash
        // collapse to the newest published.
        return out.sortedWith { a, b ->
            val (ka, kb) = versionKey(a.version) to versionKey(b.version)
            var cmp = 0
            for (i in 0 until maxOf(ka.size, kb.size)) { cmp = (kb.getOrElse(i) { 0 }).compareTo(ka.getOrElse(i) { 0 }); if (cmp != 0) break }
            if (cmp != 0) cmp else b.publishedAt.compareTo(a.publishedAt)
        }.distinctBy { displayVersion(it.version) }
    }

    /**
     * Download + verify + unpack a release into a slot. SHA-256 mismatch,
     * incompatible manifest, or a bad archive discards everything (fail-closed,
     * like the Tauri shell). Does not activate the slot.
     */
    fun download(context: Context, release: KernelRelease, onProgress: (Long, Long) -> Unit = { _, _ -> }): KernelSlot {
        var minApp = 0; var abi = ""
        if (release.manifestUrl.isNotEmpty()) {
            val m = JSONObject(httpGetText(release.manifestUrl))
            minApp = m.optInt("minAppVersionCode", 0)
            abi = m.optString("abi", "")
            val manifestVersion = m.optString("version", release.version)
            require(manifestVersion == release.version) { "manifest version $manifestVersion != release ${release.version}" }
        }
        require(minApp <= BuildConfig.VERSION_CODE) {
            "kernel ${release.version} needs app versionCode >= $minApp; this app is ${BuildConfig.VERSION_CODE}, update the app first"
        }
        require(abi.isBlank() || abi in Build.SUPPORTED_ABIS.toList()) {
            "kernel ${release.version} is for abi $abi; this device is ${Build.SUPPORTED_ABIS.joinToString()}"
        }
        val expectedSha = httpGetText(release.shaUrl).trim().split(Regex("\\s+")).first().lowercase()
        require(expectedSha.matches(Regex("[0-9a-f]{64}"))) { "release has no valid SHA-256 digest; refusing to download" }

        val staging = File(slotsRoot(context), ".staging-${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            val zipFile = File(staging, "engine.zip")
            val digest = MessageDigest.getInstance("SHA-256")
            httpDownload(release.zipUrl, zipFile, digest, onProgress)
            val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
            require(actualSha == expectedSha) { "SHA-256 mismatch (expected $expectedSha, got $actualSha); download discarded" }

            val unpacked = File(staging, "unpacked").apply { mkdirs() }
            unzip(zipFile.inputStream().buffered(), unpacked)
            val entry = File(unpacked, "node_modules/@dsh-android/bundle-android/main.mjs")
            require(entry.exists()) { "engine package is missing its entry point; discarded" }
            val packedVersion = runCatching { File(unpacked, "engine-version.txt").readText().trim() }.getOrDefault("")
            require(packedVersion == release.version) { "engine package version '$packedVersion' != release '${release.version}'; discarded" }

            val slotId = "dl-" + release.version.replace(Regex("[^A-Za-z0-9._-]"), "-") + "-" + actualSha.take(8)
            val slot = KernelSlot(slotId, release.version, actualSha, bundled = false, installed = true,
                installedAt = System.currentTimeMillis(), minAppVersionCode = minApp, abi = abi,
                sizeBytes = unpacked.walkTopDown().sumOf { it.length() })
            File(unpacked, ".installed").writeText(actualSha)
            writeMeta(unpacked, slot)
            val dest = File(slotsRoot(context), slotId)
            if (dest.exists() && File(dest, ".installed").exists()) return readMeta(context, dest) ?: slot
            dest.deleteRecursively()
            check(unpacked.renameTo(dest)) { "could not move kernel slot into place" }
            prune(context)
            Log.i(TAG, "kernel downloaded: ${slot.version} -> $slotId")
            return slot
        } finally {
            staging.deleteRecursively()
        }
    }

    // ---- helpers ------------------------------------------------------------

    private fun unzip(input: java.io.InputStream, dir: File) {
        ZipInputStream(input).use { zip ->
            generateSequence { zip.nextEntry }.forEach { e ->
                val out = File(dir, e.name).canonicalFile
                require(out.path.startsWith(dir.canonicalPath + File.separator) || out.path == dir.canonicalPath) { "bad entry ${e.name}" }
                if (e.isDirectory) out.mkdirs() else {
                    out.parentFile?.mkdirs()
                    out.outputStream().use { zip.copyTo(it) }
                }
            }
        }
    }

    private fun connect(url: String): HttpURLConnection =
        (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000; readTimeout = 60_000
            setRequestProperty("User-Agent", "DSH-Android/${BuildConfig.VERSION_NAME}")
            setRequestProperty("Accept", "application/vnd.github+json")
            instanceFollowRedirects = true
        }

    private fun httpGetText(url: String): String {
        val c = connect(url)
        check(c.responseCode in 200..299) { "HTTP ${c.responseCode} for $url" }
        return c.inputStream.bufferedReader().use { it.readText() }
    }

    private fun httpDownload(url: String, dest: File, digest: MessageDigest, onProgress: (Long, Long) -> Unit) {
        val c = connect(url)
        check(c.responseCode in 200..299) { "HTTP ${c.responseCode} for $url" }
        val total = c.contentLengthLong
        var done = 0L
        c.inputStream.buffered().use { input ->
            dest.outputStream().buffered().use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    digest.update(buf, 0, n)
                    out.write(buf, 0, n)
                    done += n
                    onProgress(done, total)
                }
            }
        }
    }

    /** files/bin holds symlinks to executables shipped as lib*.so (the only exec-allowed location). */
    private fun linkTools(context: Context) {
        val bin = File(context.filesDir, "bin").apply { mkdirs() }
        val nativeDir = context.applicationInfo.nativeLibraryDir
        mapOf("rg" to "librg.so", "node" to "libdshnode.so").forEach { (name, lib) ->
            val link = File(bin, name)
            val target = File(nativeDir, lib)
            if (!target.exists()) return@forEach
            runCatching { if (Os.readlink(link.path) == target.path) return@forEach }
            link.delete()
            Os.symlink(target.path, link.path)
        }
    }
}
