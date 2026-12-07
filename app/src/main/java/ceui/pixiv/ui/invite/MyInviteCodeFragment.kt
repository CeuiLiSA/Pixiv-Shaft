package ceui.pixiv.ui.invite

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import ceui.lisa.R
import ceui.lisa.activities.UActivity
import ceui.lisa.databinding.FragmentMyInviteCodeBinding
import ceui.lisa.databinding.ItemMyInviteRecordBinding
import ceui.lisa.utils.Params
import ceui.pixiv.login.MyInviteRecord
import ceui.pixiv.login.MyInviteState
import ceui.pixiv.login.PendingLoginInviteStore
import ceui.pixiv.login.invitePlanDisplayLabel
import ceui.pixiv.widgets.applyV3RefreshTheme
import ceui.pixiv.witstudio.theme.V3Palette
import com.hjq.toast.Toaster
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 「我的邀请码」V3 页：展示当前账号的专属邀请码（一键复制/分享文案）、
 * 邀请码带来的累计登录/注册统计、本人绑定状态以及邀请记录列表。
 */
@AndroidEntryPoint
class MyInviteCodeFragment : Fragment() {

    private val viewModel: MyInviteCodeViewModel by viewModels()
    private var _binding: FragmentMyInviteCodeBinding? = null
    private val binding get() = _binding!!

    private val dateFormatter = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
    private var maxWidthListener: View.OnLayoutChangeListener? = null
    private var renderedRecords: List<MyInviteRecord>? = null

    override fun onCreateView(
        inflater: LayoutInflater,
        container: ViewGroup?,
        savedInstanceState: Bundle?,
    ): View {
        _binding = FragmentMyInviteCodeBinding.inflate(inflater, container, false)
        return binding.root
    }

    override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
        super.onViewCreated(view, savedInstanceState)
        val palette = V3Palette.from(requireContext())

        binding.toolbarInclude.toolbarTitle.setText(R.string.my_invite_title)
        binding.toolbarInclude.toolbar.setNavigationOnClickListener {
            requireActivity().onBackPressedDispatcher.onBackPressed()
        }

        binding.swipeRefresh.applyV3RefreshTheme()
        binding.swipeRefresh.setOnRefreshListener { viewModel.refresh(initial = false) }

        applyV3Chrome(palette)
        applyInsets()
        applyMaxWidth()

        binding.retryButton.setOnClickListener { viewModel.refresh(initial = true) }
        binding.loadMoreButton.setOnClickListener { viewModel.loadMore() }
        binding.copyCodeButton.setOnClickListener {
            val data = viewModel.state.value.data ?: return@setOnClickListener
            copyToClipboard(data.code, getString(R.string.my_invite_copied_code, data.code))
        }
        binding.copyShareButton.setOnClickListener {
            val data = viewModel.state.value.data ?: return@setOnClickListener
            val shareText = getString(
                R.string.my_invite_share_text,
                data.days,
                invitePlanDisplayLabel(data.plan),
                data.code,
            )
            copyToClipboard(shareText, getString(R.string.my_invite_copied_share))
        }

        viewLifecycleOwner.lifecycleScope.launch {
            viewLifecycleOwner.repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.state.collect { render(it, palette) }
            }
        }
    }

    override fun onDestroyView() {
        maxWidthListener?.let { binding.contentScroll.removeOnLayoutChangeListener(it) }
        maxWidthListener = null
        renderedRecords = null
        _binding = null
        super.onDestroyView()
    }

    private fun applyV3Chrome(palette: V3Palette) {
        val cardRadius = dpF(22f)
        val stroke = dp(1f).coerceAtLeast(1)
        val pillRadius = dpF(999f)

        binding.heroCard.background = palette.settingsCardBg(cardRadius, stroke)
        binding.statsCard.background = palette.settingsCardBg(cardRadius, stroke)
        binding.boundCard.background = palette.settingsCardBg(cardRadius, stroke)
        binding.recordsCard.background = palette.settingsCardBg(cardRadius, stroke)

        binding.statsDivider1.setBackgroundColor(palette.cardHairline)
        binding.statsDivider2.setBackgroundColor(palette.cardHairline)

        binding.copyCodeButton.background = palette.pillPrimary(pillRadius)
        binding.copyCodeButton.setTextColor(palette.onPrimary)

        binding.copyShareButton.background = palette.pillSecondary(pillRadius, stroke)
        binding.copyShareButton.setTextColor(palette.textAccent)

        binding.retryButton.background = palette.pillPrimary(pillRadius)
        binding.retryButton.setTextColor(palette.onPrimary)

        binding.statTotalValue.setTextColor(palette.textAccent)
        binding.statTotalValue.fontFeatureSettings = "tnum"
        binding.statLoginValue.fontFeatureSettings = "tnum"
        binding.statSignupValue.fontFeatureSettings = "tnum"
        binding.loadMoreButton.setTextColor(palette.textAccent)
    }

    private fun applyInsets() {
        val baseBottom = dp(32f)
        ViewCompat.setOnApplyWindowInsetsListener(binding.contentScroll) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.updatePadding(bottom = baseBottom + bars.bottom)
            insets
        }
    }

    private fun applyMaxWidth() {
        val maxPx = dp(720f)
        val column = binding.contentColumn
        val listener = View.OnLayoutChangeListener { _, left, _, right, _, _, _, _, _ ->
            val width = right - left
            if (width <= 0) return@OnLayoutChangeListener
            val target = width.coerceAtMost(maxPx)
            if (column.layoutParams.width != target) {
                column.post {
                    val lp = column.layoutParams ?: return@post
                    if (lp.width != target) {
                        lp.width = target
                        column.layoutParams = lp
                    }
                }
            }
        }
        maxWidthListener = listener
        binding.contentScroll.addOnLayoutChangeListener(listener)
    }

    private fun render(ui: MyInviteUiState, palette: V3Palette) {
        binding.swipeRefresh.isRefreshing = ui.refreshing

        val data = ui.data
        if (ui.loading && data == null) {
            binding.loadingSpinner.visibility = View.VISIBLE
            binding.errorContainer.visibility = View.GONE
            binding.swipeRefresh.visibility = View.GONE
            return
        }

        if (data == null) {
            binding.loadingSpinner.visibility = View.GONE
            binding.swipeRefresh.visibility = View.GONE
            binding.errorContainer.visibility = View.VISIBLE
            binding.errorMessage.setText(ui.errorRes ?: R.string.login_invite_error_generic)
            return
        }

        binding.loadingSpinner.visibility = View.GONE
        binding.errorContainer.visibility = View.GONE
        binding.swipeRefresh.visibility = View.VISIBLE

        ui.refreshErrorRes?.let { errRes ->
            Toaster.showShort(getString(errRes))
            viewModel.consumeRefreshError()
        }

        ui.loadMoreErrorRes?.let { errRes ->
            Toaster.showShort(getString(errRes))
            viewModel.consumeLoadMoreError()
        }

        renderData(data, ui.loadingMore, palette)
    }

    private fun renderData(data: MyInviteState, loadingMore: Boolean, palette: V3Palette) {
        val planLabel = invitePlanDisplayLabel(data.plan)
        binding.inviteCodeValue.text = data.code
        binding.disabledNotice.visibility = if (data.disabled) View.VISIBLE else View.GONE
        binding.heroRule.text = getString(R.string.my_invite_rule, data.days, planLabel)

        binding.statTotalValue.text = data.stats.total.toString()
        binding.statLoginValue.text = data.stats.login.toString()
        binding.statSignupValue.text = data.stats.signup.toString()

        val bound = data.bound
        if (bound != null) {
            binding.boundCard.visibility = View.VISIBLE
            binding.boundDesc.text = getString(
                R.string.my_invite_bound_desc,
                bound.code,
                bound.days,
                invitePlanDisplayLabel(bound.plan),
            )
            binding.boundTime.visibility = if (bound.redeemedAt > 0L) View.VISIBLE else View.GONE
            if (bound.redeemedAt > 0L) {
                binding.boundTime.text = formatTime(bound.redeemedAt)
            }
        } else {
            binding.boundCard.visibility = View.GONE
        }

        renderRecords(data.records, data.hasMore, loadingMore, palette)
    }

    private fun renderRecords(
        records: List<MyInviteRecord>,
        hasMore: Boolean,
        loadingMore: Boolean,
        palette: V3Palette,
    ) {
        if (records != renderedRecords) {
            renderedRecords = records
            val container = binding.recordsContainer
            container.removeAllViews()

            if (records.isEmpty()) {
                binding.recordsEmpty.visibility = View.VISIBLE
            } else {
                binding.recordsEmpty.visibility = View.GONE
                val inflater = LayoutInflater.from(requireContext())
                val secondaryTextColor = ContextCompat.getColor(requireContext(), R.color.v3_text_2)

                records.forEachIndexed { idx, record ->
                    val row = ItemMyInviteRecordBinding.inflate(inflater, container, false)
                    val displayName = record.name ?: "UID ${record.uid}"
                    val initial = displayName.firstOrNull()?.uppercaseChar()?.toString() ?: "#"
                    row.recordAvatar.text = initial
                    row.recordAvatar.setTextColor(palette.textAccent)
                    row.recordAvatar.background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(palette.alpha15)
                    }

                    row.recordTitle.text = displayName

                    val isSignup = record.entryType == PendingLoginInviteStore.ENTRY_SIGNUP
                    row.recordEntryBadge.setText(
                        if (isSignup) R.string.my_invite_entry_signup else R.string.my_invite_entry_login,
                    )
                    row.recordEntryBadge.setTextColor(if (isSignup) palette.textAccent else secondaryTextColor)
                    row.recordEntryBadge.background = GradientDrawable().apply {
                        shape = GradientDrawable.RECTANGLE
                        cornerRadius = dpF(999f)
                        setColor(if (isSignup) palette.alpha20 else palette.alpha08)
                    }

                    val timeLabel = if (record.redeemedAt > 0L) formatTime(record.redeemedAt) else ""
                    row.recordMeta.text = if (timeLabel.isNotEmpty()) {
                        "UID ${record.uid} · $timeLabel"
                    } else {
                        "UID ${record.uid}"
                    }
                    row.recordReward.text = getString(
                        R.string.my_invite_reward_badge,
                        record.days,
                        invitePlanDisplayLabel(record.plan),
                    )
                    row.recordReward.setTextColor(palette.textAccent)

                    row.root.setOnClickListener {
                        startActivity(
                            Intent(requireContext(), UActivity::class.java).apply {
                                putExtra(Params.USER_ID, record.uid)
                            },
                        )
                    }
                    container.addView(row.root)

                    if (idx < records.lastIndex) {
                        val divider = View(requireContext()).apply {
                            setBackgroundColor(palette.cardHairline)
                        }
                        val lp = LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            dp(0.5f).coerceAtLeast(1),
                        ).apply {
                            marginStart = dp(68f)
                            marginEnd = dp(16f)
                        }
                        container.addView(divider, lp)
                    }
                }
            }
        }

        binding.loadMoreButton.visibility = if (records.isNotEmpty() && hasMore) View.VISIBLE else View.GONE
        binding.loadMoreButton.isEnabled = !loadingMore
        binding.loadMoreButton.alpha = if (loadingMore) 0.5f else 1f
    }

    private fun copyToClipboard(text: String, toastMessage: String) {
        val cm = requireContext().getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText("invite_code", text))
        Toaster.showShort(toastMessage)
    }

    private fun formatTime(epochMs: Long): String = dateFormatter.format(Date(epochMs))

    private fun dpF(value: Float): Float = value * resources.displayMetrics.density

    private fun dp(value: Float): Int = dpF(value).roundToInt()
}
