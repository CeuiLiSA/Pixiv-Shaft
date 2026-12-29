package ceui.pixiv.ui.search

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import ceui.lisa.model.ListTrendingtag
import ceui.pixiv.api.Client
import ceui.pixiv.shaftapi.TagGraphItem
import ceui.pixiv.ui.prime.CorpusTopicSupport
import ceui.pixiv.ui.prime.corpusMaxRestrict
import ceui.pixiv.ui.usage.MembershipTier
import java.util.Collections
import java.util.LinkedHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber

class SearchHintViewModel internal constructor(
    private val shouldWithholdWord: suspend (String) -> Boolean,
    private val shouldWithholdWhenWarm: (String) -> Boolean?,
    private val fetchFirstPartySuggestions: suspend (String) -> List<ListTrendingtag.TrendTagsBean>,
    private val fetchPixivSuggestions: suspend (String) -> List<ListTrendingtag.TrendTagsBean>,
    private val debounceMs: Long,
    private val backgroundDispatcher: CoroutineDispatcher = Dispatchers.Default,
) : ViewModel() {

    constructor() : this(
        shouldWithholdWord = { word -> SearchRiskPolicy.shouldWithhold(word) },
        shouldWithholdWhenWarm = { word ->
            SearchRiskPolicy.takeIf { it.isWarmedUp() }?.shouldWithhold(word)
        },
        fetchFirstPartySuggestions = { word -> queryTagGraphSuggestions(word) },
        fetchPixivSuggestions = { word -> Client.appApi.searchAutocomplete(word).list.orEmpty() },
        debounceMs = DEBOUNCE_MS,
        backgroundDispatcher = Dispatchers.Default,
    )

    private val _hints = MutableLiveData<List<ListTrendingtag.TrendTagsBean>>(emptyList())
    val hints: LiveData<List<ListTrendingtag.TrendTagsBean>> = _hints

    private val _currentKeyword = MutableLiveData("")
    val currentKeyword: LiveData<String> = _currentKeyword

    private val _hintsVisible = MutableLiveData(false)
    val hintsVisible: LiveData<Boolean> = _hintsVisible

    private var debounceJob: Job? = null

    fun onTextChanged(lastWord: String) {
        debounceJob?.cancel()
        // 候选词也是搜索请求；高风险输入不应在用户按下搜索前被自动补全接口发出。
        if (lastWord.isBlank()) {
            clearHints()
            return
        }
        // 热路径直接判断约为亚微秒；极端情况下后台预热还没完成，就把冷解密合并进
        // 本来已有的 debounce 协程，绝不让 TextWatcher 阻塞 UI。
        val blockedWhenWarm = shouldWithholdWhenWarm(lastWord)
        if (blockedWhenWarm == true) {
            clearHints()
            return
        }
        debounceJob = viewModelScope.launch {
            if (debounceMs > 0L) delay(debounceMs)
            if (blockedWhenWarm == null && withContext(backgroundDispatcher) {
                    shouldWithholdWord(lastWord)
                }
            ) {
                _hints.value = emptyList()
                _currentKeyword.value = ""
                _hintsVisible.value = false
                return@launch
            }
            // 优先打第一方离线标签词典（零 Pixiv 请求，且支持中/繁/英→日文官方标签联想）；
            // 仅当词典未命中或暂不可用时，再串行回退到 Pixiv 官方补全（绝不并发，避免 429）。
            val firstParty = try {
                fetchFirstPartySuggestions(lastWord)
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Timber.d(e, "first-party tagSuggest unavailable for word=%s", lastWord)
                emptyList()
            }
            if (firstParty.isNotEmpty()) {
                _hints.value = firstParty
                _currentKeyword.value = lastWord
                _hintsVisible.value = true
                return@launch
            }
            try {
                val list = fetchPixivSuggestions(lastWord)
                _hints.value = list
                _currentKeyword.value = lastWord
                _hintsVisible.value = list.isNotEmpty()
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: Exception) {
                Timber.e(e, "searchAutocomplete failed for word=$lastWord")
                _hintsVisible.value = false
            }
        }
    }

    fun hideHints() {
        _hintsVisible.value = false
    }

    fun clearHints() {
        debounceJob?.cancel()
        _hints.value = emptyList()
        _currentKeyword.value = ""
        _hintsVisible.value = false
    }

    fun showHintsIfAvailable() {
        if (!_hints.value.isNullOrEmpty()) {
            _hintsVisible.value = true
        }
    }

    companion object {
        private const val DEBOUNCE_MS = 400L
        private const val FIRST_PARTY_TIMEOUT_MS = 1_500L
        private const val FIRST_PARTY_LIMIT = 15
        private const val MAX_COUNT_CACHE = 512

        /** 轻量有界 LRU：记录来自 `/v1/tags/suggest` 的作品数，供 SearchHintAdapter 渲染热度徽标，不污染 Bean 序列化契约。 */
        private val tagWorkCounts: MutableMap<String, Int> = Collections.synchronizedMap(
            object : LinkedHashMap<String, Int>(64, 0.75f, true) {
                override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Int>?): Boolean =
                    size > MAX_COUNT_CACHE
            },
        )

        @JvmStatic
        fun workCountForTag(tagName: String?): Int {
            val clean = tagName?.trim().orEmpty()
            if (clean.isEmpty()) return 0
            return tagWorkCounts[clean] ?: 0
        }

        internal suspend fun queryTagGraphSuggestions(
            word: String,
            hasProAccess: Boolean = CorpusTopicSupport.hasTierAccess(MembershipTier.PRO),
        ): List<ListTrendingtag.TrendTagsBean> {
            if (!hasProAccess) return emptyList()
            val resp = withTimeoutOrNull(FIRST_PARTY_TIMEOUT_MS) {
                withContext(Dispatchers.IO) {
                    Client.pixshaft.tagSuggest(
                        q = word,
                        r18 = corpusMaxRestrict(),
                        limit = FIRST_PARTY_LIMIT,
                    )
                }
            } ?: return emptyList()
            if (!resp.ok || resp.items.isEmpty()) return emptyList()
            return mapTagGraphItemsToHints(resp.items)
        }

        internal fun mapTagGraphItemsToHints(
            items: List<TagGraphItem>,
        ): List<ListTrendingtag.TrendTagsBean> = items.mapNotNull { item ->
            val name = item.name.trim()
            if (name.isEmpty()) return@mapNotNull null
            if (item.work_count > 0) {
                tagWorkCounts[name] = item.work_count
            }
            ListTrendingtag.TrendTagsBean().apply {
                this.name = name
                this.tag = name
                this.translated_name = item.translated_name?.trim()?.takeIf { it.isNotEmpty() }
            }
        }
    }
}
