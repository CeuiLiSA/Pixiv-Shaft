package ceui.pixiv.qrlogin

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.asFlow
import androidx.lifecycle.viewModelScope
import ceui.lisa.R
import ceui.pixiv.session.SessionManager
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@HiltViewModel
class QrLoginViewModel @Inject constructor(
    private val repository: QrLoginRepository,
    private val sessionManager: SessionManager,
) : ViewModel() {

    enum class InputMode {
        SCAN,
        PIN,
    }

    enum class Phase {
        NOT_LOGGED_IN,
        INPUT,
        CLAIMING,
        CONFIRM,
        APPROVING,
        COMPLETE,
        ERROR,
    }

    data class AccountPreview(
        val uid: Long,
        val name: String,
        val account: String,
        val avatarUrl: String?,
    )

    data class UiState(
        val phase: Phase = Phase.INPUT,
        val inputMode: InputMode = InputMode.SCAN,
        val hasCameraPermission: Boolean = false,
        val pinInput: String = "",
        val account: AccountPreview? = null,
        val scannedSession: ScannedTargetSession? = null,
        val syncCloudData: Boolean = true,
        val approveOutcome: QrLoginApproveOutcome? = null,
        @StringRes val errorMessageRes: Int = 0,
    )

    private val _state = MutableStateFlow(initialState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var activeJob: Job? = null
    private val rejectScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    var askedCameraOnce: Boolean = false

    init {
        viewModelScope.launch {
            sessionManager.loggedInAccount.asFlow()
                .map { it.user?.id ?: 0L }
                .distinctUntilChanged()
                .collect { uid ->
                    val current = _state.value
                    if (uid <= 0L || !sessionManager.isLoggedIn) {
                        activeJob?.cancel()
                        _state.value = UiState(phase = Phase.NOT_LOGGED_IN)
                    } else if (current.phase == Phase.NOT_LOGGED_IN) {
                        _state.value = current.copy(
                            phase = Phase.INPUT,
                            account = currentAccountPreview(),
                        )
                    } else {
                        _state.value = current.copy(account = currentAccountPreview())
                    }
                }
        }
    }

    fun onCameraPermissionResult(granted: Boolean) {
        if (!isLoggedIn()) {
            _state.value = UiState(phase = Phase.NOT_LOGGED_IN)
            return
        }
        val current = _state.value
        if (current.hasCameraPermission == granted && current.phase != Phase.NOT_LOGGED_IN) return
        _state.value = current.copy(
            hasCameraPermission = granted,
            account = currentAccountPreview(),
        )
    }

    fun selectInputMode(mode: InputMode) {
        val current = _state.value
        if (current.phase != Phase.INPUT || current.inputMode == mode) return
        _state.value = current.copy(inputMode = mode, errorMessageRes = 0)
    }

    fun onPinChanged(raw: String) {
        val current = _state.value
        if (current.phase != Phase.INPUT) return
        val digits = raw.filter { it in '0'..'9' }.take(QrLoginCode.PIN_LENGTH)
        if (digits == current.pinInput) return
        _state.value = current.copy(pinInput = digits)
    }

    fun onCameraError() {
        val current = _state.value
        if (current.phase == Phase.INPUT && current.inputMode == InputMode.SCAN) {
            _state.value = current.copy(
                phase = Phase.ERROR,
                errorMessageRes = R.string.qr_login_error_camera,
            )
        }
    }

    fun onQrScanned(rawText: String) {
        val current = _state.value
        if (current.phase != Phase.INPUT || current.inputMode != InputMode.SCAN) return
        if (!isLoggedIn()) {
            _state.value = UiState(phase = Phase.NOT_LOGGED_IN)
            return
        }
        val code = QrLoginCode.decode(rawText)
        if (code == null) {
            _state.value = current.copy(
                phase = Phase.ERROR,
                errorMessageRes = R.string.qr_login_error_invalid_code,
            )
            return
        }
        claim { repository.claimByQrCode(code) }
    }

    fun submitPin() {
        val current = _state.value
        if (current.phase != Phase.INPUT || current.inputMode != InputMode.PIN) return
        if (!isLoggedIn()) {
            _state.value = UiState(phase = Phase.NOT_LOGGED_IN)
            return
        }
        val normalized = QrLoginCode.normalizePinCode(current.pinInput)
        if (normalized == null) {
            _state.value = current.copy(
                phase = Phase.ERROR,
                errorMessageRes = R.string.qr_login_error_invalid_pin,
            )
            return
        }
        claim { repository.claimByPinCode(normalized) }
    }

    private fun claim(action: suspend () -> ScannedTargetSession) {
        val base = _state.value
        activeJob?.cancel()
        _state.value = base.copy(
            phase = Phase.CLAIMING,
            account = currentAccountPreview(),
            scannedSession = null,
            errorMessageRes = 0,
        )
        activeJob = viewModelScope.launch {
            try {
                val claimed = action()
                val canAutoSync = claimed.syncMismatchOwnerUid == null
                _state.value = base.copy(
                    phase = Phase.CONFIRM,
                    account = currentAccountPreview(),
                    scannedSession = claimed,
                    syncCloudData = canAutoSync,
                    errorMessageRes = 0,
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: QrLoginException) {
                _state.value = base.copy(
                    phase = if (e.kind == QrLoginErrorKind.NOT_LOGGED_IN) Phase.NOT_LOGGED_IN else Phase.ERROR,
                    account = currentAccountPreview(),
                    errorMessageRes = mapErrorMessage(e.kind),
                )
            } catch (_: Exception) {
                _state.value = base.copy(
                    phase = Phase.ERROR,
                    account = currentAccountPreview(),
                    errorMessageRes = R.string.qr_login_error_network,
                )
            }
        }
    }

    fun approve() {
        val current = _state.value
        val session = current.scannedSession ?: return
        if (current.phase != Phase.CONFIRM) return
        if (!isLoggedIn()) {
            _state.value = UiState(phase = Phase.NOT_LOGGED_IN)
            return
        }

        activeJob?.cancel()
        val syncRequested = current.syncCloudData && session.syncMismatchOwnerUid == null
        _state.value = current.copy(phase = Phase.APPROVING)
        activeJob = viewModelScope.launch {
            try {
                val outcome = repository.approveSession(session, syncCloudData = syncRequested)
                _state.value = current.copy(
                    phase = Phase.COMPLETE,
                    account = currentAccountPreview(),
                    scannedSession = session,
                    syncCloudData = syncRequested,
                    approveOutcome = outcome,
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: QrLoginException) {
                _state.value = current.copy(
                    phase = if (e.kind == QrLoginErrorKind.NOT_LOGGED_IN) Phase.NOT_LOGGED_IN else Phase.ERROR,
                    account = currentAccountPreview(),
                    errorMessageRes = mapErrorMessage(e.kind),
                )
            } catch (_: Exception) {
                _state.value = current.copy(
                    phase = Phase.ERROR,
                    account = currentAccountPreview(),
                    errorMessageRes = R.string.qr_login_error_network,
                )
            }
        }
    }

    fun cancelAndReturnToInput(hasCameraPermission: Boolean) {
        val current = _state.value
        val pendingSessionId = current.takeIf { it.phase == Phase.CONFIRM }?.scannedSession?.sessionId
        activeJob?.cancel()
        if (pendingSessionId != null) {
            fireReject(pendingSessionId)
        }
        if (!isLoggedIn()) {
            _state.value = UiState(phase = Phase.NOT_LOGGED_IN)
            return
        }
        _state.value = UiState(
            phase = Phase.INPUT,
            inputMode = current.inputMode,
            hasCameraPermission = hasCameraPermission,
            pinInput = "",
            account = currentAccountPreview(),
        )
    }

    override fun onCleared() {
        val pendingSessionId = _state.value.takeIf { it.phase == Phase.CONFIRM }?.scannedSession?.sessionId
        if (pendingSessionId != null) {
            fireReject(pendingSessionId)
        }
        super.onCleared()
    }

    private fun fireReject(sessionId: String) {
        rejectScope.launch {
            withContext(NonCancellable) {
                repository.rejectSession(sessionId)
            }
        }
    }

    private fun initialState(): UiState =
        if (!isLoggedIn()) {
            UiState(phase = Phase.NOT_LOGGED_IN)
        } else {
            UiState(phase = Phase.INPUT, account = currentAccountPreview())
        }

    private fun isLoggedIn(): Boolean = sessionManager.isLoggedIn && sessionManager.loggedInUid > 0L

    private fun currentAccountPreview(): AccountPreview? {
        val user = sessionManager.loggedInUser ?: return null
        if (user.id <= 0L) return null
        return AccountPreview(
            uid = user.id,
            name = user.name?.takeIf { it.isNotBlank() } ?: user.account.orEmpty(),
            account = user.account.orEmpty(),
            avatarUrl = user.profile_image_urls?.findMaxSizeUrl(),
        )
    }

    @StringRes
    private fun mapErrorMessage(kind: QrLoginErrorKind): Int = when (kind) {
        QrLoginErrorKind.NOT_LOGGED_IN -> R.string.qr_login_not_logged_in_body
        QrLoginErrorKind.INVALID_CODE -> R.string.qr_login_error_invalid_code
        QrLoginErrorKind.INVALID_PIN -> R.string.qr_login_error_invalid_pin
        QrLoginErrorKind.EXPIRED -> R.string.qr_login_error_expired
        QrLoginErrorKind.ALREADY_SCANNED -> R.string.qr_login_error_already_scanned
        QrLoginErrorKind.RATE_LIMITED -> R.string.qr_login_error_rate_limited
        QrLoginErrorKind.SERVER_UNAVAILABLE -> R.string.qr_login_error_server_unavailable
        QrLoginErrorKind.UNAUTHORIZED -> R.string.qr_login_error_unauthorized
        QrLoginErrorKind.DECRYPT_FAILED -> R.string.qr_login_error_decrypt
        QrLoginErrorKind.NETWORK -> R.string.qr_login_error_network
    }
}
