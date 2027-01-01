package ceui.pixiv.widgets

import android.content.Context
import android.text.TextUtils
import android.util.AttributeSet
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.CompoundButton
import android.widget.LinearLayout
import android.widget.RelativeLayout
import androidx.annotation.StringRes
import androidx.appcompat.widget.AppCompatTextView
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import ceui.lisa.R
import kotlin.math.roundToInt

/**
 * 设置页分组里的一行：左侧标题/可选描述，右侧按 [R.styleable.M3SetRowView_m3Accessory]
 * 按需创建开关、当前值或箭头中的至多一个控件，避免每行都 inflate 整套隐藏子视图与无用 [SwitchCompat]。
 *
 * 样式对齐 XML 中的 [R.style.M3SetRow] 与 `M3SetTexts/Title/Desc/Value/Arrow/Switch`；
 * 子视图不分配 view id 且关闭状态保存（`isSaveEnabled = false`），彻底规避同页多行重复 id
 * 导致的状态互覆与恢复回写。
 *
 * 对调用方保留开关与值文本的常规读写口（[isChecked]/[setOnCheckedChangeListener]/[text]/[setText]）；
 * 开关行未显式设置 [android.view.View.OnClickListener] 时整行点击转发给内部开关，
 * 若外部挂了自定义点击监听（例如 [ceui.pixiv.ui.history.CloudHistoryConsent]）则走标准点击派发。
 */
class M3SetRowView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : RelativeLayout(context, attrs, defStyleAttr) {

    private val titleView: AppCompatTextView
    private var descView: AppCompatTextView? = null
    private var accessoryTextView: AppCompatTextView? = null
    private var toggle: SwitchCompat? = null
    private val textsMarginEnd: Int

    init {
        val a = context.obtainStyledAttributes(attrs, R.styleable.M3SetRowView, defStyleAttr, 0)
        val title: CharSequence?
        val desc: CharSequence?
        val valueText: CharSequence?
        val accessory: Int
        try {
            title = a.getText(R.styleable.M3SetRowView_m3Title)
            desc = a.getText(R.styleable.M3SetRowView_m3Desc)
            valueText = a.getText(R.styleable.M3SetRowView_m3Value)
            accessory = a.getInt(R.styleable.M3SetRowView_m3Accessory, ACCESSORY_NONE)
            textsMarginEnd = if (a.hasValue(R.styleable.M3SetRowView_m3TextsMarginEnd)) {
                a.getDimensionPixelSize(R.styleable.M3SetRowView_m3TextsMarginEnd, dp(DEFAULT_TEXTS_MARGIN_END_DP))
            } else {
                dp(DEFAULT_TEXTS_MARGIN_END_DP)
            }
        } finally {
            a.recycle()
        }

        titleView = AppCompatTextView(context).apply {
            setTextColor(ContextCompat.getColor(context, R.color.v3_text_1))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, TITLE_TEXT_SIZE_SP)
            isSaveEnabled = false
            text = title
        }

        val textContainerParams = LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
            addRule(CENTER_VERTICAL)
            marginEnd = textsMarginEnd
        }

        if (!desc.isNullOrEmpty()) {
            val descTextView = AppCompatTextView(context).apply {
                setTextColor(ContextCompat.getColor(context, R.color.v3_text_2))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, DESC_TEXT_SIZE_SP)
                isSaveEnabled = false
                text = desc
            }
            descView = descTextView

            val texts = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                isSaveEnabled = false
            }
            texts.addView(titleView, LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
            texts.addView(
                descTextView,
                LinearLayout.LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(DESC_MARGIN_TOP_DP)
                },
            )
            addView(texts, textContainerParams)
        } else {
            addView(titleView, textContainerParams)
        }

        when (accessory) {
            ACCESSORY_SWITCH -> {
                val sw = SwitchCompat(context).apply {
                    setTrackResource(R.drawable.m3_switch_track)
                    setThumbResource(R.drawable.m3_switch_thumb)
                    background = null
                    isSaveEnabled = false
                }
                toggle = sw
                addView(sw, accessoryLayoutParams())
            }
            ACCESSORY_VALUE -> {
                val tv = createAccessoryTextView(withArrow = false)
                if (valueText != null) tv.text = valueText
                accessoryTextView = tv
                addView(tv, accessoryLayoutParams())
            }
            ACCESSORY_ARROW -> {
                val tv = createAccessoryTextView(withArrow = true)
                if (valueText != null) tv.text = valueText
                accessoryTextView = tv
                addView(tv, accessoryLayoutParams())
            }
            else -> {
                if (valueText != null) {
                    val tv = createAccessoryTextView(withArrow = false)
                    tv.text = valueText
                    accessoryTextView = tv
                    addView(tv, accessoryLayoutParams())
                }
            }
        }

        if (!isEnabled) {
            syncChildrenEnabled(false)
        }
    }

    /** 开关行的选中态。非开关行读写无意义。 */
    var isChecked: Boolean
        get() = toggle?.isChecked ?: false
        set(value) {
            toggle?.isChecked = value
        }

    /**
     * 右侧值文本：`value` 行写当前值，`arrow` 行写状态说明。
     * 接受可空 [CharSequence]，与 [android.widget.TextView.setText] 保持一致，避免 Java 调用方传 null 触发 NPE。
     */
    var text: CharSequence?
        get() = accessoryTextView?.text ?: ""
        set(value) {
            ensureAccessoryTextView().text = value ?: ""
        }

    fun setOnCheckedChangeListener(listener: CompoundButton.OnCheckedChangeListener?) {
        toggle?.setOnCheckedChangeListener(listener)
    }

    /** 需要把开关本身交给别的组件（例如防重复弹窗的绑定工具）时用。 */
    fun toggleButton(): CompoundButton =
        checkNotNull(toggle) { "M3SetRowView is not configured with m3Accessory=\"toggle\"" }

    /** 动态描述行通过 m3Desc 创建描述控件，传 0 隐藏。 */
    fun setDescription(@StringRes resId: Int) {
        descView?.apply {
            if (resId != 0) setText(resId)
            visibility = if (resId == 0) View.GONE else View.VISIBLE
        }
    }

    /** 用可读、可换行的状态文字暂时代替开关，传 0 恢复开关。 */
    fun setToggleStatus(@StringRes resId: Int) {
        toggleButton().visibility = if (resId == 0) View.VISIBLE else View.GONE
        if (resId == 0) {
            accessoryTextView?.visibility = View.GONE
        } else {
            ensureAccessoryTextView().apply {
                isSingleLine = false
                ellipsize = null
                maxWidth = textsMarginEnd - dp(8)
                setText(resId)
                visibility = View.VISIBLE
            }
        }
    }

    /** Java 侧常直接传 `R.string.*`，这里替它做一次解析，等价于对原 TextView 的 `setText(int)`。 */
    fun setText(@StringRes resId: Int) {
        text = context.getString(resId)
    }

    override fun setEnabled(enabled: Boolean) {
        super.setEnabled(enabled)
        syncChildrenEnabled(enabled)
    }

    /**
     * 开关行在未显式设置 [android.view.View.OnClickListener] 时，整行点击等价于点开关；
     * 若行或开关已禁用则直接拦截，避免 [CompoundButton.performClick] 在禁用态下仍翻转状态。
     */
    override fun performClick(): Boolean {
        if (!isEnabled) return false
        if (hasOnClickListeners()) return super.performClick()
        val sw = toggle ?: return super.performClick()
        if (!sw.isEnabled) return false
        super.performClick()
        sw.performClick()
        return true
    }

    private fun syncChildrenEnabled(enabled: Boolean) {
        titleView.isEnabled = enabled
        descView?.isEnabled = enabled
        accessoryTextView?.isEnabled = enabled
        toggle?.isEnabled = enabled
    }

    private fun ensureAccessoryTextView(): AppCompatTextView {
        accessoryTextView?.let { return it }
        return createAccessoryTextView(withArrow = false).also {
            accessoryTextView = it
            addView(it, accessoryLayoutParams())
        }
    }

    private fun createAccessoryTextView(withArrow: Boolean): AppCompatTextView =
        AppCompatTextView(context).apply {
            maxWidth = dp(VALUE_MAX_WIDTH_DP)
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
            setTextColor(resolvePrimaryColor(context))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, VALUE_TEXT_SIZE_SP)
            isSaveEnabled = false
            isEnabled = this@M3SetRowView.isEnabled
            if (withArrow) {
                gravity = Gravity.CENTER_VERTICAL
                setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_arrow_right, 0)
                compoundDrawablePadding = resources.getDimensionPixelSize(R.dimen.six_dp)
            }
        }

    private fun accessoryLayoutParams(): LayoutParams =
        LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply {
            addRule(ALIGN_PARENT_END)
            addRule(CENTER_VERTICAL)
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun resolvePrimaryColor(context: Context): Int {
        val tv = TypedValue()
        if (context.theme.resolveAttribute(androidx.appcompat.R.attr.colorPrimary, tv, true)) {
            return if (tv.resourceId != 0) ContextCompat.getColor(context, tv.resourceId) else tv.data
        }
        return ContextCompat.getColor(context, R.color.v3_text_1)
    }

    private companion object {
        const val ACCESSORY_NONE = 0
        const val ACCESSORY_SWITCH = 1
        const val ACCESSORY_VALUE = 2
        const val ACCESSORY_ARROW = 3

        const val DEFAULT_TEXTS_MARGIN_END_DP = 72
        const val DESC_MARGIN_TOP_DP = 3
        const val VALUE_MAX_WIDTH_DP = 150
        const val TITLE_TEXT_SIZE_SP = 16f
        const val DESC_TEXT_SIZE_SP = 13f
        const val VALUE_TEXT_SIZE_SP = 13f
    }
}
