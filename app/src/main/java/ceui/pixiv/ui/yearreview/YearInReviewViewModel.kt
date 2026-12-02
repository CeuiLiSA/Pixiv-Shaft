package ceui.pixiv.ui.yearreview

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.asFlow
import androidx.lifecycle.viewModelScope
import ceui.lisa.R
import ceui.pixiv.auth.AuthSessionManager
import ceui.pixiv.session.SessionManager
import ceui.pixiv.shaftapi.PixshaftApi
import ceui.pixiv.shaftapi.YearInReviewReport
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

internal sealed interface YearInReviewState {
    data object Loading : YearInReviewState
    data object SignedOut : YearInReviewState
    data class Failed(@param:StringRes val message: Int) : YearInReviewState
    data class Ready(val report: YearInReviewReport) : YearInReviewState
}

@HiltViewModel
internal class YearInReviewViewModel @Inject constructor(
    private val api: PixshaftApi,
    private val auth: AuthSessionManager,
    private val session: SessionManager,
) : ViewModel() {
    private val reload = MutableStateFlow(0)
    private val mutableState = MutableStateFlow<YearInReviewState>(
        if (currentUid() > 0) YearInReviewState.Loading else YearInReviewState.SignedOut,
    )
    val state = mutableState.asStateFlow()

    init {
        viewModelScope.launch {
            val account = session.loggedInAccount.asFlow()
                .map { currentUid() }
                .onStart { emit(currentUid()) }
                .distinctUntilChanged()
            combine(account, reload) { uid, _ -> uid }.collectLatest { uid ->
                if (uid <= 0) {
                    mutableState.value = YearInReviewState.SignedOut
                } else {
                    mutableState.value = YearInReviewState.Loading
                    val result = request(uid)
                    if (currentUid() == uid) {
                        mutableState.value = result
                    }
                }
            }
        }
    }

    private fun currentUid(): Long = if (session.isLoggedIn) session.loggedInUid else 0L

    fun retry() {
        reload.update { it + 1 }
    }

    private suspend fun request(uid: Long): YearInReviewState = try {
        val response = api.yearInReview(auth.forAccount(uid))
        response.errorBody()?.close()
        val report = response.body()
        when {
            report != null && report.version == 1 && report.year >= 2026 && report.period != null ->
                YearInReviewState.Ready(report)
            response.code() == 401 -> YearInReviewState.Failed(R.string.year_review_auth_error)
            response.code() == 429 || response.code() == 503 ->
                YearInReviewState.Failed(R.string.year_review_try_later)
            else -> YearInReviewState.Failed(R.string.year_review_error)
        }
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        YearInReviewState.Failed(R.string.year_review_error)
    }
}
