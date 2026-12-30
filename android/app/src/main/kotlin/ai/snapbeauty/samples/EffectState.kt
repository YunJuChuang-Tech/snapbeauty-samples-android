package ai.snapbeauty.samples

import android.os.Bundle

/** Immutable, normalized snapshots can safely cross UI, GL and RTC threads. */
class EffectState private constructor(
    values: Map<String, Float>,
    val style: String?,
    val filter: String?,
    val maxFaces: Int,
    val frameBudgetMs: Float,
    val filterFollowsMakeup: Boolean = false,
    val lipstick: String? = null,
    val blush: String? = null,
    val eyebrow: String? = null,
    val eyeMakeup: String? = null,
    val sticker: String? = null,
    val anchorHud: Boolean = false,
    val lowLight: String? = null,
    val avatar: String? = null,
    val avatarMode: String = "head_overlay",
) {
    private val values = values.mapValues { (_, v) -> if (v.isFinite()) v.coerceIn(0f, 1f) else 0f }
    constructor(smooth: Float, white: Float, rosy: Float, slim: Float, eyes: Float, makeup: Float, style: String?) :
        this(mapOf("smooth" to smooth, "white" to white, "rosy" to rosy, "slim" to slim, "eyes" to eyes, "makeup" to makeup), style, null, 2, 1000f / 30)
    val smooth get() = value("smooth")
    val white get() = value("white")
    val rosy get() = value("rosy")
    val slim get() = value("slim")
    val eyes get() = value("eyes")
    val makeup get() = value("makeup")
    val filterIntensity get() = value("filterIntensity")
    fun value(key: String) = values[key] ?: EffectCatalog.parameters.firstOrNull { it.key == key }?.neutral ?: when (key) {
        "filterIntensity" -> .5f; "makeup" -> .4f; "backgroundBlur" -> .7f; "studioStrength" -> 1f
        "chromaSimilarity" -> .40f; "chromaSmoothness" -> .10f; "chromaSpill" -> .35f
        "blushStrength" -> .50f; "eyebrowStrength" -> .58f; "eyeMakeupStrength" -> .75f; "lowLightStrength" -> 1f
        else -> if (key.startsWith("lipstick:")) .6f else 0f
    }
    fun withValue(key: String, value: Float): EffectState {
        val updated = values + (key to value) + if (key == "makeup" && filterFollowsMakeup) mapOf("filterIntensity" to value) else emptyMap()
        return EffectState(updated, style, filter, maxFaces, frameBudgetMs, filterFollowsMakeup && key != "filterIntensity", lipstick, blush, eyebrow, eyeMakeup, sticker, anchorHud, lowLight, avatar, avatarMode)
    }
    /** Raw layer selection is also used to verify makeup independently of color grading. */
    fun withStyle(key: String?) = EffectState(values, key, filter, maxFaces, frameBudgetMs, false, lipstick, blush, eyebrow, eyeMakeup, sticker, anchorHud, lowLight, avatar, avatarMode)
    fun selectStyle(choice: EffectChoice?): EffectState {
        if (choice?.key == null) return EffectState(values, null, if (filterFollowsMakeup) null else filter, maxFaces, frameBudgetMs, false, lipstick, blush, eyebrow, eyeMakeup, sticker, anchorHud, lowLight, avatar, avatarMode)
        return EffectState(values + ("filterIntensity" to makeup), choice.key, choice.makeupFilter, maxFaces, frameBudgetMs, true, lipstick, blush, eyebrow, eyeMakeup, sticker, anchorHud, lowLight, avatar, avatarMode)
    }
    fun withFilter(key: String?) = EffectState(values, style, key, maxFaces, frameBudgetMs, false, lipstick, blush, eyebrow, eyeMakeup, sticker, anchorHud, lowLight, avatar, avatarMode)
    fun withLipstick(key: String?) = EffectState(values, style, filter, maxFaces, frameBudgetMs, filterFollowsMakeup, key?.takeIf { selected -> EffectCatalog.lipsticks.any { it.key == selected } }, blush, eyebrow, eyeMakeup, sticker, anchorHud, lowLight, avatar, avatarMode)
    fun withBlush(key: String?) = EffectState(values, style, filter, maxFaces, frameBudgetMs, filterFollowsMakeup, lipstick, key?.takeIf { selected -> EffectCatalog.blushes.any { it.key == selected } }, eyebrow, eyeMakeup, sticker, anchorHud, lowLight, avatar, avatarMode)
    fun withEyebrow(key: String?) = EffectState(values, style, filter, maxFaces, frameBudgetMs, filterFollowsMakeup, lipstick, blush, key?.takeIf { selected -> EffectCatalog.eyebrows.any { it.key == selected } }, eyeMakeup, sticker, anchorHud, lowLight, avatar, avatarMode)
    fun withEyeMakeup(key: String?) = EffectState(values, style, filter, maxFaces, frameBudgetMs, filterFollowsMakeup, lipstick, blush, eyebrow, key?.takeIf { selected -> EffectCatalog.eyeMakeups.any { it.key == selected } }, sticker, anchorHud, lowLight, avatar, avatarMode)
    fun withSticker(key: String?) = EffectState(values, style, filter, maxFaces, frameBudgetMs, filterFollowsMakeup, lipstick, blush, eyebrow, eyeMakeup, key?.takeIf { selected -> selected != "anchor_hud" && selected.isNotBlank() }, anchorHud, lowLight, avatar, avatarMode)
    fun withAnchorHud(enabled: Boolean) = EffectState(values, style, filter, maxFaces, frameBudgetMs, filterFollowsMakeup, lipstick, blush, eyebrow, eyeMakeup, sticker, enabled, lowLight, avatar, avatarMode)
    fun withLowLight(key: String?) = EffectState(values, style, filter, maxFaces, frameBudgetMs, filterFollowsMakeup, lipstick, blush, eyebrow, eyeMakeup, sticker, anchorHud, key?.takeIf { selected -> EffectCatalog.lowLights.any { it.key == selected } }, avatar, avatarMode)
    fun withAvatar(key: String?) = EffectState(values, style, filter, maxFaces, frameBudgetMs, filterFollowsMakeup, lipstick, blush, eyebrow, eyeMakeup, sticker, anchorHud, lowLight, key?.takeIf { it.isNotBlank() }, avatarMode)
    fun withAvatarMode(mode: String) = EffectState(values, style, filter, maxFaces, frameBudgetMs, filterFollowsMakeup, lipstick, blush, eyebrow, eyeMakeup, sticker, anchorHud, lowLight, avatar, if (mode == "head_overlay") "head_overlay" else "replace_bg")
    fun withTracking(faces: Int, budget: Float) = EffectState(values, style, filter, faces.coerceIn(1, 4), if (budget.isFinite()) budget.coerceAtLeast(0f) else 1000f / 30, filterFollowsMakeup, lipstick, blush, eyebrow, eyeMakeup, sticker, anchorHud, lowLight, avatar, avatarMode)
    fun save(out: Bundle) {
        out.putStringArray("effectKeys", values.keys.toTypedArray()); out.putFloatArray("effectValues", values.values.toFloatArray())
        out.putString("effectLipstick", lipstick); out.putString("effectStyle", style); out.putString("effectFilter", filter)
        out.putString("effectBlush", blush); out.putString("effectEyebrow", eyebrow); out.putString("effectEyeMakeup", eyeMakeup)
        out.putString("effectSticker", sticker); out.putBoolean("effectAnchorHud", anchorHud); out.putString("effectLowLight", lowLight); out.putString("effectAvatar", avatar); out.putString("effectAvatarMode", avatarMode)
        out.putBoolean("filterFollowsMakeup", filterFollowsMakeup)
        out.putInt("effectFaces", maxFaces); out.putFloat("effectBudget", frameBudgetMs)
    }
    companion object {
        fun defaults() = EffectState(
            mapOf(
                "smooth" to .65f, "white" to .35f, "rosy" to .1f,
                "slim" to .28f, "cheekV" to .22f, "cheekSmall" to .15f, "cheekbones" to .15f, "lowerJaw" to .18f,
                "eyes" to .18f, "eyeCircle" to .10f, "nose" to .14f,
                "blushStrength" to .70f, "makeup" to .6f, "sharpen" to .40f, "delspot" to .38f, "removePouch" to .45f, "removeNasolabial" to .35f,
                "faceThree" to .28f, "eyeBright" to .28f, "aegyoSal" to .45f, "clarity" to .12f
            ),
            null, null, 2, 1000f / 30, blush = "peach"
        )
        fun maleDefaults() = EffectState(
            mapOf(
                "smooth" to .65f, "white" to .35f, "rosy" to .12f,
                "slim" to .24f, "cheekV" to .16f, "cheekSmall" to .15f, "eyes" to .18f, "nose" to .14f,
                "makeup" to .6f, "delspot" to .48f, "removePouch" to .55f, "removeNasolabial" to .35f,
                "faceThree" to .18f, "eyeBright" to .28f, "aegyoSal" to .4f,
                "sharpen" to .22f, "clarity" to .06f, "lipstick:coral" to .26f
            ),
            null, null, 2, 1000f / 30, false, "coral"
        )
        fun restore(saved: Bundle?, fallback: EffectState = defaults()): EffectState {
            val keys = saved?.getStringArray("effectKeys") ?: return fallback
            val values = saved.getFloatArray("effectValues") ?: return fallback
            if (keys.size != values.size) return fallback
            return EffectState(
                keys.zip(values.toList()).toMap(),
                saved.getString("effectStyle"),
                saved.getString("effectFilter"),
                2,
                1000f / 30,
                saved.getBoolean("filterFollowsMakeup", false),
                saved.getString("effectLipstick")?.takeIf { selected -> EffectCatalog.lipsticks.any { it.key == selected } },
                saved.getString("effectBlush")?.takeIf { selected -> EffectCatalog.blushes.any { it.key == selected } },
                saved.getString("effectEyebrow")?.takeIf { selected -> EffectCatalog.eyebrows.any { it.key == selected } },
                saved.getString("effectEyeMakeup")?.takeIf { selected -> EffectCatalog.eyeMakeups.any { it.key == selected } },
                saved.getString("effectSticker")?.takeIf { selected -> selected != "anchor_hud" && selected.isNotBlank() },
                saved.getBoolean("effectAnchorHud", false),
                saved.getString("effectLowLight")?.takeIf { selected -> EffectCatalog.lowLights.any { it.key == selected } },
                saved.getString("effectAvatar")?.takeIf { it.isNotBlank() },
                if (saved.getString("effectAvatarMode") == "replace_bg") "replace_bg" else "head_overlay",
            ).withTracking(saved.getInt("effectFaces", 2), saved.getFloat("effectBudget", 1000f / 30))
        }
    }
}
