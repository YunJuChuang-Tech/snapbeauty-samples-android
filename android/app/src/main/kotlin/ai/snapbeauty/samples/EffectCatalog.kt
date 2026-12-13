package ai.snapbeauty.samples

data class EffectParameter(val key: String, val name: String, val neutral: Float = 0f)
data class EffectChoice(val key: String?, val name: String, val makeupFilter: String? = null)
data class EffectResources(val styles: List<EffectChoice>, val filters: List<EffectChoice>, val makeupIssue: String? = null, val stickers: List<EffectChoice> = EffectCatalog.stickers, val gestures: List<EffectChoice> = EffectCatalog.gestures) {
    /** First visit opens with the first complete style, so makeup is visible without hunting for it. */
    fun defaults() = EffectState.defaults().selectStyle(if (makeupIssue == null) styles.firstOrNull { it.key != null } else null)
    fun preset(male: Boolean) = if (male) EffectState.maleDefaults() else defaults()
}

/** Descriptions only; SDK units and calls remain in the adapter. */
object EffectCatalog {
    val backgrounds = listOf(EffectChoice(null, "关闭"), EffectChoice("blur", "背景虚化"), EffectChoice("office", "办公室"), EffectChoice("studio", "影棚"), EffectChoice("lounge", "客厅"), EffectChoice("dynamic", "动态流光"))
    val studioLights = listOf(EffectChoice(null, "关闭"), EffectChoice("studio_key", "影棚"), EffectChoice("cinematic_cool", "冷调"), EffectChoice("color_pop", "留色"))
    val chromaKeys = listOf(EffectChoice(null, "关闭"), EffectChoice("green", "绿幕"), EffectChoice("blue", "蓝幕"), EffectChoice("smoothness", "边缘羽化"), EffectChoice("spill", "去溢色"))
    val blushes = listOf(
        EffectChoice(null, "关闭"), EffectChoice("peach", "日常"), EffectChoice("apricot", "甜橙"),
        EffectChoice("rose", "蔷薇"), EffectChoice("berry", "知性"), EffectChoice("sunburn", "冻伤"), EffectChoice("tipsy", "微醺")
    )
    val eyebrows = listOf(
        EffectChoice(null, "关闭"), EffectChoice("natural", "自然"), EffectChoice("soft", "柔雾"),
        EffectChoice("wild", "野生"), EffectChoice("arch", "弯月"), EffectChoice("fine", "细挑"), EffectChoice("bold", "英气")
    )
    val eyeMakeups = listOf(
        EffectChoice(null, "关闭"),
        EffectChoice("daily", "日常裸棕"), EffectChoice("sweet", "纯欲蜜桃"), EffectChoice("smoky", "轻烟熏"),
        EffectChoice("glam", "碎钻闪耀"), EffectChoice("cool", "清冷蓝灰"), EffectChoice("forest", "森系微醺"),
        EffectChoice("lens:amber_brown", "美瞳·琥珀"), EffectChoice("lens:milk_tea", "美瞳·奶咖"),
        EffectChoice("lens:mist_gray", "美瞳·冷灰"), EffectChoice("lens:hazel_gold", "美瞳·榛果"),
        EffectChoice("lens:ocean_blue", "美瞳·蓝灰"), EffectChoice("lens:olive_green", "美瞳·橄榄")
    )
    val stickers = listOf(
        EffectChoice(null, "关闭"), EffectChoice("cat_ears", "猫耳"),
        EffectChoice("cyber_glasses", "赛博眼镜"), EffectChoice("star_bandaid", "星星创可贴"),
        EffectChoice("anchor_hud", "锚点 HUD")
    )
    val gestures = listOf(
        EffectChoice(null, "关闭"),
        EffectChoice("anchor_hud", "手势 HUD")
    )
    val lowLights = listOf(
        EffectChoice(null, "关闭"), EffectChoice("auto", "智能暗光"),
        EffectChoice("night", "夜播增强"), EffectChoice("backlit", "逆光补光")
    )
    data class LipstickShade(val key: String, val name: String, val rgba: FloatArray)
    val lipsticks = listOf(
        LipstickShade("coral", "珊瑚色", floatArrayOf(.611f, .352f, .352f, .500f)),
        LipstickShade("grapefruit", "西柚色", floatArrayOf(.752f, .267f, .231f, .543f)),
        LipstickShade("rosewood", "豆沙粉", floatArrayOf(.713f, .374f, .409f, .517f)),
        LipstickShade("tangerine", "元气橘", floatArrayOf(.786f, .326f, .252f, .629f)),
        LipstickShade("vintage", "复古红", floatArrayOf(.476f, .018f, .025f, .777f))
    )
    val skin = listOf(
        EffectParameter("smooth", "磨皮"), EffectParameter("white", "美白"), EffectParameter("rosy", "红润"),
        EffectParameter("aegyoSal", "卧蚕"),
        EffectParameter("sharpen", "锐化"), EffectParameter("clarity", "清晰"), EffectParameter("delspot", "祛斑痘"),
        EffectParameter("eyeBright", "亮眼"), EffectParameter("toothWhiten", "美牙"), EffectParameter("removePouch", "去黑眼圈"),
        EffectParameter("removeNasolabial", "去法令纹"), EffectParameter("faceThree", "五官立体")
    )
    val shape = listOf(
        EffectParameter("slim", "瘦脸"), EffectParameter("cheekV", "V 脸"), EffectParameter("cheekNarrow", "窄脸"),
        EffectParameter("cheekShort", "短脸"), EffectParameter("cheekSmall", "小脸"), EffectParameter("cheekbones", "颧骨"),
        EffectParameter("lowerJaw", "下颌骨"), EffectParameter("eyes", "大眼"), EffectParameter("eyeCircle", "圆眼"),
        EffectParameter("chin", "下巴", .5f), EffectParameter("forehead", "额头", .5f), EffectParameter("nose", "瘦鼻"),
        EffectParameter("mouth", "嘴型", .5f), EffectParameter("lipThick", "唇厚", .5f), EffectParameter("eyeHeight", "眼睛高度", .5f),
        EffectParameter("canthus", "开眼角"), EffectParameter("eyeLid", "眼睑下至"), EffectParameter("eyeSpace", "眼距", .5f),
        EffectParameter("eyeRotate", "眼睛倾斜", .5f), EffectParameter("longNose", "鼻长", .5f), EffectParameter("philtrum", "人中", .5f),
        EffectParameter("smile", "微笑嘴角"), EffectParameter("browHeight", "眉高", .5f), EffectParameter("browSpace", "眉间距", .5f),
        EffectParameter("browThick", "眉毛粗细", .5f)
    )
    val parameters = skin + shape
    val avatars = listOf(
        EffectChoice(null, "无"),
        EffectChoice("replace_bg", "小浣熊"),
        EffectChoice("head_overlay", "AR头套"),
        EffectChoice("hud_only", "52维数据"),
    )
    fun filterName(key: String): String {
        val families = mapOf("bright" to "明亮", "rose" to "玫瑰", "stylized" to "个性", "mono" to "黑白", "cool" to "冷调", "peach" to "蜜桃", "warm" to "暖调", "fresh" to "清新", "muted" to "柔灰", "natural" to "自然")
        val family = key.trimEnd { it.isDigit() }
        return families[family]?.let { "$it ${key.removePrefix(family)}" } ?: "光谱 ${key.hashCode().toUInt().toString(16).takeLast(4)}"
    }
}
