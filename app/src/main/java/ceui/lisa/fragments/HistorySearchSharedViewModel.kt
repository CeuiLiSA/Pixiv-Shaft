package ceui.lisa.fragments

import androidx.lifecycle.ViewModel
import ceui.pixiv.db.BrowseHistory
import ceui.pixiv.db.HistoryViewer
import ceui.pixiv.ui.history.HistoryOnlineSearchResult
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine

data class HistoryFeedScope(
    val uid: Long,
    val generation: String?,
    val query: String?,
    val onlineTab: Int? = null,
    val onlineRevision: Long = 0,
)

internal enum class HistoryOnlineSearchNotice { Partial, Permission, Retry }

class HistorySearchSharedViewModel : ViewModel() {
    private val query = MutableStateFlow<String?>(null)
    private val _deviceMode = MutableStateFlow(false)
    val deviceMode = _deviceMode.asStateFlow()

    private val online = MutableStateFlow<HistoryFeedScope?>(null)
    private val onlineNoticeState = MutableStateFlow<HistoryOnlineSearchNotice?>(null)
    internal val onlineNotice = onlineNoticeState.asStateFlow()
    private var firstOnlinePage: HistoryOnlineSearchResult.Page? = null
    private var revision = 0L

    fun setQuery(value: String?) {
        val search = value?.trim()?.takeIf(String::isNotEmpty)
        if (query.value == search) return
        stopOnlineSearch()
        query.value = search
    }

    fun switchDeviceMode() {
        stopOnlineSearch()
        _deviceMode.value = !_deviceMode.value
    }

    internal fun showOnlineSearch(scope: HistoryFeedScope, tab: Int, page: HistoryOnlineSearchResult.Page) {
        firstOnlinePage = page
        onlineNoticeState.value = null
        online.value = scope.copy(onlineTab = tab, onlineRevision = ++revision)
    }

    internal fun stopOnlineSearch() {
        firstOnlinePage = null
        onlineNoticeState.value = null
        online.value = null
    }

    internal fun stopOnlineSearchForOtherAccount(viewer: HistoryViewer) {
        val scope = online.value ?: return
        if (scope.uid != viewer.uid || scope.generation != viewer.generation) stopOnlineSearch()
    }

    internal fun consumeFirstOnlinePage(scope: HistoryFeedScope): HistoryOnlineSearchResult.Page? {
        if (online.value != scope) return null
        val page = firstOnlinePage
        firstOnlinePage = null
        return page
    }

    internal fun showOnlineNotice(scope: HistoryFeedScope, notice: HistoryOnlineSearchNotice?) {
        if (online.value == scope) onlineNoticeState.value = notice
    }

    fun currentScope(history: BrowseHistory): HistoryFeedScope =
        scope(history.viewer.value, deviceMode.value, query.value, online.value)

    fun scopes(history: BrowseHistory) = combine(history.viewer, deviceMode, query, online, ::scope)

    private fun scope(
        viewer: HistoryViewer,
        device: Boolean,
        text: String?,
        online: HistoryFeedScope?,
    ): HistoryFeedScope {
        if (device || viewer.uid == 0L) return HistoryFeedScope(0, null, text)
        return online?.takeIf { it.uid == viewer.uid && it.generation == viewer.generation && it.query == text }
            ?: HistoryFeedScope(viewer.uid, viewer.generation, text)
    }

    private val applied = mutableMapOf<Int, HistoryFeedScope>()

    fun markApplied(tab: Int, scope: HistoryFeedScope) {
        applied[tab] = scope
    }

    fun appliedScope(tab: Int): HistoryFeedScope? = applied[tab]
}
