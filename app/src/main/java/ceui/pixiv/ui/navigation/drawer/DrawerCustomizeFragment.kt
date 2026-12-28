package ceui.pixiv.ui.navigation.drawer

import android.os.Bundle
import android.view.View
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import ceui.lisa.R
import ceui.lisa.databinding.FragmentDrawerCustomizeBinding
import ceui.pixiv.ui.common.viewBinding
import ceui.pixiv.ui.v3.setupV3Toolbar
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch

/** 设置 · 界面 · 自定义侧边栏：与首页抽屉同一个列表，常驻编辑态，改动即时保存。 */
@AndroidEntryPoint
class DrawerCustomizeFragment : Fragment(R.layout.fragment_drawer_customize) {

    private val binding by viewBinding(FragmentDrawerCustomizeBinding::bind)
    private val viewModel: DrawerMenuViewModel by viewModels()

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        setupV3Toolbar(binding.root, getString(R.string.drawer_customize_title))
        val list = binding.drawerMenu
        ViewCompat.setOnApplyWindowInsetsListener(list) { target, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val side = resources.getDimensionPixelSize(R.dimen.sixteen_dp)
            target.setPadding(side + bars.left, target.paddingTop, side + bars.right, side + bars.bottom)
            insets
        }
        // 这一页没有浏览态，点入口不跳转
        list.listener = DrawerMenuBinder(list, viewModel) {}
        viewModel.setEditing(true)
        viewModel.refresh()
        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { list.submit(it.toItems()) }
            }
        }
    }
}
