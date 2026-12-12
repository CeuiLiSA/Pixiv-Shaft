package ceui.pixiv.widgets

import android.content.Context
import android.util.AttributeSet
import android.view.LayoutInflater
import android.view.View
import android.widget.CompoundButton
import android.widget.RelativeLayout
import android.widget.TextView
import androidx.appcompat.widget.SwitchCompat
import androidx.core.view.isVisible
import ceui.lisa.R

/**
 * 设置页分组里的一行：左侧标题/可选描述，右侧是开关、当前值或箭头。
 *
 * 这行原本在 11 个设置布局里被复制了 185 次，每次约 20 行、只差 id 与文案；其中 141 行
 * 换成了本控件，剩下 44 行因为内嵌 TextView 的 id 被代码直接引用而保留原样。
 * 样式仍全部落在 XML（[R.style.M3SetRow] 与 `M3SetTexts/Title/Desc/Value/Arrow/Switch`），
 * 本类只负责按属性把文字和右侧控件摆好。
 *
 * 对调用方保留开关与值文本的常规读写口（[setChecked]/[isChecked]/[setOnCheckedChangeListener]/
 * [text]），所以原来拿 SwitchCompat 或 TextView 的代码基本不用改语义；行本身可点击，
 * 开关行的整行点击等价于点开关 —— 反过来说，开关行不要再给行本身设 click 监听，它不会被调用。
 */
class M3SetRowView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : RelativeLayout(context, attrs, defStyleAttr) {

    private val titleView: TextView
    private val descView: TextView
    private val valueView: TextView
    private val arrowView: TextView
    private val toggle: SwitchCompat

    init {
        LayoutInflater.from(context).inflate(R.layout.view_m3_set_row, this)
        titleView = findViewById(R.id.m3_title)
        descView = findViewById(R.id.m3_desc)
        valueView = findViewById(R.id.m3_value)
        arrowView = findViewById(R.id.m3_arrow)
        toggle = findViewById(R.id.m3_switch)

        val a = context.obtainStyledAttributes(attrs, R.styleable.M3SetRowView, defStyleAttr, 0)
        try {
            titleView.text = a.getText(R.styleable.M3SetRowView_m3Title)
            val desc = a.getText(R.styleable.M3SetRowView_m3Desc)
            descView.text = desc
            descView.isVisible = !desc.isNullOrEmpty()
            valueView.text = a.getText(R.styleable.M3SetRowView_m3Value)
            arrowView.text = valueView.text

            if (a.hasValue(R.styleable.M3SetRowView_m3TextsMarginEnd)) {
                val margin = a.getDimensionPixelSize(R.styleable.M3SetRowView_m3TextsMarginEnd, 0)
                (titleView.parent as View).layoutParams = (titleView.parent as View).layoutParams.apply {
                    (this as MarginLayoutParams).marginEnd = margin
                }
            }

            when (a.getInt(R.styleable.M3SetRowView_m3Accessory, ACCESSORY_NONE)) {
                ACCESSORY_SWITCH -> toggle.isVisible = true
                ACCESSORY_VALUE -> valueView.isVisible = true
                ACCESSORY_ARROW -> arrowView.isVisible = true
            }
        } finally {
            a.recycle()
        }
    }

    /** 开关行的选中态。非开关行读写无意义。 */
    var isChecked: Boolean
        get() = toggle.isChecked
        set(value) {
            toggle.isChecked = value
        }

    /** 右侧值文本：`value` 行写当前值，`arrow` 行写状态说明。 */
    var text: CharSequence
        get() = if (arrowView.isVisible) arrowView.text else valueView.text
        set(value) {
            if (arrowView.isVisible) {
                arrowView.text = value
            } else {
                valueView.text = value
            }
        }

    fun setOnCheckedChangeListener(listener: CompoundButton.OnCheckedChangeListener?) {
        toggle.setOnCheckedChangeListener(listener)
    }

    /** 需要把开关本身交给别的组件（例如防重复弹窗的绑定工具）时用。 */
    fun toggleButton(): CompoundButton = toggle

    /** Java 侧常直接传 `R.string.*`，这里替它做一次解析，等价于对原 TextView 的 `setText(int)`。 */
    fun setText(resId: Int) {
        text = context.getString(resId)
    }

    /** 开关行的整行点击等价于点开关；其余行保持 View 的默认点击派发（交给调用方设的 listener）。 */
    override fun performClick(): Boolean =
        if (toggle.isVisible) toggle.performClick() else super.performClick()

    private companion object {
        const val ACCESSORY_NONE = 0
        const val ACCESSORY_SWITCH = 1
        const val ACCESSORY_VALUE = 2
        const val ACCESSORY_ARROW = 3
    }
}
