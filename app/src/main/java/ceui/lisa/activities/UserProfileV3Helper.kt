package ceui.lisa.activities

import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import androidx.annotation.ColorInt
import androidx.annotation.DrawableRes
import androidx.core.graphics.ColorUtils
import ceui.lisa.R
import ceui.lisa.models.ProfileBean
import ceui.pixiv.api.model.WebUserDetail
import ceui.pixiv.community.UserCommunitySummary
import ceui.pixiv.ui.user.UserTagSearchSheet
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.theme.dpF
import ceui.pixiv.witstudio.theme.hairlinePx
import java.net.URI
import java.text.NumberFormat
import java.util.Locale

internal data class UserSocialLink(
    val platformKey: String,
    val label: String,
    val platformName: String,
    val url: String,
    val hostHint: String,
)

internal data class UserSocialStyle(
    @DrawableRes val iconRes: Int,
    @ColorInt val badgeBgLight: Int,
    @ColorInt val badgeBgDark: Int,
) {
    @ColorInt
    fun badgeBg(isDark: Boolean): Int = if (isDark) badgeBgDark else badgeBgLight
}

internal enum class UserBentoMetricKind {
    WORKS,
    FOLLOWING,
    MYPIXIV,
    PUBLIC_BOOKMARKS,
    COMMUNITY_FOLLOWING,
    COMMUNITY_FOLLOWERS,
}

internal data class UserBentoMetric(
    val kind: UserBentoMetricKind,
    val count: Int,
)

internal data class UserSemanticPillPalette(
    @ColorInt val fill: Int,
    @ColorInt val stroke: Int,
    @ColorInt val text: Int,
)

/**
 * Pure formatting, data-aggregation, and contrast-verified visual helpers for
 * Variant A (Editorial Bento Gallery) on [UserActivityV3] & [UserV3InfoFragment].
 */
internal object UserProfileV3Helper {

    /**
     * Compact numeric display for Tab counts & high-volume Bento metrics:
     * - 0..999 -> exact integer (`747`)
     * - 1,000..9,999 -> `1.6k` (drops trailing `.0`, so `2,000` -> `2k`)
     * - 10,000+ -> `12k`
     */
    fun formatCompactShort(count: Int): String {
        val safe = count.coerceAtLeast(0)
        return when {
            safe < 1_000 -> safe.toString()
            safe < 10_000 -> {
                val tenths = (safe / 100)
                val whole = tenths / 10
                val frac = tenths % 10
                if (frac == 0) "${whole}k" else "$whole.${frac}k"
            }
            else -> "${safe / 1_000}k"
        }
    }

    /**
     * Metric Bento number display: exact grouped digits up to 9,999 (`2,719`),
     * compact `k` format from 10,000+ (`12.4k`) so 4-column Bento never truncates.
     */
    fun formatMetricValue(count: Int, locale: Locale = Locale.getDefault()): String {
        val safe = count.coerceAtLeast(0)
        return if (safe < 10_000) {
            NumberFormat.getIntegerInstance(locale).format(safe)
        } else {
            val tenths = safe / 100
            val whole = tenths / 10
            val frac = tenths % 10
            if (frac == 0) "${whole}k" else "$whole.${frac}k"
        }
    }

    /**
     * Computes the balanced 4-cell Bento metric strip while preserving every business metric:
     * - Non-self without community activity: Works | Following | MyPixiv | Public Bookmarks
     * - Non-self with community activity: Works | Following | MyPixiv | Community Followers
     *   (Public Bookmarks remains visible on the Collection tab)
     * - Self with community summary: Following | MyPixiv | Community Following | Community Followers
     *   (Works & Bookmarks remain visible on the tabs)
     * - Self without community (Lite / offline): Works | Following | MyPixiv | Public Bookmarks
     */
    fun buildBentoMetrics(
        isSelf: Boolean,
        totalWorks: Int,
        totalFollowing: Int,
        totalMypixiv: Int,
        totalPublicBookmarks: Int,
        community: UserCommunitySummary?,
    ): List<UserBentoMetric> {
        val hasCommunityActivity = community != null && (
            community.followerCount > 0 ||
                community.artlistCount > 0 ||
                community.plazaPostCount > 0
            )
        return when {
            isSelf && community != null -> listOf(
                UserBentoMetric(UserBentoMetricKind.FOLLOWING, totalFollowing),
                UserBentoMetric(UserBentoMetricKind.MYPIXIV, totalMypixiv),
                UserBentoMetric(UserBentoMetricKind.COMMUNITY_FOLLOWING, community.followingCount),
                UserBentoMetric(UserBentoMetricKind.COMMUNITY_FOLLOWERS, community.followerCount),
            )
            !isSelf && hasCommunityActivity -> listOf(
                UserBentoMetric(UserBentoMetricKind.WORKS, totalWorks),
                UserBentoMetric(UserBentoMetricKind.FOLLOWING, totalFollowing),
                UserBentoMetric(UserBentoMetricKind.MYPIXIV, totalMypixiv),
                UserBentoMetric(UserBentoMetricKind.COMMUNITY_FOLLOWERS, community!!.followerCount),
            )
            else -> listOf(
                UserBentoMetric(UserBentoMetricKind.WORKS, totalWorks),
                UserBentoMetric(UserBentoMetricKind.FOLLOWING, totalFollowing),
                UserBentoMetric(UserBentoMetricKind.MYPIXIV, totalMypixiv),
                UserBentoMetric(UserBentoMetricKind.PUBLIC_BOOKMARKS, totalPublicBookmarks),
            )
        }
    }

    /** Picks the smart default ajax category for the top-right artist tag search button. */
    fun pickTagSearchCategory(
        activeTabName: String?,
        totalIllusts: Int,
        totalManga: Int,
        totalNovels: Int,
    ): String = when (activeTabName) {
        "MANGA", "MANGA_SERIES" -> UserTagSearchSheet.CATEGORY_MANGA
        "NOVEL", "NOVEL_SERIES" -> UserTagSearchSheet.CATEGORY_NOVELS
        "ILLUST" -> UserTagSearchSheet.CATEGORY_ILLUSTS
        else -> when {
            totalIllusts > 0 -> UserTagSearchSheet.CATEGORY_ILLUSTS
            totalManga > 0 -> UserTagSearchSheet.CATEGORY_MANGA
            totalNovels > 0 -> UserTagSearchSheet.CATEGORY_NOVELS
            else -> UserTagSearchSheet.CATEGORY_ILLUSTS
        }
    }

    /**
     * Collects and deduplicates all social links from App API [ProfileBean] and
     * supplementary Web API [WebUserDetail] in stable display order.
     */
    fun collectSocialLinks(
        profile: ProfileBean?,
        webDetail: WebUserDetail?,
    ): List<UserSocialLink> {
        val result = ArrayList<UserSocialLink>()
        val seen = HashSet<String>()

        fun add(platformKey: String, label: String, rawUrl: String?) {
            val url = rawUrl?.trim().orEmpty()
            if (url.isEmpty()) return
            val normalizedKey = platformKey.trim().lowercase(Locale.ROOT)
            val dedupByUrl = url.lowercase(Locale.ROOT).trimEnd('/')
            val dedupKey = "$normalizedKey:$dedupByUrl"
            if (!seen.add(dedupKey) || !seen.add("url:$dedupByUrl")) return
            result.add(
                UserSocialLink(
                    platformKey = normalizedKey,
                    label = label.ifBlank { prettySocialPlatform(normalizedKey) },
                    platformName = prettySocialPlatform(normalizedKey),
                    url = url,
                    hostHint = extractHostHint(url),
                ),
            )
        }

        if (profile != null) {
            val twitterLabel = profile.twitter_account?.takeIf { it.isNotBlank() }?.let { "@$it" }
                ?: "X (Twitter)"
            add("twitter", twitterLabel, profile.twitter_url)
            add("webpage", extractHostHint(profile.webpage.orEmpty()).ifBlank { "Website" }, profile.webpage)
            add("pawoo", "Pawoo", profile.pawoo_url)
        }

        webDetail?.social?.forEach { (platform, link) ->
            val url = link.url ?: return@forEach
            val pretty = prettySocialPlatform(platform)
            val host = extractHostHint(url)
            add(platform, if (host.isNotBlank() && pretty == "Website") host else pretty, url)
        }
        webDetail?.webpage?.takeIf { it.isNotBlank() }?.let { url ->
            add("webpage", extractHostHint(url).ifBlank { "Website" }, url)
        }

        return result
    }

    fun prettySocialPlatform(platformKey: String): String = when (platformKey.lowercase(Locale.ROOT)) {
        "twitter", "x" -> "X (Twitter)"
        "youtube" -> "YouTube"
        "tiktok" -> "TikTok"
        "linkedin" -> "LinkedIn"
        "github" -> "GitHub"
        "instagram" -> "Instagram"
        "facebook" -> "Facebook"
        "spotify" -> "Spotify"
        "pawoo" -> "Pawoo"
        "webpage", "website" -> "Website"
        else -> platformKey.replaceFirstChar {
            if (it.isLowerCase()) it.titlecase(Locale.ROOT) else it.toString()
        }
    }

    fun extractHostHint(rawUrl: String): String {
        if (rawUrl.isBlank()) return ""
        return runCatching {
            val uri = URI(rawUrl.trim())
            val host = uri.host?.removePrefix("www.") ?: ""
            val path = uri.path?.trimEnd('/') ?: ""
            when {
                host.isBlank() -> rawUrl.removePrefix("https://").removePrefix("http://").trimEnd('/')
                path.isNotBlank() && path.length <= 24 -> "$host$path"
                else -> host
            }
        }.getOrElse {
            rawUrl.removePrefix("https://").removePrefix("http://").trimEnd('/')
        }
    }

    fun socialStyle(platformKey: String): UserSocialStyle = when (platformKey.lowercase(Locale.ROOT)) {
        "instagram" -> UserSocialStyle(R.drawable.ic_v3_social_instagram, 0xFFFDE4F3.toInt(), 0xFF422136.toInt())
        "facebook" -> UserSocialStyle(R.drawable.ic_v3_social_facebook, 0xFFDBF2FE.toInt(), 0xFF1F3448.toInt())
        "twitter", "x" -> UserSocialStyle(R.drawable.ic_v3_social_twitter, 0xFFEAEAEF.toInt(), 0xFF2B2B36.toInt())
        "youtube" -> UserSocialStyle(R.drawable.ic_v3_social_youtube, 0xFFFFE4E2.toInt(), 0xFF462220.toInt())
        "tiktok" -> UserSocialStyle(R.drawable.ic_v3_social_tiktok, 0xFFEAEAEF.toInt(), 0xFF2B2B36.toInt())
        "linkedin" -> UserSocialStyle(R.drawable.ic_v3_social_linkedin, 0xFFE0EFFF.toInt(), 0xFF1F3047.toInt())
        "spotify" -> UserSocialStyle(R.drawable.ic_v3_social_spotify, 0xFFD5EDC2.toInt(), 0xFF213825.toInt())
        else -> UserSocialStyle(R.drawable.ic_v3_social_link, 0xFFEBE4F5.toInt(), 0xFF2C273A.toInt())
    }

    // ── Contrast-verified semantic pill palettes (WCAG AA >= 4.5:1 day & night) ──

    fun officialPillPalette(isDark: Boolean): UserSemanticPillPalette = if (isDark) {
        UserSemanticPillPalette(
            fill = 0x2B4EA8FF,
            stroke = 0x454EA8FF,
            text = 0xFF9BD0FF.toInt(),
        )
    } else {
        UserSemanticPillPalette(
            fill = 0xFFE2F1FF.toInt(),
            stroke = 0xFFBADDFB.toInt(),
            text = 0xFF0058A3.toInt(),
        )
    }

    fun premiumPillPalette(isDark: Boolean): UserSemanticPillPalette = if (isDark) {
        UserSemanticPillPalette(
            fill = 0x29FFC845,
            stroke = 0x45FFC845,
            text = 0xFFFFE08A.toInt(),
        )
    } else {
        UserSemanticPillPalette(
            fill = 0xFFFFF4D6.toInt(),
            stroke = 0xFFEBD292.toInt(),
            text = 0xFF7D5300.toInt(),
        )
    }

    fun requestPillPalette(isDark: Boolean): UserSemanticPillPalette = if (isDark) {
        UserSemanticPillPalette(
            fill = 0x292DD4A8,
            stroke = 0x452DD4A8,
            text = 0xFF8EF0D2.toInt(),
        )
    } else {
        UserSemanticPillPalette(
            fill = 0xFFE6F4EC.toInt(),
            stroke = 0xFFBCE1CB.toInt(),
            text = 0xFF1A6B45.toInt(),
        )
    }

    fun dangerBannerPalette(isDark: Boolean): UserSemanticPillPalette = if (isDark) {
        UserSemanticPillPalette(
            fill = 0xFF331B20.toInt(),
            stroke = 0x4DFF6369,
            text = 0xFFFFB2B9.toInt(),
        )
    } else {
        UserSemanticPillPalette(
            fill = 0xFFFDE9EB.toInt(),
            stroke = 0x3DE5484D,
            text = 0xFFA93443.toInt(),
        )
    }

    fun pillDrawable(
        radiusPx: Float,
        @ColorInt fill: Int,
        @ColorInt stroke: Int,
        strokePx: Int,
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = radiusPx
        setColor(fill)
        if (strokePx > 0 && Color.alpha(stroke) > 0) {
            setStroke(strokePx, stroke)
        }
    }

    /**
     * 28dp top-rounded editorial floating sheet sitting over the bottom edge of the Banner,
     * with a very soft top ambient tint wash derived from [V3Palette.primary].
     */
    fun floatingSheetBackground(
        context: Context,
        palette: V3Palette,
        @ColorInt bgColor: Int,
    ): LayerDrawable {
        val topR = context.dpF(28f)
        val radii = floatArrayOf(topR, topR, topR, topR, 0f, 0f, 0f, 0f)
        val base = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadii = radii
            setColor(bgColor)
        }
        val tintTop = ColorUtils.compositeColors(
            V3Palette.withAlpha(palette.primary, if (palette.isDark) 0.08f else 0.06f),
            bgColor,
        )
        val wash = GradientDrawable(
            GradientDrawable.Orientation.TOP_BOTTOM,
            intArrayOf(tintTop, ColorUtils.setAlphaComponent(bgColor, 0)),
        ).apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadii = radii
        }
        val border = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadii = radii
            setColor(Color.TRANSPARENT)
            setStroke(context.hairlinePx(), palette.cardHairline)
        }
        return LayerDrawable(arrayOf(base, wash, border)).apply {
            // Restrict wash to top ~120dp visually via inset bottom=0 (gradient smoothly reaches transparent)
            setLayerInset(2, -context.hairlinePx(), 0, -context.hairlinePx(), -context.hairlinePx())
        }
    }

    /** Theme accent bar (`3.5dp × 14dp` pill) for V3 section headers in Info tab. */
    fun sectionAccentBar(context: Context, palette: V3Palette): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = context.dpF(999f)
            setColor(palette.textAccent)
        }
}
