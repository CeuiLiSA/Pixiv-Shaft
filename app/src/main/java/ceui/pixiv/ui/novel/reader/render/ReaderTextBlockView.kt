package ceui.pixiv.ui.novel.reader.render

import android.content.Context
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import android.text.Selection
import android.text.Spannable
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.AbsoluteSizeSpan
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.LeadingMarginSpan
import android.text.style.LineHeightSpan
import android.util.TypedValue
import android.view.ActionMode
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.ViewConfiguration
import androidx.appcompat.widget.AppCompatTextView
import ceui.pixiv.ui.novel.reader.model.PageElement
import ceui.pixiv.ui.novel.reader.paginate.TextMeasurer
import ceui.pixiv.ui.novel.reader.paginate.TypeStyle
import kotlin.math.roundToInt

/**
 * A selectable text block hosting a run of [PageElement.Text] slices. Uses
 * the platform's native selection (handles, magnifier, action mode) — we
 * inject a custom menu via [setCustomSelectionActionModeCallback] and
 * translate the TextView's local offsets back to source-absolute offsets
 * through [absoluteCharStart].
 *
 * Pagination and rendering share a layout pipeline. The paginator's
 * [TextMeasurer] drives an AppCompatTextView with the exact same settings
 * this view uses (see [TextMeasurer.applyLayoutSettings]), so the line
 * breaks the paginator saw for this slice are reproduced here verbatim.
 * Line count, line heights and widths match by construction.
 *
 * Sized by the paginator via explicit width/height on its LayoutParams
 * (see [ceui.pixiv.ui.novel.reader.render.PageView.rebuildTextBlocks]) —
 * a page is a fixed rect, not a scrollable region. The scrollTo /
 * scrollBy / canScrollVertically overrides below close the final escape
 * hatch in TextView's `textIsSelectable=true` path (ArrowKeyMovementMethod,
 * Editor bringPointIntoView) so the block can't accidentally become
 * internally scrollable even if measurement drift ever returns.
 */
class ReaderTextBlockView(context: Context) : AppCompatTextView(context) {

    /**
     * Local-char range → source-absolute-char mapping. Each segment is the
     * contiguous region of this view's text produced by one [PageElement.Text]
     * — gaps between segments correspond to the paragraph separator chars
     * (`\n\n`) we insert when merging multiple paragraphs into a single view.
     * [zeroWidth] = 全文翻译的译文段（issue #864）：整段映射到同一个源偏移。
     */
    private data class Segment(
        val localStart: Int,
        val localEnd: Int,
        val absoluteStart: Int,
        val zeroWidth: Boolean = false,
    ) {
        val absoluteEnd: Int get() = if (zeroWidth) absoluteStart else absoluteStart + (localEnd - localStart)

        fun toAbsolute(localOffset: Int): Int =
            if (zeroWidth) absoluteStart else absoluteStart + (localOffset - localStart)
    }
    private val segments = mutableListOf<Segment>()

    /** Hook fired when the ActionMode is created for a fresh selection so the
     *  host can populate `activeSelection` before the user taps a menu item. */
    var onSelectionStarted: ((block: ReaderTextBlockView, absStart: Int, absEnd: Int, text: CharSequence) -> Unit)? = null
    var onSelectionChanged: ((block: ReaderTextBlockView, absStart: Int, absEnd: Int, text: CharSequence) -> Unit)? = null
    var onSelectionEnded: ((block: ReaderTextBlockView) -> Unit)? = null

    /** Menu definition (title + id), populated by the host. Action dispatch flows
     *  back through [onMenuAction]. */
    data class MenuEntry(val id: Int, val title: CharSequence)

    var menuEntries: List<MenuEntry> = emptyList()
    var onMenuAction: ((id: Int) -> Unit)? = null

    /**
     * Fired when a short tap that didn't produce (or dismiss) a selection
     * lands on this text block. Coordinates are in this view's own space;
     * host is expected to translate to its own frame via [View.getX]/[View.getY].
     */
    var onBareTap: ((xInBlock: Float, yInBlock: Float) -> Unit)? = null

    private var downX: Float = 0f
    private var downY: Float = 0f
    private var downTime: Long = 0L
    private var lastUpUptime: Long = 0L
    private var swallowingDoubleTap = false

    init {
        // Layout-affecting settings (padding, break strategy, hyphenation,
        // fallback line spacing, include-font-padding) are applied through the
        // SAME helper that configures the paginator's measuring TextView. Any
        // drift here becomes a pagination/render mismatch, so keep them
        // together in [TextMeasurer.applyLayoutSettings].
        TextMeasurer.applyLayoutSettings(this)
        setTextIsSelectable(true)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
            // 与 NovelScrollReaderView 同源：禁用智能选词动画路径（SelectionActionModeHelper
            // 见 TextClassifier.NO_OP 会跳过 TextClassificationAsyncTask 与 SmartSelectSprite），
            // 避免自定义行高/段距/首行缩进 span 触发 SmartSelectSprite 中心点越界崩溃。
            setTextClassifier(android.view.textclassifier.TextClassifier.NO_OP)
        }
        // setTextIsSelectable(true) → focusable, long-clickable, and an
        // ArrowKeyMovementMethod installed — we want all that. What we don't
        // want is the default link/ripple highlight on selection.
        highlightColor = 0x665B6EFF
        setBackgroundColor(Color.TRANSPARENT)
        customSelectionActionModeCallback = buildActionModeCallback()
    }

    /**
     * Bind a contiguous run of text elements (possibly from multiple
     * paragraphs) into a single TextView so the native selection can drag
     * across paragraph boundaries.
     *
     * Between consecutive paragraphs we insert `\n\u200B\n` and stretch the
     * descent of the marker line via [GapLineHeightSpan] to match the pixel
     * gap the paginator budgeted ([TypeStyle.paragraphSpacingPx]). When that
     * gap is zero we emit a bare `\n` instead: a marker line with no span
     * falls back to one natural line height, which is what made a 0.0 setting
     * render like the 0.8 default. First-line indent is reapplied via
     * [LeadingMarginSpan.Standard] against the sliced range (the original
     * layout's LeadingMarginSpan is lost when we call `.toString()`).
     * Line-break positions survive the merge because we preserve paint, width,
     * line-spacing and the greedy break strategy used by the paginator.
     */
    fun bindTextGroup(elements: List<PageElement.Text>, style: TypeStyle) {
        segments.clear()
        val sb = SpannableStringBuilder()
        val textLineHeight = style.textLineHeightPx
        val translationLineHeight = style.translationLineHeightPx
        elements.forEachIndexed { idx, element ->
            val rawSlice = element.text.toString().trimEnd('\n')

            val segLocalStart = sb.length
            sb.append(rawSlice)
            val segLocalEnd = sb.length
            segments += Segment(
                localStart = segLocalStart,
                localEnd = segLocalEnd,
                absoluteStart = element.absoluteCharStart,
                zeroWidth = element.isTranslation,
            )

            if (element.isInterlinear && segLocalEnd > segLocalStart) {
                // 双语对照的译文：字号降一级 + 次要文字色。分页测量用的是同一个整数像素字号
                // （见 TypeStyle.translationPaint），换行位置一致。
                sb.setSpan(
                    AbsoluteSizeSpan(style.translationPaint.textSize.roundToInt()),
                    segLocalStart, segLocalEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
                sb.setSpan(
                    ForegroundColorSpan(style.translationPaint.color),
                    segLocalStart, segLocalEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
            if (!element.isInterlinear && element.isFirstLineOfParagraph && style.firstLineIndentPx > 0f) {
                sb.setSpan(
                    LeadingMarginSpan.Standard(style.firstLineIndentPx.toInt(), 0),
                    segLocalStart, segLocalEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
            // Pin every line of THIS paragraph's text to the uniform height
            // BEFORE we move on — so the span is scoped to the element range
            // and never touches the gap line below.
            if (segLocalEnd > segLocalStart) {
                sb.setSpan(
                    TextMeasurer.FixedLineHeightSpan(if (element.isInterlinear) translationLineHeight else textLineHeight),
                    segLocalStart, segLocalEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }

            if (idx < elements.size - 1) {
                // Zero paragraph spacing must mean zero. A marker line with no
                // line-height span falls back to one natural line height, which
                // is ~0.8 x fontHeight (the old default), so a 0.0 setting rendered
                // like the old default; the extra line was never budgeted by the
                // paginator either, which clipped the page bottom. Emit a bare
                // LF so a zero gap really costs zero height.
                val pixelGap = (elements[idx + 1].top - element.bottom).coerceAtLeast(0f).roundToInt()
                if (pixelGap > 0) {
                    // `\n\u200B\n` — a terminating LF, a zero-width-space
                    // marker, and another LF. The ZWSP sits in its own
                    // single-line paragraph, so the line-height span below can
                    // target it without bleeding onto the surrounding text
                    // paragraphs.
                    sb.append('\n')
                    val gapLineStart = sb.length
                    sb.append('\u200B')
                    val gapLineEnd = sb.length
                    sb.append('\n')
                    sb.setSpan(
                        AbsoluteSizeSpan(1),
                        gapLineStart, gapLineEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                    sb.setSpan(
                        GapLineHeightSpan(pixelGap),
                        gapLineStart, gapLineEnd, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                    )
                } else {
                    sb.append('\n')
                }
            }
        }
        setTextSize(TypedValue.COMPLEX_UNIT_PX, style.textPaint.textSize)
        typeface = style.textPaint.typeface
        setTextColor(style.textPaint.color)
        letterSpacing = style.textPaint.letterSpacing
        // Line heights are driven entirely by the per-range FixedLineHeight
        // and GapLineHeight spans above — reset setLineSpacing to a no-op
        // so its (add, mult) path doesn't compound on top of them.
        setLineSpacing(0f, 1f)
        text = sb
        highlightColor = style.selectionColor
    }

    /**
     * Apply a list of absolute-coord highlight ranges as [BackgroundColorSpan]s
     * over this block's text. Replaces previously applied overlay spans each
     * call — safe to invoke on every overlay change. Ranges outside this
     * block's segments are ignored; partial overlaps are clipped.
     */
    fun applyOverlayHighlights(hits: List<HighlightRange>) {
        val t = text as? Spannable ?: return
        t.getSpans(0, t.length, SearchHighlightSpan::class.java).forEach { t.removeSpan(it) }
        if (segments.isEmpty()) return
        for (hit in hits) {
            for (seg in segments) {
                if (seg.zeroWidth) continue
                val s = maxOf(hit.absoluteStart, seg.absoluteStart)
                val e = minOf(hit.absoluteEnd, seg.absoluteEnd)
                if (e <= s) continue
                val localStart = seg.localStart + (s - seg.absoluteStart)
                val localEnd = seg.localStart + (e - seg.absoluteStart)
                t.setSpan(
                    SearchHighlightSpan(hit.color),
                    localStart, localEnd,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
                )
            }
        }
        invalidate()
    }

    /** Marker subclass so we can find-and-remove our own overlay spans on
     *  refresh without touching the paginator's layout spans. */
    private class SearchHighlightSpan(color: Int) : BackgroundColorSpan(color)

    /**
     * Convert this block's local char offset to the source-absolute offset.
     * When [localOffset] falls inside a paragraph separator (between segments)
     * it snaps to the adjacent paragraph's edge.
     */
    fun localToAbsolute(localOffset: Int): Int {
        if (segments.isEmpty()) return 0
        for (seg in segments) {
            if (localOffset <= seg.localEnd) {
                return seg.toAbsolute(localOffset.coerceAtLeast(seg.localStart))
            }
        }
        return segments.last().absoluteEnd
    }

    fun absoluteCharAt(x: Float, y: Float): Int? {
        val offset = textOffsetAt(x, y) ?: return null
        val segment = segments.firstOrNull { offset in it.localStart until it.localEnd } ?: return null
        return segment.toAbsolute(offset)
    }

    private fun buildActionModeCallback(): ActionMode.Callback {
        return object : ActionMode.Callback {
            override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean {
                populateMenu(menu)
                notifySelection(onSelectionStarted)
                return true
            }

            override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean {
                // Rebuild on every prepare: the platform's Editor injects its own
                // stock items (selectAll / share / translate / PROCESS_TEXT
                // targets) into the same Menu after onCreateActionMode returns,
                // so a one-shot clear() in onCreate leaves duplicates behind on
                // selection-change refreshes. Blast the whole menu and replay
                // our entries each time — cheap at this scale.
                populateMenu(menu)
                notifySelection(onSelectionChanged)
                return true
            }

            override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean {
                val id = item.itemId
                if (id == ID_SELECT_ALL) {
                    performSelectAll()
                    // Keep the mode open — the refreshed selection will be
                    // reported via [onPrepareActionMode] + [notifySelection].
                    notifySelection(onSelectionChanged)
                    mode.invalidate()
                    return true
                }
                if (menuEntriesHasId(id)) {
                    notifySelection(onSelectionChanged)
                    onMenuAction?.invoke(id)
                    mode.finish()
                    return true
                }
                return false
            }

            override fun onDestroyActionMode(mode: ActionMode) {
                onSelectionEnded?.invoke(this@ReaderTextBlockView)
            }
        }
    }

    private fun populateMenu(menu: Menu) {
        menu.clear()
        menuEntries.forEachIndexed { index, entry ->
            menu.add(Menu.NONE, entry.id, index, entry.title)
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_ALWAYS)
        }
    }

    private fun menuEntriesHasId(id: Int): Boolean =
        menuEntries.any { it.id == id }

    private fun notifySelection(cb: ((ReaderTextBlockView, Int, Int, CharSequence) -> Unit)?) {
        if (cb == null) return
        val start = selectionStart.coerceAtLeast(0)
        val end = selectionEnd.coerceAtLeast(start)
        val sliced = if (end > start && end <= text.length) text.subSequence(start, end) else ""
        cb(this, localToAbsolute(start), localToAbsolute(end), sliced)
    }

    /**
     * Transparent for clicks when nothing is selected — a bare tap should fall
     * through to the parent [NovelReaderView] so the tap-zones (flip / chrome
     * toggle) keep working on text areas. Long-press still goes to TextView via
     * super() so native selection starts; once a selection is active, TextView
     * consumes all motion (handles, drag).
     */
    private fun performSelectAll() {
        val t = text
        val spannable: Spannable = when (t) {
            is Spannable -> t
            else -> {
                val s = SpannableString(t)
                text = s
                s
            }
        }
        Selection.setSelection(spannable, 0, spannable.length)
    }

    /**
     * Pins a line's font metrics so the rendered line (after StaticLayout
     * applies `lineSpacingMultiplier`) is exactly the target pixel height.
     *
     * Must be applied to a span range that lives entirely inside a
     * *single-line* paragraph (we sandwich a ZWSP between two `\n`s for
     * this). On a multi-line paragraph the span would drag every line —
     * the very trap that made the previous version's per-line gaps stack.
     *
     * Why pin (not add): StaticLayout post-multiplies `(descent-ascent)` by
     * the line-spacing multiplier, so an additive span gets re-amplified.
     * Setting ascent=0, descent=targetDescent makes the multiplied line
     * height deterministic; the caller feeds in `gap / mult` so the final
     * rendered line ends up at `gap` pixels.
     */
    private class GapLineHeightSpan(private val targetDescent: Int) : LineHeightSpan {
        override fun chooseHeight(
            text: CharSequence,
            start: Int,
            end: Int,
            spanstartv: Int,
            v: Int,
            fm: Paint.FontMetricsInt,
        ) {
            fm.ascent = 0
            fm.top = 0
            fm.descent = targetDescent
            fm.bottom = targetDescent
        }
    }

    companion object {
        /** Menu id reserved for the TextView's built-in "全选本页" action.
         *  Routed inside [ReaderTextBlockView] — host's [onMenuAction] is not
         *  called for this id. */
        const val ID_SELECT_ALL = -100
    }

    /**
     * TextView with `textIsSelectable = true` consumes every tap as a no-op
     * click, which kills the reader's flip-on-tap zones over text areas.
     * Android doesn't dispatch an intercepted UP to the parent's
     * `onTouchEvent` (only cancels the child), so the tap can't be rescued
     * upstream. Detect bare taps here and relay via [onBareTap].
     *
     * A bare tap means: DOWN and UP within a short time and small travel,
     * with no selection created or dismissed.
     *
     * Blocks are pooled across page flips, so the platform Editor sees two
     * quick page-turn taps as a double tap and selects a word on the new page
     * (#1150). A DOWN inside the double-tap window never reaches TextView;
     * selection is long-press only. Editor measures the window with
     * [SystemClock.uptimeMillis] at UP, and our timestamp is never earlier.
     */
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val hadSelectionAtDown = selectionStart != selectionEnd
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            downX = event.x
            downY = event.y
            downTime = System.currentTimeMillis()
            swallowingDoubleTap = !hadSelectionAtDown &&
                SystemClock.uptimeMillis() - lastUpUptime <= ViewConfiguration.getDoubleTapTimeout()
        }
        val handled = swallowingDoubleTap || super.onTouchEvent(event)
        if (event.actionMasked == MotionEvent.ACTION_CANCEL) swallowingDoubleTap = false
        if (event.actionMasked == MotionEvent.ACTION_UP) {
            lastUpUptime = SystemClock.uptimeMillis()
            swallowingDoubleTap = false
            val nowHasSelection = selectionStart != selectionEnd
            if (!hadSelectionAtDown && !nowHasSelection) {
                val elapsed = System.currentTimeMillis() - downTime
                val dx = event.x - downX
                val dy = event.y - downY
                val travel = kotlin.math.hypot(dx, dy)
                val slopPx = context.resources.displayMetrics.density * 8f
                if (elapsed < 260L && travel < slopPx) {
                    onBareTap?.invoke(event.x, event.y)
                }
            }
        }
        return handled
    }

    /**
     * Hard-disable internal vertical scrolling. A page is a fixed rect; any
     * scroll here means content drifted past the paginator's budget and the
     * right recovery is to clip, not to let the user pan the block inside
     * itself. `setTextIsSelectable(true)` installs ArrowKeyMovementMethod, and
     * Editor code paths (bringPointIntoView on cursor moves, long-press
     * selection auto-scroll, accessibility) can still call [scrollTo] /
     * [scrollBy] behind our back — neutralise those entry points.
     *
     * Horizontal scroll is left untouched: we never set
     * [setHorizontallyScrolling], so the TextView has no cause to scroll on X
     * anyway, and preserving `scrollTo(x, 0)` keeps bidi edge cases intact.
     */
    override fun canScrollVertically(direction: Int): Boolean = false

    override fun scrollTo(x: Int, y: Int) {
        super.scrollTo(x, 0)
    }

    override fun scrollBy(x: Int, y: Int) {
        super.scrollBy(x, 0)
    }
}

/** Hit-test actual text, excluding margins and paragraph spacers. */
internal fun android.widget.TextView.textOffsetAt(x: Float, y: Float): Int? {
    val textLayout = layout ?: return null
    val localX = x - totalPaddingLeft + scrollX
    val localY = y - totalPaddingTop + scrollY
    if (localY < 0 || localY >= textLayout.height) return null
    val line = textLayout.getLineForVertical(localY.toInt())
    if (localX < textLayout.getLineLeft(line) || localX >= textLayout.getLineRight(line)) return null
    return textLayout.getOffsetForHorizontal(line, localX).coerceAtMost(text.length - 1).takeIf { it >= 0 }
}
