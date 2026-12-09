package ceui.pixiv.ui.common

import android.view.LayoutInflater
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import androidx.fragment.app.FragmentActivity
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.pixiv.ui.comments.applyV3CommentAccents
import com.bumptech.glide.Glide
import com.bumptech.glide.GlideBuilder
import com.github.panpf.zoomimage.GlideZoomImageView
import com.google.android.material.imageview.ShapeableImageView
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.android.controller.ActivityController
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = ShapeableImageViewMigrationTest.TestApplication::class)
class ShapeableImageViewMigrationTest {

    class TestApplication : Shaft() {
        override fun onCreate() = Unit
    }

    private lateinit var controller: ActivityController<FragmentActivity>
    private lateinit var activity: FragmentActivity

    @Before
    fun setUp() {
        Glide.init(RuntimeEnvironment.getApplication(), GlideBuilder())
        controller = Robolectric.buildActivity(FragmentActivity::class.java)
        controller.get().setTheme(R.style.AppTheme)
        controller.setup()
        activity = controller.get()
    }

    @After
    fun tearDown() {
        controller.pause().stop().destroy()
        Glide.tearDown()
    }

    @Test
    fun `migrated CircleImageView and RoundImageView layouts inflate as ShapeableImageView`() {
        val inflater = LayoutInflater.from(activity)
        val parent = FrameLayout(activity)

        val commentRoot = inflater.inflate(R.layout.cell_comment, parent, false)
        val avatar = commentRoot.findViewById<ShapeableImageView>(R.id.user_icon)
        assertNotNull(avatar)
        assertEquals(ImageView.ScaleType.CENTER_CROP, avatar.scaleType)
        assertTrue("bordered avatar must have positive strokeWidth", avatar.strokeWidth > 0f)
        assertTrue("bordered avatar must pad by >= half strokeWidth", avatar.paddingLeft >= avatar.strokeWidth / 2f - 1f)
        assertNotNull("strokeColor must be explicitly defined", avatar.strokeColor)

        val stamp = commentRoot.findViewById<ShapeableImageView>(R.id.comment_stamp)
        assertNotNull(stamp)
        assertNotNull(stamp.strokeColor)

        val coverRoot = inflater.inflate(R.layout.activity_cover, parent, false)
        val coverAvatar = coverRoot.findViewById<ShapeableImageView>(R.id.user_head)
        assertNotNull(coverAvatar)
        assertEquals(ImageView.ScaleType.CENTER_CROP, coverAvatar.scaleType)
        assertTrue(coverAvatar.strokeWidth > 0f)
        assertNotNull(coverAvatar.strokeColor)

        val notificationRoot = inflater.inflate(R.layout.cell_notification, parent, false)
        val notifAvatar = notificationRoot.findViewById<ShapeableImageView>(R.id.left_avatar)
        val notifThumb = notificationRoot.findViewById<ShapeableImageView>(R.id.right_thumb)
        assertNotNull(notifAvatar)
        assertNotNull(notifThumb)
        assertEquals(ImageView.ScaleType.CENTER_CROP, notifThumb.scaleType)
        assertNotNull(notifThumb.strokeColor)

        val corpusRoot = inflater.inflate(R.layout.cell_item_corpus_tag, parent, false)
        assertNotNull(corpusRoot.findViewById<ShapeableImageView>(R.id.illust_1))
        assertNotNull(corpusRoot.findViewById<ShapeableImageView>(R.id.illust_2))
        assertNotNull(corpusRoot.findViewById<ShapeableImageView>(R.id.illust_3))

        val novelMarkersRoot = inflater.inflate(R.layout.recy_novel_markers, parent, false)
        assertNotNull(novelMarkersRoot.findViewById<ShapeableImageView>(R.id.cover))
        val markerAvatar = novelMarkersRoot.findViewById<ShapeableImageView>(R.id.user_head)
        assertNotNull(markerAvatar)
        assertEquals(ImageView.ScaleType.CENTER_CROP, markerAvatar.scaleType)
    }

    @Test
    fun `applyV3CommentAccents updates ShapeableImageView strokeColor`() {
        val avatar = ShapeableImageView(activity)
        val badge = TextView(activity)
        val reply = TextView(activity)

        applyV3CommentAccents(activity, isAuthor = false, avatar = avatar, badge = badge, reply = reply)
        val normalColor = avatar.strokeColor?.defaultColor

        applyV3CommentAccents(activity, isAuthor = true, avatar = avatar, badge = badge, reply = reply)
        val authorColor = avatar.strokeColor?.defaultColor

        assertEquals(activity.getColor(R.color.v3_border_2), normalColor)
        assertTrue(authorColor != null && authorColor != normalColor)
    }

    @Test
    fun `migrated ZoomImage layouts inflate as GlideZoomImageView`() {
        val inflater = LayoutInflater.from(activity)
        val parent = FrameLayout(activity)

        val detail = inflater.inflate(R.layout.fragment_image_detail, parent, false)
        assertNotNull(detail.findViewById<GlideZoomImageView>(R.id.image))

        val comic = inflater.inflate(R.layout.cell_comic_page, parent, false)
        assertNotNull(comic.findViewById<GlideZoomImageView>(R.id.image))

        val rembg = inflater.inflate(R.layout.fragment_rembg_preview, parent, false)
        assertNotNull(rembg.findViewById<GlideZoomImageView>(R.id.image_preview))

        val compare = inflater.inflate(R.layout.fragment_upscale_compare, parent, false)
        assertNotNull(compare.findViewById<GlideZoomImageView>(R.id.image_original))
        assertNotNull(compare.findViewById<GlideZoomImageView>(R.id.image_enhanced))

        val dismissTest = inflater.inflate(R.layout.activity_viewer_dismiss_test, parent, false)
        assertNotNull(dismissTest.findViewById<GlideZoomImageView>(R.id.image))
    }
}
