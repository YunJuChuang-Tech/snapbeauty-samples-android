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

data class AvatarModelSpec(
    val id: String,
    val version: String,
    val bundleUrl: String,
    val bundleSha256: String,
    val bundleBytes: Long,
)

data class AvatarPackSpec(
    val id: String,
    val name: String,
    val mode: String, // "replace_bg" | "head_overlay"
    val archiveFormat: String?,
    val archiveUrl: String?,
    val archiveSha256: String?,
    val archiveBytes: Long,
)

/**
 * App-layer dynamic manifest & on-demand downloader for 3D Avatar assets and the encrypted
 * 52-dim Blendshape model bundle, backed by Justson/Downloader + SHA-256 verification.
 * Mirrors StickerAssetManager so avatars can be updated on COS without shipping a new APK.
 */
object AvatarAssetManager {
    private const val TAG = "AvatarAssetManager"
    private const val MODEL_TASK_KEY = "__avatar_blendshape_model__"
    private const val DEFAULT_MANIFEST_URL = "https://downloads.snapbeauty.cn/samples/avatar/v1/manifest.json"
    private const val MANIFEST_REFRESH_MIN_MS = 60_000L
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()

    private class PendingTask {
        var progress: Int = 0
        val progressListeners = mutableListOf<(Int) -> Unit>()
        val resultListeners = mutableListOf<(Result<File>) -> Unit>()
    }

    private val lock = Any()
    @Volatile private var cachedManifestUrl: String = DEFAULT_MANIFEST_URL
    @Volatile private var cachedManifestSha256: String? = null
    @Volatile private var cachedModelSpec: AvatarModelSpec? = null
    @Volatile private var cachedAvatars: List<AvatarPackSpec>? = null
    @Volatile private var lastManifestFetchMs: Long = 0L
    @Volatile private var manifestFetching: Boolean = false
    private val inFlight = HashMap<String, PendingTask>()
    private val activeDownloads = HashMap<String, Int>()
    private val manifestListeners = mutableListOf<() -> Unit>()

    private fun manifestCacheFile(context: Context): File =
        File(File(context.applicationContext.cacheDir, "avatar-manifest-v1").apply { mkdirs() }, "manifest.json")

    private fun sha256Bytes(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun sha256File(file: File): String {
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

    private data class ParsedManifest(
        val manifestUrl: String,
        val model: AvatarModelSpec?,
        val avatars: List<AvatarPackSpec>,
    )

    private fun parseManifest(raw: String): ParsedManifest? {
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        if (root.optInt("schema", -1) != 1) return null
        val manifestUrl = root.optString("manifestUrl").takeIf { it.startsWith("https://") } ?: DEFAULT_MANIFEST_URL
        val model = root.optJSONObject("model")?.let { m ->
            val url = m.optString("bundleUrl")
            val sha = m.optString("bundleSha256")
            if (url.isNotBlank() && sha.length == 64) {
                AvatarModelSpec(
                    id = m.optString("id", "snapbeauty_blendshape"),
                    version = m.optString("version", "1.0.0"),
                    bundleUrl = url,
                    bundleSha256 = sha,
                    bundleBytes = m.optLong("bundleBytes", 0L),
                )
            } else null
        }
        val arr = root.optJSONArray("avatars") ?: return null
        val list = mutableListOf<AvatarPackSpec>()
        val seen = HashSet<String>()
        for (i in 0 until arr.length()) {
            val a = arr.optJSONObject(i) ?: continue
            val id = a.optString("id")
            if (id.isBlank() || !seen.add(id)) continue
            list.add(
                AvatarPackSpec(
                    id = id,
                    name = a.optString("name", id),
                    mode = a.optString("mode", "replace_bg"),
                    archiveFormat = a.optString("archiveFormat").takeIf { it.isNotBlank() },
                    archiveUrl = a.optString("archiveUrl").takeIf { it.isNotBlank() },
                    archiveSha256 = a.optString("archiveSha256").takeIf { it.isNotBlank() },
                    archiveBytes = a.optLong("archiveBytes", 0L),
                )
            )
        }
        if (list.isEmpty()) return null
        return ParsedManifest(manifestUrl, model, list)
    }

    private fun ensureLoaded(context: Context) {
        if (cachedAvatars != null) return
        val app = context.applicationContext
        val cachedFile = manifestCacheFile(app)
        val cachedRaw = runCatching { if (cachedFile.isFile) cachedFile.readText(Charsets.UTF_8) else null }.getOrNull()
        val parsedCached = cachedRaw?.let { parseManifest(it) }
        val bundledRaw = runCatching {
            app.assets.open("avatar/manifest.json").bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrNull()
        val parsedBundled = bundledRaw?.let { parseManifest(it) }
        val chosen = parsedCached ?: parsedBundled
        val chosenRaw = if (parsedCached != null) cachedRaw else bundledRaw
        synchronized(lock) {
            if (cachedAvatars == null && chosen != null) {
                cachedManifestUrl = chosen.manifestUrl
                cachedModelSpec = chosen.model
                cachedAvatars = chosen.avatars
                cachedManifestSha256 = chosenRaw?.let { sha256Bytes(it.toByteArray(Charsets.UTF_8)) }
            }
        }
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
        ensureLoaded(app)
        val now = System.currentTimeMillis()
        synchronized(lock) {
            if (manifestFetching) return
            if (!force && now - lastManifestFetchMs < MANIFEST_REFRESH_MIN_MS) return
            manifestFetching = true
            lastManifestFetchMs = now
        }
        val urlStr = cachedManifestUrl
        ioExecutor.execute {
            try {
                val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 8_000
                    readTimeout = 10_000
                    useCaches = false
                    setRequestProperty("Cache-Control", "no-cache")
                }
                val bodyBytes = try {
                    if (conn.responseCode != 200) return@execute
                    conn.inputStream.use { it.readBytes() }
                } finally {
                    conn.disconnect()
                }
                val newSha = sha256Bytes(bodyBytes)
                if (newSha == cachedManifestSha256) return@execute
                val rawText = String(bodyBytes, Charsets.UTF_8)
                val parsed = parseManifest(rawText) ?: return@execute
                val cacheFile = manifestCacheFile(app)
                val tmp = File(cacheFile.parentFile, "manifest.json.tmp")
                tmp.writeBytes(bodyBytes)
                if (!tmp.renameTo(cacheFile)) {
                    tmp.copyTo(cacheFile, overwrite = true)
                    tmp.delete()
                }
                val listeners: List<() -> Unit>
                synchronized(lock) {
                    cachedManifestUrl = parsed.manifestUrl
                    cachedModelSpec = parsed.model
                    cachedAvatars = parsed.avatars
                    cachedManifestSha256 = newSha
                    listeners = manifestListeners.toList()
                }
                mainHandler.post { listeners.forEach { it.invoke() } }
            } catch (t: Throwable) {
                Log.w(TAG, "Manifest refresh failed: ${t.message}")
            } finally {
                synchronized(lock) { manifestFetching = false }
            }
        }
    }

    fun avatars(context: Context): List<AvatarPackSpec> {
        ensureLoaded(context)
        return cachedAvatars.orEmpty()
    }

    fun spec(context: Context, id: String): AvatarPackSpec? = avatars(context).firstOrNull { it.id == id }

    fun modelSpec(context: Context): AvatarModelSpec? {
        ensureLoaded(context)
        return cachedModelSpec
    }

    private fun modelTargetFile(context: Context, spec: AvatarModelSpec): File {
        val dir = File(context.applicationContext.cacheDir, "avatar-model-v1/${spec.id}").apply { mkdirs() }
        return File(dir, "${spec.bundleSha256.take(16)}.bundle")
    }

    private fun packTargetFile(context: Context, spec: AvatarPackSpec): File {
        val sha = spec.archiveSha256?.take(16) ?: spec.id
        val ext = when (spec.archiveFormat) {
            "glb" -> "glb"
            "vrm" -> "vrm"
            else -> "bundle"
        }
        // Key by content SHA so multiple modes sharing the same .bundle (e.g. raccoon_head & raccoon_ar) share one cached file.
        val dir = File(context.applicationContext.cacheDir, "avatar-packs-v1").apply { mkdirs() }
        return File(dir, "$sha.$ext")
    }

    fun cachedModelFile(context: Context): File? {
        val spec = modelSpec(context) ?: return null
        val f = modelTargetFile(context, spec)
        return if (f.isFile && f.length() > 0L && (spec.bundleBytes <= 0L || f.length() == spec.bundleBytes)) f else null
    }

    fun isModelReady(context: Context): Boolean = cachedModelFile(context) != null

    fun cachedPackFile(context: Context, id: String): File? {
        val spec = spec(context, id) ?: return null
        if (spec.archiveUrl == null) return null
        val f = packTargetFile(context, spec)
        return if (f.isFile && f.length() > 0L && (spec.archiveBytes <= 0L || f.length() == spec.archiveBytes)) f else null
    }

    fun isDownloaded(context: Context, id: String): Boolean {
        if (id == "hud_only") return isModelReady(context)
        val spec = spec(context, id) ?: return false
        val packOk = spec.archiveUrl == null || cachedPackFile(context, id) != null
        return isModelReady(context) && packOk
    }

    fun downloadProgress(context: Context, id: String): Int? {
        synchronized(lock) {
            return activeDownloads[id]
        }
    }

    private fun setActiveProgress(id: String, pct: Int) {
        synchronized(lock) { activeDownloads[id] = pct.coerceIn(0, 99) }
    }

    private fun clearActiveProgress(id: String) {
        synchronized(lock) { activeDownloads.remove(id) }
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
        val isFirst: Boolean
        synchronized(lock) {
            val existing = inFlight[taskKey]
            if (existing != null) {
                existing.progressListeners.add(onProgress)
                existing.resultListeners.add(onComplete)
                mainHandler.post { onProgress(existing.progress) }
                isFirst = false
            } else {
                val task = PendingTask()
                task.progressListeners.add(onProgress)
                task.resultListeners.add(onComplete)
                inFlight[taskKey] = task
                isFirst = true
            }
        }
        if (!isFirst) return

        val dlDir = File(app.cacheDir, "avatar-dl-tmp").apply { mkdirs() }
        val tmpFile = File(dlDir, "${prefix}${System.nanoTime()}.part")
        if (tmpFile.exists()) tmpFile.delete()

        fun dispatchProgress(pct: Int) {
            val clamped = pct.coerceIn(0, 99)
            val listeners: List<(Int) -> Unit>
            synchronized(lock) {
                val task = inFlight[taskKey] ?: return
                if (task.progress == clamped) return
                task.progress = clamped
                listeners = task.progressListeners.toList()
            }
            mainHandler.post { listeners.forEach { it(clamped) } }
        }

        fun finish(result: Result<File>) {
            val listeners: List<(Result<File>) -> Unit>
            synchronized(lock) {
                val task = inFlight.remove(taskKey) ?: return
                listeners = task.resultListeners.toList()
            }
            mainHandler.post { listeners.forEach { it(result) } }
        }

        try {
            DownloadImpl.getInstance(app)
                .url(url)
                .target(tmpFile)
                .setForceDownload(true)
                .setEnableIndicator(false)
                .setQuickProgress(true)
                .enqueue(object : DownloadListenerAdapter() {
                    override fun onStart(
                        url: String?,
                        userAgent: String?,
                        contentDisposition: String?,
                        mimetype: String?,
                        contentLength: Long,
                        extra: Extra?,
                    ) {
                        dispatchProgress(1)
                    }

                    override fun onProgress(url: String?, downloaded: Long, length: Long, usedTime: Long) {
                        val total = if (length > 0L) length else expectedBytes
                        if (total > 0L) dispatchProgress(((downloaded * 99L) / total).toInt())
                    }

                    override fun onResult(throwable: Throwable?, path: Uri?, url: String?, extra: Extra?): Boolean {
                        if (throwable != null || !tmpFile.isFile || tmpFile.length() == 0L) {
                            tmpFile.delete()
                            finish(Result.failure(throwable ?: IllegalStateException("Download $label failed")))
                            return true
                        }
                        ioExecutor.execute {
                            try {
                                if (!expectedSha256.isNullOrBlank()) {
                                    val actual = sha256File(tmpFile)
                                    if (!actual.equals(expectedSha256, ignoreCase = true)) {
                                        tmpFile.delete()
                                        finish(Result.failure(IllegalStateException("SHA-256 mismatch for $label")))
                                        return@execute
                                    }
                                }
                                finalFile.parentFile?.mkdirs()
                                if (finalFile.exists()) finalFile.delete()
                                if (!tmpFile.renameTo(finalFile)) {
                                    tmpFile.copyTo(finalFile, overwrite = true)
                                    tmpFile.delete()
                                }
                                finish(Result.success(finalFile))
                            } catch (e: Throwable) {
                                tmpFile.delete()
                                finish(Result.failure(e))
                            }
                        }
                        return true
                    }
                })
        } catch (t: Throwable) {
            tmpFile.delete()
            finish(Result.failure(t))
        }
    }

    fun downloadModel(
        context: Context,
        onProgress: (Int) -> Unit,
        onComplete: (Result<File>) -> Unit,
    ) {
        val app = context.applicationContext
        val spec = modelSpec(app)
        if (spec == null) {
            mainHandler.post { onComplete(Result.failure(IllegalStateException("Avatar model manifest missing"))) }
            return
        }
        cachedModelFile(app)?.let { existing ->
            mainHandler.post { onComplete(Result.success(existing)) }
            return
        }
        enqueueDownload(
            app = app,
            taskKey = MODEL_TASK_KEY,
            prefix = "${spec.id}_",
            url = spec.bundleUrl,
            expectedBytes = spec.bundleBytes,
            expectedSha256 = spec.bundleSha256,
            finalFile = modelTargetFile(app, spec),
            label = "blendshape model",
            onProgress = onProgress,
            onComplete = onComplete,
        )
    }

    fun download(
        context: Context,
        id: String,
        onProgress: (Int) -> Unit,
        onComplete: (Result<File>) -> Unit,
    ) {
        val app = context.applicationContext
        if (id == "hud_only") {
            setActiveProgress(id, 1)
            downloadModel(
                app,
                onProgress = { pct -> setActiveProgress(id, pct); onProgress(pct) },
                onComplete = { res -> clearActiveProgress(id); onComplete(res) },
            )
            return
        }
        val spec = spec(app, id)
        if (spec == null) {
            mainHandler.post { onComplete(Result.failure(IllegalStateException("Unknown avatar $id"))) }
            return
        }
        val needModel = !isModelReady(app)
        val needPack = spec.archiveUrl != null && cachedPackFile(app, id) == null
        if (!needModel && !needPack) {
            val f = cachedPackFile(app, id) ?: cachedModelFile(app) ?: File("")
            mainHandler.post { onComplete(Result.success(f)) }
            return
        }
        val packKey = spec.archiveSha256 ?: spec.id
        setActiveProgress(id, 1)
        if (!needModel) {
            enqueueDownload(
                app = app,
                taskKey = packKey,
                prefix = "${spec.id}_",
                url = spec.archiveUrl!!,
                expectedBytes = spec.archiveBytes,
                expectedSha256 = spec.archiveSha256,
                finalFile = packTargetFile(app, spec),
                label = spec.name,
                onProgress = { pct -> setActiveProgress(id, pct); onProgress(pct) },
                onComplete = { res -> clearActiveProgress(id); onComplete(res) },
            )
            return
        }
        if (!needPack) {
            downloadModel(
                app,
                onProgress = { pct -> setActiveProgress(id, pct); onProgress(pct) },
                onComplete = { res ->
                    clearActiveProgress(id)
                    onComplete(res.map { cachedPackFile(app, id) ?: it })
                },
            )
            return
        }

        // Parallel download: encrypted blendshape model + 3D avatar archive.
        val modelWeight = modelSpec(app)?.bundleBytes?.coerceAtLeast(1L) ?: 1L
        val packWeight = spec.archiveBytes.coerceAtLeast(1L)
        val totalWeight = modelWeight + packWeight
        var modelPct = 0
        var packPct = 0
        var modelDone: Result<File>? = null
        var packDone: Result<File>? = null
        var delivered = false

        fun reportCombined() {
            if (delivered) return
            val combined = ((modelPct * modelWeight + packPct * packWeight) / totalWeight).toInt().coerceIn(0, 99)
            setActiveProgress(id, combined)
            onProgress(combined)
        }

        fun checkDone() {
            if (delivered) return
            val mr = modelDone
            val pr = packDone
            if (mr != null && mr.isFailure) {
                delivered = true
                clearActiveProgress(id)
                onComplete(Result.failure(mr.exceptionOrNull() ?: IllegalStateException("Blendshape model failed")))
                return
            }
            if (pr != null && pr.isFailure) {
                delivered = true
                clearActiveProgress(id)
                onComplete(Result.failure(pr.exceptionOrNull() ?: IllegalStateException("Avatar archive failed")))
                return
            }
            if (mr != null && pr != null) {
                delivered = true
                clearActiveProgress(id)
                onComplete(pr)
            }
        }

        downloadModel(
            app,
            onProgress = { pct -> modelPct = pct; reportCombined() },
            onComplete = { res -> modelDone = res; checkDone() },
        )
        enqueueDownload(
            app = app,
            taskKey = packKey,
            prefix = "${spec.id}_",
            url = spec.archiveUrl!!,
            expectedBytes = spec.archiveBytes,
            expectedSha256 = spec.archiveSha256,
            finalFile = packTargetFile(app, spec),
            label = spec.name,
            onProgress = { pct -> packPct = pct; reportCombined() },
            onComplete = { res -> packDone = res; checkDone() },
        )
    }
}
