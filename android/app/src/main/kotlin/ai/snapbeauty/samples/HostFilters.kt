package ai.snapbeauty.samples

import android.content.res.AssetManager
import ai.snapbeauty.core.SnapBeautyEngine

/**
 * Filter LUTs this app ships itself (assets/host-filters/luts/<id>.png) and registers with the SDK.
 * They are adapted from the RawTherapee Film Simulation Collection under CC BY-SA 4.0; attribution,
 * changes and the licence text ship next to them in assets/host-filters/ (NOTICE.md, LICENSE-CC-BY-SA-4.0.txt).
 */
object HostFilters {
    private const val DIR = "host-filters/luts"
    private const val SDK_DIR = "snapbeauty/luts"
    private const val CORE_BUNDLE = "snapbeauty/snapbeauty_core.bundle"
    internal val SDK_BUNDLED_IDS: List<String> = listOf(
        "bright1", "bright2", "bright4",
        "cool1", "cool4", "cool11",
        "fresh2", "fresh3",
        "muted1", "natural1",
        "peach1", "peach5",
        "rose1", "rose2", "rose7", "rose8",
        "stylized5",
    )
    fun hasCoreBundle(assets: AssetManager): Boolean =
        runCatching { assets.open(CORE_BUNDLE).use { true } }.getOrDefault(false)
    fun ids(assets: AssetManager): List<String> =
        assets.list(DIR).orEmpty().filter { it.endsWith(".png") }.map { it.removeSuffix(".png") }.sorted()
    fun builtIn(assets: AssetManager): List<String> {
        val plaintext = assets.list(SDK_DIR).orEmpty().filter { it.endsWith(".png") }.map { it.removeSuffix(".png") }
        return (if (plaintext.isEmpty() && hasCoreBundle(assets)) SDK_BUNDLED_IDS else plaintext).sorted()
    }
    /** Asset path of a filter LUT: the SDK's built-in one, else this app's host pack. */
    fun lutPaths(id: String) = listOf("$SDK_DIR/$id.png", "$DIR/$id.png")
    /** Core bundle asset path when built-in LUTs are packaged into snapbeauty_core.bundle. */
    fun coreBundlePath() = CORE_BUNDLE
    /** Registers every host LUT on [engine]; afterwards setFilter(id, strength) works as for built-in filters. */
    fun register(assets: AssetManager, engine: SnapBeautyEngine) {
        for (id in ids(assets)) engine.registerFilter(id, assets.open("$DIR/$id.png").use { it.readBytes() })
    }
}
