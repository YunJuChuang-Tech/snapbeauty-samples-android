package ai.snapbeauty.samples

import ai.snapbeauty.core.AvatarMode

import android.content.Context
import android.graphics.BitmapFactory
import android.opengl.GLES20.*
import ai.snapbeauty.core.ChromaKeyParams
import ai.snapbeauty.core.EyeMakeupParams
import ai.snapbeauty.core.FaceParams
import ai.snapbeauty.core.LowLightParams
import ai.snapbeauty.core.SkinParams
import ai.snapbeauty.core.SnapBeautyEngine
import ai.snapbeauty.core.SnapBeauty
import ai.snapbeauty.core.StudioLightingParams
import java.io.File
import java.nio.ByteBuffer
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

object ProcessorFactory {
    private val stickerExtractionLock = Any()

    fun resources(context: Context): EffectResources {
        // SDK built-in LUTs plus the CC BY-SA host pack this app registers itself (HostFilters).
        val filters = (HostFilters.builtIn(context.assets) + HostFilters.ids(context.assets)).distinct().sorted()
            .map { EffectChoice(it, EffectCatalog.filterName(it)) }
        val makeup = MakeupAssets.load(context.assets)
        val (stickers, gestures) = stickerAndGestureChoices(context)
        return EffectResources(listOf(EffectChoice(null, "无妆")) + makeup.choices,
            listOf(EffectChoice(null, "原色")) + filters,
            if (makeup.complete) null else "妆容资源不完整，请重新安装完整示例", stickers, gestures)
    }
    internal fun stickerAndGestureChoices(context: Context): Pair<List<EffectChoice>, List<EffectChoice>> {
        val stickers = mutableListOf(EffectChoice(null, "关闭"))
        val gestures = mutableListOf(EffectChoice(null, "关闭"))
        StickerAssetManager.specs(context).forEach { spec ->
            val choice = EffectChoice(spec.id, spec.name)
            if (spec.isGesture) gestures.add(choice) else stickers.add(choice)
        }
        stickers.add(EffectChoice("anchor_hud", "锚点 HUD"))
        gestures.add(EffectChoice("anchor_hud", "手势 HUD"))
        return stickers to gestures
    }
    internal fun faceParams(state: EffectState) = FaceParams(
                faceSlimming = state.slim, faceVTaper = state.value("cheekV"), faceNarrowing = state.value("cheekNarrow"), faceShortening = state.value("cheekShort"),
                faceShrinking = state.value("cheekSmall"), cheekboneWidth = state.value("cheekbones"), jawWidth = state.value("lowerJaw"),
                eyeScale = state.eyes, eyeRoundness = state.value("eyeCircle"), chinLength = state.value("chin"), foreheadHeight = state.value("forehead"),
                noseWidth = state.value("nose"), mouthSize = state.value("mouth"), lipFullness = state.value("lipThick"), eyePosition = state.value("eyeHeight"),
                eyeCornerOpening = state.value("canthus"), eyelidFold = state.value("eyeLid"), eyeDistance = state.value("eyeSpace"), eyeTilt = state.value("eyeRotate"),
                noseLength = state.value("longNose"), philtrumLength = state.value("philtrum"), mouthCorners = state.value("smile"),
                browPosition = state.value("browHeight"), browDistance = state.value("browSpace"), browThickness = state.value("browThick"))
    internal fun skinParams(state: EffectState) = SkinParams(
                smoothing = state.smooth * 6f, brightening = state.white, rosiness = state.rosy,
                sharpness = state.value("sharpen"), texture = state.value("clarity"), blemishRemoval = state.value("delspot"),
                eyeBrightening = state.value("eyeBright"), teethWhitening = state.value("toothWhiten"), undereyeBags = state.value("removePouch"),
                smileLines = state.value("removeNasolabial"), faceContour = state.value("faceThree"), aegyoSal = state.value("aegyoSal"))
    fun create(context: Context): BeautyProcessor = object : BeautyProcessor {
        private val makeup = MakeupAssets.load(context.assets)
        private val engine = SnapBeautyEngine(context.applicationContext).also { HostFilters.register(context.assets, it) }
        private val bridge = SdkTextureBridge()
        private var appliedHandBundlePath: String? = null
        private fun configureHandBundle() {
            val localPath = StickerAssetManager.cachedHandBundle(context)?.absolutePath ?: runCatching {
                val dir = File(context.cacheDir, "hand_bundle_v1").apply { mkdirs() }
                val target = File(dir, "snapbeauty_hand.bundle")
                if (!target.isFile || target.length() == 0L) {
                    context.assets.open("hand/snapbeauty_hand.bundle").use { input -> target.outputStream().use { input.copyTo(it) } }
                }
                target.takeIf { it.isFile && it.length() > 0L }?.absolutePath
            }.getOrNull() ?: return
            if (localPath == appliedHandBundlePath) return
            runCatching {
                engine.javaClass.getMethod("setHandBundle", String::class.java).invoke(engine, localPath)
                appliedHandBundlePath = localPath
            }.onFailure { android.util.Log.w("SnapBeautySample", "Hand bundle unavailable", it) }
        }
        private var missingMakeup = false
        private var neutral = false
        private val debugLogging = context.applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        private var faceLogAt = 0L
        private var faceLogFrames = 0
        private var faceLogCostMs = 0.0
        private var appliedBackground = -1
        private var appliedBlur = -1f
        private var appliedSticker: String? = null
        private val extractedStickers = HashMap<String, String>()
        private var appliedAnchorHud = false
        @Volatile private var anchorSummary = ""
        private var appliedAvatar: String? = null
        private var appliedAvatarMode: String = "head_overlay"
        private var appliedBlendshapeModelPath: String? = null
        @Volatile private var avatarSummary = ""
        private fun configureBlendshapeModel() {
            val path = AvatarAssetManager.cachedModelFile(context)?.absolutePath
            if (path != null && path != appliedBlendshapeModelPath) {
                engine.setBlendshapeModelPath(path)
                appliedBlendshapeModelPath = path
            }
        }
        private var activeChromaMode = 0
        private var activeLowLight: String? = null
        private var dynBgTex = 0
        private val dynSide = 64
        private val dynBytes = ByteArray(dynSide * dynSide * 4)
        private val dynBuf = ByteBuffer.allocateDirect(dynBytes.size)
        private val startMs = System.nanoTime() / 1_000_000L
        private fun resolveStickerPath(packId: String): String? {
            StickerAssetManager.cachedFile(context, packId)?.let { return it.absolutePath }
            if (StickerAssetManager.spec(context, packId)?.archiveUrl != null) return null
            return extractStickerPack(packId)
        }
        private fun extractStickerPack(packId: String): String? {
            extractedStickers[packId]?.let { return it }
            return runCatching {
                val assetDir = "stickers/$packId"
                val config = context.assets.open("$assetDir/config.json").use { it.readBytes() }
                val revision = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(config).joinToString("") { "%02x".format(it) }
                val outDir = File(context.applicationContext.cacheDir, "stickers-v2/$packId/$revision")
                val ready = File(outDir, ".complete")

                fun copyTree(src: String, dst: File) {
                    val children = context.assets.list(src).orEmpty()
                    if (children.isEmpty()) {
                        dst.parentFile?.mkdirs()
                        context.assets.open(src).use { input -> dst.outputStream().use { input.copyTo(it) } }
                    } else {
                        children.forEach { child -> copyTree("$src/$child", File(dst, child)) }
                    }
                }

                // An APK update can keep the same pack ID while replacing its config and frames.
                synchronized(stickerExtractionLock) {
                    if (!ready.isFile) {
                        copyTree(assetDir, outDir)
                        ready.createNewFile()
                    }
                }
                outDir.absolutePath.also { extractedStickers[packId] = it }
            }.onFailure { android.util.Log.w("SnapBeautySample", "Could not extract sticker $packId", it) }.getOrNull()
        }
        private fun updateDynamicBackgroundTexture() {
            val t = ((System.nanoTime() / 1_000_000L - startMs) * 0.001f)
            val s = dynSide.toFloat()
            var p = 0
            for (y in 0 until dynSide) {
                val fy = y / s
                for (x in 0 until dynSide) {
                    val fx = x / s
                    val w1 = 0.5f + 0.5f * sin(fx * 4.2f + t * 1.3f + cos(fy * 3.1f - t * 0.9f))
                    val w2 = 0.5f + 0.5f * cos(fy * 4.5f - t * 1.1f + sin(fx * 2.7f + t * 0.7f))
                    val r = (24f + 150f * w1 + 55f * (1f - w2)).toInt().coerceIn(0, 255)
                    val g = (32f + 135f * w2 + 40f * w1).toInt().coerceIn(0, 255)
                    val b = (92f + 145f * (0.5f * w1 + 0.5f * (1f - fy))).toInt().coerceIn(0, 255)
                    dynBytes[p++] = r.toByte()
                    dynBytes[p++] = g.toByte()
                    dynBytes[p++] = b.toByte()
                    dynBytes[p++] = 255.toByte()
                }
            }
            dynBuf.clear(); dynBuf.put(dynBytes); dynBuf.flip()
            val prevTex = IntArray(1); glGetIntegerv(GL_TEXTURE_BINDING_2D, prevTex, 0)
            if (dynBgTex == 0) {
                val ids = IntArray(1); glGenTextures(1, ids, 0); dynBgTex = ids[0]
                glBindTexture(GL_TEXTURE_2D, dynBgTex)
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR)
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
                glPixelStorei(GL_UNPACK_ALIGNMENT, 1)
                glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, dynSide, dynSide, 0, GL_RGBA, GL_UNSIGNED_BYTE, dynBuf)
            } else {
                glBindTexture(GL_TEXTURE_2D, dynBgTex)
                glPixelStorei(GL_UNPACK_ALIGNMENT, 1)
                glTexSubImage2D(GL_TEXTURE_2D, 0, 0, 0, dynSide, dynSide, GL_RGBA, GL_UNSIGNED_BYTE, dynBuf)
            }
            glBindTexture(GL_TEXTURE_2D, prevTex[0])
            engine.setVirtualBackgroundTexture(dynBgTex, dynSide, dynSide, false)
        }
        override fun available() = SnapBeautyEngine.isSupported()
        override fun label() = "美颜与美妆"
        override fun apply(state: EffectState) {
            engine.skin = skinParams(state)
            engine.face = faceParams(state)
            missingMakeup = state.style != null && state.style !in makeup.keys
            val lipstick = EffectCatalog.lipsticks.firstOrNull { it.key == state.lipstick }
            val lipstickStrength = lipstick?.let { state.value("lipstick:${it.key}") } ?: 0f
            val bgMax = EffectCatalog.backgrounds.lastIndex
            val bg = (state.value("backgroundChoice") * bgMax).roundToInt().coerceIn(0, bgMax)
            val chromaMode = (state.value("chromaMode") * 2).roundToInt().coerceIn(0, 2)
            activeChromaMode = chromaMode
            val blushStrength = if (state.blush != null) state.value("blushStrength") else 0f
            val browStrength = if (state.eyebrow != null) state.value("eyebrowStrength") else 0f
            val eyeKey = state.eyeMakeup
            val eyeStrength = if (eyeKey != null) state.value("eyeMakeupStrength") else 0f
            val llPreset = when (state.lowLight) {
                "auto" -> LowLightParams.AUTO
                "night" -> LowLightParams.NIGHT
                "backlit" -> LowLightParams.BACKLIT
                else -> LowLightParams.OFF
            }
            val llScale = state.value("lowLightStrength")
            val lowLightActive = llPreset.enabled && llScale > 0f
            activeLowLight = if (lowLightActive) state.lowLight else null
            neutral = (lipstick == null || lipstickStrength <= 0f) && blushStrength <= 0f && browStrength <= 0f && eyeStrength <= 0f &&
                state.sticker == null && !state.anchorHud && !lowLightActive &&
                EffectCatalog.parameters.all { state.value(it.key) == it.neutral } &&
                (state.style == null || missingMakeup || state.makeup <= 0f) && (state.filter == null || state.filterIntensity <= 0f) &&
                bg == 0 && chromaMode == 0 && (state.value("studioChoice") == 0f || state.value("studioStrength") == 0f)
            engine.setMakeup(if (missingMakeup || state.makeup <= 0f) null else state.style, state.makeup)
            engine.setFilter(state.filter, state.filterIntensity)
            engine.setLipstick(lipstick?.rgba, lipstickStrength)
            engine.setBlush(if (blushStrength > 0f) state.blush else null, blushStrength)
            engine.setEyebrow(if (browStrength > 0f) state.eyebrow else null, browStrength)
            engine.eyeMakeup = when {
                eyeKey == null || eyeStrength <= 0f -> EyeMakeupParams.OFF
                eyeKey.startsWith("lens:") -> EyeMakeupParams.contactLensOnly(eyeKey.removePrefix("lens:"), eyeStrength)
                else -> EyeMakeupParams(id = eyeKey, strength = eyeStrength)
            }
            if (state.sticker != appliedSticker) {
                val packId = state.sticker
                val path = if (packId != null) resolveStickerPath(packId) else null
                if (path != null) {
                    configureHandBundle()
                    engine.setSticker(path)
                } else {
                    engine.clearSticker()
                }
                appliedSticker = packId
            }
            if (state.anchorHud != appliedAnchorHud) {
                appliedAnchorHud = state.anchorHud
                if (appliedAnchorHud) configureHandBundle()
                if (!appliedAnchorHud) {
                    anchorSummary = ""
                    engine.setFaceAnchorListener(null)
                } else {
                    engine.setFaceAnchorListener { anchors ->
                        anchorSummary = if (anchors.isEmpty()) "锚点:无脸" else {
                            val f = anchors[0]
                            val flags = buildList {
                                if (f.mouthOpen) add("张嘴")
                                if (f.eyeBlink) add("眨眼")
                                if (f.headNod) add("点头")
                            }.joinToString("/").ifEmpty { "常态" }
                            "Y${f.yaw.roundToInt()}° P${f.pitch.roundToInt()}° R${f.roll.roundToInt()}° $flags"
                        }
                    }
                }
            }
            if (state.avatar != appliedAvatar || state.avatarMode != appliedAvatarMode) {
                appliedAvatar = state.avatar
                appliedAvatarMode = state.avatarMode
                val avatarId = appliedAvatar
                if (avatarId != null) {
                    configureBlendshapeModel()
                }
                when {
                    avatarId == null || avatarId == "hud_only" -> engine.clearAvatar()
                    else -> {
                        val file = AvatarAssetManager.cachedPackFile(context, avatarId)
                        if (file != null) {
                            val mode = if (appliedAvatarMode == "head_overlay") AvatarMode.HEAD_OVERLAY else AvatarMode.REPLACE_BG
                            engine.setAvatarAsset(file.absolutePath, mode)
                        } else {
                            engine.clearAvatar()
                        }
                    }
                }
                if (avatarId == null) {
                    avatarSummary = ""
                    engine.setFaceBlendshapeListener(null)
                } else {
                    engine.setFaceBlendshapeListener { list ->
                        avatarSummary = if (list.isEmpty()) "3D:无脸" else {
                            val f = list[0]
                            val jaw = (f.weight("jawOpen") * 100f).roundToInt()
                            val blink = (maxOf(f.weight("eyeBlinkLeft"), f.weight("eyeBlinkRight")) * 100f).roundToInt()
                            val smile = (maxOf(f.weight("mouthSmileLeft"), f.weight("mouthSmileRight")) * 100f).roundToInt()
                            "Y${f.yaw.roundToInt()}° P${f.pitch.roundToInt()}° R${f.roll.roundToInt()}° 嘴${jaw} 眨${blink} 笑${smile}"
                        }
                    }
                }
            }
            engine.lowLightEnhance = if (lowLightActive) {
                llPreset.copy(
                    strength = (llPreset.strength * llScale).coerceIn(0f, 1f),
                    denoise = (llPreset.denoise * llScale).coerceIn(0f, 1f),
                    exposure = (llPreset.exposure * llScale).coerceIn(-1f, 1f),
                    temperature = (llPreset.temperature * llScale).coerceIn(-1f, 1f),
                )
            } else LowLightParams.OFF
            engine.maxFaces = state.maxFaces; engine.frameBudgetMs = state.frameBudgetMs
            val blur = state.value("backgroundBlur")
            if (bg != appliedBackground || (bg == 1 && blur != appliedBlur)) {
                when (bg) {
                    0 -> engine.clearVirtualBackground()
                    1 -> engine.setVirtualBackgroundBlur(blur)
                    5 -> Unit // updated per-frame on GL thread via setVirtualBackgroundTexture
                    else -> {
                        val name = requireNotNull(EffectCatalog.backgrounds[bg].key)
                        val bitmap = context.assets.open("vbg/$name.jpg").use { BitmapFactory.decodeStream(it) }
                        requireNotNull(bitmap) { "Invalid background: $name" }
                        try { engine.setVirtualBackgroundImage(bitmap) } finally { bitmap.recycle() }
                    }
                }
                appliedBackground = bg; appliedBlur = blur
            }
            engine.chromaKey = when (chromaMode) {
                1 -> ChromaKeyParams.GREEN_SCREEN.copy(
                    similarity = state.value("chromaSimilarity"),
                    smoothness = state.value("chromaSmoothness"),
                    spill = state.value("chromaSpill")
                )
                2 -> ChromaKeyParams.BLUE_SCREEN.copy(
                    similarity = state.value("chromaSimilarity"),
                    smoothness = state.value("chromaSmoothness"),
                    spill = state.value("chromaSpill")
                )
                else -> ChromaKeyParams.OFF
            }
            val preset = when ((state.value("studioChoice") * 3).roundToInt()) {
                1 -> StudioLightingParams.STUDIO_KEY
                2 -> StudioLightingParams.CINEMATIC_COOL
                3 -> StudioLightingParams.COLOR_POP
                else -> StudioLightingParams.OFF
            }
            val strength = state.value("studioStrength")
            engine.studioLighting = preset.copy(bgDim = preset.bgDim * strength, bgDesaturate = preset.bgDesaturate * strength,
                bgWarmth = preset.bgWarmth * strength, fgLift = preset.fgLift * strength, rimLight = preset.rimLight * strength)
        }
        override fun process(texture: Int, width: Int, height: Int): Int {
            if (neutral || !available()) return texture
            if (appliedBackground == 5) updateDynamicBackgroundTexture()
            val input = bridge.flip(texture, width, height, 0)
            val output = engine.process(input, width, height)
            if (debugLogging) logFacePerformance(width, height)
            return if (output == input) texture else bridge.flip(output, width, height, 1)
        }
        private fun logFacePerformance(width: Int, height: Int) {
            val now = android.os.SystemClock.elapsedRealtime()
            if (faceLogAt == 0L) {
                faceLogAt = now
                return
            }
            faceLogFrames++
            faceLogCostMs += engine.lastCostMs
            val elapsedMs = now - faceLogAt
            if (elapsedMs < 2000) return
            val fps = (faceLogFrames * 1000.0 / elapsedMs).roundToInt()
            val avgMs = (faceLogCostMs / faceLogFrames).roundToInt()
            val license = SnapBeauty.licenseStatus()
            android.util.Log.i("SnapBeautyFaces", "frame=${width}x$height fps=$fps avgMs=$avgMs requested=${engine.maxFaces} active=${engine.activeFaceLimit} detected=${engine.faceCount} budgetMs=${engine.frameBudgetMs} license=${license.code} multiface=${"multiface" in license.features}")
            faceLogAt = now
            faceLogFrames = 0
            faceLogCostMs = 0.0
        }
        override fun status() = if (missingMakeup) "妆容资源不完整，请重新安装完整示例" else
            (if (appliedAvatar != null && avatarSummary.isNotEmpty()) "$avatarSummary  ·  " else "") +
            (if (appliedAnchorHud && anchorSummary.isNotEmpty()) "$anchorSummary  ·  " else "") +
            (when (activeChromaMode) { 1 -> "绿幕 · "; 2 -> "蓝幕 · "; else -> "" }) +
            (when (activeLowLight) { "auto" -> "暗光 · "; "night" -> "夜播 · "; "backlit" -> "逆光 · "; else -> "" }) +
            (if (engine.faceDetected) "已识别 ${engine.faceCount} 人脸" else "将面部放入画面") +
            (if (engine.maxFaces > 1 && engine.activeFaceLimit < engine.maxFaces) "  ·  实际上限 ${engine.activeFaceLimit}/${engine.maxFaces}" else "") +
            "  ·  ${engine.lastCostMs.roundToInt()} ms"
        override fun resetTracking() = engine.resetSmoothing()
        override fun release() {
            if (dynBgTex != 0) { glDeleteTextures(1, intArrayOf(dynBgTex), 0); dynBgTex = 0 }
            engine.release(); bridge.release()
        }
    }
}
