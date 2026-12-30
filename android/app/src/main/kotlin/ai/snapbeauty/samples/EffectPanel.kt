package ai.snapbeauty.samples

import android.app.AlertDialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.*
import kotlin.math.abs
import kotlin.math.roundToInt

/** Complete shared controls for local camera and all RTC scenes. */
class EffectPanel(context: Context, initial: EffectState, private val effectResources: EffectResources, private val changed: (EffectState) -> Unit) : LinearLayout(context) {
    var state = initial; private set
    var malePreset = false; private set
    private var group = 0
    private val selected = IntArray(15)
    private var available = true
    private val tabs = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    private val options = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    // Horizontal strip: the sheet owns vertical gestures, so options never compete with collapse dragging.
    private val scroll = HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false; addView(options) }
    private val label = TextView(context)
    private val amount = TextView(context)
    private val slider = SeekBar(context)
    private val restore = TextView(context)
    private val avatarModeRow = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    private val avatarModePortrait = TextView(context)
    private val avatarModeAr = TextView(context)
    private val sliderRow = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    private val bottomBar = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
    private val settings = Button(context)
    private var updating = false
    private var pendingDownloadId: String? = null
    private var lastProgressBucket = -1
    private var stickers: List<EffectChoice> = effectResources.stickers
    private var gestures: List<EffectChoice> = effectResources.gestures
    private var avatars: List<EffectChoice> = buildAvatarChoices(context)
    private fun buildAvatarChoices(ctx: Context): List<EffectChoice> {
        val dynamic = AvatarAssetManager.avatars(ctx).map { EffectChoice(it.id, it.name) }
        return listOf(EffectChoice(null, "无")) + dynamic + listOf(EffectChoice("hud_only", "52维数据"))
    }
    private val onManifestUpdated: () -> Unit = {
        val (s, g) = ProcessorFactory.stickerAndGestureChoices(context)
        stickers = s
        gestures = g
        keepScroll()
    }
    private val onAvatarManifestUpdated: () -> Unit = {
        avatars = buildAvatarChoices(context)
        keepScroll()
    }
    init {
        orientation = VERTICAL
        selected[2] = effectResources.styles.indexOfFirst { it.key == state.style }.coerceAtLeast(0)
        selected[3] = effectResources.filters.indexOfFirst { it.key == state.filter }.coerceAtLeast(0)
        label.setTextColor(TEXT); label.textSize = 11f; label.maxLines = 1
        sliderRow.addView(label, LayoutParams(-2, dp(28)).apply { rightMargin = dp(4) })
        slider.max = 100; slider.progressTintList = ColorStateList.valueOf(ACCENT); slider.thumbTintList = ColorStateList.valueOf(ACCENT)
        slider.setPadding(dp(8), 0, dp(8), 0)
        slider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seek: SeekBar, progress: Int, fromUser: Boolean) {
                if (updating || !fromUser) return
                state = state.withValue(parameterKey(), progress / 100f); amount.text = display(progress); changed(state)
            }
            override fun onStartTrackingTouch(seek: SeekBar) = Unit
            // Refresh adjusted markers once per gesture instead of rebuilding options on every frame.
            override fun onStopTrackingTouch(seek: SeekBar) {
                trackCurrentFeature(parameterKey())
                keepScroll()
            }
        }); sliderRow.addView(slider, LayoutParams(0, dp(30), 1f))
        amount.setTextColor(ACCENT); amount.textSize = 12f; amount.typeface = Typeface.MONOSPACE; amount.gravity = Gravity.CENTER_VERTICAL or Gravity.END
        sliderRow.addView(amount, LayoutParams(dp(30), dp(28)))
        restore.text = "恢复默认"; restore.textSize = 10f; restore.setTextColor(MUTED); restore.gravity = Gravity.CENTER; restore.setPadding(dp(6), 0, dp(2), 0)
        restore.setOnClickListener { state = state.withValue(parameterKey(), currentDefaults().value(parameterKey())); changed(state); keepScroll() }
        sliderRow.addView(restore, LayoutParams(-2, dp(28)))
        avatarModePortrait.apply {
            text = "头像"; textSize = 11f; gravity = Gravity.CENTER; setPadding(dp(14), 0, dp(14), 0)
            setOnClickListener {
                if (state.avatarMode != "replace_bg") {
                    state = state.withAvatarMode("replace_bg"); changed(state); keepScroll()
                }
            }
        }
        avatarModeAr.apply {
            text = "AR头套"; textSize = 11f; gravity = Gravity.CENTER; setPadding(dp(14), 0, dp(14), 0)
            setOnClickListener {
                if (state.avatarMode != "head_overlay") {
                    state = state.withAvatarMode("head_overlay"); changed(state); keepScroll()
                }
            }
        }
        avatarModeRow.apply {
            background = rounded(0x7a262d28.toInt())
            setPadding(dp(2), dp(2), dp(2), dp(2))
            addView(avatarModePortrait, LayoutParams(-2, dp(24)))
            addView(avatarModeAr, LayoutParams(-2, dp(24)))
            visibility = View.GONE
        }
        sliderRow.addView(avatarModeRow, LayoutParams(-2, dp(28)).apply { leftMargin = dp(8) })
        addView(sliderRow, LayoutParams(-1, dp(32)))
        addView(scroll, LayoutParams(-1, dp(36)))
        listOf("美肤", "美型", "妆容", "滤镜", "口红", "腮红", "眉毛", "眼妆", "贴纸", "手势", "暗光", "背景", "追光", "绿幕", "3D头像").forEachIndexed { index, name ->
            tabs.addView(text(name, 13).apply {
                gravity = Gravity.CENTER; setPadding(dp(8), 0, dp(8), 0)
                setOnClickListener {
                    if (index == 8 || index == 9) StickerAssetManager.refreshManifest(context)
                    if (index == 14) AvatarAssetManager.refreshManifest(context)
                    if (group != index) { group = index; render(); revealSelected(false) }
                }
            }, LayoutParams(-2, dp(32)))
        }
        bottomBar.addView(HorizontalScrollView(context).apply { isHorizontalScrollBarEnabled = false; addView(tabs) }, LayoutParams(0, dp(32), 1f))
        settings.text = "人脸设置"; settings.textSize = 10f; settings.isAllCaps = false; settings.setTextColor(ACCENT)
        settings.setPadding(dp(8), 0, dp(8), 0); settings.minWidth = 0; settings.minimumWidth = 0; settings.minHeight = 0; settings.minimumHeight = 0
        settings.background = rounded(0x802b332d.toInt()); settings.contentDescription = "多人脸与处理预算设置"
        settings.setOnClickListener { trackingSettings() }
        bottomBar.addView(settings, LayoutParams(-2, dp(24)).apply { leftMargin = dp(6) })
        addView(bottomBar, LayoutParams(-1, dp(34))); render()
    }
    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        StickerAssetManager.addManifestListener(onManifestUpdated)
        StickerAssetManager.refreshManifest(context)
        AvatarAssetManager.addManifestListener(onAvatarManifestUpdated)
        AvatarAssetManager.refreshManifest(context)
    }
    override fun onDetachedFromWindow() {
        StickerAssetManager.removeManifestListener(onManifestUpdated)
        AvatarAssetManager.removeManifestListener(onAvatarManifestUpdated)
        super.onDetachedFromWindow()
    }
    private fun currentDefaults() = effectResources.preset(malePreset)
    fun setAvailable(value: Boolean) { available = value; render() }
    fun applyGenderPreset(male: Boolean) {
        pendingDownloadId = null
        malePreset = male
        state = effectResources.preset(male).withTracking(state.maxFaces, state.frameBudgetMs)
        selected[2] = effectResources.styles.indexOfFirst { it.key == state.style }.coerceAtLeast(0)
        selected[3] = effectResources.filters.indexOfFirst { it.key == state.filter }.coerceAtLeast(0)
        selected[4] = EffectCatalog.lipsticks.indexOfFirst { it.key == state.lipstick } + 1
        changed(state); render(); revealSelected(false)
    }
    fun reset() {
        pendingDownloadId = null
        state = currentDefaults(); selected.fill(0)
        selected[2] = effectResources.styles.indexOfFirst { it.key == state.style }.coerceAtLeast(0)
        selected[3] = effectResources.filters.indexOfFirst { it.key == state.filter }.coerceAtLeast(0)
        selected[4] = EffectCatalog.lipsticks.indexOfFirst { it.key == state.lipstick } + 1
        changed(state); render(); revealSelected(false)
    }
    fun saveUi(out: Bundle) { out.putInt("effectTab", group); out.putIntArray("effectSelected", selected); out.putInt("effectScroll", scroll.scrollX); out.putBoolean("effectMalePreset", malePreset) }
    fun restoreUi(saved: Bundle?) {
        malePreset = saved?.getBoolean("effectMalePreset", false) ?: false
        group = saved?.getInt("effectTab", 0)?.coerceIn(0, 14) ?: 0
        saved?.getIntArray("effectSelected")?.let { arr -> arr.copyInto(selected, 0, 0, minOf(arr.size, selected.size)) }
        selected[0] = selected[0].coerceIn(0, EffectCatalog.skin.lastIndex); selected[1] = selected[1].coerceIn(0, EffectCatalog.shape.lastIndex)
        selected[2] = effectResources.styles.indexOfFirst { it.key == state.style }.coerceAtLeast(0)
        selected[3] = effectResources.filters.indexOfFirst { it.key == state.filter }.coerceAtLeast(0)
        render(); scroll.post { scroll.scrollTo(saved?.getInt("effectScroll", 0) ?: 0, 0) }
    }
    private fun keepScroll() { val position = scroll.scrollX; render(); scroll.post { scroll.scrollTo(position, 0) } }
    /** Keeps the picked option on screen after tab switches, so the slider never edits something invisible. */
    private fun revealSelected(smooth: Boolean) = scroll.post {
        val chip = options.getChildAt(selected[group]) ?: return@post
        val x = (chip.left + chip.width / 2 - scroll.width / 2).coerceAtLeast(0)
        if (smooth) scroll.smoothScrollTo(x, 0) else scroll.scrollTo(x, 0)
    }
    private fun adjusted(key: String?) = key != null && abs(state.value(key) - currentDefaults().value(key)) > .005f
    private fun bidirectional(key: String) = EffectCatalog.parameters.firstOrNull { it.key == key }?.neutral == .5f
    private fun display(progress: Int) = if (!bidirectional(parameterKey())) "$progress" else (progress - 50).let { if (it > 0) "+$it" else "$it" }
    private fun choices() = when (group) {
        0 -> EffectCatalog.skin.map { EffectChoice(it.key, it.name) }
        1 -> EffectCatalog.shape.map { EffectChoice(it.key, it.name) }
        2 -> effectResources.styles
        3 -> effectResources.filters
        4 -> listOf(EffectChoice(null, "无")) + EffectCatalog.lipsticks.map { EffectChoice(it.key, it.name) }
        5 -> EffectCatalog.blushes
        6 -> EffectCatalog.eyebrows
        7 -> EffectCatalog.eyeMakeups
        8 -> stickers
        9 -> gestures
        10 -> EffectCatalog.lowLights
        11 -> EffectCatalog.backgrounds
        12 -> EffectCatalog.studioLights
        13 -> EffectCatalog.chromaKeys
        else -> avatars
    }
    private fun parameterKey() = when (group) {
        0 -> EffectCatalog.skin[selected[0]].key
        1 -> EffectCatalog.shape[selected[1]].key
        2 -> "makeup"
        3 -> "filterIntensity"
        4 -> "lipstick:${state.lipstick ?: ""}"
        5 -> "blushStrength"
        6 -> "eyebrowStrength"
        7 -> "eyeMakeupStrength"
        8 -> "sticker"
        9 -> "gesture"
        10 -> "lowLightStrength"
        11 -> "backgroundBlur"
        12 -> "studioStrength"
        13 -> when (selected[13]) { 3 -> "chromaSmoothness"; 4 -> "chromaSpill"; else -> "chromaSimilarity" }
        else -> "avatar"
    }
    private fun render() {
        val bgMax = EffectCatalog.backgrounds.lastIndex
        selected[3] = effectResources.filters.indexOfFirst { it.key == state.filter }.coerceAtLeast(0)
        selected[4] = EffectCatalog.lipsticks.indexOfFirst { it.key == state.lipstick } + 1
        selected[5] = EffectCatalog.blushes.indexOfFirst { it.key == state.blush }.coerceAtLeast(0)
        selected[6] = EffectCatalog.eyebrows.indexOfFirst { it.key == state.eyebrow }.coerceAtLeast(0)
        selected[7] = EffectCatalog.eyeMakeups.indexOfFirst { it.key == state.eyeMakeup }.coerceAtLeast(0)
        selected[8] = stickers.indexOfFirst { it.key == state.sticker }.coerceAtLeast(0)
        selected[9] = gestures.indexOfFirst { it.key == state.sticker }.coerceAtLeast(0)
        selected[10] = EffectCatalog.lowLights.indexOfFirst { it.key == state.lowLight }.coerceAtLeast(0)
        selected[11] = (state.value("backgroundChoice") * bgMax).roundToInt().coerceIn(0, bgMax)
        selected[12] = (state.value("studioChoice") * 3).roundToInt().coerceIn(0, 3)
        val chromaMode = (state.value("chromaMode") * 2).roundToInt().coerceIn(0, 2)
        if (chromaMode == 0) selected[13] = 0 else if (selected[13] == 0) selected[13] = chromaMode
        selected[14] = avatars.indexOfFirst { it.key == state.avatar }.coerceAtLeast(0)
        for (i in 0 until tabs.childCount) (tabs.getChildAt(i) as TextView).apply { setTextColor(if (group == i) ACCENT else MUTED); setTypeface(null, if (group == i) Typeface.BOLD else Typeface.NORMAL); alpha = if (available) 1f else .4f }
        options.removeAllViews()
        val choices = choices()
        choices.forEachIndexed { index, choice ->
            val isStickerTab = group == 8 || group == 9
            val isAvatarTab = group == 14
            val isAnchorChip = isStickerTab && choice.key == "anchor_hud"
            val isGestureHudNeedingHand = group == 9 && isAnchorChip && !StickerAssetManager.isHandBundleReady(context)
            val packKey = choice.key
            val isRemotePack = isStickerTab && packKey != null && !isAnchorChip
            val isRemoteAvatar = isAvatarTab && packKey != null
            val downloadPct = when {
                isRemotePack -> StickerAssetManager.downloadProgress(context, packKey)
                isRemoteAvatar -> AvatarAssetManager.downloadProgress(context, packKey)
                group == 9 && isAnchorChip -> StickerAssetManager.handBundleProgress()
                else -> null
            }
            val downloaded = when {
                isRemotePack -> StickerAssetManager.isDownloaded(context, packKey)
                isRemoteAvatar -> AvatarAssetManager.isDownloaded(context, packKey)
                isGestureHudNeedingHand -> false
                else -> true
            }
            val picked = if (isAnchorChip) state.anchorHud else index == selected[group]
            val marked = (group < 2 && adjusted(choice.key)) ||
                (group == 13 && chromaMode > 0 && index == chromaMode && !picked) ||
                (downloadPct != null && !picked)
            val chipLabel = when {
                downloadPct != null -> "${choice.name} $downloadPct%"
                (isRemotePack || isRemoteAvatar || isGestureHudNeedingHand) && !downloaded -> "${choice.name} ↓"
                else -> choice.name
            }
            val option = text(chipLabel, 11).apply {
                gravity = Gravity.CENTER; minWidth = dp(48); setPadding(dp(11), 0, dp(11), 0); setTextColor(if (picked) BACKGROUND else TEXT)
                background = rounded(if (picked) ACCENT else 0x7a262d28.toInt()).apply { if (marked && !picked) setStroke(dp(1), ACCENT) }
                contentDescription = if (marked) "${choice.name}，已调整" else choice.name
                setOnClickListener {
                    if (isAnchorChip) {
                        if (group == 9 && !state.anchorHud && !StickerAssetManager.isHandBundleReady(context)) {
                            pendingDownloadId = "anchor_hud"
                            lastProgressBucket = -1
                            keepScroll()
                            StickerAssetManager.downloadHandBundle(
                                context,
                                onProgress = { pct ->
                                    val bucket = pct / 2
                                    if (bucket != lastProgressBucket || pct == 0 || pct >= 99) {
                                        lastProgressBucket = bucket
                                        if (group == 9) keepScroll()
                                    }
                                },
                                onComplete = { result ->
                                    result.onSuccess {
                                        if (pendingDownloadId == "anchor_hud") {
                                            pendingDownloadId = null
                                            state = state.withAnchorHud(true)
                                            changed(state)
                                        }
                                        if (group == 8 || group == 9) keepScroll()
                                    }.onFailure {
                                        if (pendingDownloadId == "anchor_hud") {
                                            pendingDownloadId = null
                                            Toast.makeText(context, "手势模型下载失败，请检查网络", Toast.LENGTH_SHORT).show()
                                        }
                                        if (group == 8 || group == 9) keepScroll()
                                    }
                                },
                            )
                            return@setOnClickListener
                        }
                        state = state.withAnchorHud(!state.anchorHud); changed(state)
                        keepScroll(); return@setOnClickListener
                    }
                    if (isStickerTab) {
                        val packId = choice.key
                        if (packId == null) {
                            pendingDownloadId = null
                            selected[group] = index
                            state = state.withSticker(null); changed(state)
                            keepScroll(); revealSelected(true)
                        } else if (StickerAssetManager.isDownloaded(context, packId)) {
                            pendingDownloadId = null
                            selected[group] = index
                            state = state.withSticker(packId); changed(state)
                            DemoAnalytics.trackFeatureTry(if (group == 9) "gesture" else "sticker", packId)
                            keepScroll(); revealSelected(true)
                        } else {
                            // Do not activate sticker/gesture until hand model (if gesture) & pack finish and verify.
                            pendingDownloadId = packId
                            lastProgressBucket = -1
                            keepScroll()
                            StickerAssetManager.download(
                                context,
                                packId,
                                onProgress = { pct ->
                                    val bucket = pct / 2
                                    if (bucket != lastProgressBucket || pct == 0 || pct >= 99) {
                                        lastProgressBucket = bucket
                                        if (group == 8 || group == 9) keepScroll()
                                    }
                                },
                                onComplete = { result ->
                                    result.onSuccess {
                                        if (pendingDownloadId == packId) {
                                            pendingDownloadId = null
                                            state = state.withSticker(packId)
                                            changed(state)
                                            DemoAnalytics.trackFeatureTry(if (group == 9) "gesture" else "sticker", packId)
                                            keepScroll()
                                            revealSelected(true)
                                        } else if (group == 8 || group == 9) {
                                            keepScroll()
                                        }
                                    }.onFailure {
                                        if (pendingDownloadId == packId) {
                                            pendingDownloadId = null
                                            Toast.makeText(context, "${choice.name} 下载失败，请检查网络", Toast.LENGTH_SHORT).show()
                                        }
                                        if (group == 8 || group == 9) keepScroll()
                                    }
                                },
                            )
                        }
                        return@setOnClickListener
                    }
                    if (isAvatarTab) {
                        val avatarId = choice.key
                        if (avatarId == null) {
                            pendingDownloadId = null
                            selected[group] = index
                            state = state.withAvatar(null); changed(state)
                            keepScroll(); revealSelected(true)
                        } else if (AvatarAssetManager.isDownloaded(context, avatarId)) {
                            pendingDownloadId = null
                            selected[group] = index
                            state = state.withAvatar(avatarId); changed(state)
                            DemoAnalytics.trackFeatureTry("avatar_3d", avatarId)
                            keepScroll(); revealSelected(true)
                        } else {
                            pendingDownloadId = "avatar:$avatarId"
                            lastProgressBucket = -1
                            keepScroll()
                            AvatarAssetManager.download(
                                context,
                                avatarId,
                                onProgress = { pct ->
                                    val bucket = pct / 2
                                    if (bucket != lastProgressBucket || pct == 0 || pct >= 99) {
                                        lastProgressBucket = bucket
                                        if (group == 14) keepScroll()
                                    }
                                },
                                onComplete = { result ->
                                    result.onSuccess {
                                        if (pendingDownloadId == "avatar:$avatarId") {
                                            pendingDownloadId = null
                                            state = state.withAvatar(avatarId)
                                            changed(state)
                                            DemoAnalytics.trackFeatureTry("avatar_3d", avatarId)
                                            keepScroll()
                                            revealSelected(true)
                                        } else if (group == 14) {
                                            keepScroll()
                                        }
                                    }.onFailure {
                                        if (pendingDownloadId == "avatar:$avatarId") {
                                            pendingDownloadId = null
                                            Toast.makeText(context, "${choice.name} 下载失败，请检查网络", Toast.LENGTH_SHORT).show()
                                        }
                                        if (group == 14) keepScroll()
                                    }
                                },
                            )
                        }
                        return@setOnClickListener
                    }
                    if (index == selected[group] && group < 2) return@setOnClickListener
                    selected[group] = index
                    if (group == 2) { state = state.selectStyle(choice); changed(state); if (choice.key != null) DemoAnalytics.trackFeatureTry("makeup", choice.key) }
                    if (group == 3) { state = state.withFilter(choice.key); changed(state); if (choice.key != null) DemoAnalytics.trackFeatureTry("filter", choice.key) }
                    if (group == 4) { state = state.withLipstick(choice.key); changed(state); if (choice.key != null) DemoAnalytics.trackFeatureTry("makeup", "lipstick_${choice.key}") }
                    if (group == 5) { state = state.withBlush(choice.key); changed(state); if (choice.key != null) DemoAnalytics.trackFeatureTry("makeup", "blush_${choice.key}") }
                    if (group == 6) { state = state.withEyebrow(choice.key); changed(state); if (choice.key != null) DemoAnalytics.trackFeatureTry("makeup", "eyebrow_${choice.key}") }
                    if (group == 7) { state = state.withEyeMakeup(choice.key); changed(state); if (choice.key != null) DemoAnalytics.trackFeatureTry("makeup", choice.key) }
                    if (group == 10) { state = state.withLowLight(choice.key); changed(state); if (choice.key != null) DemoAnalytics.trackFeatureTry("retouch", "lowlight_${choice.key}") }
                    if (group == 11) { state = state.withValue("backgroundChoice", index.toFloat() / bgMax); changed(state); if (index > 0) DemoAnalytics.trackFeatureTry("segmentation", choice.key ?: "bg_$index") }
                    if (group == 12) { state = state.withValue("studioChoice", index / 3f); changed(state); if (index > 0) DemoAnalytics.trackFeatureTry("retouch", "studio_${choice.key ?: index}") }
                    if (group == 13) {
                        var next = state
                        when (index) {
                            0 -> next = next.withValue("chromaMode", 0f)
                            1, 2 -> {
                                next = next.withValue("chromaMode", index / 2f)
                                if (next.value("backgroundChoice") == 0f) next = next.withValue("backgroundChoice", 3f / bgMax)
                            }
                            else -> {
                                if ((next.value("chromaMode") * 2).roundToInt() == 0) {
                                    next = next.withValue("chromaMode", .5f)
                                    if (next.value("backgroundChoice") == 0f) next = next.withValue("backgroundChoice", 3f / bgMax)
                                }
                            }
                        }
                        state = next; changed(state)
                        if (index > 0) DemoAnalytics.trackFeatureTry("segmentation", choice.key ?: "chroma_$index")
                    }
                    if (group == 14) { state = state.withAvatar(choice.key); changed(state); if (choice.key != null) DemoAnalytics.trackFeatureTry("avatar_3d", choice.key) }
                    keepScroll(); revealSelected(true)
                }
            }
            options.addView(option, LayoutParams(-2, dp(28)).apply { setMargins(dp(2), 0, dp(2), 0) })
        }
        val key = parameterKey()
        val pendingChoice = pendingDownloadId?.let { pid ->
            val cleanId = pid.removePrefix("avatar:")
            choices.firstOrNull { it.key == cleanId }
        }
        val pendingPct = pendingDownloadId?.let { pid ->
            when {
                pid == "anchor_hud" -> StickerAssetManager.handBundleProgress()
                pid.startsWith("avatar:") -> AvatarAssetManager.downloadProgress(context, pid.removePrefix("avatar:"))
                else -> StickerAssetManager.downloadProgress(context, pid)
            }
        }
        label.text = when (group) {
            2 -> "妆容浓度"; 3 -> "滤镜"; 4 -> "口红"; 5 -> "腮红强度"; 6 -> "眉毛强度"
            7 -> if (state.eyeMakeup?.startsWith("lens:") == true) "美瞳强度" else "眼妆强度"
            8 -> if (pendingChoice != null && pendingPct != null) "下载 ${pendingChoice.name} $pendingPct%" else "2D 贴纸"
            9 -> if (pendingChoice != null && pendingPct != null) "下载 ${pendingChoice.name} $pendingPct%" else "手势特效"
            10 -> "暗光强度"; 11 -> "虚化强度"; 12 -> "追光强度"
            13 -> when (selected[13]) { 0 -> "绿幕抠图"; 1 -> "绿幕相似度"; 2 -> "蓝幕相似度"; 3 -> "边缘羽化"; else -> "去溢色" }
            14 -> if (pendingChoice != null && pendingPct != null) "下载 ${pendingChoice.name} $pendingPct%" else "显示模式"
            else -> choices[selected[group]].name
        }
        slider.contentDescription = "${label.text}强度"; updating = true; slider.progress = (state.value(key) * 100).roundToInt(); updating = false; amount.text = display(slider.progress)
        val isAvatarModeBar = group == 14
        slider.visibility = if (isAvatarModeBar) View.GONE else View.VISIBLE
        amount.visibility = if (isAvatarModeBar) View.GONE else View.VISIBLE
        avatarModeRow.visibility = if (available && isAvatarModeBar) View.VISIBLE else View.GONE
        if (isAvatarModeBar) {
            val isAr = state.avatarMode == "head_overlay"
            avatarModePortrait.apply {
                setTextColor(if (!isAr) BACKGROUND else TEXT)
                setTypeface(null, if (!isAr) Typeface.BOLD else Typeface.NORMAL)
                background = if (!isAr) rounded(ACCENT) else null
            }
            avatarModeAr.apply {
                setTextColor(if (isAr) BACKGROUND else TEXT)
                setTypeface(null, if (isAr) Typeface.BOLD else Typeface.NORMAL)
                background = if (isAr) rounded(ACCENT) else null
            }
        }
        slider.isEnabled = available && (group < 2 || when (group) {
            8, 9, 14 -> false
            11 -> selected[11] == 1
            13 -> chromaMode > 0 && selected[13] > 0
            else -> choices.getOrNull(selected[group])?.key != null
        })
        if (!slider.isEnabled) amount.text = "—"
        scroll.visibility = if (available) View.VISIBLE else View.GONE
        sliderRow.visibility = scroll.visibility; bottomBar.visibility = scroll.visibility
        restore.visibility = if (!isAvatarModeBar && available && ((group < 2 && adjusted(key)) || (group == 13 && chromaMode > 0 && adjusted(key)))) View.VISIBLE else View.GONE
        restore.contentDescription = "${label.text}恢复默认"
    }
    private fun trackingSettings() {
        val form = LinearLayout(context).apply { orientation = VERTICAL; setPadding(dp(22), dp(8), dp(22), 0) }
        form.addView(text("最多处理人脸", 13))
        val faces = Spinner(context).apply { adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, arrayOf("1 人", "2 人", "3 人", "4 人")); setSelection(state.maxFaces - 1) }; form.addView(faces)
        form.addView(text("多人脸处理预算", 13))
        form.addView(text("超过预算时会自动减少处理人数；选择不限制可关闭自动降级。多人脸需要相应授权。", 12))
        val budgets = floatArrayOf(16.67f, 33.33f, 66.67f, 0f)
        val budget = Spinner(context).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, arrayOf("16.7 ms", "33.3 ms", "66.7 ms", "不限制"))
            setSelection(budgets.indices.minBy { kotlin.math.abs(budgets[it] - state.frameBudgetMs) })
        }; form.addView(budget)
        AlertDialog.Builder(context).setTitle("人脸设置").setView(form).setPositiveButton("应用") { _, _ ->
            val maxFaces = faces.selectedItemPosition + 1
            state = state.withTracking(maxFaces, budgets[budget.selectedItemPosition])
            changed(state); render()
            if (maxFaces > 1) DemoAnalytics.trackFeatureTry("multi_face", "faces_$maxFaces")
        }.setNegativeButton("取消", null).show()
    }
    private fun trackCurrentFeature(key: String) {
        when (group) {
            0 -> {
                val isRetouch = key == "delspot" || key == "removePouch" || key == "removeNasolabial" ||
                    key == "faceThree" || key == "eyeBright" || key == "aegyoSal"
                DemoAnalytics.trackFeatureTry(if (isRetouch) "retouch" else "skin_beauty", key)
            }
            1 -> DemoAnalytics.trackFeatureTry("face_reshape", key)
            2, 4, 5, 6, 7 -> DemoAnalytics.trackFeatureTry("makeup", key)
            3 -> DemoAnalytics.trackFeatureTry("filter", state.filter ?: "default")
            10, 12 -> DemoAnalytics.trackFeatureTry("retouch", key)
            11, 13 -> DemoAnalytics.trackFeatureTry("segmentation", key)
        }
    }
    private fun text(value: String, size: Int) = TextView(context).apply { text = value; textSize = size.toFloat(); setTextColor(TEXT) }
    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).roundToInt()
    private fun rounded(color: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(18).toFloat() }
}
