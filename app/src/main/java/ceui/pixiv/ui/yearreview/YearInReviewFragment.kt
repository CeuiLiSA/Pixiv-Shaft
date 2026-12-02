package ceui.pixiv.ui.yearreview

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import ceui.lisa.R
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.utils.Params
import ceui.pixiv.shaftapi.YearInReviewItem
import ceui.pixiv.ui.common.openNovelDetail
import ceui.pixiv.ui.common.openUserActivity
import ceui.pixiv.ui.navigation.TemplateRoute
import ceui.pixiv.ui.v3.setupV3Toolbar
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

@AndroidEntryPoint
class YearInReviewFragment : Fragment(R.layout.fragment_year_in_review) {
    private val model by viewModels<YearInReviewViewModel>()

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setupV3Toolbar(
            root = view,
            title = getString(R.string.year_review_title),
            content = view.findViewById(R.id.year_review_scroll),
        )
        val content = YearInReviewContent(
            view.findViewById<LinearLayout>(R.id.year_review_content),
            onLogin = { openRoute(TemplateRoute.LOGIN) },
            onRetry = model::retry,
            onItem = ::openItem,
            onArtist = { openUserActivity(it) },
        )
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                model.state.collect(content::render)
            }
        }
    }

    private fun openItem(item: YearInReviewItem) {
        when (item.type) {
            "illust", "manga" -> openRoute(TemplateRoute.PLAZA_OPEN_ILLUST) {
                putExtra(Params.ILLUST_ID, item.id)
            }
            "novel" -> openNovelDetail(item.id)
            "user" -> openUserActivity(item.id)
        }
    }

    private fun openRoute(route: TemplateRoute, extras: Intent.() -> Unit = {}) {
        startActivity(
            Intent(requireContext(), TemplateActivity::class.java).apply {
                putExtra(TemplateActivity.EXTRA_FRAGMENT, route.key)
                extras()
            }
        )
    }
}
