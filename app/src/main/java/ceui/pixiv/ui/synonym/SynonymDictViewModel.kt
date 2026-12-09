package ceui.pixiv.ui.synonym

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import ceui.pixiv.db.synonym.SynonymDao
import ceui.pixiv.db.synonym.SynonymTagEntity
import ceui.pixiv.db.synonym.SynonymTargetEntity
import ceui.pixiv.db.synonym.TargetWithSynonyms
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update

/**
 * 同义词词典管理页 ViewModel（issue #904）。
 *
 * 数据全部在这里：词典流、搜索词、展开状态、跳转目标开关；Fragment 只渲染 + 转发点击。
 *
 * 线程模型：词典/搜索词/展开态经 [combine] 汇总，过滤+扁平化通过 [flowOn] 落在后台线程
 * （导入预生成词典后可达数万条，避免主线程全量扫描卡顿），再通过 [stateIn] 暴露给 UI。
 */
@HiltViewModel
class SynonymDictViewModel internal constructor(
    dao: SynonymDao,
    computeDispatcher: CoroutineDispatcher,
) : ViewModel() {

    @Inject
    constructor(dao: SynonymDao) : this(dao, Dispatchers.Default)

    /** 搜索词（同时匹配目标标签名 / 同义词名 / 备注） */
    val searchQuery = MutableStateFlow("")

    /** 单击跳转目标：false=插画/漫画收藏，true=小说收藏（issue：页面顶部切换） */
    val jumpToNovel = MutableStateFlow(false)

    /** 单击跳转目标：false=公开收藏，true=私人收藏 */
    val jumpToPrivate = MutableStateFlow(false)

    /** 已展开的目标标签 id（issue #905：默认折叠，导入内置词典后全量平铺有数万行） */
    private val expandedTargetIds = MutableStateFlow<Set<Long>>(emptySet())

    private val allEntries = dao.observeAllWithSynonyms()
        .shareIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), replay = 1)

    /** 扁平化后的树形列表（目标行 + 缩进同义词行），首次查询落盘前为 null 避免闪出空态 */
    val displayItems: StateFlow<List<DictItem>?> =
        combine(allEntries, searchQuery, expandedTargetIds) { entries, rawQuery, expanded ->
            buildDisplayItems(entries, rawQuery.trim(), expanded)
        }
            .flowOn(computeDispatcher)
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** 总数统计（目标标签数 to 同义词数），过滤前的全量 */
    val totalCount: StateFlow<Pair<Int, Int>> = allEntries
        .map { list -> list.size to list.sumOf { it.synonyms.size } }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), 0 to 0)

    /** 展开 ↔ 折叠某个目标标签 */
    fun toggleExpanded(targetId: Long) {
        expandedTargetIds.update { current ->
            if (targetId in current) current - targetId else current + targetId
        }
    }

    private fun buildDisplayItems(
        entries: List<TargetWithSynonyms>,
        query: String,
        expanded: Set<Long>,
    ): List<DictItem> {
        val items = ArrayList<DictItem>()
        entries.forEach { entry ->
            if (query.isEmpty()) {
                // 无搜索词：目标行默认折叠，点击展开（issue #905 —— 内置词典数千组全量平铺不可读）
                val isExpanded = entry.target.id in expanded
                items.add(DictItem.Target(entry.target, entry.synonyms.size, isExpanded))
                if (isExpanded) {
                    entry.synonyms.forEach { items.add(DictItem.Synonym(it)) }
                }
                return@forEach
            }

            val targetHit = entry.target.name.contains(query, ignoreCase = true)
            val hitSynonyms = entry.synonyms.filter {
                it.name.contains(query, ignoreCase = true) ||
                    it.remark?.contains(query, ignoreCase = true) == true
            }
            // issue 搜索规则：无关结果隐藏，但保持从属关系与缩进；命中项自动展开（折叠会让结果不可见）
            if (targetHit || hitSynonyms.isNotEmpty()) {
                items.add(DictItem.Target(entry.target, entry.synonyms.size, expanded = true))
                // 目标自身命中 → 展示其全部同义词；只有同义词命中 → 只展示命中的
                val toShow = if (targetHit) entry.synonyms else hitSynonyms
                toShow.forEach { items.add(DictItem.Synonym(it)) }
            }
        }
        return items
    }

    /** 树形列表的两种行 */
    sealed class DictItem {
        data class Target(
            val entity: SynonymTargetEntity,
            val synonymCount: Int,
            val expanded: Boolean,
        ) : DictItem()

        data class Synonym(val entity: SynonymTagEntity) : DictItem()
    }
}
