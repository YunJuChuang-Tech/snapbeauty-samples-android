package ai.snapbeauty.samples

import android.app.Activity
import android.app.AlertDialog
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Typeface
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Lightweight, zero-third-party-SDK, privacy-compliant Umami telemetry strictly for the official
 * SnapBeauty Demo / Sample App shell. Never ship inside the public SDK AAR.
 */
object DemoAnalytics {
    private const val TAG = "DemoAnalytics"
    private const val ENDPOINT = "https://snapbeauty.cn/u/api/send"
    private const val WEBSITE_ID = "5e7082a6-7119-4919-8d16-dcdba90da963"
    private const val HOSTNAME = "www.snapbeauty.cn"
    private const val PLATFORM = "android"
    private const val VIRTUAL_URL = "/demo-app/android"
    private const val APP_VERSION = "1.4.8"
    private const val UTM_CAMPAIGN = "demo_v148"
    private const val PREFS_NAME = "snapbeauty_demo_analytics"
    private const val KEY_ENABLED = "analytics_enabled"
    private const val CONNECT_TIMEOUT_MS = 2000
    private const val READ_TIMEOUT_MS = 3000
    private const val PERF_WINDOW_MS = 5000L

    internal const val PRIVACY_NOTICE =
        "本体验包仅上报匿名功能体验与帧率分桶统计（不含设备唯一标识与画面数据），正式交付的 SDK 不含任何统计上报"

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "sb-demo-analytics").apply {
            isDaemon = true
            priority = Thread.MIN_PRIORITY
        }
    }

    @Volatile private var appContext: Context? = null
    @Volatile private var releaseBuild = false
    @Volatile private var userEnabled = true
    @Volatile private var forceUploadForTesting = false
    @Volatile private var screenDim = "0x0"

    private val launchReported = AtomicBoolean(false)
    private val cameraReported = AtomicBoolean(false)
    private val depthReported = AtomicBoolean(false)
    private val sessionStartMs = SystemClock.elapsedRealtime()
    private val triedModules = LinkedHashSet<String>()
    private val lock = Any()

    // Lightweight perf window accumulator (no allocations on render thread)
    private val perfReportsSent = AtomicInteger(0)
    @Volatile private var perfWindowStartMs = 0L
    @Volatile private var perfFrameCount = 0
    @Volatile private var perfFrameMsSum = 0.0
    @Volatile private var perfHeavyTriggered = false

    fun init(application: Application) {
        val ctx = application.applicationContext
        appContext = ctx
        releaseBuild = (ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) == 0
        val prefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        userEnabled = prefs.getBoolean(KEY_ENABLED, true)
        val dm = ctx.resources.displayMetrics
        val density = if (dm.density > 0f) dm.density else 1f
        val wDp = (dm.widthPixels / density).roundToInt()
        val hDp = (dm.heightPixels / density).roundToInt()
        screenDim = if (wDp > 0 && hDp > 0) "${wDp}x${hDp}" else "0x0"

        val startedActivities = AtomicInteger(0)
        application.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
            override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) = Unit
            override fun onActivityStarted(activity: Activity) {
                startedActivities.incrementAndGet()
            }
            override fun onActivityResumed(activity: Activity) = Unit
            override fun onActivityPaused(activity: Activity) = Unit
            override fun onActivityStopped(activity: Activity) {
                if (startedActivities.decrementAndGet() <= 0) {
                    startedActivities.set(0)
                    trackSessionDepth()
                }
            }
            override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
            override fun onActivityDestroyed(activity: Activity) = Unit
        })
    }

    fun isEnabled(): Boolean = userEnabled

    fun setEnabled(enabled: Boolean) {
        userEnabled = enabled
        appContext?.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            ?.edit()?.putBoolean(KEY_ENABLED, enabled)?.apply()
    }

    fun isUploadActive(): Boolean = userEnabled && (releaseBuild || forceUploadForTesting)

    internal fun setForceUploadForTesting(enabled: Boolean) {
        forceUploadForTesting = enabled
    }

    fun trackAppLaunch() {
        if (!launchReported.compareAndSet(false, true)) return
        val data = JSONObject().apply {
            put("platform", PLATFORM)
            put("app_version", APP_VERSION)
            put("os_major", Build.VERSION.SDK_INT.toString())
            put("lang", currentLang())
        }
        sendEvent("demo_app_launch", data)
    }

    fun trackCameraReady(status: String, errorCode: String, width: Int, height: Int) {
        if (!cameraReported.compareAndSet(false, true)) return
        val data = JSONObject().apply {
            put("platform", PLATFORM)
            put("status", status)
            put("error_code", errorCode.ifBlank { "none" })
            put("resolution", resolutionBucket(width, height))
        }
        sendEvent("demo_camera_ready", data)
    }

    fun trackFeatureTry(module: String, preset: String = "default") {
        val cleanModule = module.trim()
        if (cleanModule.isEmpty()) return
        val firstTime = synchronized(lock) { triedModules.add(cleanModule) }
        if (!firstTime) return
        if (cleanModule == "avatar_3d" || cleanModule == "segmentation" ||
            cleanModule == "sticker" || cleanModule == "gesture" || cleanModule == "multi_face"
        ) {
            // Allow a second steady-state perf sample after activating a heavy module.
            if (!perfHeavyTriggered && perfReportsSent.get() == 1) {
                perfHeavyTriggered = true
                perfWindowStartMs = 0L
                perfFrameCount = 0
                perfFrameMsSum = 0.0
            }
        }
        val data = JSONObject().apply {
            put("platform", PLATFORM)
            put("module", cleanModule)
            put("preset", preset.ifBlank { "default" })
        }
        sendEvent("demo_feature_try", data)
    }

    /**
     * Called from render thread with O(1) primitive updates and zero allocation per frame.
     * Emits at most 2 bucketed performance reports per session.
     */
    fun recordFrameSample(processMs: Double, activeModulesCount: Int) {
        val sent = perfReportsSent.get()
        if (sent >= 2) return
        if (sent == 1 && !perfHeavyTriggered) return
        val now = SystemClock.elapsedRealtime()
        if (perfWindowStartMs == 0L) {
            perfWindowStartMs = now
            perfFrameCount = 1
            perfFrameMsSum = processMs.coerceAtLeast(0.0)
            return
        }
        perfFrameCount += 1
        perfFrameMsSum += processMs.coerceAtLeast(0.0)
        val elapsed = now - perfWindowStartMs
        if (elapsed < PERF_WINDOW_MS || perfFrameCount < 10) return

        val count = perfFrameCount
        val sumMs = perfFrameMsSum
        perfWindowStartMs = 0L
        perfFrameCount = 0
        perfFrameMsSum = 0.0
        if (!perfReportsSent.compareAndSet(sent, sent + 1)) return

        val fps = count * 1000.0 / elapsed.coerceAtLeast(1L)
        val avgMs = sumMs / count
        val data = JSONObject().apply {
            put("platform", PLATFORM)
            put("fps_bucket", fpsBucket(fps))
            put("frame_ms_bucket", frameMsBucket(avgMs))
            put("active_modules_count", activeModulesCount.coerceAtLeast(0))
        }
        sendEvent("demo_perf_bucket", data)
    }

    fun trackSessionDepth() {
        if (!depthReported.compareAndSet(false, true)) return
        val staySec = (SystemClock.elapsedRealtime() - sessionStartMs) / 1000L
        val modulesCount = synchronized(lock) { triedModules.size }
        val data = JSONObject().apply {
            put("platform", PLATFORM)
            put("modules_tried_count", modulesCount)
            put("stay_bucket", stayBucket(staySec))
        }
        sendEvent("demo_session_depth", data)
    }

    fun trackCtaClick(target: String) {
        val data = JSONObject().apply {
            put("platform", PLATFORM)
            put("target", target)
        }
        sendEvent("demo_cta_click", data)
    }

    fun ctaUrl(target: String): String {
        val utm = "utm_source=demo_app&utm_medium=$PLATFORM&utm_campaign=$UTM_CAMPAIGN"
        return when (target) {
            "trial" -> "https://www.snapbeauty.cn/trial.html?$utm"
            "api_docs" -> "https://www.snapbeauty.cn/api.html?$utm"
            "pricing" -> "https://www.snapbeauty.cn/?$utm#pricing"
            else -> "https://www.snapbeauty.cn/?contact=trial&$utm"
        }
    }

    fun openCta(activity: Activity, target: String) {
        trackCtaClick(target)
        runCatching {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(ctaUrl(target))))
        }.onFailure {
            Toast.makeText(activity, "无法打开浏览器，请访问 www.snapbeauty.cn", Toast.LENGTH_SHORT).show()
        }
    }

    fun countActiveModules(state: EffectState): Int {
        var count = 0
        if (state.smooth > 0.01f || state.white > 0.01f || state.rosy > 0.01f) count++
        if (state.slim > 0.01f || state.eyes > 0.01f || state.value("cheekV") > 0.01f || state.value("nose") > 0.01f) count++
        if (state.value("delspot") > 0.01f || state.value("removePouch") > 0.01f ||
            state.lowLight != null || state.value("studioChoice") > 0.01f) count++
        if (state.filter != null) count++
        if (state.style != null || state.lipstick != null || state.blush != null ||
            state.eyebrow != null || state.eyeMakeup != null) count++
        if (state.maxFaces > 1) count++
        if (state.value("backgroundChoice") > 0.01f || state.value("chromaMode") > 0.01f) count++
        if (state.sticker != null) count++
        if (state.avatar != null) count++
        return count
    }

    fun showAboutDialog(activity: Activity) {
        fun dp(v: Int) = (v * activity.resources.displayMetrics.density).roundToInt()
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(14), dp(20), dp(8))
        }
        container.addView(TextView(activity).apply {
            text = "SnapBeauty 官方体验包 · SDK $APP_VERSION"
            textSize = 14f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, 0, dp(10))
        })
        container.addView(TextView(activity).apply {
            text = PRIVACY_NOTICE
            textSize = 12f
            setPadding(0, 0, 0, dp(12))
        })
        val toggle = Switch(activity).apply {
            text = "允许匿名功能与帧率统计"
            textSize = 13f
            isChecked = isEnabled()
            setOnCheckedChangeListener { _, checked -> setEnabled(checked) }
        }
        container.addView(toggle, LinearLayout.LayoutParams(-1, -2).apply { bottomMargin = dp(14) })
        container.addView(TextView(activity).apply {
            text = "快速入口"
            textSize = 12f
            setTypeface(null, Typeface.BOLD)
            setPadding(0, 0, 0, dp(6))
        })
        val ctas = listOf(
            "15 天全功能试用  ↗" to "trial",
            "查看五端接入文档  ↗" to "api_docs",
            "在线咨询  ↗" to "chat",
        )
        var dialog: AlertDialog? = null
        ctas.forEach { (label, target) ->
            val btn = TextView(activity).apply {
                text = label
                textSize = 13f
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(12), dp(10), dp(12), dp(10))
                setOnClickListener {
                    dialog?.dismiss()
                    openCta(activity, target)
                }
            }
            container.addView(btn, LinearLayout.LayoutParams(-1, -2))
        }
        dialog = AlertDialog.Builder(activity)
            .setTitle("关于与隐私设置")
            .setView(container)
            .setPositiveButton("关闭", null)
            .show()
    }

    internal fun buildPayloadJson(name: String, data: JSONObject): String {
        val payload = JSONObject().apply {
            put("website", WEBSITE_ID)
            put("hostname", HOSTNAME)
            put("url", VIRTUAL_URL)
            put("language", currentLang())
            put("screen", screenDim)
            put("name", name)
            put("data", data)
        }
        return JSONObject().apply {
            put("type", "event")
            put("payload", payload)
        }.toString()
    }

    private fun sendEvent(name: String, data: JSONObject) {
        if (!userEnabled) return
        val body = buildPayloadJson(name, data)
        if (!releaseBuild && !forceUploadForTesting) {
            Log.d(TAG, "[dry-run] $name $body")
            return
        }
        executor.execute {
            postJson(body)
        }
    }

    private fun postJson(body: String) {
        var conn: HttpURLConnection? = null
        try {
            conn = (URL(ENDPOINT).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                doOutput = true
                useCaches = false
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("x-umami-website-id", WEBSITE_ID)
                setRequestProperty("x-umami-hostname", HOSTNAME)
                setRequestProperty(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android ${Build.VERSION.RELEASE ?: Build.VERSION.SDK_INT}) AppleWebKit/537.36 (KHTML, like Gecko) Mobile Safari/537.36 SnapBeautyDemo/$APP_VERSION"
                )
            }
            OutputStreamWriter(conn.outputStream, StandardCharsets.UTF_8).use { writer ->
                writer.write(body)
            }
            val code = conn.responseCode
            runCatching {
                (if (code in 200..299) conn.inputStream else conn.errorStream)?.close()
            }
        } catch (_: Throwable) {
            // Silent drop on offline/timeout; never disturb preview or show dialogs.
        } finally {
            conn?.disconnect()
        }
    }

    private fun currentLang(): String {
        val locale = Locale.getDefault()
        val lang = locale.language.ifBlank { "zh" }
        val country = locale.country
        return if (country.isBlank()) lang else "$lang-$country"
    }

    internal fun resolutionBucket(width: Int, height: Int): String {
        if (width <= 0 || height <= 0) return "other"
        val shortSide = min(width, height)
        val longSide = max(width, height)
        return when {
            shortSide in 680..760 && longSide in 1200..1360 -> "720p"
            shortSide in 1020..1120 && longSide in 1880..2000 -> "1080p"
            else -> "other"
        }
    }

    internal fun fpsBucket(fps: Double): String = when {
        fps < 20.0 -> "<20"
        fps < 28.0 -> "20-28"
        else -> "28-30+"
    }

    internal fun frameMsBucket(ms: Double): String = when {
        ms < 20.0 -> "<20ms"
        ms < 30.0 -> "20-30ms"
        ms < 45.0 -> "30-45ms"
        else -> ">45ms"
    }

    internal fun stayBucket(seconds: Long): String = when {
        seconds < 15L -> "<15s"
        seconds < 60L -> "15-60s"
        seconds < 180L -> "1-3m"
        else -> ">3m"
    }
}
