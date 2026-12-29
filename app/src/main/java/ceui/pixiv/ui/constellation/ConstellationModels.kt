package ceui.pixiv.ui.constellation

import ceui.pixiv.api.model.Illust
import ceui.pixiv.shaftapi.TagGraphItem

/**
 * A single celestial node inside the Tag Constellation gravity graph.
 */
data class ConstellationNode(
    val tag: String,
    val translatedName: String? = null,
    val aliases: List<String> = emptyList(),
    val workCount: Int = 0,
    val coCount: Int = 0,
    val affinityScore: Double = 0.0,
    val previewUrls: List<String> = emptyList(),
    val isCore: Boolean = false,
    val isExplored: Boolean = false,
    val historyHits: Int = 0,
    val isSoulTag: Boolean = false,
    val newlyDiscovered: Boolean = false,
) {
    val displayTitle: String
        get() = translatedName?.trim()?.takeIf { it.isNotEmpty() } ?: tag

    val secondaryLabel: String?
        get() = tag.takeIf { translatedName?.trim()?.let { tr -> tr.isNotEmpty() && !tr.equals(tag, ignoreCase = true) } == true }

    val primaryPreviewUrl: String?
        get() = previewUrls.firstOrNull { it.startsWith("https://") }
}

/**
 * Semantic NPMI gravity bond between two tags.
 * [isPrimary] distinguishes core-to-satellite orbits from secondary inter-satellite web filaments.
 */
data class ConstellationEdge(
    val fromTag: String,
    val toTag: String,
    val weight: Float,
    val coCount: Int = 0,
    val isPrimary: Boolean = true,
)

/**
 * Complete snapshot of the active constellation centered around [core].
 */
data class ConstellationGraph(
    val core: ConstellationNode,
    val satellites: List<ConstellationNode>,
    val edges: List<ConstellationEdge>,
    val r18Level: Int = 0,
    val isLocalFallback: Boolean = false,
) {
    val allNodes: List<ConstellationNode>
        get() = buildList(satellites.size + 1) {
            add(core)
            addAll(satellites)
        }

    val exploredSatelliteCount: Int
        get() = satellites.count { it.isExplored }

    val fogSatelliteCount: Int
        get() = satellites.count { !it.isExplored }

    fun findNode(tag: String): ConstellationNode? {
        if (core.tag.equals(tag, ignoreCase = true)) return core
        return satellites.firstOrNull { it.tag.equals(tag, ignoreCase = true) }
    }
}

/**
 * User's personalized 30-day soul tag derived from on-device browse history, bookmarks, and profile.
 */
data class SoulTag(
    val tag: String,
    val translatedName: String? = null,
    val score: Float = 0f,
    val historyCount: Int = 0,
    val bookmarkCount: Int = 0,
    val previewUrl: String? = null,
) {
    val displayTitle: String
        get() = translatedName?.trim()?.takeIf { it.isNotEmpty() } ?: tag
}

/**
 * Compact breadcrumb item representing one hop along the user's constellation journey.
 */
data class WarpTrailEntry(
    val tag: String,
    val displayTitle: String,
    val previewUrl: String? = null,
)

/**
 * Two stars fused together via magnetic drag-to-collide or quick fuse action.
 */
data class FusionPair(
    val starA: ConstellationNode,
    val starB: ConstellationNode,
)

enum class FusionSourceKind {
    EXACT_INTERSECTION,
    HYBRID_EXPANDED,
}

enum class FusionPresentation {
    NONE,
    CARD_REVEAL,
    RESULTS_SHEET,
}

sealed interface FusionFeedState {
    data object Idle : FusionFeedState
    data class Loading(val pair: FusionPair) : FusionFeedState
    data class Ready(
        val pair: FusionPair,
        val illusts: List<Illust>,
        val exactMatchCount: Int,
        val sourceKind: FusionSourceKind,
        val hasMore: Boolean = false,
        val isLoadingMore: Boolean = false,
    ) : FusionFeedState
    data class Empty(val pair: FusionPair) : FusionFeedState
    data class Error(val pair: FusionPair, val message: String) : FusionFeedState
}

enum class ConstellationLoadStatus {
    LOADING,
    READY,
    ERROR,
}

data class ConstellationUiState(
    val status: ConstellationLoadStatus = ConstellationLoadStatus.LOADING,
    val graph: ConstellationGraph? = null,
    val focusedTag: String? = null,
    val soulTags: List<SoulTag> = emptyList(),
    val warpTrail: List<WarpTrailEntry> = emptyList(),
    val totalDiscoveredInSession: Int = 0,
    val totalDiscoveredAllTime: Int = 0,
    val fogHighlightActive: Boolean = false,
    val isWarping: Boolean = false,
    val isMaxGated: Boolean = false,
    val errorMessage: String? = null,
    val searchQuery: String = "",
    val searchSuggestions: List<TagGraphItem> = emptyList(),
    val isSearching: Boolean = false,
    val fusionState: FusionFeedState = FusionFeedState.Idle,
    val fusionPresentation: FusionPresentation = FusionPresentation.NONE,
) {
    val focusedNode: ConstellationNode?
        get() = focusedTag?.let { graph?.findNode(it) }
}

sealed interface ConstellationEvent {
    data class FogCleared(
        val tag: String,
        val displayTitle: String,
        val sessionDiscoveries: Int,
        val focusCamera: Boolean = false,
    ) : ConstellationEvent

    data class FusionTriggered(
        val starA: ConstellationNode,
        val starB: ConstellationNode,
    ) : ConstellationEvent

    data class RequireMaxUpgrade(val tag: String) : ConstellationEvent

    data class ToastMessage(val text: String) : ConstellationEvent
}

/**
 * Pure helper utilities shared across physics, repository, and tests.
 */
object ConstellationTagNormalizer {
    private val USERS_MILESTONE_RE = Regex("\\d+users入り$", RegexOption.IGNORE_CASE)
    private val R18_NOISE_RE = Regex("^(?:r-?18g?|r18g?|nsfw|閲覧注意)$", RegexOption.IGNORE_CASE)

    private val GENERIC_NOISE_TAGS = setOf(
        "女の子",
        "オリジナル",
        "創作",
        "漫画",
        "イラスト",
        "落書き",
        "背景",
        "少女",
        "美少女",
        "男の子",
        "腐向け",
        "aiイラスト",
        "ai生成",
        "ai-generated",
        "novelai",
        "stablediffusion",
        "pixiv",
        "illust",
        "manga",
        "novel",
        "illustration",
        "art",
        "artwork",
        "drawing",
        "original",
        "girl",
        "girls",
        "users入り",
    )

    fun canonicalKey(raw: String?): String = raw?.trim()?.lowercase().orEmpty()

    fun isNoiseTag(raw: String?): Boolean {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty() || trimmed.length > 64) return true
        if (USERS_MILESTONE_RE.containsMatchIn(trimmed)) return true
        if (R18_NOISE_RE.matches(trimmed)) return true
        return trimmed.lowercase() in GENERIC_NOISE_TAGS
    }

    fun formatCompactCount(count: Int): String = when {
        count >= 100_000 -> String.format(java.util.Locale.US, "%.1f万", count / 10_000.0)
        count >= 10_000 -> String.format(java.util.Locale.US, "%.1f万", count / 10_000.0)
        count >= 1_000 -> String.format(java.util.Locale.US, "%.1fk", count / 1_000.0)
        count > 0 -> count.toString()
        else -> ""
    }
}
