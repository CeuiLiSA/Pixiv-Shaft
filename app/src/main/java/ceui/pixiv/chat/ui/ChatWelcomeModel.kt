package ceui.pixiv.chat.ui

import androidx.annotation.ColorInt
import androidx.core.graphics.ColorUtils
import ceui.lisa.utils.Params
import ceui.loxia.ConstantUser
import ceui.loxia.User
import ceui.pixiv.api.model.Illust
import ceui.pixiv.api.model.Profile
import ceui.pixiv.api.model.UserResponse
import ceui.pixiv.sticker.Sticker
import ceui.pixiv.ui.navigation.drawer.DrawerGatesSource

/**
 * Room-level presentation context for the chat empty welcome screen.
 * Distinguishes regular 1v1 DMs, the developer feedback channel, and the public global room.
 */
internal enum class ChatWelcomeRoomKind {
    PEER_DM,
    DEVELOPER_FEEDBACK,
    GLOBAL_ROOM,
}

internal enum class ChatStatKind {
    WORKS,
    FOLLOWING,
    BOOKMARKS,
}

internal data class ChatWelcomeStat(
    val kind: ChatStatKind,
    val count: Int,
)

internal data class ChatWelcomeWorkThumb(
    val illustId: Long,
    val imageUrl: String,
    val title: String,
)

internal data class ChatWelcomePeerSnapshot(
    val uid: Long,
    val displayName: String,
    val handle: String?,
    val avatarUrl: String?,
    val bannerUrl: String?,
    val bio: String?,
    val isPremium: Boolean,
    val isOfficial: Boolean,
    val isVolunteer: Boolean,
    val isAcceptRequest: Boolean,
    val isFollowed: Boolean?,
    val stats: List<ChatWelcomeStat>,
    val hasWorks: Boolean,
    val recentWorks: List<ChatWelcomeWorkThumb>,
)

/**
 * Pure formatting, filtering, and ranking logic for [ChatEmptyWelcomeView].
 * Kept Android-free where possible so every branch is fast and deterministic in JVM unit tests.
 */
internal object ChatWelcomeModel {

    private const val MAX_BIO_LENGTH = 140
    const val MAX_PREVIEW_WORKS = 3
    const val MAX_QUICK_STICKERS = 4

    private val GREETING_STICKER_SUBSTRINGS = listOf(
        "hello",
        "wave",
        "greet",
        "morning",
        "nice",
        "smile",
        "happy",
        "like",
        "love",
        "heart",
        "你好",
        "嗨",
        "早",
        "招手",
        "打招呼",
        "贴",
        "赞",
        "开心",
        "抱",
        "比心",
    )

    // Short ASCII tokens must sit on non-letter boundaries so "thinking" doesn't match "hi".
    private val GREETING_SHORT_WORD_REGEX = Regex("(^|[^a-z])(hi|hey|ok)([^a-z]|$)")

    fun resolveRoomKind(peerUid: Long?): ChatWelcomeRoomKind = when {
        peerUid == null || peerUid <= 0L -> ChatWelcomeRoomKind.GLOBAL_ROOM
        peerUid == DrawerGatesSource.DEVELOPER_UID -> ChatWelcomeRoomKind.DEVELOPER_FEEDBACK
        else -> ChatWelcomeRoomKind.PEER_DM
    }

    /**
     * Build a [ChatWelcomePeerSnapshot] from either an already-cached [User] (frame 0) or
     * a full [UserResponse] (with stats & cover banner). Preserves any previously loaded
     * thumbnails when refreshing metadata.
     */
    fun fromUser(
        peerUid: Long,
        user: User?,
        profile: Profile? = null,
        fallbackName: String? = null,
        followedOverride: Boolean? = null,
        recentWorks: List<ChatWelcomeWorkThumb> = emptyList(),
    ): ChatWelcomePeerSnapshot {
        val resolvedUid = user?.id?.takeIf { it > 0L } ?: peerUid
        val displayName = user?.name?.trim()?.takeIf { it.isNotEmpty() }
            ?: fallbackName?.trim()?.takeIf { it.isNotEmpty() }
            ?: "UID $resolvedUid"
        val handle = normalizeHandle(user?.account)
        val avatarUrl = user?.profile_image_urls?.findMaxSizeUrl()
        val bannerUrl = profile?.background_image_url?.trim()?.takeIf { it.isNotEmpty() }
        val bio = sanitizeBio(user?.comment)
        val isPremium = profile?.is_premium == true || user?.is_premium == true
        val isOfficial = resolvedUid in ConstantUser.officialUsers
        val isVolunteer = resolvedUid in ConstantUser.volunteerUsers
        val isAcceptRequest = user?.is_accept_request == true
        val isFollowed = followedOverride ?: user?.is_followed

        val totalWorks = if (profile != null) {
            profile.total_illusts.coerceAtLeast(0) +
                profile.total_manga.coerceAtLeast(0) +
                (profile.total_novels ?: 0).coerceAtLeast(0)
        } else {
            0
        }
        val stats = buildStats(profile, totalWorks)
        val hasVisualWorks = profile != null &&
            (profile.total_illusts > 0 || profile.total_manga > 0)

        return ChatWelcomePeerSnapshot(
            uid = resolvedUid,
            displayName = displayName,
            handle = handle,
            avatarUrl = avatarUrl,
            bannerUrl = bannerUrl,
            bio = bio,
            isPremium = isPremium,
            isOfficial = isOfficial,
            isVolunteer = isVolunteer,
            isAcceptRequest = isAcceptRequest,
            isFollowed = isFollowed,
            stats = stats,
            hasWorks = totalWorks > 0 || hasVisualWorks,
            recentWorks = recentWorks.take(MAX_PREVIEW_WORKS),
        )
    }

    fun fromUserResponse(
        peerUid: Long,
        response: UserResponse,
        fallbackName: String? = null,
        followedOverride: Boolean? = null,
        recentWorks: List<ChatWelcomeWorkThumb> = emptyList(),
    ): ChatWelcomePeerSnapshot = fromUser(
        peerUid = peerUid,
        user = response.user,
        profile = response.profile,
        fallbackName = fallbackName,
        followedOverride = followedOverride,
        recentWorks = recentWorks,
    )

    fun normalizeHandle(account: String?): String? {
        val cleaned = account?.trim()?.removePrefix("@")?.trim()
        return cleaned?.takeIf { it.isNotEmpty() }?.let { "@$it" }
    }

    fun formatIdentityLine(handle: String?, uid: Long): String = when {
        !handle.isNullOrBlank() && uid > 0L -> "$handle · UID $uid"
        !handle.isNullOrBlank() -> handle
        uid > 0L -> "UID $uid"
        else -> ""
    }

    fun formatToolbarSubtitle(
        kind: ChatWelcomeRoomKind,
        handle: String?,
        uid: Long?,
        developerLabel: String,
        globalLabel: String,
        globalClosedLabel: String,
        globalSendClosed: Boolean,
    ): String = when (kind) {
        ChatWelcomeRoomKind.GLOBAL_ROOM -> if (globalSendClosed) globalClosedLabel else globalLabel
        ChatWelcomeRoomKind.DEVELOPER_FEEDBACK -> {
            val suffix = handle ?: uid?.takeIf { it > 0L }?.let { "UID $it" }
            if (suffix != null) "$developerLabel · $suffix" else developerLabel
        }
        ChatWelcomeRoomKind.PEER_DM -> handle ?: uid?.takeIf { it > 0L }?.let { "UID $it" }.orEmpty()
    }

    fun sanitizeBio(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val collapsed = raw
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(" · ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (collapsed.isEmpty()) return null
        return if (collapsed.length <= MAX_BIO_LENGTH) {
            collapsed
        } else {
            collapsed.take(MAX_BIO_LENGTH - 1).trimEnd() + "…"
        }
    }

    fun buildStats(profile: Profile?, totalWorks: Int): List<ChatWelcomeStat> {
        if (profile == null) return emptyList()
        val following = (profile.total_follow_users ?: 0).coerceAtLeast(0)
        val bookmarks = profile.total_illust_bookmarks_public.coerceAtLeast(0)
        if (totalWorks == 0 && following == 0 && bookmarks == 0) return emptyList()
        val out = ArrayList<ChatWelcomeStat>(3)
        if (totalWorks > 0) {
            out.add(ChatWelcomeStat(ChatStatKind.WORKS, totalWorks))
        }
        if (following > 0 || totalWorks > 0) {
            out.add(ChatWelcomeStat(ChatStatKind.FOLLOWING, following))
        }
        if (bookmarks > 0) {
            out.add(ChatWelcomeStat(ChatStatKind.BOOKMARKS, bookmarks))
        }
        return out
    }

    fun formatCompactCount(count: Int): String {
        val safe = count.coerceAtLeast(0)
        return when {
            safe < 1_000 -> safe.toString()
            safe < 10_000 -> {
                val tenths = safe / 100
                val whole = tenths / 10
                val frac = tenths % 10
                if (frac == 0) "${whole}k" else "$whole.${frac}k"
            }
            else -> "${safe / 1_000}k"
        }
    }

    /**
     * Picks up to [limit] clean, SFW, non-blocked artwork thumbnails from a creator's illusts.
     * Matches Discover Hero safety semantics: strictly SFW (`!isR18File()` and `sanity_level < 6`)
     * plus caller-supplied mute/AI predicate.
     */
    fun pickSafePreviewWorks(
        candidates: List<Illust>?,
        isAllowed: (Illust) -> Boolean = { true },
        limit: Int = MAX_PREVIEW_WORKS,
    ): List<ChatWelcomeWorkThumb> {
        if (candidates.isNullOrEmpty() || limit <= 0) return emptyList()
        val result = ArrayList<ChatWelcomeWorkThumb>(limit)
        val seenIds = HashSet<Long>()
        for (illust in candidates) {
            if (result.size >= limit) break
            if (illust.id <= 0L || !seenIds.add(illust.id)) continue
            if (illust.isUnavailable) continue
            if (illust.isR18File()) continue
            if ((illust.sanity_level ?: 0) >= 6) continue
            if (!isAllowed(illust)) continue
            val thumb = illust.image_urls?.square_medium?.takeIf { it.isNotBlank() }
                ?: illust.image_urls?.medium?.takeIf { it.isNotBlank() }
                ?: illust.image_urls?.large?.takeIf { it.isNotBlank() }
                ?: continue
            result.add(
                ChatWelcomeWorkThumb(
                    illustId = illust.id,
                    imageUrl = thumb,
                    title = illust.title?.trim().orEmpty(),
                ),
            )
        }
        return result
    }

    /**
     * Picks up to [limit] friendly stickers from an already-installed Shaft-chan pack.
     * Prioritizes stickers whose names suggest greetings/warmth while preserving deterministic order.
     */
    fun pickGreetingStickers(
        stickers: List<Sticker>,
        limit: Int = MAX_QUICK_STICKERS,
    ): List<Sticker> {
        if (stickers.isEmpty() || limit <= 0) return emptyList()
        val prioritized = ArrayList<Sticker>(limit)
        val seen = HashSet<Long>()
        for (sticker in stickers) {
            if (prioritized.size >= limit) break
            val lower = sticker.name.lowercase()
            val matches = GREETING_STICKER_SUBSTRINGS.any { it in lower } ||
                GREETING_SHORT_WORD_REGEX.containsMatchIn(lower)
            if (matches && seen.add(sticker.stickerId)) {
                prioritized.add(sticker)
            }
        }
        for (sticker in stickers) {
            if (prioritized.size >= limit) break
            if (seen.add(sticker.stickerId)) {
                prioritized.add(sticker)
            }
        }
        return prioritized
    }

    fun monogramOf(name: String?): String {
        val trimmed = name?.trim().orEmpty()
        if (trimmed.isEmpty()) return "?"
        val first = trimmed.first()
        return first.uppercase()
    }

    /**
     * Picks the Pixiv `type` query param for loading a creator's mini preview strip:
     * prefers `"illust"` when the creator has illustrations, falls back to `"manga"` for
     * manga-only creators, and returns `null` when they have neither.
     */
    fun preferredVisualWorkType(profile: Profile?): String? = when {
        profile == null -> null
        profile.total_illusts > 0 -> Params.TYPE_ILLUST
        profile.total_manga > 0 -> Params.TYPE_MANGA
        else -> null
    }

    /**
     * Adjusts HSL lightness of [fg] until its WCAG contrast against opaque [bg] reaches at
     * least [minRatio] (4.5:1 by default), preserving hue and saturation.
     */
    @ColorInt
    fun ensureBadgeContrast(
        @ColorInt fg: Int,
        @ColorInt bg: Int,
        goLighter: Boolean,
        minRatio: Double = 4.5,
    ): Int {
        val opaqueBg = bg or (0xFF shl 24)
        val opaqueFg = fg or (0xFF shl 24)
        if (ColorUtils.calculateContrast(opaqueFg, opaqueBg) >= minRatio) return opaqueFg
        val hsl = FloatArray(3)
        ColorUtils.colorToHSL(opaqueFg, hsl)
        var result = opaqueFg
        repeat(40) {
            hsl[2] = (hsl[2] + if (goLighter) 0.02f else -0.02f).coerceIn(0f, 1f)
            result = ColorUtils.HSLToColor(hsl)
            if (ColorUtils.calculateContrast(result, opaqueBg) >= minRatio) return result
            if (hsl[2] <= 0f || hsl[2] >= 1f) return result
        }
        return result
    }
}
