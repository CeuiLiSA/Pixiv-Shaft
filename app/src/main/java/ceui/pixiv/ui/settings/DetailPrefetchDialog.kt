package ceui.pixiv.ui.settings

import android.content.Context
import android.view.LayoutInflater
import android.view.View
import android.widget.SeekBar
import ceui.lisa.R
import ceui.lisa.databinding.DialogDetailPrefetchBinding
import ceui.lisa.utils.Common
import ceui.lisa.utils.Local
import ceui.lisa.utils.Settings
import ceui.pixiv.services.SettingsProvider
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogAction
import ceui.pixiv.witstudio.dialog.WitDialogView
import ceui.pixiv.witstudio.theme.V3Palette
import java.util.Locale

/**
 * 「插画详情页预加载」统一配置弹窗：
 * - 向后预加载（0..5，默认 2）
 * - 向前预加载（0..3，默认 1）
 * - 同时预加载并发数（1..3，默认 1）
 *
 * 三个参数互相耦合，收拢在同一弹窗里一次调完；点击「确定」才落盘。
 */
object DetailPrefetchDialog {

    @JvmStatic
    fun formatSummary(context: Context, settings: Settings?): String {
        val forward = settings?.detailPrefetchForwardCount ?: Settings.DETAIL_PREFETCH_FORWARD_DEFAULT
        val backward = settings?.detailPrefetchBackwardCount ?: Settings.DETAIL_PREFETCH_BACKWARD_DEFAULT
        val concurrency = settings?.detailPrefetchConcurrency ?: Settings.DETAIL_PREFETCH_CONCURRENCY_DEFAULT
        if (forward == 0 && backward == 0) {
            return context.getString(R.string.detail_prefetch_summary_off)
        }
        return context.getString(R.string.detail_prefetch_summary, forward, backward, concurrency)
    }

    @JvmStatic
    fun show(
        context: Context,
        settingsProvider: SettingsProvider,
        onChanged: Runnable? = null,
    ): WitDialog {
        val initial = settingsProvider.current()
        var forward = initial?.detailPrefetchForwardCount ?: Settings.DETAIL_PREFETCH_FORWARD_DEFAULT
        var backward = initial?.detailPrefetchBackwardCount ?: Settings.DETAIL_PREFETCH_BACKWARD_DEFAULT
        var concurrency = initial?.detailPrefetchConcurrency ?: Settings.DETAIL_PREFETCH_CONCURRENCY_DEFAULT

        return object : WitDialog.CustomDialogBuilder(context) {
            override fun onCreateContent(
                dialog: WitDialog,
                parent: WitDialogView,
                context: Context,
            ): View {
                val binding = DialogDetailPrefetchBinding.inflate(
                    LayoutInflater.from(context),
                    parent,
                    false,
                )
                val accent = V3Palette.from(context).textAccent
                binding.detailPrefetchForwardValue.setTextColor(accent)
                binding.detailPrefetchBackwardValue.setTextColor(accent)
                binding.detailPrefetchConcurrencyValue.setTextColor(accent)

                val locale = Locale.getDefault()
                binding.detailPrefetchForwardMin.text =
                    String.format(locale, "%d", Settings.DETAIL_PREFETCH_FORWARD_MIN)
                binding.detailPrefetchForwardMax.text =
                    String.format(locale, "%d", Settings.DETAIL_PREFETCH_FORWARD_MAX)
                binding.detailPrefetchBackwardMin.text =
                    String.format(locale, "%d", Settings.DETAIL_PREFETCH_BACKWARD_MIN)
                binding.detailPrefetchBackwardMax.text =
                    String.format(locale, "%d", Settings.DETAIL_PREFETCH_BACKWARD_MAX)
                binding.detailPrefetchConcurrencyMin.text =
                    String.format(locale, "%d", Settings.DETAIL_PREFETCH_CONCURRENCY_MIN)
                binding.detailPrefetchConcurrencyMax.text =
                    String.format(locale, "%d", Settings.DETAIL_PREFETCH_CONCURRENCY_MAX)

                fun refreshLabels() {
                    binding.detailPrefetchForwardValue.text = formatArtworkCount(context, forward)
                    binding.detailPrefetchBackwardValue.text = formatArtworkCount(context, backward)
                    binding.detailPrefetchConcurrencyValue.text =
                        context.getString(R.string.detail_prefetch_concurrency_value, concurrency)
                    val enabled = forward > 0 || backward > 0
                    binding.detailPrefetchConcurrencySlider.isEnabled = enabled
                    binding.detailPrefetchConcurrencyGroup.alpha = if (enabled) 1f else 0.45f
                }

                bindDiscreteSlider(
                    slider = binding.detailPrefetchForwardSlider,
                    min = Settings.DETAIL_PREFETCH_FORWARD_MIN,
                    max = Settings.DETAIL_PREFETCH_FORWARD_MAX,
                    initial = forward,
                ) { value ->
                    forward = value
                    refreshLabels()
                }
                bindDiscreteSlider(
                    slider = binding.detailPrefetchBackwardSlider,
                    min = Settings.DETAIL_PREFETCH_BACKWARD_MIN,
                    max = Settings.DETAIL_PREFETCH_BACKWARD_MAX,
                    initial = backward,
                ) { value ->
                    backward = value
                    refreshLabels()
                }
                bindDiscreteSlider(
                    slider = binding.detailPrefetchConcurrencySlider,
                    min = Settings.DETAIL_PREFETCH_CONCURRENCY_MIN,
                    max = Settings.DETAIL_PREFETCH_CONCURRENCY_MAX,
                    initial = concurrency,
                ) { value ->
                    concurrency = value
                    refreshLabels()
                }

                refreshLabels()
                return wrapWithScroll(binding.root)
            }
        }.setTitle(R.string.detail_prefetch_title)
            .addAction(R.string.string_cancel) { dialog, _ -> dialog.dismiss() }
            .addAction(0, R.string.sure, WitDialogAction.ACTION_PROP_POSITIVE) { dialog, _ ->
                settingsProvider.current()?.let { settings ->
                    val changed =
                        settings.detailPrefetchForwardCount != forward ||
                            settings.detailPrefetchBackwardCount != backward ||
                            settings.detailPrefetchConcurrency != concurrency
                    if (changed) {
                        settings.detailPrefetchForwardCount = forward
                        settings.detailPrefetchBackwardCount = backward
                        settings.detailPrefetchConcurrency = concurrency
                        Local.setSettings(settings)
                        onChanged?.run()
                        Common.showToast(context.getString(R.string.string_428), 2)
                    }
                }
                dialog.dismiss()
            }
            .show()
    }

    private fun formatArtworkCount(context: Context, count: Int): String =
        if (count <= 0) {
            context.getString(R.string.detail_prefetch_count_off)
        } else {
            context.getString(R.string.detail_prefetch_count_value, count)
        }

    private fun bindDiscreteSlider(
        slider: SeekBar,
        min: Int,
        max: Int,
        initial: Int,
        onChange: (Int) -> Unit,
    ) {
        slider.max = max - min
        slider.progress = (initial - min).coerceIn(0, max - min)
        slider.setOnSeekBarChangeListener(
            object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        onChange(min + progress)
                    }
                }

                override fun onStartTrackingTouch(seekBar: SeekBar) = Unit

                override fun onStopTrackingTouch(seekBar: SeekBar) = Unit
            },
        )
    }
}
