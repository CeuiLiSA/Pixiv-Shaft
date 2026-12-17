package ceui.pixiv.ui.invite

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import ceui.lisa.R
import ceui.pixiv.login.LoginInviteRepository
import ceui.pixiv.login.LoginInviteResult
import ceui.pixiv.login.MyInviteState
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.common.canLoadNextPage
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

data class MyInviteUiState(
    val loading: Boolean = true,
    val refreshing: Boolean = false,
    val loadingMore: Boolean = false,
    val data: MyInviteState? = null,
    @param:StringRes val errorRes: Int? = null,
    @param:StringRes val refreshErrorRes: Int? = null,
    @param:StringRes val loadMoreErrorRes: Int? = null,
)

@HiltViewModel
class MyInviteCodeViewModel @Inject constructor(
    private val repository: LoginInviteRepository,
) : ViewModel() {

    private val _state = MutableStateFlow(MyInviteUiState())
    val state: StateFlow<MyInviteUiState> = _state.asStateFlow()

    private var loadJob: Job? = null
    private var loadMoreJob: Job? = null
    private var requestGeneration: Long = 0L

    init {
        refresh(initial = true)
    }

    fun refresh(initial: Boolean = false) {
        val uid = SessionManager.loggedInUid
        loadJob?.cancel()
        loadMoreJob?.cancel()
        loadMoreJob = null
        val gen = ++requestGeneration
        if (uid <= 0L) {
            _state.value = MyInviteUiState(
                loading = false,
                refreshing = false,
                data = null,
                errorRes = R.string.my_invite_login_required,
            )
            return
        }
        _state.update {
            it.copy(
                loading = initial || it.data == null,
                refreshing = !initial && it.data != null,
                loadingMore = false,
                errorRes = null,
                refreshErrorRes = null,
                loadMoreErrorRes = null,
            )
        }
        loadJob = viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                repository.fetchMine(uid = uid, limit = PAGE_SIZE, offset = 0)
            }
            if (gen != requestGeneration || SessionManager.loggedInUid != uid) return@launch
            when (result) {
                is LoginInviteResult.Success -> {
                    _state.value = MyInviteUiState(
                        loading = false,
                        refreshing = false,
                        loadingMore = false,
                        data = result.value,
                        errorRes = null,
                        refreshErrorRes = null,
                    )
                }

                is LoginInviteResult.Failure -> {
                    _state.update { cur ->
                        val hasContent = cur.data != null
                        cur.copy(
                            loading = false,
                            refreshing = false,
                            loadingMore = false,
                            errorRes = if (hasContent) null else result.error.messageRes,
                            refreshErrorRes = if (hasContent) result.error.messageRes else null,
                        )
                    }
                }
            }
        }
    }

    fun loadMore() {
        val current = _state.value
        val existing = current.data ?: return
        if (
            current.refreshing ||
            !canLoadNextPage(
                hasNextPage = existing.hasMore,
                loading = current.loading,
                loadingMore = current.loadingMore,
            )
        ) {
            return
        }
        val uid = SessionManager.loggedInUid
        if (uid <= 0L || existing.uid != uid) return

        val gen = requestGeneration
        _state.update { it.copy(loadingMore = true, loadMoreErrorRes = null) }
        loadMoreJob?.cancel()
        loadMoreJob = viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                repository.fetchMine(uid = uid, limit = PAGE_SIZE, offset = existing.records.size)
            }
            if (gen != requestGeneration || SessionManager.loggedInUid != uid) return@launch
            when (result) {
                is LoginInviteResult.Success -> {
                    val next = result.value
                    val merged = (existing.records + next.records).distinctBy { it.uid }
                    _state.update {
                        it.copy(
                            loadingMore = false,
                            loadMoreErrorRes = null,
                            data = next.copy(
                                records = merged,
                                hasMore = next.hasMore && merged.size < next.totalRecords,
                            ),
                        )
                    }
                }

                is LoginInviteResult.Failure -> {
                    _state.update { it.copy(loadingMore = false, loadMoreErrorRes = result.error.messageRes) }
                }
            }
        }
    }

    fun consumeRefreshError() {
        _state.update { it.copy(refreshErrorRes = null) }
    }

    fun consumeLoadMoreError() {
        _state.update { it.copy(loadMoreErrorRes = null) }
    }

    companion object {
        private const val PAGE_SIZE = 50
    }
}
