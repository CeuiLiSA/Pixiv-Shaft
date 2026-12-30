package ceui.pixiv.widgets

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.util.AttributeSet
import android.util.LruCache
import androidx.core.graphics.toColorInt
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.findViewTreeLifecycleOwner
import androidx.lifecycle.lifecycleScope
import ceui.lisa.R
import ceui.lisa.activities.SearchActivity
import ceui.lisa.activities.Shaft
import ceui.lisa.core.JavaAsync
import ceui.lisa.database.AppDatabase
import ceui.lisa.database.SearchEntity
import ceui.lisa.helper.IllustNovelFilter
import ceui.lisa.models.TagsBean
import ceui.lisa.utils.ClipBoardUtils
import ceui.lisa.utils.LocalRuleDb
import ceui.lisa.utils.Params
import ceui.lisa.utils.PixivOperate
import ceui.lisa.utils.SearchTypeUtil
import ceui.loxia.Tag
import ceui.pixiv.analytics.Analytics
import ceui.pixiv.db.DbCallTracker
import ceui.pixiv.ui.muted.TagRuleConflict
import ceui.pixiv.ui.muted.TagRuleConflictDialog
import ceui.pixiv.ui.prime.CorpusNavigation
import ceui.pixiv.ui.prime.CorpusTopicGate
import ceui.pixiv.ui.prime.CorpusTopicSupport
import ceui.pixiv.ui.prime.trackCorpusEntryFromContext
import ceui.pixiv.ui.settings.CustomThemeColor
import ceui.pixiv.ui.settings.ThemeColorCatalog
import ceui.pixiv.ui.synonym.SynonymOperate
import ceui.pixiv.ui.translate.translateTag
import ceui.pixiv.utils.buildPinnedTagPreviewJson
import ceui.pixiv.utils.pinnedTagTranslation
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.theme.V3Palette
import ceui.pixiv.witstudio.widget.WitTagFlowView
import ceui.pixiv.witstudio.widget.WitTagItem
import com.hjq.toast.Toaster
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import timber.log.Timber

internal fun resolveTagTranslationColor(palette: V3Palette): Int {
    // 译文属"非原文"：一律走未增强口径，用户设的颜色不该被增强静默改掉。
    val settings = Shaft.sSettings ?: return palette.textTagAux
    if (settings.isTagTranslationColorFollowTheme) return palette.textTagAux
    val index = settings.tagTranslationColorIndex
    val hex = when {
        index == CustomThemeColor.INDEX ->
            CustomThemeColor.normalize(settings.tagTranslationColorCustomHex)
        index in ThemeColorCatalog.entries.indices -> ThemeColorCatalog.hexOf(index)
        else -> null
    } ?: return palette.textTagAux
    return palette.tagAuxTextColor(V3Palette(hex.toColorInt(), palette.isDark).textTag)
}

/** Pixiv 标签的业务入口。布局、主题、编辑器与选择能力统一由 witstudio 提供。 */
class V3TagFlowView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : WitTagFlowView(context, attrs, defStyleAttr) {
    var searchIndex: Int = 0
    var onPinTag: ((name: String, translated: String?, newPinned: Boolean) -> Unit)? = null
    var onViewAuthorWorks: ((name: String) -> Unit)? = null
    /** 搜索首页把标签拼进输入框做多标签搜索（#1183）；不设则菜单里没有这一项。 */
    var onAppendToSearch: ((name: String) -> Unit)? = null
    /** 搜索首页在固定 / 屏蔽状态变化后刷新（固定区、热门标签行）；详情和 feed 无需额外处理。 */
    var onTagActionsChanged: Runnable? = null

    private var pendingMenuJob: Job? = null

    override fun onDetachedFromWindow() {
        pendingMenuJob?.cancel()
        pendingMenuJob = null
        super.onDetachedFromWindow()
    }

    override fun setItems(values: List<WitTagItem>) {
        values.forEach { item ->
            item.translation?.takeIf { it.isNotBlank() }?.let { knownTranslations.put(item.name, it) }
        }
        super.setItems(values)
    }

    fun setTags(tags: List<Tag>) {
        setItems(tags.map { WitTagItem(it.name.orEmpty(), it.name.orEmpty(), it.translated_name) })
    }

    fun setJavaTags(tags: List<TagsBean>) {
        setItems(tags.map { WitTagItem(it.name.orEmpty(), it.name.orEmpty(), it.translated_name) })
    }

    override fun translationColor(palette: V3Palette): Int = resolveTagTranslationColor(palette)

    override fun onDefaultTagClick(item: WitTagItem) {
        context.startActivity(Intent(context, SearchActivity::class.java).apply {
            putExtra(Params.KEY_WORD, item.name)
            putExtra(Params.INDEX, searchIndex)
        })
    }

    override fun onDefaultTagLongClick(item: WitTagItem): Boolean {
        showTagActionMenu(item.name, item.translation)
        return true
    }

    @JvmOverloads
    fun showTagActionMenu(name: String, translation: String?, allowTopicAuthors: Boolean = true) {
        val appContext = context.applicationContext ?: context
        val wasAttached = isAttachedToWindow
        pendingMenuJob?.cancel()
        pendingMenuJob = localScope().launch(DbCallTracker.pageContextElement(context.findActivity())) {
            val (existing, alreadyMuted) = try {
                LocalRuleDb.execute {
                    val existing = PixivOperate.getSearchHistory(name, SearchTypeUtil.SEARCH_TYPE_DB_KEYWORD)
                    val alreadyMuted = AppDatabase.getAppDatabase(appContext).searchDao()
                        .getTagMuteEntityByID(name.hashCode()) != null
                    existing to alreadyMuted
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Timber.w(e, "V3TagFlowView.showTagActionMenu query failed")
                return@launch
            }
            if (!canShowHostDialog(wasAttached)) return@launch
            showTagActionMenu(name, translation, allowTopicAuthors, existing, alreadyMuted)
        }
    }

    private fun showTagActionMenu(
        name: String,
        translation: String?,
        allowTopicAuthors: Boolean,
        existing: SearchEntity?,
        alreadyMuted: Boolean,
    ) {
        val translated = translation?.takeIf { it.isNotBlank() }
            ?: knownTranslations.get(name) ?: pinnedTagTranslation(existing?.previewIllustsJson)
        val hasTranslation = !translated.isNullOrBlank()
        // 顺序：添加到搜索词（可选）/ 原文 / 译文（可选）/ 翻译 / 固定 / 添加为同义词 / 屏蔽 / 该作者相关作品 / 题材作者
        val labels = mutableListOf<String>()
        val actions = mutableListOf<() -> Unit>()
        onAppendToSearch?.let { handler ->
            labels.add(context.getString(R.string.tag_menu_append_to_search))
            actions.add { handler(name) }
        }
        labels.add(context.getString(R.string.v3_tag_menu_copy_original))
        actions.add { copyToClipboard(name) }
        if (hasTranslation) {
            labels.add(context.getString(R.string.v3_tag_menu_copy_translation))
            actions.add { copyToClipboard(translated!!) }
        }
        // 翻译原文（#1054）：冷门 tag 没译名、或 pixiv 只给英文译名时现翻成 app 内语言。
        // 不按「有没有译名」做条件隐藏——译名是英文的情况判不准，恒显示最省心。
        // 协程挂在宿主 Fragment 的 view lifecycle 上（列表/详情都在 Fragment 里），
        // 拿不到再退到 Activity；两者都没有的场合不会有这个菜单。
        labels.add(context.getString(R.string.string_translate_caption))
        actions.add {
            val owner = findViewTreeLifecycleOwner() ?: (context as? LifecycleOwner)
            if (owner != null) {
                translateTag(context, owner.lifecycleScope, name)
            }
        }
        val pinHandler = onPinTag
        val pinned = existing != null && existing.isPinned
        labels.add(context.getString(if (pinned) R.string.string_443 else R.string.string_442))
        actions.add {
            if (pinHandler != null) {
                pinHandler.invoke(name, translated, !pinned)
                onTagActionsChanged?.run()
            } else {
                val wasAttached = isAttachedToWindow
                launchLocalWrite {
                    LocalRuleDb.execute {
                        val preview = existing?.previewIllustsJson ?: buildPinnedTagPreviewJson(
                            TagsBean().apply {
                                this.name = name
                                this.translated_name = translated
                            },
                        )
                        PixivOperate.insertPinnedSearchHistory(
                            name,
                            SearchTypeUtil.SEARCH_TYPE_DB_KEYWORD,
                            !pinned,
                            preview,
                        )
                    }
                    Toaster.showShort(R.string.operate_success)
                    if (!wasAttached || isAttachedToWindow) onTagActionsChanged?.run()
                }
            }
        }
        // 同义词词典（issue #904）：长按标签加入词典，备注自动填译文。
        // 功能总开关默认关闭，关闭时菜单与本功能存在之前完全一致。
        if (Shaft.sSettings.isSynonymDictEnabled) {
            labels.add(context.getString(R.string.synonym_add_as_synonym))
            actions.add {
                SynonymOperate.showAddAsSynonymDialog(context, name, translated)
            }
        }
        // 已屏蔽的 tag 给「取消屏蔽」而不是再屏蔽一次（issue #1003）——重复 muteTag 的
        // REPLACE 会把「已屏蔽但未生效」的记录重置成生效，且用户无从在此解除屏蔽。
        if (alreadyMuted) {
            labels.add(context.getString(R.string.v3_tag_menu_unmute))
            actions.add {
                unMuteTag(name, translated)
            }
        } else {
            labels.add(context.getString(R.string.v3_tag_menu_mute))
            actions.add {
                muteTag(name, translated)
            }
        }

        onViewAuthorWorks?.let { handler ->
            labels.add(context.getString(R.string.tag_menu_author_works))
            actions.add { handler(name) }
        }

        if (allowTopicAuthors && CorpusTopicSupport.isAvailable()) {
            CorpusTopicSupport.normalizeSingleTopicTag(name)?.let { topicTag ->
                labels.add(context.getString(R.string.corpus_tags_action_open_corpus))
                actions.add {
                    trackCorpusEntryFromContext(
                        context,
                        Analytics.CorpusEntry.TAG_LONG_PRESS,
                        Analytics.CorpusScope.TAG_DETAIL,
                    )
                    CorpusNavigation.openTagDetail(context, topicTag)
                }
                labels.add(context.getString(R.string.corpus_topic_authors))
                actions.add {
                    trackCorpusEntryFromContext(
                        context,
                        Analytics.CorpusEntry.TAG_LONG_PRESS,
                        Analytics.CorpusScope.TOPIC_AUTHORS,
                    )
                    CorpusTopicGate.openAuthorsFromContext(context, topicTag)
                }
            }
        }

        // 标题写明按中的是哪个 tag（issue #1003：列表卡片的 chip 小，容易误按）。
        // 原文译文都给，QMUI 标题不限行数，过长会换行不会截断。
        WitDialog.MenuDialogBuilder(context)
            .setTitle(buildString {
                append(name)
                if (hasTranslation) {
                    append("  "); append(translated)
                }
            })
            .addItems(labels.toTypedArray()) { dialog, which ->
                actions[which].invoke()
                dialog.dismiss()
            }
            .show()
    }

    private fun copyToClipboard(text: String) {
        if (ClipBoardUtils.setPrimaryClip(context, ClipData.newPlainText("pixiv-tag", text))) {
            Toaster.showShort(R.string.has_copyed)
        } else {
            Toaster.showShort(R.string.msg_copy_failed)
        }
    }

    /**
     * 长按菜单「屏蔽此 tag」：和「屏蔽标签」列表页走同一套冲突预检。
     *
     * 这里没有多名单上下文（用户就在作品卡片上屏蔽一个标签，落的是黑名单），所以对面只有白名单。
     * 一旦撞上白名单已有的规则，问一句「留哪一边」——否则白名单命中即整条放行，用户加完这条
     * 黑名单会发现它对那件作品毫无作用，却不知道是自己另一条规则让它失效的。
     *
     * 落库与 toast 的先后没变：写成功才报「已屏蔽」。
     */
    private fun muteTag(name: String, translated: String?) {
        val bean = TagsBean().apply {
            this.name = name
            this.translated_name = translated
        }
        val wasAttached = isAttachedToWindow
        launchLocalWrite {
            // Java 方法的参数名对 Kotlin 不可见，这里只能按位置传。
            val hits: List<TagRuleConflict.Hit>? = LocalRuleDb.execute {
                val hits = TagRuleConflict.findIncomingConflicts(
                    listOf(bean),
                    false,
                    IllustNovelFilter.getMutedTags(),
                    IllustNovelFilter.getAllowTags(),
                )
                if (hits.isEmpty()) {
                    PixivOperate.muteTag(bean)
                    null
                } else {
                    hits
                }
            }
            if (hits == null) {
                Toaster.showShort(R.string.string_382)
                if (!wasAttached || isAttachedToWindow) onTagActionsChanged?.run()
                return@launchLocalWrite
            }
            if (!canShowHostDialog(wasAttached)) return@launchLocalWrite
            TagRuleConflictDialog.show(context, hits) { keep ->
                launchLocalWrite {
                    val toWrite = LocalRuleDb.execute {
                        val toWrite = TagRuleConflictDialog.resolve(hits, keep, listOf(bean))
                        toWrite.forEach { PixivOperate.muteTag(it) }
                        toWrite
                    }
                    // 选了「保留白名单」等于没加这条，什么都不该报——它本来就没进过名单，
                    // 说「已取消屏蔽」是答非所问。
                    if (toWrite.isNotEmpty()) Toaster.showShort(R.string.string_382)
                    if (!wasAttached || isAttachedToWindow) onTagActionsChanged?.run()
                }
            }
        }
    }

    private fun unMuteTag(name: String, translated: String?) {
        val bean = TagsBean().apply {
            this.name = name
            this.translated_name = translated
        }
        val wasAttached = isAttachedToWindow
        launchLocalWrite {
            LocalRuleDb.execute { PixivOperate.unMuteTag(bean, false) }
            Toaster.showShort(R.string.string_383)
            if (!wasAttached || isAttachedToWindow) onTagActionsChanged?.run()
        }
    }

    private fun canShowHostDialog(wasAttached: Boolean): Boolean {
        if (wasAttached && !isAttachedToWindow) return false
        val host = context.findActivity()
        return host == null || (!host.isFinishing && !host.isDestroyed)
    }

    private fun localScope(): CoroutineScope {
        val owner = findViewTreeLifecycleOwner() ?: context.findLifecycleOwner()
        return owner?.lifecycleScope ?: JavaAsync.appScope
    }

    private fun launchLocalWrite(block: suspend () -> Unit) {
        JavaAsync.appScope.launch(DbCallTracker.pageContextElement(context.findActivity())) {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Timber.w(e, "V3TagFlowView local rule write failed")
            }
        }
    }

    private companion object {
        // 只记 API 已返回的官方译文；打开菜单不预取网络，搜索历史正文仍保持原文。
        val knownTranslations = LruCache<String, String>(256)
    }
}

private fun Context.findActivity(): Activity? {
    var current: Context = this
    while (true) {
        if (current is Activity) return current
        val base = (current as? ContextWrapper)?.baseContext ?: return null
        if (base === current) return null
        current = base
    }
}

private fun Context.findLifecycleOwner(): LifecycleOwner? {
    var current: Context = this
    while (true) {
        if (current is LifecycleOwner) return current
        val base = (current as? ContextWrapper)?.baseContext ?: return null
        if (base === current) return null
        current = base
    }
}
