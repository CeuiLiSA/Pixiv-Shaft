package ceui.pixiv.witstudio.dialog

import android.content.Context
import android.content.DialogInterface
import android.graphics.drawable.GradientDrawable
import android.text.method.TransformationMethod
import android.util.TypedValue
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.LinearLayout
import androidx.annotation.LayoutRes
import androidx.annotation.StringRes
import androidx.annotation.StyleRes
import androidx.appcompat.app.AppCompatDialog
import androidx.appcompat.widget.AppCompatEditText
import androidx.appcompat.widget.AppCompatImageView
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.content.ContextCompat
import androidx.dynamicanimation.animation.FloatValueHolder
import androidx.dynamicanimation.animation.SpringAnimation
import androidx.dynamicanimation.animation.SpringForce
import ceui.pixiv.witstudio.R
import ceui.pixiv.witstudio.dialog.internal.WitMenuItemView
import ceui.pixiv.witstudio.motion.WitMotionCurves
import ceui.pixiv.witstudio.theme.WitDisplay
import ceui.pixiv.witstudio.theme.motionEnabled
import java.util.BitSet

/**
 * V3 / MD3-E 语汇的弹窗，替代 `QMUIDialog`。
 *
 * 嵌套 builder 用**完全相同的简单名**（`MessageDialogBuilder`、`MenuDialogBuilder`…）和
 * 完全相同的语义，所以 146 处调用点的迁移是 `s/QMUIDialog/WitDialog/` + 改 import，
 * 多出来的任何改动都该被当成 bug 看待。
 *
 * 视觉上与 QMUI 的差别（有意为之）：
 * - 卡片 28dp 圆角 + hairline，底色由 `V3Palette.settingsCardBg` 运行时派生 → 跟随十档主题与自定义 HEX。
 * - 按钮不再是写死的 #1B88EE，见 [WitDialogAction] 的配色说明。
 * - 日夜两套值来自模块自带的 `wit_*`（含 `values-night`），不依赖任何 host 主题属性，
 *   只读 `?attr/colorPrimary` 一个 —— 这就是它能同时活在旧 AppCompat 主题和 phase 6 之后的 M3 主题下的原因。
 */
public class WitDialog @JvmOverloads constructor(
    context: Context,
    @StyleRes styleRes: Int = R.style.ThemeOverlay_Wit_Dialog,
) : AppCompatDialog(context, styleRes) {

    internal var springContentView: View? = null
    private var enterSpring: SpringAnimation? = null
    private var enterPreDrawListener: ViewTreeObserver.OnPreDrawListener? = null

    override fun onStart() {
        super.onStart()
        installDialogEntranceMotion()
    }

    override fun onStop() {
        clearDialogEntranceMotion()
        super.onStop()
    }

    private fun installDialogEntranceMotion() {
        clearDialogEntranceMotion()
        val card = springContentView ?: return
        if (!motionEnabled()) return

        val travelPx = WitDisplay.dp2pxF(card.context, ENTRANCE_TRAVEL_DP)
        val listener = object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                val vto = card.viewTreeObserver
                if (vto.isAlive) vto.removeOnPreDrawListener(this)
                if (enterPreDrawListener === this) enterPreDrawListener = null

                if (card.width > 0 && card.height > 0) {
                    card.pivotX = card.width * 0.5f
                    card.pivotY = card.height * 0.5f
                }
                card.alpha = 0f
                card.scaleX = ENTRANCE_SCALE_FROM
                card.scaleY = ENTRANCE_SCALE_FROM
                card.translationY = travelPx

                val holder = FloatValueHolder(0f)
                enterSpring = SpringAnimation(holder).apply {
                    spring = SpringForce(WitMotionCurves.SPRING_SCALE).apply {
                        stiffness = WitMotionCurves.DIALOG_STIFFNESS
                        dampingRatio = WitMotionCurves.DIALOG_DAMPING
                    }
                    minimumVisibleChange = WitMotionCurves.SPRING_MIN_VISIBLE_CHANGE
                    addUpdateListener { _, value, _ ->
                        val p = value / WitMotionCurves.SPRING_SCALE
                        val alphaP = WitMotionCurves.segmentProgress(p, 0f, 0.52f)
                        card.alpha = WitMotionCurves.smoothstep(alphaP)
                        val scale = WitMotionCurves.lerp(ENTRANCE_SCALE_FROM, 1f, p)
                        card.scaleX = scale
                        card.scaleY = scale
                        card.translationY = travelPx * (1f - p)
                    }
                    addEndListener { _, _, _, _ ->
                        card.alpha = 1f
                        card.scaleX = 1f
                        card.scaleY = 1f
                        card.translationY = 0f
                        enterSpring = null
                    }
                    start()
                }
                return true
            }
        }
        enterPreDrawListener = listener
        card.viewTreeObserver.addOnPreDrawListener(listener)
    }

    private fun clearDialogEntranceMotion() {
        enterSpring?.cancel()
        enterSpring = null
        val card = springContentView
        val preDraw = enterPreDrawListener
        if (card != null && preDraw != null) {
            val vto = card.viewTreeObserver
            if (vto.isAlive) vto.removeOnPreDrawListener(preDraw)
        }
        enterPreDrawListener = null
        card?.let {
            it.alpha = 1f
            it.scaleX = 1f
            it.scaleY = 1f
            it.translationY = 0f
        }
    }

    private companion object {
        const val ENTRANCE_SCALE_FROM = 0.925f
        const val ENTRANCE_TRAVEL_DP = 10f
    }

    // ── Message ─────────────────────────────────────────────────────

    /** 标题 + 正文的普通弹窗。本项目里用得最多的一种（83 处）。 */
    public open class MessageDialogBuilder(context: Context) :
        WitDialogBuilder<MessageDialogBuilder>(context) {

        protected var mMessage: CharSequence? = null

        public fun setMessage(message: CharSequence?): MessageDialogBuilder =
            apply { mMessage = message }

        public fun setMessage(@StringRes resId: Int): MessageDialogBuilder =
            setMessage(context.resources.getString(resId))

        override fun onCreateContent(
            dialog: WitDialog,
            parent: WitDialogView,
            context: Context,
        ): View? {
            if (mMessage.isNullOrEmpty()) return null
            val textView = AppCompatTextView(context).apply {
                text = mMessage
                setTextSize(TypedValue.COMPLEX_UNIT_SP, WitDialogMetrics.MESSAGE_TEXT_SP)
                setTextColor(ContextCompat.getColor(context, R.color.wit_text_2))
                setLineSpacing(
                    WitDisplay.dp2pxF(context, WitDialogMetrics.MESSAGE_LINE_SPACING_DP), 1f
                )
                val padH = WitDisplay.dp2px(context, WitDialogMetrics.PADDING_HORIZONTAL_DP)
                val padTop = WitDisplay.dp2px(
                    context,
                    if (hasTitle()) WitDialogMetrics.MESSAGE_PADDING_TOP_DP
                    else WitDialogMetrics.MESSAGE_PADDING_TOP_WHEN_NO_TITLE_DP,
                )
                setPadding(
                    padH,
                    padTop,
                    padH,
                    WitDisplay.dp2px(context, WitDialogMetrics.MESSAGE_PADDING_BOTTOM_DP),
                )
            }
            return wrapWithScroll(textView)
        }
    }

    // ── CheckBoxMessage ─────────────────────────────────────────────

    /**
     * 带复选框的弹窗（「清除缓存」「注销」这类「下次不再提示」用）。
     *
     * 默认形态**只有一行复选框**：[setMessage] 的文案就写在复选框右边，存量调用点全是这么用的。
     * 两个可选槽位都能单独加，**不加就与从前完全一致**（内边距、行距、可点区域一个像素都不动）：
     *
     * - [setDescription]：复选框行**上方**的一段正文；
     * - [setSubCheck]：**从属复选框**，只在主复选框勾上时出现，表达「主操作 + 它的可选附带项」。
     */
    public open class CheckBoxMessageDialogBuilder(context: Context) :
        WitDialogBuilder<CheckBoxMessageDialogBuilder>(context) {

        protected var mMessage: CharSequence? = null

        /** 复选框行上方的正文，可选。见类文档。 */
        private var mDescription: CharSequence? = null

        /** 从属复选框的文案，可选。见 [setSubCheck]。 */
        private var mSubMessage: CharSequence? = null

        private var checked: Boolean = false
        private var subChecked: Boolean = false
        private var checkBoxView: AppCompatImageView? = null
        private var subCheckBoxView: AppCompatImageView? = null
        private var subRowView: LinearLayout? = null

        public fun setMessage(message: String?): CheckBoxMessageDialogBuilder =
            apply { mMessage = message }

        public fun setMessage(@StringRes resId: Int): CheckBoxMessageDialogBuilder =
            setMessage(context.resources.getString(resId))

        public fun setDescription(description: CharSequence?): CheckBoxMessageDialogBuilder =
            apply { mDescription = description }

        public fun setDescription(@StringRes resId: Int): CheckBoxMessageDialogBuilder =
            setDescription(context.resources.getString(resId))

        /**
         * 从属复选框：**主复选框勾上才出现**，排在主行下方、缩进到与主文案左缘对齐。
         *
         * 表达的是「主操作 + 它的可选附带项」。不勾主项时它不该出现 —— 出现了用户会以为能单独选它，
         * 而它单独存在没有意义（附带项依附于主项）。
         */
        @JvmOverloads
        public fun setSubCheck(
            message: CharSequence?,
            checked: Boolean = true,
        ): CheckBoxMessageDialogBuilder = apply {
            mSubMessage = message
            subChecked = checked
            syncCheckBox()
        }

        @JvmOverloads
        public fun setSubCheck(
            @StringRes resId: Int,
            checked: Boolean = true,
        ): CheckBoxMessageDialogBuilder =
            setSubCheck(context.resources.getString(resId), checked)

        public val isChecked: Boolean get() = checked

        /**
         * 从属复选框自己的状态。主复选框没勾时它不出现，但这里仍返回它自己的值 ——
         * 调用方一般只在 [isChecked] 为 true 时才读它。
         */
        public val isSubChecked: Boolean get() = subChecked

        public fun setChecked(checked: Boolean): CheckBoxMessageDialogBuilder = apply {
            this.checked = checked
            syncCheckBox()
        }

        private fun syncCheckBox() {
            paintBox(checkBoxView, checked)
            paintBox(subCheckBoxView, subChecked)
            // 从属行跟着主复选框走：没勾主项就不出现。
            subRowView?.visibility = if (checked) View.VISIBLE else View.GONE
        }

        private fun paintBox(view: AppCompatImageView?, on: Boolean) {
            val target = view ?: return
            target.setImageResource(
                if (on) R.drawable.wit_ic_dialog_checkbox_on
                else R.drawable.wit_ic_dialog_checkbox_off
            )
            target.imageTintList = android.content.res.ColorStateList.valueOf(
                if (on) palette.textAccent
                else ContextCompat.getColor(target.context, R.color.wit_text_3)
            )
        }

        override fun onCreateContent(
            dialog: WitDialog,
            parent: WitDialogView,
            context: Context,
        ): View? {
            val padH = WitDisplay.dp2px(context, WitDialogMetrics.PADDING_HORIZONTAL_DP)
            val padTop = WitDisplay.dp2px(
                context,
                if (hasTitle()) WitDialogMetrics.MESSAGE_PADDING_TOP_DP
                else WitDialogMetrics.MESSAGE_PADDING_TOP_WHEN_NO_TITLE_DP,
            )
            val padBottom = WitDisplay.dp2px(context, WitDialogMetrics.MESSAGE_PADDING_BOTTOM_DP)

            val mainRow = buildCheckBoxRow(context, mMessage, indentDp = 0) { checkBoxView = it }
                .also { row ->
                    // 整行可点，不要求用户精准点中 22dp 的小方框。
                    row.setOnClickListener { setChecked(!checked) }
                }
            val hasDescription = !mDescription.isNullOrEmpty()
            val hasSub = !mSubMessage.isNullOrEmpty()

            // 两个可选槽位都没用：内边距全挂在复选框行自己身上，与从前一模一样。
            if (!hasDescription && !hasSub) {
                mainRow.setPadding(padH, padTop, padH, padBottom)
                syncCheckBox()
                return wrapWithScroll(mainRow)
            }

            // 有额外槽位：内边距上移到容器，各行只留自己那道间隙 ——
            // 否则左右会吃到双份 PADDING_HORIZONTAL_DP。
            val column = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(padH, padTop, padH, padBottom)
            }
            if (hasDescription) {
                column.addView(
                    AppCompatTextView(context).apply {
                        text = mDescription
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, WitDialogMetrics.MESSAGE_TEXT_SP)
                        setTextColor(ContextCompat.getColor(context, R.color.wit_text_2))
                        setLineSpacing(
                            WitDisplay.dp2pxF(context, WitDialogMetrics.MESSAGE_LINE_SPACING_DP), 1f
                        )
                    },
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ),
                )
            }
            column.addView(
                mainRow,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    if (hasDescription) {
                        topMargin = WitDisplay.dp2px(
                            context, WitDialogMetrics.CHECKBOX_DESCRIPTION_SPACE_DP
                        )
                    }
                },
            )
            if (hasSub) {
                // 缩进到与主文案左缘对齐：读起来才是主文案的子项，而不是并列的第二项。
                val indent = WitDialogMetrics.CHECKBOX_SIZE_DP + WitDialogMetrics.CHECKBOX_SPACE_DP
                val subRow = buildCheckBoxRow(context, mSubMessage, indentDp = indent) {
                    subCheckBoxView = it
                }.also { row ->
                    row.setOnClickListener {
                        subChecked = !subChecked
                        syncCheckBox()
                    }
                    subRowView = row
                }
                column.addView(
                    subRow,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
                    ).apply {
                        topMargin = WitDisplay.dp2px(context, WitDialogMetrics.CHECKBOX_SUB_SPACE_DP)
                    },
                )
            }
            syncCheckBox()
            return wrapWithScroll(column)
        }

        /**
         * 复选框 + 文案那一行。内边距刻意留给调用方按「有没有额外槽位」决定：
         * 单行时挂在行上，带额外槽位时上移到容器。[indentDp] 给从属行缩进用。
         */
        private fun buildCheckBoxRow(
            context: Context,
            label: CharSequence?,
            indentDp: Int,
            register: (AppCompatImageView) -> Unit,
        ): LinearLayout {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isClickable = true
                if (indentDp > 0) {
                    setPadding(WitDisplay.dp2px(context, indentDp), 0, 0, 0)
                }
            }
            val size = WitDisplay.dp2px(context, WitDialogMetrics.CHECKBOX_SIZE_DP)
            val box = AppCompatImageView(context)
            register(box)
            row.addView(
                box,
                LinearLayout.LayoutParams(size, size).apply {
                    marginEnd = WitDisplay.dp2px(context, WitDialogMetrics.CHECKBOX_SPACE_DP)
                },
            )
            row.addView(
                AppCompatTextView(context).apply {
                    text = label
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, WitDialogMetrics.MESSAGE_TEXT_SP)
                    setTextColor(ContextCompat.getColor(context, R.color.wit_text_2))
                    setLineSpacing(
                        WitDisplay.dp2pxF(context, WitDialogMetrics.MESSAGE_LINE_SPACING_DP), 1f
                    )
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
            )
            return row
        }
    }

    // ── EditText ────────────────────────────────────────────────────

    /** 带单行输入框的弹窗。`getEditText()` 是调用方读回内容的唯一路径，必须非空。 */
    public open class EditTextDialogBuilder(context: Context) :
        WitDialogBuilder<EditTextDialogBuilder>(context) {

        /**
         * 刻意在构造时就建好而不是等到 `onCreateContent`：QMUI 那边 `getEditText()` 在 create 前
         * 返回 null，调用方全都靠「create 之后再读」的时序默契活着。这里直接消灭这个空档，
         * 于是迁移时 `builder.getEditText()` 是纯改名，不用在每个调用点补 `?.`。
         */
        private val mEditText: AppCompatEditText = AppCompatEditText(context)

        private var mRightImageView: AppCompatImageView? = null

        /**
         * 写成属性而不是 `fun getEditText()`,是为了让迁移保持纯改名:
         * QMUI 是 Java,`getEditText()` 在 Kotlin 侧能当合成属性 `.editText` 用,
         * 全仓 16 处 Kotlin 调用点就是这么写的;而 Kotlin 的**函数**没有这个待遇。
         * 属性的 JVM 签名仍是 `getEditText()`,4 处 Java 调用点一并照顾到。
         * 本类其余只读 getter 同理。
         */
        public val editText: EditText get() = mEditText

        public val rightImageView: AppCompatImageView? get() = mRightImageView

        public fun setPlaceholder(placeholder: String?): EditTextDialogBuilder =
            apply { mEditText.hint = placeholder }

        public fun setPlaceholder(@StringRes resId: Int): EditTextDialogBuilder =
            setPlaceholder(context.resources.getString(resId))

        public fun setDefaultText(defaultText: CharSequence?): EditTextDialogBuilder = apply {
            if (!defaultText.isNullOrEmpty()) {
                mEditText.setText(defaultText)
                mEditText.setSelection(mEditText.text?.length ?: 0)
            }
        }

        public fun setInputType(inputType: Int): EditTextDialogBuilder =
            apply { mEditText.inputType = inputType }

        public fun setTransformationMethod(
            transformationMethod: TransformationMethod?,
        ): EditTextDialogBuilder = apply {
            mEditText.transformationMethod = transformationMethod
        }

        public fun setTextWatcher(textWatcher: android.text.TextWatcher?): EditTextDialogBuilder =
            apply { if (textWatcher != null) mEditText.addTextChangedListener(textWatcher) }

        override fun onCreateContent(
            dialog: WitDialog,
            parent: WitDialogView,
            context: Context,
        ): View {
            val padH = WitDisplay.dp2px(context, WitDialogMetrics.EDIT_PADDING_HORIZONTAL_DP)
            mEditText.apply {
                setTextSize(TypedValue.COMPLEX_UNIT_SP, WitDialogMetrics.EDIT_TEXT_SP)
                setTextColor(ContextCompat.getColor(context, R.color.wit_text_1))
                setHintTextColor(ContextCompat.getColor(context, R.color.wit_text_3))
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                minHeight = WitDisplay.dp2px(context, WitDialogMetrics.EDIT_MIN_HEIGHT_DP)
                // 输入框是实心圆角块 + hairline，不是 AppCompat 那条下划线 ——
                // 下划线的颜色来自 host 的 colorControlActivated，phase 5/6 会变，不能依赖。
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = WitDisplay.dp2pxF(context, WitDialogMetrics.EDIT_RADIUS_DP)
                    setColor(ContextCompat.getColor(context, R.color.wit_surface_2))
                    setStroke(WitDisplay.hairline(context), palette.cardHairline)
                }
                setPadding(padH, 0, padH, 0)
                // 光标 / 选中高亮跟主题色走。
                highlightColor = palette.alpha30
            }
            val container = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                val outerPadH = WitDisplay.dp2px(context, WitDialogMetrics.PADDING_HORIZONTAL_DP)
                setPadding(
                    outerPadH,
                    WitDisplay.dp2px(context, WitDialogMetrics.EDIT_MARGIN_TOP_DP),
                    outerPadH,
                    WitDisplay.dp2px(context, WitDialogMetrics.EDIT_MARGIN_BOTTOM_DP),
                )
            }
            (mEditText.parent as? ViewGroup)?.removeView(mEditText)
            container.addView(
                mEditText,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
            return container
        }

        override fun onAfterCreate(
            dialog: WitDialog,
            rootLayout: WitDialogRootLayout,
            context: Context,
        ) {
            dialog.window?.setSoftInputMode(
                WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE or
                        WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
            )
            mEditText.requestFocus()
            // 收键盘挂在 detach 而不是 dialog.setOnDismissListener 上：后者只有一个槽位，
            // 占掉了调用方就没法再设自己的 dismiss 回调。
            mEditText.addOnAttachStateChangeListener(
                object : View.OnAttachStateChangeListener {
                    override fun onViewAttachedToWindow(v: View) = Unit
                    override fun onViewDetachedFromWindow(v: View) {
                        val imm = v.context.getSystemService(Context.INPUT_METHOD_SERVICE)
                                as? InputMethodManager
                        imm?.hideSoftInputFromWindow(v.windowToken, 0)
                    }
                }
            )
        }
    }

    // ── Menu 家族 ───────────────────────────────────────────────────

    /**
     * 菜单类弹窗的共同基类。
     *
     * 与 QMUI 的差别：不暴露 `ItemViewFactory` / `QMUIDialogMenuItemView` 那套自定义行视图的扩展点
     * —— 全仓一处都没用过（grep = 0），保留只会把内部视图结构变成公开契约。
     */
    public abstract class MenuBaseDialogBuilder<T : MenuBaseDialogBuilder<T>> internal constructor(
        context: Context,
        private val itemStyle: WitMenuItemView.Style,
    ) : WitDialogBuilder<T>(context) {

        private val items = mutableListOf<Pair<CharSequence, DialogInterface.OnClickListener?>>()
        private val itemViews = mutableListOf<WitMenuItemView>()

        private var mHint: CharSequence? = null
        private var mHintView: AppCompatTextView? = null
        private var mHintExpanded: Boolean = false

        @Suppress("UNCHECKED_CAST")
        private fun selfMenu(): T = this as T

        public fun clear(): Unit = items.clear()

        public open fun addItem(
            item: CharSequence,
            listener: DialogInterface.OnClickListener?,
        ): T = selfMenu().also { items.add(item to listener) }

        public open fun addItems(
            items: Array<out CharSequence>,
            listener: DialogInterface.OnClickListener?,
        ): T = selfMenu().also { items.forEach { addItem(it, listener) } }

        /** 子类在这里更新选中态。**注意不 dismiss**，与 QMUI 一致 —— 关窗由 listener 自己决定。 */
        protected open fun onItemClick(index: Int) {}

        // 行视图本身是模块内部结构，不外泄给子类；子类只通过下面三个不带内部类型的接口读写选中态。
        protected fun itemCount(): Int = itemViews.size

        protected fun isItemChecked(index: Int): Boolean =
            itemViews.getOrNull(index)?.isChecked == true

        protected fun setItemChecked(index: Int, checked: Boolean) {
            itemViews.getOrNull(index)?.isChecked = checked
        }

        /**
         * 给第 [index] 行挂一行副标题（连通性 / 延迟这类实时状态），传 null 即收起。
         *
         * ⚠️ 行视图是在 [onCreateContent] 里才建出来的，所以**必须在 `create()` 之后调用**；
         * 在那之前调等于什么都没做（不抛异常，静默无效）。
         */
        public fun setItemStatus(index: Int, text: CharSequence?, colorInt: Int? = null): T =
            selfMenu().also { itemViews.getOrNull(index)?.setStatus(text, colorInt) }

        /**
         * 菜单顶部一行**可折叠**说明，默认收起 —— 配标题栏那颗问号图标用。
         *
         * 先例是「预测性返回」弹窗里的 `?`（`dialog_predictive_back.xml` 的 `pb_help` 与
         * `pb_help_text`）：解释文字平时不占留白，点开才出现。这里把那条交互收进弹窗套件，
         * 于是宿主只要 [setHintExpanded] 一下，不用自己往菜单内容里塞 View。
         *
         * 传 null / 空串即整行不存在：内容区与从前逐像素一致。
         */
        public fun setCollapsibleHint(text: CharSequence?): T = selfMenu().also {
            mHint = text
            mHintView?.text = text
            syncHint()
        }

        /** 展开 / 收起说明行；没有说明行时是 no-op。 */
        public fun setHintExpanded(expanded: Boolean): T = selfMenu().also {
            mHintExpanded = expanded
            syncHint()
        }

        /** 说明行当前是否**真的**展开着（没设说明、或说明是空串时恒为 false）。 */
        public val isHintExpanded: Boolean get() = mHintView?.visibility == View.VISIBLE

        private fun syncHint() {
            val view = mHintView ?: return
            view.visibility = if (mHintExpanded && !mHint.isNullOrEmpty()) View.VISIBLE else View.GONE
        }

        override fun onCreateContent(
            dialog: WitDialog,
            parent: WitDialogView,
            context: Context,
        ): View? {
            val layout = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            val padTop = WitDisplay.dp2px(
                context,
                if (hasTitle()) WitDialogMetrics.MENU_CONTAINER_PADDING_TOP_WHEN_TITLE_DP
                else WitDialogMetrics.MENU_CONTAINER_PADDING_VERTICAL_DP,
            )
            val padBottom = WitDisplay.dp2px(
                context,
                if (mActions.isNotEmpty()) WitDialogMetrics.MENU_CONTAINER_PADDING_BOTTOM_WHEN_ACTION_DP
                else WitDialogMetrics.MENU_CONTAINER_PADDING_VERTICAL_DP,
            )
            layout.setPadding(0, padTop, 0, padBottom)

            // 可折叠说明：默认 GONE 且是内容列的第一个孩子，展开时顶在菜单之上。
            mHintView = mHint?.takeIf { it.isNotEmpty() }?.let { hint ->
                AppCompatTextView(context).apply {
                    text = hint
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, WitDialogMetrics.MENU_HINT_TEXT_SP)
                    setTextColor(ContextCompat.getColor(context, R.color.wit_text_2))
                    val padH = WitDisplay.dp2px(context, WitDialogMetrics.PADDING_HORIZONTAL_DP)
                    setPadding(
                        padH,
                        WitDisplay.dp2px(context, WitDialogMetrics.MENU_HINT_PADDING_TOP_DP),
                        padH,
                        WitDisplay.dp2px(context, WitDialogMetrics.MENU_HINT_PADDING_BOTTOM_DP),
                    )
                    visibility = View.GONE
                }.also { view ->
                    layout.addView(
                        view,
                        LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                        ),
                    )
                }
            }
            syncHint()

            itemViews.clear()
            val itemHeight = WitDisplay.dp2px(context, WitDialogMetrics.MENU_ITEM_HEIGHT_DP)
            items.forEachIndexed { index, (text, listener) ->
                val itemView = WitMenuItemView(context, itemStyle, text, palette)
                // 长文案 / 大字体允许换行撑高，52dp 只作为最小触控高度（#1102）。
                itemView.minimumHeight = itemHeight
                itemView.menuIndex = index
                itemView.setListener { clickedIndex ->
                    onItemClick(clickedIndex)
                    listener?.onClick(dialog, clickedIndex)
                }
                layout.addView(
                    itemView,
                    LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                    ),
                )
                itemViews.add(itemView)
            }
            return wrapWithScroll(layout)
        }
    }

    /** 纯菜单：一列可点条目，点击回调自己决定要不要 dismiss。 */
    public open class MenuDialogBuilder(context: Context) :
        MenuBaseDialogBuilder<MenuDialogBuilder>(context, WitMenuItemView.Style.TEXT)

    /** 单选：选中项右侧打勾。 */
    public open class CheckableDialogBuilder(context: Context) :
        MenuBaseDialogBuilder<CheckableDialogBuilder>(context, WitMenuItemView.Style.MARK) {

        private var mCheckedIndex: Int = -1

        public val checkedIndex: Int get() = mCheckedIndex

        public fun setCheckedIndex(checkedIndex: Int): CheckableDialogBuilder =
            apply { mCheckedIndex = checkedIndex }

        override fun onCreateContent(
            dialog: WitDialog,
            parent: WitDialogView,
            context: Context,
        ): View? {
            val result = super.onCreateContent(dialog, parent, context)
            if (mCheckedIndex in 0 until itemCount()) setItemChecked(mCheckedIndex, true)
            return result
        }

        override fun onItemClick(index: Int) {
            for (i in 0 until itemCount()) setItemChecked(i, i == index)
            mCheckedIndex = index
        }
    }

    /** 多选：每行左侧一个复选框。 */
    public open class MultiCheckableDialogBuilder(context: Context) :
        MenuBaseDialogBuilder<MultiCheckableDialogBuilder>(context, WitMenuItemView.Style.CHECK) {

        private val mCheckedItems = BitSet()

        public fun setCheckedItems(checkedItems: BitSet?): MultiCheckableDialogBuilder = apply {
            mCheckedItems.clear()
            if (checkedItems != null) mCheckedItems.or(checkedItems)
        }

        public fun setCheckedItems(checkedIndexes: IntArray?): MultiCheckableDialogBuilder = apply {
            mCheckedItems.clear()
            checkedIndexes?.forEach { mCheckedItems.set(it) }
        }

        public val checkedItemRecord: BitSet get() = mCheckedItems.clone() as BitSet

        /** 被选中的下标数组，如选中第 1、3 项则为 `[1, 3]`。 */
        public val checkedItemIndexes: IntArray
            get() = (0 until itemCount()).filter { isItemChecked(it) }.toIntArray()

        override fun onCreateContent(
            dialog: WitDialog,
            parent: WitDialogView,
            context: Context,
        ): View? {
            val result = super.onCreateContent(dialog, parent, context)
            for (i in 0 until itemCount()) setItemChecked(i, mCheckedItems.get(i))
            return result
        }

        override fun onItemClick(index: Int) {
            val next = !isItemChecked(index)
            setItemChecked(index, next)
            mCheckedItems.set(index, next)
        }
    }

    // ── Custom ──────────────────────────────────────────────────────

    /** 内容区完全自定义：要么 `setLayout(...)`，要么覆写 `onCreateContent`。 */
    public open class CustomDialogBuilder(context: Context) :
        WitDialogBuilder<CustomDialogBuilder>(context) {

        @LayoutRes
        private var layoutId: Int = 0

        public fun setLayout(@LayoutRes layoutResId: Int): CustomDialogBuilder =
            apply { layoutId = layoutResId }

        override fun onCreateContent(
            dialog: WitDialog,
            parent: WitDialogView,
            context: Context,
        ): View? {
            if (layoutId == 0) return null
            return LayoutInflater.from(context).inflate(layoutId, parent, false)
        }
    }
}
