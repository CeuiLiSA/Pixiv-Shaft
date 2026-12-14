package ceui.pixiv.ui.muted

import android.os.Bundle
import android.text.InputType
import android.view.MenuItem
import androidx.appcompat.widget.Toolbar
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.RecyclerView
import androidx.viewbinding.ViewBinding
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.database.AppDatabase
import ceui.lisa.databinding.RecyMutedTagBinding
import ceui.lisa.helper.IllustNovelFilter
import ceui.lisa.models.TagsBean
import ceui.lisa.utils.Common
import ceui.lisa.utils.PixivOperate
import ceui.lisa.view.LinearItemDecoration
import ceui.pixiv.db.DbCallTracker
import ceui.pixiv.feeds.FeedFragment
import ceui.pixiv.feeds.FeedItem
import ceui.pixiv.feeds.FeedPage
import ceui.pixiv.feeds.FeedRenderer
import ceui.pixiv.feeds.FeedSource
import ceui.pixiv.feeds.FeedViewModel
import ceui.pixiv.feeds.LoadState
import ceui.pixiv.feeds.feedRenderer
import ceui.pixiv.feeds.feedViewModels
import ceui.pixiv.utils.ppppx
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogAction
import ceui.pixiv.witstudio.dialog.WitDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 「屏蔽标签」列表页（feeds 框架版，替代 legacy FragmentMutedTags + MutedTagAdapter）。
 *
 * 宿主 [ceui.lisa.fragments.FragmentViewPager] 的屏蔽记录分支独占 toolbar/tab，菜单点击经
 * `((Toolbar.OnMenuItemClickListener) current).onMenuItemClick(item)` 派发给当前页——故本类
 * **必须** implements [Toolbar.OnMenuItemClickListener]，原样复刻 legacy 的
 * action_delete（全部删除）/ action_add（新增，普通 + 正则两档）。导入 / 导出由宿主自理，与本页无关。
 *
 * 一个 Fragment 管两份名单：黑名单与白名单只差 type，判定、去重、列表渲染、空态全部同构，
 * 拆成两个 Fragment 会把这些一致性维护两遍。二级分段的点击由宿主经 [setAllowList] 传进来。
 * 两份名单各自一个 [FeedViewModel]（key 不同），切回时直接用上次的结果、不重读库。
 */
class MutedTagsFeedFragment : FeedFragment(), Toolbar.OnMenuItemClickListener {

    /** 当前在看白名单还是黑名单。默认黑名单——白名单是可选增强，没配过的人不该先看到空表。 */
    private var allowMode = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) {
            allowMode = savedInstanceState.getBoolean(STATE_ALLOW_MODE, allowMode)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STATE_ALLOW_MODE, allowMode)
    }

    /**
     * ⚠️ 零捕获约定（见 [feedViewModels] 文档）：两个 lambda 都只捕获字面量 Boolean，
     * 不碰 Fragment 属性，否则 VM 会把旋转前的旧 Fragment 钉在内存里。
     *
     * 白名单那个 autoLoad = false：没点过「白名单」的用户不该在进页面时白读一次库，
     * 首次切过去时由 [setAllowList] 调 [FeedViewModel.ensureLoaded] 补上。
     */
    private val blockVms by feedViewModels<Int>(key = KEY_BLOCK) {
        MutedTagsFeedSource(allow = false)
    }
    private val allowVms by feedViewModels<Int>(key = KEY_ALLOW, autoLoad = false) {
        MutedTagsFeedSource(allow = true)
    }

    /** 随 [allowMode] 指向对应名单的 VM；框架所有读写（刷新 / 改条目 / 空态）都走它。 */
    override val feedViewModel: FeedViewModel<*>
        get() = vmFor(allowMode)

    private fun vmFor(allow: Boolean): FeedViewModel<Int> = if (allow) allowVms else blockVms

    /**
     * 刷新已加载过的黑白两份名单（导入屏蔽记录等外部整体写库场景）。
     * 未首次切入过的懒加载白名单保持不主动查库。
     */
    fun refreshLoadedLists() {
        if (!hasFeedView) return
        scrollToTop()
        feedViewModel.refresh()
        val other = vmFor(!allowMode)
        if (other.uiState.value.hasLoadedOnce) {
            other.refresh()
        }
    }

    /**
     * 切换当前名单，由宿主的二级分段回调。
     *
     * 视图还没建也算成功：宿主的 {@code mFragments} 是它自己 new 的，而 pager 复用的可能是
     * FragmentManager 恢复的旧实例、这份数组里的孤儿从未 attach。切换只改状态，真正订阅发生在
     * 视图重建时的 [onViewCreated]——那时 getter 读到的已经是新状态。视图已建则必须重启订阅，
     * 旧订阅挂在旧 VM 的 StateFlow 上，收不到新名单的数据。
     *
     * 重复传同一个值直接返回：分段控件会出现「点已选中那颗」，不该白重建一次列表。
     */
    fun setAllowList(allow: Boolean) {
        if (allowMode == allow) return
        allowMode = allow
        // 视图未建就此打住：状态已改够，订阅与首屏留给 onViewCreated（那时 getter 读的是新状态）。
        // 在这里往下走会在孤儿实例上取 ViewModelStore 抛 ISE。
        if (!hasFeedView) return
        // 懒加载：白名单首次被切到时补一次首屏（已加载过就 no-op）
        if (allow) allowVms.ensureLoaded()
        restartStateCollect()
    }

    override fun onCreateRenderers(): List<FeedRenderer<out FeedItem, out ViewBinding>> =
        listOf(mutedTagRenderer())

    /** 12dp 行间距，对齐 legacy ListFragment.verticalRecyclerView 的 LinearItemDecoration。 */
    override fun onListReady(listView: RecyclerView) {
        listView.addItemDecoration(LinearItemDecoration(12.ppppx))
    }

    /**
     * 两份名单的空态同构，只换名词（§4）。副行给成可点按钮：把「去哪加」写成一句话、
     * 再让用户自己去右上角找那颗图标，等于把人堵在死胡同。
     */
    override val emptyStateText: CharSequence
        get() = getString(
            if (allowMode) R.string.tag_list_allow_empty else R.string.tag_list_block_empty
        )

    override val emptyStateAction: Pair<CharSequence, () -> Unit>
        get() = getString(
            if (allowMode) R.string.tag_list_allow_add_hint else R.string.tag_list_block_add_hint
        ) to { showAddDialog() }

    /**
     * recy_muted_tag 一行：标签名（`#name` / `#name/译名` / 空名走 string_155）、RE 角标（正则模式）、
     * 生效开关、删除（移出名单）按钮——逐条复刻 MutedTagAdapter.bindData。
     */
    private fun mutedTagRenderer(): FeedRenderer<MutedTagFeedItem, RecyMutedTagBinding> =
        feedRenderer<MutedTagFeedItem, RecyMutedTagBinding>(
            inflate = RecyMutedTagBinding::inflate,
            create = { cell ->
                // 整行点击 = 改名（计划书 §2.5.5 的第 4 种触发场景）。列表行原本就写了
                // android:clickable + selectableItemBackground，只是从没挂过监听，点了毫无反应。
                cell.binding.root.setOnClickListener {
                    val item = cell.itemOrNull ?: return@setOnClickListener
                    showRenameDialog(item)
                }
                // 删除 = 移出当前名单：DB 写走 IO，回主线程把这一行摘掉（空了框架自然回落空态）。
                cell.binding.deleteItem.setOnClickListener {
                    val item = cell.itemOrNull ?: return@setOnClickListener
                    val allow = allowMode
                    val targetVm = vmFor(allow)
                    lifecycleScope.launch(DbCallTracker.pageContextElement(this)) {
                        withContext(Dispatchers.IO) {
                            if (allow) {
                                PixivOperate.unAllowTag(item.tag, false)
                            } else {
                                PixivOperate.unMuteTag(item.tag, false)
                            }
                        }
                        targetVm.removeItems {
                            it is MutedTagFeedItem && it.feedKey == item.feedKey
                        }
                    }
                }
            },
        ) { cell ->
            val tag = cell.item.tag
            val name = tag.name
            cell.binding.starSize.text = when {
                name.isNullOrEmpty() -> getString(R.string.string_155)
                !tag.translated_name.isNullOrEmpty() -> "#${name}/${tag.translated_name}"
                else -> "#${name}"
            }
            cell.binding.sideDecorator.isVisible = tag.filter_mode != 0

            // 生效开关：先摘监听再 setChecked，避免复用/回填时把程序性赋值当成用户操作误写一次（复刻 legacy）。
            cell.binding.isEffective.setOnCheckedChangeListener(null)
            cell.binding.isEffective.isChecked = tag.isEffective
            cell.binding.isEffective.setOnCheckedChangeListener { _, isChecked ->
                tag.isEffective = isChecked
                val allow = allowMode
                lifecycleScope.launch(Dispatchers.IO + DbCallTracker.pageContextElement(this)) {
                    if (allow) PixivOperate.updateAllowTag(tag) else PixivOperate.updateTag(tag)
                }
            }
        }

    /**
     * 新增一条规则。
     *
     * 先按 (name, filter_mode) 在**当前名单内**去重——命中则 toast「已存在于屏蔽列表」，不弹窗
     * （§2.5.4：同名单下完全相同的规则是「已经在了」，不是冲突）。
     *
     * 剩下的一律先让 [TagRuleConflict.findIncomingConflicts] 判重叠：跨名单的、以及同名单里
     * 不同但重叠的，都进 [TagRuleConflictDialog] 问一句「留哪一边」；没问出东西才直接落库。
     *
     * 同一条规则可以黑白各存一行（主键是 (name.hashCode(), type)），那是用户明确的两份意思，
     * 所以本名单内的去重管不着对面——对面那份正是冲突弹窗要问的。
     */
    private fun addTagRule(tagName: String, filterMode: Int) {
        val allow = allowMode
        val targetVm = vmFor(allow)
        val bean = TagsBean().apply {
            name = tagName
            filter_mode = filterMode
        }
        lifecycleScope.launch(DbCallTracker.pageContextElement(this)) {
            // 用 IO 线程现读的真源名单做去重与冲突预检：避免懒加载白名单首屏尚未返回或后台云同步
            // 刚写入时，读到空/陈旧的 VM 列表而绕过去重直接覆写既有规则（抹掉生效开关与译名）。
            val check = withContext(Dispatchers.IO) {
                val blockTags = IllustNovelFilter.getMutedTags()
                val allowTags = IllustNovelFilter.getAllowTags()
                val samePool = if (allow) allowTags else blockTags
                val exists = samePool.any { TagRuleConflict.isSameRule(bean, it) }
                if (exists) {
                    null
                } else {
                    TagRuleConflict.findIncomingConflicts(listOf(bean), allow, blockTags, allowTags)
                }
            }
            if (check == null) {
                showAlreadyExistsToast(tagName, allow)
                return@launch
            }
            val hits = check
            if (hits.isNotEmpty()) {
                val host = activity ?: return@launch
                if (host.isFinishing || host.isDestroyed) return@launch
                TagRuleConflictDialog.show(host, hits) { keep ->
                    lifecycleScope.launch(DbCallTracker.pageContextElement(this@MutedTagsFeedFragment)) {
                        // 裁决删旧与写新放在同一段 IO 内连续执行，避免中间多一次切线程挂起点在页面
                        // 退出取消时把「删完旧规则但新规则未写入」撕成半截状态。
                        val wrote = withContext(Dispatchers.IO) {
                            val toWrite = TagRuleConflictDialog.resolve(hits, keep, listOf(bean))
                            if (toWrite.isNotEmpty()) writeRules(toWrite, allow)
                            toWrite.isNotEmpty()
                        }
                        refreshAfterConflict(allow, hits, scrollTop = wrote)
                    }
                }
                return@launch
            }
            withContext(Dispatchers.IO) { writeRules(listOf(bean), allow) }
            val state = targetVm.uiState.value
            if (!state.hasLoadedOnce || state.refresh is LoadState.Loading) {
                targetVm.refresh()
            } else {
                targetVm.mutateItems { listOf(MutedTagFeedItem(bean)) + it }
            }
            if (allowMode == allow) scrollToTop()
        }
    }

    /**
     * 点列表行改名（计划书 §2.5.5 的「编辑既有规则」场景）。
     *
     * <p>判定用的是 {@link TagRuleConflict#findRenameConflicts}：它把改名前的自己从名单里摘掉，
     * 否则「罗小黑 → 罗小黑TV版」会被自己那条 罗小黑 报一次重叠。
     *
     * <p>改名在存储层不是 UPDATE：主键是 (name.hashCode(), type)，新名字算出新 id，旧行还在。
     * 所以「改名」= 插新行 + 删旧行，由 {@code PixivOperate.renameTag/renameAllowTag} 负责。
     *
     * <p>用户点「保留原有」等于放弃改名：新行不写，旧行已在 resolve 里被删掉——这是刻意的，
     * 否则他会得到两份同时存在的规则，而弹窗承诺了「只能留一个」。
     */
    private fun showRenameDialog(item: MutedTagFeedItem) {
        val activity = activity ?: return
        val oldTag = item.tag
        val oldName = TagRuleConflict.displayName(oldTag)
        if (oldName.isEmpty()) {
            // 空名字的行（列表上显示「#全部」那种脏数据）没有可改的东西
            return
        }
        val isRegex = TagRuleConflict.isRegexRule(oldTag)
        val builder = WitDialog.EditTextDialogBuilder(activity)
        builder.setTitle(
            getString(if (allowMode) R.string.tag_rename_title_allow else R.string.tag_rename_title_block)
        )
            .setPlaceholder(getString(R.string.string_211))
            .setDefaultText(oldName)
            .setInputType(InputType.TYPE_CLASS_TEXT)
            .setActionContainerOrientation(WitDialogBuilder.VERTICAL)
            .addAction(getString(R.string.string_212)) { dialog, _ -> dialog.dismiss() }
            .addAction(getString(R.string.save)) { dialog, _ ->
                val newName = builder.editText.text?.toString()?.trim().orEmpty()
                if (newName.isEmpty()) {
                    Common.showToast(getString(R.string.string_214))
                    return@addAction
                }
                if (newName == oldName) {
                    // 什么都没改，别白跑一次「删了再插」
                    dialog.dismiss()
                    return@addAction
                }
                dialog.dismiss()
                submitRename(oldTag, newName, isRegex)
            }
            .show()
    }

    private fun submitRename(oldTag: TagsBean, newName: String, isRegex: Boolean) {
        val allow = allowMode
        val targetVm = vmFor(allow)
        val newBean = TagsBean().apply {
            name = newName
            filter_mode = if (isRegex) 1 else 0
            isEffective = oldTag.isEffective
        }
        lifecycleScope.launch(DbCallTracker.pageContextElement(this)) {
            // 与本名单里另一条完全同规则时，rename 会把那行覆盖掉（主键相同），看起来像「改成功了」
            // 但其实是两条并成一条。这里基于 IO 真源快照判定（按原始 name + filter_mode 排除自身），
            // 与新增的 §2.5.4 口径一致，也不受缓存重建后引用变化或 VM 未刷新影响。
            val check = withContext(Dispatchers.IO) {
                val blockTags = IllustNovelFilter.getMutedTags()
                val allowTags = IllustNovelFilter.getAllowTags()
                val samePool = if (allow) allowTags else blockTags
                val duplicated = samePool.any { other ->
                    (other.name != oldTag.name || other.filter_mode != oldTag.filter_mode) &&
                        TagRuleConflict.isSameRule(newBean, other)
                }
                if (duplicated) {
                    null
                } else {
                    TagRuleConflict.findRenameConflicts(oldTag, newBean, allow, blockTags, allowTags)
                }
            }
            if (check == null) {
                showAlreadyExistsToast(newName, allow)
                return@launch
            }
            val hits = check
            if (hits.isEmpty()) {
                withContext(Dispatchers.IO) {
                    if (allow) {
                        PixivOperate.renameAllowTag(oldTag, newBean)
                    } else {
                        PixivOperate.renameTag(oldTag, newBean)
                    }
                }
                targetVm.refresh()
                return@launch
            }
            val host = activity ?: return@launch
            if (host.isFinishing || host.isDestroyed) return@launch
            TagRuleConflictDialog.show(host, hits) { keep ->
                lifecycleScope.launch(DbCallTracker.pageContextElement(this@MutedTagsFeedFragment)) {
                    withContext(Dispatchers.IO) {
                        val toWrite = TagRuleConflictDialog.resolve(
                            hits,
                            keep,
                            listOf(newBean),
                            oldTag,
                            allow,
                        )
                        if (toWrite.isNotEmpty()) writeRules(toWrite, allow)
                    }
                    refreshAfterConflict(allow, hits, scrollTop = false)
                }
            }
        }
    }

    /** 冲突裁决后同步刷新目标名单；涉及跨名单删行时连同已加载的对侧名单一并刷新。 */
    private fun refreshAfterConflict(
        targetAllow: Boolean,
        hits: List<TagRuleConflict.Hit>,
        scrollTop: Boolean,
    ) {
        vmFor(targetAllow).refresh()
        if (hits.any { !it.sameList() }) {
            val oppositeVm = vmFor(!targetAllow)
            if (oppositeVm.uiState.value.hasLoadedOnce) {
                oppositeVm.refresh()
            }
        }
        if (scrollTop && allowMode == targetAllow) {
            scrollToTop()
        }
    }

    private fun showAlreadyExistsToast(tagName: String, allow: Boolean) {
        val ctx = context ?: return
        val listName = ctx.getString(if (allow) R.string.tag_list_allow else R.string.tag_list_block)
        Common.showToast(ctx.getString(R.string.tag_list_already_exists, tagName, listName))
    }

    /** 把一批规则写进指定名单。IO 线程调用。 */
    private fun writeRules(beans: List<TagsBean>, allow: Boolean) {
        beans.forEach { bean ->
            if (allow) PixivOperate.allowTag(bean) else PixivOperate.muteTag(bean)
        }
    }

    /**
     * 宿主 toolbar 菜单（R.menu.delete_and_add）委派进来：action_delete 全部删除、action_add 新增。
     * 无论是否命中都返回 true（对齐 legacy），把这两个 id 吃掉。
     */
    override fun onMenuItemClick(item: MenuItem): Boolean {
        val activity = activity ?: return true
        when (item.itemId) {
            R.id.action_delete -> {
                if (feedViewModel.uiState.value.items.isEmpty()) {
                    Common.showToast(
                        getString(
                            if (allowMode) R.string.tag_list_allow_delete_empty else R.string.tag_list_block_delete_empty
                        )
                    )
                } else {
                    val allow = allowMode
                    val targetVm = vmFor(allow)
                    WitDialog.MessageDialogBuilder(activity)
                        .setTitle(getString(R.string.string_216))
                        .setMessage(
                            getString(
                                if (allow) R.string.tag_list_allow_delete_all else R.string.tag_list_block_delete_all
                            )
                        )
                        .addAction(getString(R.string.string_218)) { dialog, _ -> dialog.dismiss() }
                        .addAction(
                            0,
                            getString(R.string.string_219),
                            WitDialogAction.ACTION_PROP_NEGATIVE,
                        ) { dialog, _ ->
                            dialog.dismiss()
                            lifecycleScope.launch(DbCallTracker.pageContextElement(this)) {
                                withContext(Dispatchers.IO) {
                                    val dao = AppDatabase.getAppDatabase(Shaft.getContext()).searchDao()
                                    if (allow) dao.deleteAllAllowTags() else dao.deleteAllMutedTags()
                                    // 判定读的是进程级缓存，清库后必须作废，否则名单仍在生效
                                    IllustNovelFilter.invalidateMutedTags()
                                    ceui.pixiv.sync.notifyCloudSyncChanged(
                                        Shaft.getContext(),
                                        ceui.pixiv.sync.SyncCollections.MUTES,
                                    )
                                }
                                Common.showToast(
                                    getString(
                                        if (allow) R.string.tag_list_allow_delete_done else R.string.tag_list_block_delete_done
                                    )
                                )
                                targetVm.refresh()
                            }
                        }
                        .create()
                        .show()
                }
            }

            R.id.action_add -> showAddDialog()
        }
        return true
    }

    /** 新增规则弹窗：标题随名单走，两颗按钮分别是「添加正则」「添加」（普通模式）。 */
    private fun showAddDialog() {
        val activity = activity ?: return
        val builder = WitDialog.EditTextDialogBuilder(activity)
        builder.setTitle(
            getString(
                if (allowMode) R.string.add_allow_tag_title else R.string.add_mute_tag_title
            )
        )
            .setPlaceholder(getString(R.string.string_211))
            .setInputType(InputType.TYPE_CLASS_TEXT)
            .setActionContainerOrientation(WitDialogBuilder.VERTICAL)
            .addAction(getString(R.string.string_212)) { dialog, _ -> dialog.dismiss() }
            .addAction(getString(R.string.string_437)) { dialog, _ ->
                val text = builder.editText.text?.toString()?.trim().orEmpty()
                if (text.isNotEmpty()) {
                    addTagRule(text, 1)
                    dialog.dismiss()
                } else {
                    Common.showToast(getString(R.string.string_214))
                }
            }
            .addAction(getString(R.string.string_213)) { dialog, _ ->
                val text = builder.editText.text?.toString()?.trim().orEmpty()
                if (text.isNotEmpty()) {
                    addTagRule(text, 0)
                    dialog.dismiss()
                } else {
                    Common.showToast(getString(R.string.string_214))
                }
            }
            .show()
    }

    private companion object {
        /** 两个 VM 的 key 必须显式不同：同 key 会直接抛「key 撞车」（见 feedViewModels）。 */
        const val KEY_BLOCK = "muted_tags_block"
        const val KEY_ALLOW = "muted_tags_allow"
        const val STATE_ALLOW_MODE = "state_allow_mode"
    }
}

/**
 * 单条标签规则。规则没有 id，身份 = 标签名 + 过滤模式（0 普通 / 1 正则）——
 * 这也正是 addTagRule 的去重键。生效开关是对 [tag] 的就地翻转，不改 [feedKey]，不触发 diff 重排。
 */
data class MutedTagFeedItem(val tag: TagsBean) : FeedItem {
    override val feedKey: Any
        get() = "${tag.name}#${tag.filter_mode}"
}

/**
 * 标签规则数据源：[IllustNovelFilter.getMutedTags] / [IllustNovelFilter.getAllowTags] 全量单页，
 * 无翻页（nextCursor 恒为 null，对齐 legacy LocalRepo.next() 返回 null）。游标类型 Int 只是占位、从不使用。
 *
 * 零 Fragment 捕获：只持有 [allow] 这个 Boolean，DB 读走 [Shaft.getContext] 的 application context。
 */
class MutedTagsFeedSource(private val allow: Boolean) : FeedSource<Int> {

    override suspend fun load(cursor: Int?): FeedPage<Int> {
        val items: List<FeedItem> = withContext(Dispatchers.IO) {
            val rules = if (allow) IllustNovelFilter.getAllowTags() else IllustNovelFilter.getMutedTags()
            rules.map { MutedTagFeedItem(it) }
        }
        return FeedPage(items, null)
    }
}
