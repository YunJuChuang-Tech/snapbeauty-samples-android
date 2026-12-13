package ai.snapbeauty.samples

import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Log
import com.download.library.DownloadImpl
import com.download.library.DownloadListenerAdapter
import com.download.library.Extra
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.Executors

data class StickerPackSpec(
    val id: String,
    val name: String,
    val category: String,
    val isGesture: Boolean,
    val archiveFormat: String?,
    val archiveUrl: String?,
    val archiveSha256: String?,
    val archiveBytes: Long,
)

data class HandBundleSpec(
    val id: String,
    val version: String,
    val bundleUrl: String,
    val bundleSha256: String,
    val bundleBytes: Long,
)

/**
 * App-layer on-demand archive downloader backed by Justson/Downloader.
 * Handles both remote sticker/gesture archives (.bundle / .zip) and the encrypted hand model bundle
 * (snapbeauty_hand.bundle), verifying SHA-256 before passing local paths directly to the SDK.
 */
object StickerAssetManager {
    private const val TAG = "StickerAssetManager"
    private const val HAND_TASK_KEY = "__hand_bundle__"
    private const val DEFAULT_MANIFEST_URL = "https://downloads.snapbeauty.cn/samples/stickers/v2/manifest.json"
    private const val MANIFEST_REFRESH_MIN_MS = 60_000L
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()

    private class PendingTask {
        var progress: Int = 0
        val progressListeners = mutableListOf<(Int) -> Unit>()
        val resultListeners = mutableListOf<(Result<File>) -> Unit>()
    }

    private val lock = Any()
    @Volatile private var cachedSpecs: List<StickerPackSpec>? = null
    @Volatile private var cachedManifestUrl: String = DEFAULT_MANIFEST_URL
    @Volatile private var cachedManifestSha256: String? = null
    @Volatile private var lastManifestFetchMs: Long = 0L
    @Volatile private var manifestFetching: Boolean = false
    @Volatile private var cachedHandSpecLoaded = false
    @Volatile private var cachedHandSpec: HandBundleSpec? = null
    private val inFlight = HashMap<String, PendingTask>()
    private val manifestListeners = mutableListOf<() -> Unit>()

    private fun isGestureJson(obj: JSONObject): Boolean {
        if (obj.optString("category") == "gesture") return true
        val triggers = obj.optJSONArray("triggers") ?: return false
        for (i in 0 until triggers.length()) {
            if (triggers.optString(i).startsWith("gesture_")) return true
        }
        return false
    }

    private fun manifestCacheFile(context: Context): File =
        File(File(context.applicationContext.cacheDir, "stickers-manifest-v1").apply { mkdirs() }, "manifest.json")

    private fun sha256Bytes(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun parseManifestSpecs(raw: String, app: Context): Pair<String, List<StickerPackSpec>>? {
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        if (root.optInt("schema", -1) != 1) return null
        val packs = root.optJSONArray("packs") ?: return null
        if (packs.length() == 0) return null
        val list = mutableListOf<StickerPackSpec>()
        val seen = HashSet<String>()
        for (i in 0 until packs.length()) {
            val p = packs.optJSONObject(i) ?: continue
            val id = p.optString("id")
            if (id.isNotBlank() && seen.add(id)) {
                val url = p.optString("archiveUrl").takeIf { it.isNotBlank() }
                val fmt = p.optString("archiveFormat").takeIf { it.isNotBlank() }
                val sha = p.optString("archiveSha256").takeIf { it.isNotBlank() }
                list.add(
                    StickerPackSpec(
                        id = id,
                        name = p.optString("name", id),
                        category = p.optString("category", "face"),
                        isGesture = isGestureJson(p),
                        archiveFormat = fmt,
                        archiveUrl = url,
                        archiveSha256 = sha,
                        archiveBytes = p.optLong("archiveBytes", 0L),
                    )
                )
            }
        }
        if (list.isEmpty()) return null
        app.assets.list("stickers")?.sorted()?.forEach { id ->
            if (!seen.contains(id)) runCatching {
                val cfgRaw = app.assets.open("stickers/$id/config.json").bufferedReader().use { it.readText() }
                val cfg = JSONObject(cfgRaw)
                seen.add(id)
                list.add(
                    StickerPackSpec(
                        id = id,
                        name = cfg.optString("name", id),
                        category = cfg.optString("category", "face"),
                        isGesture = isGestureJson(cfg),
                        archiveFormat = null,
                        archiveUrl = null,
                        archiveSha256 = null,
                        archiveBytes = 0L,
                    )
                )
            }
        }
        val remoteUrl = root.optString("manifestUrl").takeIf { it.startsWith("https://") } ?: DEFAULT_MANIFEST_URL
        return remoteUrl to list
    }

    fun addManifestListener(listener: () -> Unit) {
        synchronized(lock) {
            if (!manifestListeners.contains(listener)) manifestListeners.add(listener)
        }
    }

    fun removeManifestListener(listener: () -> Unit) {
        synchronized(lock) { manifestListeners.remove(listener) }
    }

    fun refreshManifest(context: Context, force: Boolean = false) {
        val app = context.applicationContext
        // Ensure bundled/cached manifest is loaded first so we know manifestUrl and current sha.
        specs(app)
        val now = System.currentTimeMillis()
        synchronized(lock) {
            if (manifestFetching) return
            if (!force && now - lastManifestFetchMs < MANIFEST_REFRESH_MIN_MS) return
            manifestFetching = true
            lastManifestFetchMs = now
        }
        val url = cachedManifestUrl
        ioExecutor.execute {
            try {
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 8_000
                    readTimeout = 8_000
                    useCaches = false
                    instanceFollowRedirects = true
                    setRequestProperty("Cache-Control", "no-cache")
                }
                try {
                    val code = conn.responseCode
                    if (code != 200) {
                        Log.w(TAG, "Remote sticker manifest HTTP $code from $url")
                        return@execute
                    }
                    val bytes = conn.inputStream.use { it.readBytes() }
                    if (bytes.isEmpty() || bytes.size > 512 * 1024) return@execute
                    val sha = sha256Bytes(bytes)
                    if (sha == cachedManifestSha256) return@execute
                    val raw = bytes.toString(Charsets.UTF_8)
                    val parsed = parseManifestSpecs(raw, app) ?: run {
                        Log.w(TAG, "Ignoring invalid remote sticker manifest from $url")
                        return@execute
                    }
                    val target = manifestCacheFile(app)
                    val tmp = File(target.parentFile, "${target.name}.tmp")
                    tmp.writeBytes(bytes)
                    if (target.exists()) target.delete()
                    if (!tmp.renameTo(target)) {
                        tmp.copyTo(target, overwrite = true)
                        tmp.delete()
                    }
                    val listeners = synchronized(lock) {
                        cachedManifestUrl = parsed.first
                        cachedSpecs = parsed.second
                        cachedManifestSha256 = sha
                        manifestListeners.toList()
                    }
                    Log.i(TAG, "Updated remote sticker manifest (${parsed.second.size} packs, sha=${sha.take(12)})")
                    mainHandler.post { listeners.forEach { it() } }
                } finally {
                    conn.disconnect()
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Failed to refresh remote sticker manifest from $url", t)
            } finally {
                synchronized(lock) { manifestFetching = false }
            }
        }
    }

    fun specs(context: Context): List<StickerPackSpec> {
        cachedSpecs?.let { return it }
        synchronized(lock) {
            cachedSpecs?.let { return it }
            val app = context.applicationContext
            // 1. Prefer previously fetched remote manifest cached on disk.
            runCatching {
                val cachedFile = manifestCacheFile(app)
                if (cachedFile.isFile && cachedFile.length() in 1L..(512L * 1024L)) {
                    val bytes = cachedFile.readBytes()
                    val parsed = parseManifestSpecs(bytes.toString(Charsets.UTF_8), app)
                    if (parsed != null) {
                        cachedManifestUrl = parsed.first
                        cachedManifestSha256 = sha256Bytes(bytes)
                        cachedSpecs = parsed.second
                        return parsed.second
                    }
                }
            }.onFailure { Log.w(TAG, "Failed to read cached sticker manifest", it) }

            // 2. Fall back to bundled assets/stickers/manifest.json.
            runCatching {
                val bytes = app.assets.open("stickers/manifest.json").use { it.readBytes() }
                val parsed = parseManifestSpecs(bytes.toString(Charsets.UTF_8), app)
                if (parsed != null) {
                    cachedManifestUrl = parsed.first
                    cachedManifestSha256 = sha256Bytes(bytes)
                    cachedSpecs = parsed.second
                    return parsed.second
                }
            }.onFailure { Log.w(TAG, "Failed to parse bundled stickers/manifest.json", it) }

            val list = mutableListOf<StickerPackSpec>()
            app.assets.list("stickers")?.sorted()?.forEach { id ->
                runCatching {
                    val raw = app.assets.open("stickers/$id/config.json").bufferedReader().use { it.readText() }
                    val cfg = JSONObject(raw)
                    list.add(
                        StickerPackSpec(
                            id = id,
                            name = cfg.optString("name", id),
                            category = cfg.optString("category", "face"),
                            isGesture = isGestureJson(cfg),
                            archiveFormat = null,
                            archiveUrl = null,
                            archiveSha256 = null,
                            archiveBytes = 0L,
                        )
                    )
                }
            }
            cachedSpecs = list
            return list
        }
    }

    fun spec(context: Context, packId: String): StickerPackSpec? =
        specs(context).firstOrNull { it.id == packId }

    fun handBundleSpec(context: Context): HandBundleSpec? {
        if (cachedHandSpecLoaded) return cachedHandSpec
        synchronized(lock) {
            if (cachedHandSpecLoaded) return cachedHandSpec
            val app = context.applicationContext
            cachedHandSpec = runCatching {
                val raw = app.assets.open("hand/manifest.json").bufferedReader().use { it.readText() }
                val j = JSONObject(raw)
                val url = j.optString("bundleUrl")
                val sha = j.optString("bundleSha256")
                val bytes = j.optLong("bundleBytes", 0L)
                if (url.isBlank()) null else HandBundleSpec(
                    id = j.optString("id", "snapbeauty_hand"),
                    version = j.optString("version", "1.0.0"),
                    bundleUrl = url,
                    bundleSha256 = sha,
                    bundleBytes = bytes,
                )
            }.getOrNull()
            cachedHandSpecLoaded = true
            return cachedHandSpec
        }
    }

    private fun cacheDir(context: Context): File =
        File(context.applicationContext.cacheDir, "stickers-dl-v1").apply { mkdirs() }

    private fun handCacheDir(context: Context): File =
        File(context.applicationContext.cacheDir, "hand-dl-v1").apply { mkdirs() }

    private fun targetFile(context: Context, spec: StickerPackSpec): File {
        val ext = if (spec.archiveFormat == "bundle") "bundle" else "zip"
        val rev = spec.archiveSha256?.take(12) ?: "v1"
        return File(cacheDir(context), "${spec.id}_$rev.$ext")
    }

    private fun handTargetFile(context: Context, spec: HandBundleSpec): File {
        val rev = spec.bundleSha256.take(12).ifBlank { "v1" }
        return File(handCacheDir(context), "${spec.id}_$rev.bundle")
    }

    fun cachedFile(context: Context, packId: String): File? {
        val spec = spec(context, packId) ?: return null
        if (spec.archiveUrl == null) return null
        val file = targetFile(context, spec)
        if (!file.isFile || file.length() <= 0L) return null
        if (spec.archiveBytes > 0L && file.length() != spec.archiveBytes) return null
        return file
    }

    fun cachedHandBundle(context: Context): File? {
        val spec = handBundleSpec(context) ?: return null
        val file = handTargetFile(context, spec)
        if (!file.isFile || file.length() <= 0L) return null
        if (spec.bundleBytes > 0L && file.length() != spec.bundleBytes) return null
        return file
    }

    fun isHandBundleReady(context: Context): Boolean {
        val spec = handBundleSpec(context) ?: return true
        return cachedHandBundle(context) != null
    }

    fun isDownloaded(context: Context, packId: String): Boolean {
        val spec = spec(context, packId) ?: return true
        val packReady = spec.archiveUrl == null || cachedFile(context, packId) != null
        return if (spec.isGesture) packReady && isHandBundleReady(context) else packReady
    }

    fun handBundleProgress(): Int? = synchronized(lock) { inFlight[HAND_TASK_KEY]?.progress }

    fun downloadProgress(context: Context, packId: String): Int? {
        val spec = spec(context, packId)
        synchronized(lock) {
            val packPct = inFlight[packId]?.progress
            val handPct = if (spec?.isGesture == true) inFlight[HAND_TASK_KEY]?.progress else null
            return when {
                packPct != null && handPct != null -> {
                    val hb = handBundleSpec(context)?.bundleBytes?.coerceAtLeast(1L) ?: 1L
                    val pb = spec?.archiveBytes?.coerceAtLeast(1L) ?: 1L
                    ((handPct * hb + packPct * pb) / (hb + pb)).toInt().coerceIn(0, 99)
                }
                packPct != null -> packPct
                handPct != null -> handPct
                else -> null
            }
        }
    }

    fun downloadHandBundle(
        context: Context,
        onProgress: (Int) -> Unit,
        onComplete: (Result<File>) -> Unit,
    ) {
        val app = context.applicationContext
        val spec = handBundleSpec(app)
        if (spec == null) {
            mainHandler.post { onComplete(Result.failure(IllegalStateException("Hand bundle manifest missing"))) }
            return
        }
        cachedHandBundle(app)?.let { existing ->
            mainHandler.post { onComplete(Result.success(existing)) }
            return
        }
        enqueueDownload(
            app = app,
            taskKey = HAND_TASK_KEY,
            prefix = "${spec.id}_",
            url = spec.bundleUrl,
            expectedBytes = spec.bundleBytes,
            expectedSha256 = spec.bundleSha256,
            finalFile = handTargetFile(app, spec),
            label = "hand bundle",
            onProgress = onProgress,
            onComplete = onComplete,
        )
    }

    fun download(
        context: Context,
        packId: String,
        onProgress: (Int) -> Unit,
        onComplete: (Result<File>) -> Unit,
    ) {
        val app = context.applicationContext
        val spec = spec(app, packId)
        if (spec == null) {
            mainHandler.post { onComplete(Result.failure(IllegalStateException("Unknown sticker $packId"))) }
            return
        }
        val needHand = spec.isGesture && !isHandBundleReady(app)
        val needPack = spec.archiveUrl != null && cachedFile(app, packId) == null
        if (!needHand && !needPack) {
            val f = cachedFile(app, packId) ?: cachedHandBundle(app) ?: File("")
            mainHandler.post { onComplete(Result.success(f)) }
            return
        }
        if (!needHand) {
            downloadPackOnly(app, spec, onProgress, onComplete)
            return
        }
        if (!needPack) {
            downloadHandBundle(app, onProgress) { res ->
                onComplete(res.map { cachedFile(app, packId) ?: it })
            }
            return
        }

        // Download hand model bundle and gesture sticker archive in parallel; activate only after both verify.
        val handWeight = handBundleSpec(app)?.bundleBytes?.coerceAtLeast(1L) ?: 1L
        val packWeight = spec.archiveBytes.coerceAtLeast(1L)
        val totalWeight = handWeight + packWeight
        var handPct = 0
        var packPct = 0
        var handDone: Result<File>? = null
        var packDone: Result<File>? = null
        var delivered = false

        fun reportCombined() {
            if (delivered) return
            val combined = ((handPct * handWeight + packPct * packWeight) / totalWeight).toInt().coerceIn(0, 99)
            onProgress(combined)
        }

        fun checkDone() {
            if (delivered) return
            val hr = handDone
            val pr = packDone
            if (hr != null && hr.isFailure) {
                delivered = true
                onComplete(Result.failure(hr.exceptionOrNull() ?: IllegalStateException("Hand bundle download failed")))
                return
            }
            if (pr != null && pr.isFailure) {
                delivered = true
                onComplete(Result.failure(pr.exceptionOrNull() ?: IllegalStateException("Sticker download failed")))
                return
            }
            if (hr != null && pr != null) {
                delivered = true
                onComplete(pr)
            }
        }

        downloadHandBundle(
            app,
            onProgress = { pct -> handPct = pct; reportCombined() },
            onComplete = { res -> if (res.isSuccess) handPct = 100; handDone = res; reportCombined(); checkDone() },
        )
        downloadPackOnly(
            app,
            spec,
            onProgress = { pct -> packPct = pct; reportCombined() },
            onComplete = { res -> if (res.isSuccess) packPct = 100; packDone = res; reportCombined(); checkDone() },
        )
    }

    private fun downloadPackOnly(
        app: Context,
        spec: StickerPackSpec,
        onProgress: (Int) -> Unit,
        onComplete: (Result<File>) -> Unit,
    ) {
        val url = spec.archiveUrl
        if (url.isNullOrBlank()) {
            mainHandler.post { onComplete(Result.failure(IllegalStateException("Sticker ${spec.id} has no remote URL"))) }
            return
        }
        cachedFile(app, spec.id)?.let { existing ->
            mainHandler.post { onComplete(Result.success(existing)) }
            return
        }
        enqueueDownload(
            app = app,
            taskKey = spec.id,
            prefix = "${spec.id}_",
            url = url,
            expectedBytes = spec.archiveBytes,
            expectedSha256 = spec.archiveSha256,
            finalFile = targetFile(app, spec),
            label = "${spec.id} (${spec.archiveFormat})",
            onProgress = onProgress,
            onComplete = onComplete,
        )
    }

    private fun enqueueDownload(
        app: Context,
        taskKey: String,
        prefix: String,
        url: String,
        expectedBytes: Long,
        expectedSha256: String?,
        finalFile: File,
        label: String,
        onProgress: (Int) -> Unit,
        onComplete: (Result<File>) -> Unit,
    ) {
        val shouldStart: Boolean
        val initialProgress: Int
        synchronized(lock) {
            val existing = inFlight[taskKey]
            if (existing != null) {
                existing.progressListeners.add(onProgress)
                existing.resultListeners.add(onComplete)
                shouldStart = false
                initialProgress = existing.progress
            } else {
                val task = PendingTask()
                task.progressListeners.add(onProgress)
                task.resultListeners.add(onComplete)
                inFlight[taskKey] = task
                shouldStart = true
                initialProgress = 0
            }
        }
        mainHandler.post { onProgress(initialProgress) }
        if (!shouldStart) return

        val partFile = File(finalFile.parentFile, "${finalFile.name}.part")
        if (partFile.exists()) partFile.delete()

        DownloadImpl.getInstance(app)
            .url(url)
            .target(partFile)
            .setUniquePath(false)
            .setForceDownload(true)
            .setEnableIndicator(false)
            .closeAutoOpen()
            .setOpenBreakPointDownload(false)
            .setQuickProgress(true)
            .setRetry(2)
            .enqueue(object : DownloadListenerAdapter() {
                override fun onProgress(url: String?, downloaded: Long, length: Long, usedTime: Long) {
                    val total = if (length > 0L) length else expectedBytes
                    val pct = if (total > 0L) ((downloaded * 100L) / total).toInt().coerceIn(0, 99) else 0
                    val listeners = synchronized(lock) {
                        val t = inFlight[taskKey] ?: return
                        if (pct <= t.progress) return
                        t.progress = pct
                        t.progressListeners.toList()
                    }
                    mainHandler.post { listeners.forEach { it(pct) } }
                }

                override fun onResult(throwable: Throwable?, path: Uri?, url: String?, extra: Extra?): Boolean {
                    ioExecutor.execute {
                        val result = finalizeDownload(label, prefix, expectedBytes, expectedSha256, partFile, path, finalFile, throwable)
                        val listeners = synchronized(lock) {
                            inFlight.remove(taskKey)?.resultListeners?.toList().orEmpty()
                        }
                        mainHandler.post { listeners.forEach { it(result) } }
                    }
                    return true
                }
            })
    }

    private fun finalizeDownload(
        label: String,
        prefix: String,
        expectedBytes: Long,
        expectedSha256: String?,
        partFile: File,
        uri: Uri?,
        finalFile: File,
        throwable: Throwable?,
    ): Result<File> {
        if (throwable != null) {
            partFile.delete()
            Log.w(TAG, "Download failed for $label", throwable)
            return Result.failure(throwable)
        }
        val downloaded = when {
            partFile.isFile && partFile.length() > 0L -> partFile
            uri?.path != null -> File(uri.path!!).takeIf { it.isFile && it.length() > 0L }
            else -> null
        }
        if (downloaded == null) {
            partFile.delete()
            return Result.failure(IllegalStateException("Downloaded file missing for $label"))
        }
        if (expectedBytes > 0L && downloaded.length() != expectedBytes) {
            downloaded.delete()
            return Result.failure(
                IllegalStateException("Size mismatch for $label: ${downloaded.length()} != $expectedBytes")
            )
        }
        if (!expectedSha256.isNullOrBlank()) {
            val actualSha = sha256(downloaded)
            if (!actualSha.equals(expectedSha256, ignoreCase = true)) {
                downloaded.delete()
                return Result.failure(
                    IllegalStateException("SHA-256 mismatch for $label: $actualSha")
                )
            }
        }
        finalFile.parentFile?.listFiles()?.forEach { old ->
            if (old.name.startsWith(prefix) && old != downloaded && old != finalFile) {
                old.delete()
            }
        }
        if (downloaded != finalFile) {
            if (finalFile.exists()) finalFile.delete()
            if (!downloaded.renameTo(finalFile)) {
                downloaded.copyTo(finalFile, overwrite = true)
                downloaded.delete()
            }
        }
        Log.i(TAG, "Downloaded & verified $label: ${finalFile.absolutePath}")
        return Result.success(finalFile)
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(16 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n <= 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
