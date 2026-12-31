package ceui.pixiv.chat.ui

import android.app.Activity
import android.app.Application
import android.graphics.Rect
import android.os.Looper
import android.os.SystemClock
import android.view.LayoutInflater
import android.view.MotionEvent
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.TextView
import androidx.core.view.descendants
import androidx.fragment.app.DialogFragment
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import androidx.recyclerview.widget.RecyclerView
import ceui.lisa.R
import ceui.pixiv.chat.data.ChatMessageEntity
import ceui.pixiv.chat.forward.ChatForwardItem
import ceui.pixiv.chat.forward.ChatForwardRecord
import ceui.pixiv.chat.forward.ForwardTarget
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import retrofit2.HttpException
import retrofit2.Response

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ChatForwardGestureTest {
    @Test
    fun `mode survives recreation only while checked messages exist`() {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java)
        controller.get().setTheme(R.style.AppTheme_Index0)
        controller.setup()
        val manager = controller.get().supportFragmentManager
        ChatForwardModeSheet.newInstance(2, "Title", listOf("A", "B")).showNow(manager, ChatForwardModeSheet.TAG)
        controller.recreate()
        val restored = controller.get().supportFragmentManager
        assertFalse(restored.discardOrphanedForwardDialogs(hasSelection = false, hasCheckedMessages = true))
        assertTrue(restored.findFragmentByTag(ChatForwardModeSheet.TAG) is ChatForwardModeSheet)
        assertTrue(restored.discardOrphanedForwardDialogs(hasSelection = false, hasCheckedMessages = false))
        assertNull(restored.findFragmentByTag(ChatForwardModeSheet.TAG))
    }

    @Test
    fun `restored dialogs require their selection and cannot deliver stale confirmation`() {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java)
        val ctx = controller.get()
        ctx.setTheme(R.style.AppTheme_Index0)
        controller.setup()
        val host = PreviewHost()
        ctx.supportFragmentManager.beginTransaction().add(host, "host").commitNow()
        val manager = host.childFragmentManager
        DialogFragment().showNow(manager, ChatForwardTargetSheet.FRAGMENT_TAG)
        val confirm = ChatForwardConfirmDialog.newInstance(listOf(ForwardTarget.Global("Public")), "Title", listOf("text"), 1)
        confirm.showNow(manager, ChatForwardConfirmDialog.TAG)
        assertFalse(manager.discardOrphanedForwardDialogs(hasSelection = true))
        assertTrue(confirm.isAdded)
        manager.setFragmentResult(ChatForwardConfirmDialog.REQUEST_KEY, android.os.Bundle())
        assertTrue(manager.discardOrphanedForwardDialogs(hasSelection = false))
        assertNull(manager.findFragmentByTag(ChatForwardTargetSheet.FRAGMENT_TAG))
        assertNull(manager.findFragmentByTag(ChatForwardConfirmDialog.TAG))
        manager.setFragmentResultListener(ChatForwardConfirmDialog.REQUEST_KEY, host) { _, _ ->
            throw AssertionError("A stale confirmation reached the new selection")
        }
    }

    @Test
    fun `network outages are distinct from expired records`() {
        fun http(code: Int) = HttpException(Response.error<Unit>(code, "".toResponseBody()))
        assertTrue(http(404).recordUnavailable())
        assertTrue(http(410).recordUnavailable())
        assertFalse(http(503).recordUnavailable())
        assertFalse(SocketTimeoutException().recordUnavailable())
    }

    @Test
    @Config(qualifiers = "w320dp-h540dp-night")
    fun `a public room beyond the avatar stack still requires explicit public confirmation`() {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java)
        val ctx = controller.get()
        ctx.setTheme(R.style.AppTheme_Index0)
        controller.setup()
        val people = (1L..4L).map { ForwardTarget.DirectMessage(it, "Recipient $it") }
        val global = ForwardTarget.Global("Public room")
        val dialog = ChatForwardConfirmDialog.newInstance(people + global, "Messages", listOf("text"), 1)
        dialog.showNow(ctx.supportFragmentManager, "confirm")
        val root = dialog.requireDialog().window!!.decorView as ViewGroup
        val labels = root.descendants.filterIsInstance<TextView>().map { it.text.toString() }.toList()
        assertTrue(labels.any { it.contains(global.title) && it.contains(people.first().title) })
        assertTrue(ctx.getString(R.string.chat_forward_public_warning) in labels)
        assertTrue(ctx.getString(R.string.chat_forward_send_public) in labels)
        dialog.dismissNow()
        val privateOnly = ChatForwardConfirmDialog.newInstance(people, "Messages", listOf("text"), 1)
        privateOnly.showNow(ctx.supportFragmentManager, "private")
        val privateRoot = privateOnly.requireDialog().window!!.decorView as ViewGroup
        assertTrue(
            privateRoot.descendants.filterIsInstance<TextView>().none {
                it.text.toString() == ctx.getString(R.string.chat_forward_public_warning)
            }
        )
        privateOnly.dismissNow()
    }

    class PreviewHost : Fragment(), ForwardPreviewHost {
        override fun forwardPreviewAdapter(): RecyclerView.Adapter<*> {
            val items = List(100) { ChatForwardItem(1, "A", 1000L + it, "完整内容 $it") }
            return ChatForwardDetailFragment.previewAdapter(requireContext(), ChatForwardRecord("Title", 100, items = items)) {}
        }
    }

    @Test
    fun `opening full preview does not enqueue or discard the comment`() {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java)
        val ctx = controller.get()
        ctx.setTheme(R.style.AppTheme_Index0)
        controller.setup()
        val host = PreviewHost()
        ctx.supportFragmentManager.beginTransaction().add(host, "host").commitNow()
        val dialog = ChatForwardConfirmDialog.newInstance(listOf(ForwardTarget.DirectMessage(2, "B")), "Title", listOf("text"), 100)
        val manager = host.childFragmentManager
        val results = mutableListOf<String>()
        manager.setFragmentResultListener(ChatForwardConfirmDialog.REQUEST_KEY, host) { _, bundle ->
            results += bundle.getString(ChatForwardConfirmDialog.RESULT_COMMENT).orEmpty()
        }
        dialog.showNow(manager, "confirm")
        val root = dialog.requireDialog().window!!.decorView as ViewGroup
        val input = root.descendants.filterIsInstance<EditText>().single()
        val labels = root.descendants.filterIsInstance<TextView>()
        input.setText("draft")
        labels.first { it.text == ctx.getString(R.string.chat_forward_preview_full) }.performClick()
        val list = root.descendants.filterIsInstance<RecyclerView>().single()
        assertEquals(101, list.adapter!!.itemCount)
        labels.first { it.text == ctx.getString(R.string.chat_forward_preview_hide) }.performClick()
        assertNull(list.adapter)
        assertTrue(results.isEmpty())
        assertEquals("draft", input.text.toString())
        labels.first { it.text == ctx.getString(R.string.chat_forward_confirm_send) }.performClick()
        assertEquals(listOf("draft"), results)
    }

    @Test
    fun `links and recycled plain rows open one action menu and respect selection gestures`() {
        val controller = Robolectric.buildActivity(Activity::class.java)
        val ctx = controller.get()
        ctx.setTheme(R.style.AppTheme_Index0)
        controller.setup()
        val host = FrameLayout(ctx)
        ctx.setContentView(host)
        val holder = ChatMessageAdapter.BubbleHolder(LayoutInflater.from(ctx), host, R.layout.chat_bubble_received, false)
        val row = holder.itemView as ViewGroup
        host.addView(row)
        val content = row.findViewById<TextView>(R.id.tv_content)
        val looper = shadowOf(Looper.getMainLooper())
        var menus = 0
        var ranges = 0
        var toggles = 0
        val adapter = ChatMessageAdapter(
            1L,
            onLongClick = { menus++ },
            onSelectionToggle = { toggles++ },
            onRangeSelect = { ranges++ },
        )

        fun press(duration: Long) {
            val rect = Rect(0, 0, content.width, content.height)
            row.offsetDescendantRectToMyCoords(content, rect)
            val down = SystemClock.uptimeMillis()
            fun touch(action: Int) {
                val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, rect.left + 2f, rect.exactCenterY(), 0)
                row.dispatchTouchEvent(event)
                event.recycle()
            }
            touch(MotionEvent.ACTION_DOWN)
            looper.idleFor(duration, TimeUnit.MILLISECONDS)
            touch(MotionEvent.ACTION_UP)
            looper.idleFor(150, TimeUnit.MILLISECONDS)
        }

        for ((index, text) in listOf("plain", "https://example.com", "plain again").withIndex()) {
            val msg = ChatMessageEntity(localKey = "msg", uid = 2, room = "global", ts = 1000, text = text)
            adapter.updateSelection(false, emptySet())
            adapter.submitList(null)
            adapter.submitList(listOf(msg))
            adapter.onBindViewHolder(holder, 0)
            looper.idleFor(300, TimeUnit.MILLISECONDS)
            assertEquals(text, content.text.toString())
            if (index == 1) assertTrue(content.urls.isNotEmpty())
            press(900)
            assertEquals(index + 1, menus)
            assertNull(shadowOf(ctx).nextStartedActivity)
            adapter.updateSelection(true, setOf(msg.localKey))
            adapter.onBindViewHolder(holder, 0)
            looper.idleFor(300, TimeUnit.MILLISECONDS)
            press(30)
            press(900)
            assertEquals(index + 1, toggles)
            assertEquals(index + 1, ranges)
            assertEquals(index + 1, menus)
            assertNull(shadowOf(ctx).nextStartedActivity)
        }
    }
}
