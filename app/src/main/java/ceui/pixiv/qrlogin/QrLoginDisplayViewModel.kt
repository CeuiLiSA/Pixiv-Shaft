package ceui.pixiv.qrlogin

import android.os.SystemClock
import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import ceui.lisa.R
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@HiltViewModel
class QrLoginDisplayViewModel @Inject constructor(
    private val repository: QrLoginRepository,
) : ViewModel() {

    sealed interface Phase {
        data object Loading : Phase
        data class Waiting(
            val qrText: String,
            val pinCode: String,
            val expiresAtRealtimeMs: Long,
        ) : Phase
        data class Scanned(
            val scannerName: String,
            val scannerDevice: String,
            val expiresAtRealtimeMs: Long,
        ) : Phase
        data object Completing : Phase
        data object Rejected : Phase
        data object Expired : Phase
        data class Failed(@StringRes val messageRes: Int) : Phase
    }

    sealed interface Effect {
        data class LoggedIn(val uid: Long) : Effect
    }

    data class UiState(
        val phase: Phase = Phase.Loading,
    )

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private val _effects = Channel<Effect>(Channel.BUFFERED)
    val effects: Flow<Effect> = _effects.receiveAsFlow()

    private var activeSession: CreatedQrTargetSession? = null
    private var pollingJob: Job? = null
    private val cancelScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    init {
        startNewSession()
    }

    fun startNewSession() {
        cancelActiveSession()
        _state.value = UiState(phase = Phase.Loading)
        pollingJob = viewModelScope.launch {
            val session = try {
                repository.createTargetSession()
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: QrLoginException) {
                _state.value = UiState(phase = Phase.Failed(mapError(e.kind)))
                return@launch
            } catch (_: Exception) {
                _state.value = UiState(phase = Phase.Failed(R.string.qr_login_error_network))
                return@launch
            }

            activeSession = session
            _state.value = UiState(
                phase = Phase.Waiting(
                    qrText = session.qrText,
                    pinCode = session.pinCode,
                    expiresAtRealtimeMs = session.expiresAtRealtimeMs,
                ),
            )
            pollLoop(session)
        }
    }

    fun checkExpiration() {
        val current = _state.value.phase
        val exp = when (current) {
            is Phase.Waiting -> current.expiresAtRealtimeMs
            is Phase.Scanned -> current.expiresAtRealtimeMs
            else -> return
        }
        if (SystemClock.elapsedRealtime() >= exp) {
            cancelActiveSession()
            _state.value = UiState(phase = Phase.Expired)
        }
    }

    private suspend fun pollLoop(session: CreatedQrTargetSession) {
        var consecutiveErrors = 0
        var currentExpiry = session.expiresAtRealtimeMs
        while (viewModelScope.isActive && activeSession?.sessionId == session.sessionId) {
            delay(session.pollIntervalMs)
            if (activeSession?.sessionId != session.sessionId) return
            if (SystemClock.elapsedRealtime() >= currentExpiry) {
                activeSession = null
                _state.value = UiState(phase = Phase.Expired)
                return
            }

            try {
                val outcome = repository.pollTargetSession(session)
                consecutiveErrors = 0
                if (activeSession?.sessionId != session.sessionId) return
                when (outcome) {
                    QrPollOutcome.Pending -> Unit
                    is QrPollOutcome.Scanned -> {
                        if (outcome.expiresAtRealtimeMs != null) {
                            currentExpiry = outcome.expiresAtRealtimeMs
                        }
                        _state.value = UiState(
                            phase = Phase.Scanned(
                                scannerName = outcome.scannerName,
                                scannerDevice = outcome.scannerDevice,
                                expiresAtRealtimeMs = currentExpiry,
                            ),
                        )
                    }
                    is QrPollOutcome.Approved -> {
                        activeSession = null
                        _state.value = UiState(phase = Phase.Completing)
                        try {
                            val uid = repository.completeTargetLogin(
                                session = session,
                                scannerUid = outcome.scannerUid,
                                encrypted = outcome.payload,
                            )
                            _effects.trySend(Effect.LoggedIn(uid))
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (e: QrLoginException) {
                            _state.value = UiState(phase = Phase.Failed(mapError(e.kind)))
                        } catch (_: Exception) {
                            _state.value = UiState(phase = Phase.Failed(R.string.qr_login_error_decrypt))
                        }
                        return
                    }
                    QrPollOutcome.Rejected -> {
                        activeSession = null
                        _state.value = UiState(phase = Phase.Rejected)
                        return
                    }
                    QrPollOutcome.Expired -> {
                        activeSession = null
                        _state.value = UiState(phase = Phase.Expired)
                        return
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: QrLoginException) {
                if (e.kind == QrLoginErrorKind.EXPIRED) {
                    activeSession = null
                    _state.value = UiState(phase = Phase.Expired)
                    return
                }
                if (e.kind == QrLoginErrorKind.SERVER_UNAVAILABLE || e.kind == QrLoginErrorKind.UNAUTHORIZED) {
                    activeSession = null
                    _state.value = UiState(phase = Phase.Failed(mapError(e.kind)))
                    return
                }
                consecutiveErrors += 1
                if (consecutiveErrors >= 6) {
                    activeSession = null
                    _state.value = UiState(phase = Phase.Failed(mapError(e.kind)))
                    return
                }
            } catch (_: Exception) {
                consecutiveErrors += 1
                if (consecutiveErrors >= 6) {
                    activeSession = null
                    _state.value = UiState(phase = Phase.Failed(R.string.qr_login_error_network))
                    return
                }
            }
        }
    }

    private fun cancelActiveSession() {
        pollingJob?.cancel()
        pollingJob = null
        val current = activeSession ?: return
        activeSession = null
        cancelScope.launch {
            withContext(NonCancellable) {
                repository.cancelTargetSession(current.sessionId, current.pollSecret)
            }
        }
    }

    override fun onCleared() {
        cancelActiveSession()
        super.onCleared()
    }

    @StringRes
    private fun mapError(kind: QrLoginErrorKind): Int = when (kind) {
        QrLoginErrorKind.RATE_LIMITED -> R.string.qr_login_error_rate_limited
        QrLoginErrorKind.SERVER_UNAVAILABLE -> R.string.qr_login_error_server_unavailable
        QrLoginErrorKind.DECRYPT_FAILED -> R.string.qr_login_error_decrypt
        else -> R.string.qr_login_error_network
    }
}
