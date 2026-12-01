package ceui.pixiv.ui.common

import android.content.Intent
import android.view.ViewGroup
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import ceui.lisa.R
import ceui.lisa.databinding.FragmentToolbarFeedBinding
import ceui.loxia.Novel
import com.blankj.utilcode.util.BarUtils

/**
 * 旧 PixivFragment 框架清理后保留下来的共享工具方法。
 */

/**
 * fragment_toolbar_feed 的设置页式 AppCompat Toolbar(fragment_webview 5 件套)。
 * BaseActivity 开了 EdgeToEdge:状态栏 inset 走 BarUtils 手动 padding,不用
 * fitsSystemWindows(会把 status + nav 两个 inset 都当 padding 套上);[content] 底部让出导航栏。
 */
fun Fragment.setUpToolbar(binding: FragmentToolbarFeedBinding, content: ViewGroup) {
    binding.toolbar.updatePadding(top = BarUtils.getStatusBarHeight())
    binding.toolbar.setNavigationOnClickListener {
        requireActivity().finish()
    }
    ViewCompat.setOnApplyWindowInsetsListener(binding.root) { _, windowInsets ->
        val insets = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())
        content.updatePadding(0, 0, 0, insets.bottom)
        WindowInsetsCompat.CONSUMED
    }
}

const val NOVEL_URL_HEAD = "https://www.pixiv.net/novel/show.php?id="

fun Fragment.shareNovel(novel: Novel) {
    launchSuspend {
        val ctx = requireContext()
        val shareText = ctx.getString(
            R.string.share_illust,
            novel.title,
            novel.user?.name,
            NOVEL_URL_HEAD + novel.id
        )

        Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, shareText)
        }.also { intent ->
            startActivity(Intent.createChooser(intent, ctx.getString(R.string.share)))
        }
    }
}
