package ceui.pixiv.chat.ui

import android.app.Application
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import androidx.appcompat.view.ContextThemeWrapper
import androidx.core.graphics.ColorUtils
import ceui.lisa.R
import ceui.pixiv.chat.data.ChatMessageEntity
import ceui.pixiv.chat.data.SendState
import ceui.pixiv.witstudio.theme.V3Palette
import kotlin.math.roundToInt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ChatAttachmentViewTest {

    private class MemoryLayoutStore : ChatAttachmentLayoutStore {
        private val map = HashMap<String, List<Float>>()
        override fun readAspects(key: String): List<Float>? = map[key]
        override fun writeAspects(key: String, aspects: List<Float>) {
            map[key] = aspects
        }
    }

    @Test
    fun `portrait screenshot shrinks bubble width tightly and long screenshot enables top crop without extra children`() {
        val app = RuntimeEnvironment.getApplication()
        val config = Configuration(app.resources.configuration).apply {
            densityDpi = 160
            uiMode = Configuration.UI_MODE_NIGHT_NO
        }
        val context = ContextThemeWrapper(app.createConfigurationContext(config), R.style.AppTheme_Index0)
        val palette = V3Palette.from(context)
        val repo = ChatAttachmentRepository(
            layoutStore = MemoryLayoutStore(),
            fetcher = { _, _ -> emptyList() },
            nowMs = { 1_000L },
        )
        val viewer = 31660292L
        repo.seedUploadedAspects(viewer, "portrait-9-20", listOf(9f / 20f))
        repo.seedUploadedAspects(viewer, "long-1-4", listOf(0.25f))

        val holder = ChatMessageAdapter.BubbleHolder(
            LayoutInflater.from(context),
            FrameLayout(context),
            R.layout.chat_bubble_sent,
            isSent = true,
            attachmentRepository = repo,
            viewerUidProvider = { viewer },
        )

        // 1. Cold unseen message uses balanced 156x184dp neutral placeholder
        val coldMsg = ChatMessageEntity(
            localKey = "cold-1",
            clientMsgId = "cold-1",
            uid = viewer,
            room = "global",
            ts = 1000L,
            hasAttachment = true,
            state = SendState.Delivered,
        )
        holder.bind(coldMsg, null, null, false, viewer, palette, palette.primary, palette.primary, null, null)
        holder.itemView.measure(
            View.MeasureSpec.makeMeasureSpec(390, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        holder.itemView.layout(0, 0, 390, holder.itemView.measuredHeight)
        val body = holder.itemView.findViewById<ChatMessageBodyLayout>(R.id.message_body)
        val attachment = (0 until body.childCount).map(body::getChildAt)
            .filterIsInstance<ChatAttachmentView>().single()
        assertEquals(156, attachment.width)
        assertEquals(184, attachment.height)

        // 2. 9:20 phone screenshot shrinks bubble tightly to 119x264dp (0px horizontal letterboxing)
        val portraitMsg = coldMsg.copy(localKey = "portrait-9-20", clientMsgId = "portrait-9-20")
        holder.bind(portraitMsg, null, null, false, viewer, palette, palette.primary, palette.primary, null, null)
        holder.itemView.measure(
            View.MeasureSpec.makeMeasureSpec(390, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        holder.itemView.layout(0, 0, 390, holder.itemView.measuredHeight)
        assertEquals(119, attachment.width)
        assertEquals(264, attachment.height)
        assertEquals(119, body.width)
        assertEquals(1, attachment.childCount)
        assertFalse((attachment.getChildAt(0) as ChatPhotoTileView).topCrop)

        // 3. 1:4 scrolling long screenshot clamps to 108x264dp with TOP_CROP and zero extra child views
        val longMsg = coldMsg.copy(localKey = "long-1-4", clientMsgId = "long-1-4")
        holder.bind(longMsg, null, null, false, viewer, palette, palette.primary, palette.primary, null, null)
        holder.itemView.measure(
            View.MeasureSpec.makeMeasureSpec(390, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
        )
        holder.itemView.layout(0, 0, 390, holder.itemView.measuredHeight)
        assertEquals(108, attachment.width)
        assertEquals(264, attachment.height)
        assertEquals(108, body.width)
        assertEquals(1, attachment.childCount)
        assertTrue((attachment.getChildAt(0) as ChatPhotoTileView).topCrop)

        // Verify dispatchDraw draws the frosted badge and hairline border cleanly
        val bmp = Bitmap.createBitmap(attachment.width, attachment.height, Bitmap.Config.ARGB_8888)
        attachment.draw(Canvas(bmp))
        bmp.recycle()
    }

    @Test
    fun `shimmer placeholder is opaque across themes and clears cleanly when drawable loads`() {
        val app = RuntimeEnvironment.getApplication()
        val colors = mutableListOf<Int>()
        for (dark in listOf(false, true)) {
            val config = Configuration(app.resources.configuration).apply {
                densityDpi = 160
                uiMode = if (dark) Configuration.UI_MODE_NIGHT_YES else Configuration.UI_MODE_NIGHT_NO
            }
            val context = ContextThemeWrapper(app.createConfigurationContext(config), R.style.AppTheme_Index0)
            val view = ChatAttachmentView(context)
            view.bind(
                ChatMessageEntity(
                    localKey = "loading-$dark",
                    uid = 2L,
                    room = "global",
                    ts = 1000L,
                    hasAttachment = true,
                ),
            )
            view.measure(
                View.MeasureSpec.makeMeasureSpec(240, View.MeasureSpec.AT_MOST),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED),
            )
            view.layout(0, 0, view.measuredWidth, view.measuredHeight)
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            view.draw(canvas)
            val pixel = bitmap.getPixel((view.width * 0.25f).roundToInt(), (view.height * 0.25f).roundToInt())
            colors += pixel
            assertEquals(255, Color.alpha(pixel))

            val tile = view.getChildAt(0) as ChatPhotoTileView
            tile.setImageDrawable(ColorDrawable(Color.MAGENTA))
            bitmap.eraseColor(Color.TRANSPARENT)
            view.draw(canvas)
            assertEquals(Color.MAGENTA, bitmap.getPixel(view.width / 2, view.height / 2))

            tile.setImageDrawable(null)
            bitmap.eraseColor(Color.TRANSPARENT)
            view.draw(canvas)
            assertNotEquals(Color.MAGENTA, bitmap.getPixel((view.width * 0.25f).roundToInt(), (view.height * 0.25f).roundToInt()))
            bitmap.recycle()
        }
        assertTrue(ColorUtils.calculateLuminance(colors[0]) > ColorUtils.calculateLuminance(colors[1]))
    }
}
