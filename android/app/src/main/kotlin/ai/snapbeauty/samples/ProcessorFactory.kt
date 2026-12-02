package ai.snapbeauty.samples

import android.content.Context
import android.graphics.BitmapFactory
import android.opengl.GLES20.*
import ai.snapbeauty.core.ChromaKeyParams
import ai.snapbeauty.core.SnapBeautyEngine
import ai.snapbeauty.core.FaceParams
import ai.snapbeauty.core.SkinParams
import ai.snapbeauty.core.StudioLightingParams
import java.nio.ByteBuffer
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

object ProcessorFactory {
    fun resources(context: Context): EffectResources {
        // SDK built-in LUTs plus the CC BY-SA host pack this app registers itself (HostFilters).
        val filters = (HostFilters.builtIn(context.assets) + HostFilters.ids(context.assets)).distinct().sorted()
            .map { EffectChoice(it, EffectCatalog.filterName(it)) }
        val makeup = MakeupAssets.load(context.assets)
        return EffectResources(listOf(EffectChoice(null, "无妆")) + makeup.choices,
            listOf(EffectChoice(null, "原色")) + filters,
            if (makeup.complete) null else "妆容资源不完整，请重新安装完整示例")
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
        private var missingMakeup = false
        private var neutral = false
        private var appliedBackground = -1
        private var appliedBlur = -1f
        private var activeChromaMode = 0
        private var dynBgTex = 0
        private val dynSide = 64
        private val dynBytes = ByteArray(dynSide * dynSide * 4)
        private val dynBuf = ByteBuffer.allocateDirect(dynBytes.size)
        private val startMs = System.nanoTime() / 1_000_000L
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
            neutral = (lipstick == null || lipstickStrength <= 0f) && EffectCatalog.parameters.all { state.value(it.key) == it.neutral } &&
                (state.style == null || missingMakeup || state.makeup <= 0f) && (state.filter == null || state.filterIntensity <= 0f) &&
                bg == 0 && chromaMode == 0 && (state.value("studioChoice") == 0f || state.value("studioStrength") == 0f)
            engine.setMakeup(if (missingMakeup || state.makeup <= 0f) null else state.style, state.makeup)
            engine.setFilter(state.filter, state.filterIntensity)
            engine.setLipstick(lipstick?.rgba, lipstickStrength)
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
            return if (output == input) texture else bridge.flip(output, width, height, 1)
        }
        override fun status() = if (missingMakeup) "妆容资源不完整，请重新安装完整示例" else
            (when (activeChromaMode) { 1 -> "绿幕 · "; 2 -> "蓝幕 · "; else -> "" }) +
            (if (engine.faceDetected) "已识别 ${engine.faceCount} 人脸" else "将面部放入画面") +
            "  ·  ${engine.lastCostMs.roundToInt()} ms"
        override fun resetTracking() = engine.resetSmoothing()
        override fun release() {
            if (dynBgTex != 0) { glDeleteTextures(1, intArrayOf(dynBgTex), 0); dynBgTex = 0 }
            engine.release(); bridge.release()
        }
    }
}
