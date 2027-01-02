package ceui.pixiv.chat.ui

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.ContextThemeWrapper
import android.view.View
import androidx.core.graphics.ColorUtils
import ceui.lisa.R
import ceui.lisa.utils.Params
import ceui.loxia.ImageUrls
import ceui.loxia.User
import ceui.pixiv.api.model.Illust
import ceui.pixiv.api.model.Profile
import ceui.pixiv.api.model.UserResponse
import ceui.pixiv.sticker.Sticker
import ceui.pixiv.sticker.StickerMedia
import ceui.pixiv.ui.navigation.drawer.DrawerGatesSource
import ceui.pixiv.witstudio.theme.V3Palette
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ChatWelcomeModelTest {

    @Test
    fun `resolveRoomKind distinguishes global, developer feedback, and peer dm`() {
        assertEquals(ChatWelcomeRoomKind.GLOBAL_ROOM, ChatWelcomeModel.resolveRoomKind(null))
        assertEquals(ChatWelcomeRoomKind.GLOBAL_ROOM, ChatWelcomeModel.resolveRoomKind(0L))
        assertEquals(ChatWelcomeRoomKind.GLOBAL_ROOM, ChatWelcomeModel.resolveRoomKind(-1L))
        assertEquals(
            ChatWelcomeRoomKind.DEVELOPER_FEEDBACK,
            ChatWelcomeModel.resolveRoomKind(DrawerGatesSource.DEVELOPER_UID),
        )
        assertEquals(ChatWelcomeRoomKind.PEER_DM, ChatWelcomeModel.resolveRoomKind(123456L))
    }

    @Test
    fun `fromUserResponse formats creator stats, identity, and collapsed bio`() {
        val user = User(
            id = 42001L,
            name = "  FFFKKK  ",
            account = "@fffkkk",
            comment = "Line one\r\n\r\n  Line two   here  ",
            profile_image_urls = ImageUrls(medium = "https://i.pximg.net/user/avatar.jpg"),
            is_followed = true,
            is_accept_request = true,
        )
        val profile = Profile(
            background_image_url = "https://i.pximg.net/user/bg.jpg",
            total_illusts = 18,
            total_manga = 2,
            total_novels = 1,
            total_follow_users = 150,
            total_illust_bookmarks_public = 1_640,
            is_premium = true,
        )
        val snapshot = ChatWelcomeModel.fromUserResponse(
            peerUid = 42001L,
            response = UserResponse(profile = profile, user = user),
        )

        assertEquals("FFFKKK", snapshot.displayName)
        assertEquals("@fffkkk", snapshot.handle)
        assertEquals("https://i.pximg.net/user/avatar.jpg", snapshot.avatarUrl)
        assertEquals("https://i.pximg.net/user/bg.jpg", snapshot.bannerUrl)
        assertEquals("Line one · Line two here", snapshot.bio)
        assertTrue(snapshot.isPremium)
        assertTrue(snapshot.isAcceptRequest)
        assertTrue(snapshot.hasWorks)
        assertEquals(true, snapshot.isFollowed)
        assertEquals(
            listOf(
                ChatWelcomeStat(ChatStatKind.WORKS, 21),
                ChatWelcomeStat(ChatStatKind.FOLLOWING, 150),
                ChatWelcomeStat(ChatStatKind.BOOKMARKS, 1_640),
            ),
            snapshot.stats,
        )
    }

    @Test
    fun `buildStats suppresses all-zero strip and omits zero works for viewers`() {
        val emptyProfile = Profile(
            total_illusts = 0,
            total_manga = 0,
            total_novels = 0,
            total_follow_users = 0,
            total_illust_bookmarks_public = 0,
        )
        assertTrue(ChatWelcomeModel.buildStats(emptyProfile, totalWorks = 0).isEmpty())

        val viewerProfile = Profile(
            total_illusts = 0,
            total_manga = 0,
            total_novels = 0,
            total_follow_users = 42,
            total_illust_bookmarks_public = 310,
        )
        assertEquals(
            listOf(
                ChatWelcomeStat(ChatStatKind.FOLLOWING, 42),
                ChatWelcomeStat(ChatStatKind.BOOKMARKS, 310),
            ),
            ChatWelcomeModel.buildStats(viewerProfile, totalWorks = 0),
        )
    }

    @Test
    fun `sanitizeBio trims, collapses whitespace, and caps long text`() {
        assertNull(ChatWelcomeModel.sanitizeBio("   \n\t  "))
        val longBio = "a".repeat(200)
        val sanitized = ChatWelcomeModel.sanitizeBio(longBio)!!
        assertEquals(140, sanitized.length)
        assertTrue(sanitized.endsWith("…"))
    }

    @Test
    fun `formatIdentityLine and formatToolbarSubtitle handle every room variant`() {
        assertEquals("@fffkkk · UID 99", ChatWelcomeModel.formatIdentityLine("@fffkkk", 99L))
        assertEquals("UID 99", ChatWelcomeModel.formatIdentityLine(null, 99L))

        assertEquals(
            "公开聊天室",
            ChatWelcomeModel.formatToolbarSubtitle(
                kind = ChatWelcomeRoomKind.GLOBAL_ROOM,
                handle = null,
                uid = null,
                developerLabel = "开发者",
                globalLabel = "公开聊天室",
                globalClosedLabel = "已暂停发言",
                globalSendClosed = false,
            ),
        )
        assertEquals(
            "已暂停发言",
            ChatWelcomeModel.formatToolbarSubtitle(
                kind = ChatWelcomeRoomKind.GLOBAL_ROOM,
                handle = null,
                uid = null,
                developerLabel = "开发者",
                globalLabel = "公开聊天室",
                globalClosedLabel = "已暂停发言",
                globalSendClosed = true,
            ),
        )
        assertEquals(
            "开发者 · @meppoi",
            ChatWelcomeModel.formatToolbarSubtitle(
                kind = ChatWelcomeRoomKind.DEVELOPER_FEEDBACK,
                handle = "@meppoi",
                uid = DrawerGatesSource.DEVELOPER_UID,
                developerLabel = "开发者",
                globalLabel = "公开聊天室",
                globalClosedLabel = "已暂停发言",
                globalSendClosed = false,
            ),
        )
        assertEquals(
            "@fffkkk",
            ChatWelcomeModel.formatToolbarSubtitle(
                kind = ChatWelcomeRoomKind.PEER_DM,
                handle = "@fffkkk",
                uid = 123L,
                developerLabel = "开发者",
                globalLabel = "公开聊天室",
                globalClosedLabel = "已暂停发言",
                globalSendClosed = false,
            ),
        )
    }

    @Test
    fun `formatCompactCount matches V3 metric formatting`() {
        assertEquals("0", ChatWelcomeModel.formatCompactCount(-3))
        assertEquals("0", ChatWelcomeModel.formatCompactCount(0))
        assertEquals("999", ChatWelcomeModel.formatCompactCount(999))
        assertEquals("1k", ChatWelcomeModel.formatCompactCount(1_000))
        assertEquals("1.6k", ChatWelcomeModel.formatCompactCount(1_640))
        assertEquals("2k", ChatWelcomeModel.formatCompactCount(2_049))
        assertEquals("12k", ChatWelcomeModel.formatCompactCount(12_500))
    }

    @Test
    fun `pickSafePreviewWorks filters R18, high sanity, muted, and duplicates`() {
        fun sample(
            id: Long,
            xRestrict: Int = 0,
            sanity: Int = 2,
            visible: Boolean = true,
            thumb: String? = "https://i.pximg.net/$id.jpg",
        ) = Illust(
            id = id,
            title = "Work $id",
            x_restrict = xRestrict,
            sanity_level = sanity,
            visible = visible,
            image_urls = thumb?.let { ImageUrls(square_medium = it) },
        )

        val candidates = listOf(
            sample(1, xRestrict = 1), // R-18 -> rejected
            sample(2, sanity = 6), // high sanity -> rejected
            sample(3, visible = false), // unavailable -> rejected
            sample(4, thumb = null), // missing URL -> rejected
            sample(5), // blocked by predicate -> rejected
            sample(6),
            sample(6), // duplicate -> ignored
            sample(7),
            sample(8),
            sample(9), // exceeds limit=3
        )

        val picked = ChatWelcomeModel.pickSafePreviewWorks(
            candidates = candidates,
            isAllowed = { it.id != 5L },
        )
        assertEquals(listOf(6L, 7L, 8L), picked.map { it.illustId })
    }

    @Test
    fun `pickGreetingStickers prioritizes greeting keywords and fills deterministically`() {
        fun sticker(id: Long, name: String) = Sticker(
            stickerId = id,
            name = name,
            media = StickerMedia(baseUrl = "", resourceList = emptyList()),
        )

        val catalog = listOf(
            sticker(1, "sleep"),
            sticker(2, "cry"),
            sticker(3, "wave_hi"),
            sticker(4, "angry"),
            sticker(5, "你好呀"),
            sticker(6, "thinking"),
        )
        val picked = ChatWelcomeModel.pickGreetingStickers(catalog, limit = 4)
        assertEquals(listOf(3L, 5L, 1L, 2L), picked.map { it.stickerId })
    }

    @Test
    fun `monogramOf extracts uppercase first char with safe fallback`() {
        assertEquals("F", ChatWelcomeModel.monogramOf("fffkkk"))
        assertEquals("画", ChatWelcomeModel.monogramOf("  画师 "))
        assertEquals("?", ChatWelcomeModel.monogramOf("   "))
        assertEquals("?", ChatWelcomeModel.monogramOf(null))
    }

    @Test
    fun `welcome chips and badges maintain WCAG AA contrast across extreme V3 palettes`() {
        val primaries = intArrayOf(
            0xFFFF7A9C.toInt(), // Cherry Pink (user screenshot)
            0xFF686BDD.toInt(), // Indigo Purple
            0xFFFEE65E.toInt(), // Summer Yellow (high luminance edge case)
            0xFF4CAF50.toInt(), // Green
            0xFFFFFFFF.toInt(), // Custom near-white edge case
            0xFF03D0BF.toInt(), // Teal
        )
        for (primary in primaries) {
            for (isDark in listOf(false, true)) {
                val palette = V3Palette(primary, isDark)
                val chipBg = ColorUtils.compositeColors(palette.alpha10, palette.cardFill)
                val badgeBg = ColorUtils.compositeColors(palette.alpha15, palette.cardFill)
                val chipContrast = ColorUtils.calculateContrast(palette.textTagAux, chipBg)
                val badgeContrast = ColorUtils.calculateContrast(palette.textTagAux, badgeBg)
                val accentContrast = ColorUtils.calculateContrast(palette.textAccent, palette.cardFill)
                assertTrue(
                    "Chip contrast failed for primary=${Integer.toHexString(primary)} isDark=$isDark: $chipContrast",
                    chipContrast >= 4.5,
                )
                assertTrue(
                    "Badge contrast failed for primary=${Integer.toHexString(primary)} isDark=$isDark: $badgeContrast",
                    badgeContrast >= 4.5,
                )
                assertTrue(
                    "Accent contrast failed for primary=${Integer.toHexString(primary)} isDark=$isDark: $accentContrast",
                    accentContrast >= 4.5,
                )
            }
        }
    }

    @Test
    fun `preferredVisualWorkType falls back to manga for manga-only creators`() {
        assertNull(ChatWelcomeModel.preferredVisualWorkType(null))
        assertNull(ChatWelcomeModel.preferredVisualWorkType(Profile(total_illusts = 0, total_manga = 0)))
        assertEquals(
            Params.TYPE_ILLUST,
            ChatWelcomeModel.preferredVisualWorkType(Profile(total_illusts = 5, total_manga = 3)),
        )
        assertEquals(
            Params.TYPE_MANGA,
            ChatWelcomeModel.preferredVisualWorkType(Profile(total_illusts = 0, total_manga = 12)),
        )
    }

    @Test
    fun `ensureBadgeContrast enforces WCAG AA for v3_blue and v3_green badges in light and dark modes`() {
        val lightBlue = 0xFF2B6FCC.toInt()
        val lightGreen = 0xFF1DA88A.toInt()
        val darkBlue = 0xFF3D8BFD.toInt()
        val darkGreen = 0xFF2DD4A8.toInt()
        val primaries = intArrayOf(
            0xFFFF7A9C.toInt(),
            0xFFFEE65E.toInt(),
            0xFFFFFFFF.toInt(),
            0xFF686BDD.toInt(),
        )
        for (primary in primaries) {
            val lightPalette = V3Palette(primary, isDark = false)
            for (raw in intArrayOf(lightBlue, lightGreen)) {
                val bg = ColorUtils.compositeColors(V3Palette.withAlpha(raw, 0.14f), lightPalette.cardFill)
                val fg = ChatWelcomeModel.ensureBadgeContrast(raw, bg, goLighter = false)
                assertTrue(
                    "Light badge contrast < 4.5 for ${Integer.toHexString(raw)}",
                    ColorUtils.calculateContrast(fg, bg) >= 4.5,
                )
            }
            val darkPalette = V3Palette(primary, isDark = true)
            for (raw in intArrayOf(darkBlue, darkGreen)) {
                val bg = ColorUtils.compositeColors(V3Palette.withAlpha(raw, 0.14f), darkPalette.cardFill)
                val fg = ChatWelcomeModel.ensureBadgeContrast(raw, bg, goLighter = true)
                assertTrue(
                    "Dark badge contrast < 4.5 for ${Integer.toHexString(raw)}",
                    ColorUtils.calculateContrast(fg, bg) >= 4.5,
                )
            }
        }
    }

    @Test
    fun `ChatCanvasBackgroundView and ChatEmptyWelcomeView measure, layout, and draw cleanly`() {
        val ctx = ContextThemeWrapper(RuntimeEnvironment.getApplication(), R.style.AppTheme_Index1)

        val backdrop = ChatCanvasBackgroundView(ctx)
        backdrop.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
        )
        backdrop.layout(0, 0, 1080, 1920)
        val bitmap = Bitmap.createBitmap(1080, 1920, Bitmap.Config.ARGB_8888)
        backdrop.draw(Canvas(bitmap))
        bitmap.recycle()

        var promptCaptured: String? = null
        val noopCallbacks = object : ChatEmptyWelcomeView.Callbacks {
            override fun onOpenProfile() = Unit
            override fun onToggleFollow(anchor: View) = Unit
            override fun onLongPressFollow(anchor: View) = Unit
            override fun onOpenIllust(illustId: Long) = Unit
            override fun onSelectPrompt(text: String) {
                promptCaptured = text
            }
            override fun onSendSticker(stickerId: Long) = Unit
            override fun onOpenStickerPanel() = Unit
            override fun onPickPhotos() = Unit
            override fun onBlankAreaTap() = Unit
        }

        val dmWelcome = ChatEmptyWelcomeView(ctx, ChatWelcomeRoomKind.PEER_DM, noopCallbacks)
        dmWelcome.bindPeer(
            ChatWelcomeModel.fromUserResponse(
                peerUid = 778899L,
                response = UserResponse(
                    user = User(id = 778899L, name = "FFFKKK", account = "fffkkk", comment = "Hello Pixiv"),
                    profile = Profile(total_follow_users = 12, total_illust_bookmarks_public = 88),
                ),
            ),
        )
        dmWelcome.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY),
        )
        dmWelcome.layout(0, 0, 1080, 1600)
        assertTrue(dmWelcome.measuredHeight == 1600)
        assertFalse(promptCaptured != null)

        val globalWelcome = ChatEmptyWelcomeView(ctx, ChatWelcomeRoomKind.GLOBAL_ROOM, noopCallbacks)
        globalWelcome.setComposerAvailability(canSendSticker = true, canSendPhotos = true, globalClosed = true)
        globalWelcome.measure(
            View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1600, View.MeasureSpec.EXACTLY),
        )
        globalWelcome.layout(0, 0, 1080, 1600)
        assertTrue(globalWelcome.measuredHeight == 1600)
    }
}
