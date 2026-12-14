package ceui.pixiv.ui.muted

import android.app.Activity
import android.content.Context
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.BackgroundColorSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import androidx.annotation.StringRes
import ceui.lisa.R
import ceui.lisa.models.TagsBean
import ceui.lisa.utils.PixivOperate
import ceui.pixiv.ui.muted.TagRuleConflict.Hit
import ceui.pixiv.ui.muted.TagRuleConflict.Keep
import ceui.pixiv.ui.muted.TagRuleConflict.displayName
import ceui.pixiv.ui.muted.TagRuleConflict.isRegexRule
import ceui.pixiv.ui.muted.TagRuleConflict.leftKeep
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogAction
import ceui.pixiv.witstudio.theme.V3Palette

/**
 * 「标签冲突 / 标签重复」弹窗：把 [TagRuleConflict.findIncomingConflicts] 算出的重叠摆给用户，
 * 让他决定留哪一边。判定不在这里，这里只管问和落库。
 *
 * ## 为什么只有一个弹窗、两颗按钮
 * 一次可能问出好几条（批量屏蔽一次勾十几条标签），逐条弹窗会把用户拖进「关一个再来一个」的
 * 循环，而且每关一个就丢一次上下文。所以全部冲突行摆进同一个正文，两颗按钮对整批统一裁决。
 *
 * ## 底色刻意不用红绿
 * 黑名单与白名单是两种对等立场，没有对错。染成红色等于指责用户「你这样是错的」。中性深底
 * （黑名单）配主题浅底（白名单）足够区分，且日夜两套由 [V3Palette] 运行时派生、自动跟随。
 *
 * ## 按钮是「留哪一边」，不是「确定 / 取消」
 * 被动取消留给点弹窗外部——横排三颗按钮在小屏会挤到换行，而「取消」本身就是「什么都别做」，
 * 点空白处已经表达了。
 */
object TagRuleConflictDialog {

    /**
     * 弹出冲突裁决窗。没有冲突时不该调到这里——调用方先用
     * [TagRuleConflict.findIncomingConflicts] 判空，走各自的无冲突路径（直接落库）。
     *
     * @param onDecision 用户选了哪一边。**只在这一刻回调**，点弹窗外部取消不会有回调，
     *                   调用方因此天然得到「什么都没发生」的语义，不用特殊处理。
     */
    fun show(context: Context, hits: List<Hit>, onDecision: (Keep) -> Unit) {
        if (hits.isEmpty()) return
        if (context is Activity && (context.isFinishing || context.isDestroyed)) return
        val palette = V3Palette.from(context)

        // 只要有一条是跨名单的，就用「保留黑名单 / 保留白名单」那套文案：那是更严重的一种，
        // 用户的注意力该先落在它上面。混批时同类那几条也跟着同一次裁决走。
        val cross = hits.firstOrNull { !it.sameList() }
        val mixed = cross != null && hits.any { it.sameList() }
        // 左永远是「主动」那一格，右是它的反面；混批时按钮按跨名单口径展示，Keep 也必须按跨名单方向计算。
        val leftChoice = resolveLeftChoice(hits)
        val rightChoice = if (leftChoice == Keep.INCOMING) Keep.EXISTING else Keep.INCOMING

        val title = if (cross != null) {
            R.string.tag_conflict_title
        } else {
            R.string.tag_conflict_title_dup
        }
        // 跨类时两颗按钮的文案就是「保留黑名单 / 保留白名单」——点名立场，比「保留新增」更不容易选错。
        val left = if (cross != null) {
            context.getString(R.string.tag_conflict_keep_block)
        } else {
            context.getString(R.string.tag_conflict_keep_new)
        }
        val right = if (cross != null) {
            context.getString(R.string.tag_conflict_keep_allow)
        } else {
            context.getString(R.string.tag_conflict_keep_old)
        }

        WitDialog.MessageDialogBuilder(context)
            .setTitle(context.getString(title))
            .setMessage(body(context, palette, hits, cross != null, mixed))
            .addAction(
                0,
                left,
                WitDialogAction.ACTION_PROP_NEUTRAL,
            ) { dialog, _ ->
                dialog.dismiss()
                onDecision(leftChoice)
            }
            .addAction(
                0,
                right,
                WitDialogAction.ACTION_PROP_POSITIVE,
            ) { dialog, _ ->
                dialog.dismiss()
                onDecision(rightChoice)
            }
            .show()
    }

    /**
     * 按用户的裁决逐条写库，返回**还需要写入**的 incoming 规则。
     *
     * 两条路：
     * - [Keep.INCOMING]：删掉每一条冲突里对面那条，返回整批 incoming（含没冲突的）。
     * - [Keep.EXISTING]：对面那条不动，只返回**没冲突**的那些；冲突的那几条放弃。
     *
     * 后者只放弃冲突的、不整批丢弃，是本实现相对计划书那句「放弃新增，名单维持不动」的取舍：
     * 批量勾 10 条、其中 2 条撞车时，为了 2 条把另外 8 条一起扔掉，用户八成要骂人。单条场景
     * （最常走的那条路）两种解释结果相同。
     *
     * 调用方负责线程与 toast——这里只动库、不弹任何提示，因为一次裁决可能同时写好几条。
     *
     * @param stale      改名前的旧规则，老名字那一行会在裁决的同时被删掉；新增场景传 null
     * @param staleAllow 旧规则在哪个名单（{@code stale} 为 null 时无意义）
     */
    fun resolve(
        hits: List<Hit>,
        keep: Keep,
        incoming: List<TagsBean>,
        stale: TagsBean? = null,
        staleAllow: Boolean = false,
    ): List<TagsBean> {
        // 改名：老名字那一行在这里就删掉，不等调用方看返回值。调用方拿到空表（用户选了
        // 「保留原有」）会直接返回不落库，旧行要是留到那时才删，就永远删不掉了——用户看到
        // 的是「改名没生效」，实际库多了一条他以为早换掉的规则。
        if (stale != null && !stale.name.isNullOrEmpty()) remove(stale, staleAllow)
        if (hits.isEmpty()) return incoming
        val affected = hits.groupBy { keyOf(it.incoming, it.incomingAllow) }
        return when (keep) {
            Keep.INCOMING -> {
                // 对面那条逐条删除；同一行被多条命中时只删一次。
                hits.map { keyOf(it.existing, it.existingAllow) to it }
                    .distinctBy { it.first }
                    .forEach { (_, hit) -> remove(hit.existing, hit.existingAllow) }
                incoming
            }
            Keep.EXISTING -> incoming.filter { bean ->
                keyOf(bean, hits[0].incomingAllow) !in affected
            }
        }
    }

    /** 一条规则的身份：名单 + 名字 + 模式。同名同模式但分属两个名单是两条不同的记录。 */
    private fun keyOf(bean: TagsBean, allow: Boolean): String =
        (if (allow) "allow:" else "block:") + displayName(bean) +
            (if (isRegexRule(bean)) ":re" else ":txt")

    private fun remove(bean: TagsBean, allow: Boolean) {
        val rawName = bean.name
        if (rawName.isNullOrEmpty()) return
        val payload = TagsBean().apply { this.name = rawName }
        if (allow) {
            PixivOperate.unAllowTag(payload, false)
        } else {
            PixivOperate.unMuteTag(payload, false)
        }
    }

    /** 左按钮对应的裁决方向；混批含跨名单冲突时统一按跨名单口径（黑名单在左）。 */
    internal fun resolveLeftChoice(hits: List<Hit>): Keep {
        val hasCross = hits.any { !it.sameList() }
        return leftKeep(hits[0].incomingAllow, !hasCross)
    }

    /** 构造弹窗正文；供单测直接验证多语言换序模板与批量文案着色。 */
    internal fun buildMessage(
        context: Context,
        palette: V3Palette,
        hits: List<Hit>,
    ): CharSequence {
        val cross = hits.any { !it.sameList() }
        val mixed = cross && hits.any { it.sameList() }
        return body(context, palette, hits, cross, mixed)
    }

    // ── 正文 ────────────────────────────────────────────────────────────

    private fun body(
        context: Context,
        palette: V3Palette,
        hits: List<Hit>,
        cross: Boolean,
        mixed: Boolean,
    ): CharSequence {
        if (cross && hits.size == 1) {
            return singleCross(context, palette, hits[0], mixed)
        }
        if (cross) {
            return batchCross(context, palette, hits, mixed)
        }
        return singleSameList(context, palette, hits)
    }

    /** 单条跨类：「罗小黑战记」已在黑名单，与白名单的「罗小黑」重叠。 */
    private fun singleCross(
        context: Context,
        palette: V3Palette,
        hit: Hit,
        mixed: Boolean,
    ): CharSequence {
        val existing = sideOf(context, palette, hit.existingAllow)
        val incoming = sideOf(context, palette, hit.incomingAllow)
        val builder = formatStyled(
            context,
            R.string.tag_conflict_body_cross,
            existing.paint(displayName(hit.existing)),
            existing.paint(existing.label),
            incoming.paint(incoming.label),
            incoming.paint(displayName(hit.incoming)),
        )
        if (mixed) {
            builder.append("\n")
            builder.append(context.getString(R.string.tag_conflict_mixed_hint))
        }
        return builder
    }

    /** 单名单重复：白名单里已有「罗小黑」，新加的「罗小黑战记」与它重叠。 */
    private fun singleSameList(
        context: Context,
        palette: V3Palette,
        hits: List<Hit>,
    ): CharSequence {
        val side = sideOf(context, palette, hits[0].incomingAllow)
        val first = hits[0]
        val builder = formatStyled(
            context,
            R.string.tag_conflict_body_dup,
            side.paint(side.label),
            side.paint(displayName(first.existing)),
            side.paint(displayName(first.incoming)),
        )
        if (hits.size > 1) {
            builder.append("\n")
            builder.append(context.getString(R.string.tag_conflict_more, hits.size - 1))
        }
        return builder
    }

    /** 批量跨类：一句汇总 + 每行一对。 */
    private fun batchCross(
        context: Context,
        palette: V3Palette,
        hits: List<Hit>,
        mixed: Boolean,
    ): CharSequence {
        val incoming = sideOf(context, palette, hits[0].incomingAllow)
        val opposite = sideOf(context, palette, !hits[0].incomingAllow)
        val builder = formatStyled(
            context,
            R.string.tag_conflict_body_batch,
            hits.size,
            opposite.paint(opposite.label),
        )
        hits.forEach { hit ->
            val existing = sideOf(context, palette, hit.existingAllow)
            builder.append("\n")
            builder.append(
                formatStyled(
                    context,
                    R.string.tag_conflict_line,
                    existing.paint(existing.label),
                    existing.paint(displayName(hit.existing)),
                    incoming.paint(incoming.label),
                    incoming.paint(displayName(hit.incoming)),
                ),
            )
        }
        if (mixed) {
            builder.append("\n")
            builder.append(context.getString(R.string.tag_conflict_mixed_hint))
        }
        return builder
    }

    // ── 着色 ────────────────────────────────────────────────────────────

    /** 一侧名单的配色。黑名单走中性深底（不抢主题色），白名单走主题浅底。 */
    private class Side(val label: String, val bg: Int, val fg: Int) {
        /** 这一侧某个词该贴的底色 / 前景。 */
        fun paint(token: String): Token = Token(token, bg, fg)
    }

    private fun sideOf(context: Context, palette: V3Palette, allow: Boolean): Side =
        if (allow) {
            Side(
                label = context.getString(R.string.tag_list_allow),
                bg = palette.alpha20,
                fg = palette.textAccent,
            )
        } else {
            Side(
                label = context.getString(R.string.tag_list_block),
                bg = context.getColor(R.color.v3_surface_3),
                fg = context.getColor(R.color.v3_text_1),
            )
        }

    private class Token(val text: String, val bg: Int, val fg: Int)

    /**
     * 把模板整句里的若干 [Token] 逐段贴底色 / 加粗 / 上色。
     *
     * 为什么不「拆成多段 string 再逐段拼」：那样一句话会碎成七八个资源键，翻译者拼不出语序，
     * 换语言就散架。这里把私有区唯一哨兵传给 [Context.getString] 让 `String.format` 按各语言真实语序
     * 落位（英/俄语的 `tag_conflict_body_cross` 会把 `%4$s` 排在 `%3$s` 之前），再从右向左替换为
     * 真实文案并贴 span——既保住整句可译，也不受占位符顺序或短标签名与正文重合的影响。
     *
     * [BackgroundColorSpan] 画的是紧贴文字的矩形、没有内边距，所以底色 span 向两侧各扩一个
     * 半角空格——空格本身也带底色，于是小括号内外有了呼吸。这是权衡后的取巧：自绘圆角
     * LineBackgroundSpan 在一句话里套四段不同底色会很啰嗦。
     */
    private fun formatStyled(
        context: Context,
        @StringRes resId: Int,
        vararg args: Any,
    ): SpannableStringBuilder {
        val markers = ArrayList<Pair<String, Token>>(args.size)
        val formatArgs = Array<Any>(args.size) { index ->
            val arg = args[index]
            if (arg is Token) {
                val marker = "\uE000$index\uE001"
                markers.add(marker to arg)
                marker
            } else {
                arg
            }
        }
        val formatted = context.getString(resId, *formatArgs)
        val builder = SpannableStringBuilder(formatted)
        val placements = markers.mapNotNull { (marker, token) ->
            val start = formatted.indexOf(marker)
            if (start < 0) null else Triple(start, start + marker.length, token)
        }.sortedByDescending { it.first }

        placements.forEach { (start, end, token) ->
            builder.replace(start, end, token.text)
            if (token.text.isEmpty()) return@forEach
            val tokenEnd = start + token.text.length
            val bgStart = if (start > 0 && builder[start - 1] == ' ') start - 1 else start
            val bgEnd = if (tokenEnd < builder.length && builder[tokenEnd] == ' ') tokenEnd + 1 else tokenEnd
            builder.setSpan(
                BackgroundColorSpan(token.bg),
                bgStart,
                bgEnd,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            builder.setSpan(
                ForegroundColorSpan(token.fg),
                start,
                tokenEnd,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
            builder.setSpan(
                StyleSpan(Typeface.BOLD),
                start,
                tokenEnd,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE,
            )
        }
        return builder
    }
}
