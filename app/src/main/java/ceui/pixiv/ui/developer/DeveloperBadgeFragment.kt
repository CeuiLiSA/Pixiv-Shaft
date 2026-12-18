package ceui.pixiv.ui.developer

import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.View
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import ceui.lisa.R
import ceui.lisa.databinding.FragmentDeveloperBadgeBinding
import ceui.lisa.helper.WebLinkHelper
import ceui.pixiv.witstudio.haptic.WitHaptics
import ceui.pixiv.witstudio.theme.V3Palette
import dagger.hilt.android.AndroidEntryPoint

/**
 * Shaft 开发者 3D 互动工牌页（灵感源自 React Bits Lanyard）：
 * 支持手指拖拽抛甩、点击翻面查看背面、重放甩入入场及切换全息/光泽/金属/哑光四种卡片表面质感。
 */
@AndroidEntryPoint
class DeveloperBadgeFragment : Fragment(R.layout.fragment_developer_badge) {

    private var viewBinding: FragmentDeveloperBadgeBinding? = null
    private val binding: FragmentDeveloperBadgeBinding
        get() = checkNotNull(viewBinding)

    private var currentFinish: LanyardFinish = LanyardFinish.HOLOGRAPHIC
    private lateinit var palette: V3Palette

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        viewBinding = FragmentDeveloperBadgeBinding.bind(view)
        palette = V3Palette.from(requireContext())
        savedInstanceState?.getString(STATE_FINISH)?.let { saved ->
            currentFinish = LanyardFinish.entries.firstOrNull { it.name == saved } ?: currentFinish
        }

        setupInsets()
        setupChrome()
        setupFinishChips()
        binding.lanyardView.cardFinish = currentFinish
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(STATE_FINISH, currentFinish.name)
    }

    override fun onResume() {
        super.onResume()
        viewBinding?.lanyardView?.onResume()
    }

    override fun onPause() {
        viewBinding?.lanyardView?.onPause()
        super.onPause()
    }

    override fun onDestroyView() {
        viewBinding = null
        super.onDestroyView()
    }

    private fun setupInsets() {
        val b = binding
        val baseTopPad = b.topBar.paddingTop
        val baseBottomPad = b.bottomDock.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(b.root) { _, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            b.topBar.updatePadding(top = baseTopPad + bars.top)
            b.bottomDock.updatePadding(bottom = baseBottomPad + bars.bottom)
            insets
        }
        ViewCompat.requestApplyInsets(b.root)
    }

    private fun setupChrome() {
        val b = binding
        val density = resources.displayMetrics.density
        val circleBg = ColorUtils.setAlphaComponent(palette.cardFill, if (palette.isDark) 210 else 225)
        val circleStroke = palette.cardHairline

        fun makeCirclePill(): GradientDrawable = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(circleBg)
            setStroke((1f * density).toInt().coerceAtLeast(1), circleStroke)
        }

        b.btnBack.background = makeCirclePill()
        b.btnReplay.background = makeCirclePill()

        b.btnBack.setOnClickListener {
            WitHaptics.tick(it)
            activity?.finish()
        }
        b.btnReplay.setOnClickListener {
            WitHaptics.tick(it)
            b.lanyardView.replayIntro()
        }

        // 主操作胶囊：翻转工牌（主题实色）
        b.btnFlip.background = GradientDrawable().apply {
            cornerRadius = 22f * density
            setColor(palette.primary)
        }
        b.btnFlip.setTextColor(palette.onPrimary)
        b.btnFlip.setOnClickListener {
            b.lanyardView.flipCard()
        }

        // 次操作胶囊：打开 GitHub 项目主页
        b.btnGithub.background = GradientDrawable().apply {
            cornerRadius = 22f * density
            setColor(circleBg)
            setStroke((1f * density).toInt().coerceAtLeast(1), circleStroke)
        }
        b.btnGithub.setTextColor(ContextCompat.getColor(requireContext(), R.color.v3_text_1))
        b.btnGithub.setOnClickListener {
            WitHaptics.tick(it)
            WebLinkHelper.openUrl(requireContext(), REPO_URL)
        }
    }

    private fun setupFinishChips() {
        val b = binding
        val chips = listOf(
            b.chipHolographic to LanyardFinish.HOLOGRAPHIC,
            b.chipGlossy to LanyardFinish.GLOSSY,
            b.chipMetallic to LanyardFinish.METALLIC,
            b.chipMatte to LanyardFinish.MATTE,
        )
        chips.forEach { (view, finish) ->
            view.setOnClickListener {
                if (currentFinish != finish) {
                    currentFinish = finish
                    b.lanyardView.cardFinish = finish
                    WitHaptics.selection(it)
                    renderChipStyles(chips)
                }
            }
        }
        renderChipStyles(chips)
    }

    private fun renderChipStyles(chips: List<Pair<TextView, LanyardFinish>>) {
        val density = resources.displayMetrics.density
        val idleFill = ColorUtils.setAlphaComponent(palette.cardFill, if (palette.isDark) 204 else 220)
        val selectedFill = ColorUtils.compositeColors(palette.alpha20, palette.cardFill)
        val idleText = ContextCompat.getColor(requireContext(), R.color.v3_text_2)
        val strokePx = (1f * density).toInt().coerceAtLeast(1)

        chips.forEach { (chip, finish) ->
            val selected = finish == currentFinish
            chip.background = GradientDrawable().apply {
                cornerRadius = 20f * density
                setColor(if (selected) selectedFill else idleFill)
                setStroke(strokePx, if (selected) palette.alpha30 else palette.cardHairline)
            }
            chip.setTextColor(if (selected) palette.textAccent else idleText)
        }
    }

    companion object {
        private const val REPO_URL = "https://github.com/CeuiLiSA/Pixiv-Shaft"
        private const val STATE_FINISH = "lanyard_finish"
    }
}
