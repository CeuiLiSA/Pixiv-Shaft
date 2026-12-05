package ceui.pixiv.ui.history

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import ceui.lisa.R
import ceui.pixiv.db.BrowseHistory
import ceui.pixiv.db.HistoryViewer
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

internal enum class HistoryDeviceScreen(val acceptsInput: Boolean = false) {
    Loading,
    Menu,
    EnterPair(true),
    ShowPair,
    Email,
    ConfirmEmail(true),
    ShowRecovery,
    EnterRecovery(true),
    RecoverByEmail,
    Complete,
    Closed,
}

internal data class HistoryDeviceState(
    val screen: HistoryDeviceScreen = HistoryDeviceScreen.Loading,
    val trusted: Boolean = false,
    val busy: Boolean = false,
    val draft: String = "",
    val secret: String? = null,
    val expiresAt: Long? = null,
    val maskedEmail: String? = null,
    val emailWindow: HistoryRecoveryWindow? = null,
    val emailCodeExpired: Boolean = false,
    @StringRes val error: Int? = null,
) {
    val acceptsInput: Boolean
        get() = screen.acceptsInput || (screen == HistoryDeviceScreen.RecoverByEmail && emailWindow?.canClaim == true)
}

@HiltViewModel
internal class HistoryDeviceViewModel @Inject constructor(
    private val history: BrowseHistory,
    private val access: HistoryDeviceAccess,
) : ViewModel() {
    private val _state = MutableStateFlow(HistoryDeviceState())
    val state = _state.asStateFlow()
    val syncEnabled: Boolean get() = history.syncRequested()

    private var viewer: HistoryViewer? = null
    private var action: Job? = null
    private var emailExpiry: Job? = null
    private val savedCodeFormat = Regex("[A-Za-z0-9_-]{43}")
    private var pairAttempt: HistoryPairClaim? = null
    private var recoveryAttempt: HistoryRecoveryClaim? = null

    fun open(owner: HistoryViewer, emailRecoveryEnabled: Boolean) {
        if (viewer != null) return
        viewer = owner
        viewModelScope.launch {
            history.viewer.collect { current ->
                if (owner != current) {
                    action?.cancel()
                    clearInputs()
                    publish(HistoryDeviceState(screen = HistoryDeviceScreen.Closed))
                }
            }
        }
        action = viewModelScope.launch {
            val menu = HistoryDeviceState(screen = HistoryDeviceScreen.Menu, trusted = access.hasCredentials(owner))
            if (!history.isCurrentViewer(owner)) return@launch
            publish(menu)
            if (!emailRecoveryEnabled) return@launch

            val status = try {
                if (menu.trusted) access.recoveryEmailSetupStatus(owner) else access.recoveryEmailStatus(owner)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                return@launch
            }
            if (_state.value !== menu || !history.isCurrentViewer(owner)) return@launch
            if (!status.canClaim || activeWindow(status) == null) return@launch
            val next = if (menu.trusted) HistoryDeviceScreen.ConfirmEmail else HistoryDeviceScreen.RecoverByEmail
            publish(menu.move(next).copy(emailWindow = status))
        }
    }

    fun draft(text: String) {
        val current = _state.value
        if (current.acceptsInput && !current.busy && current.draft != text) {
            _state.value = current.copy(draft = text, error = null)
        }
    }

    fun primary() {
        val owner = viewer ?: return
        val current = _state.value
        if (current.busy) return
        val text = current.draft.trim()
        when (current.screen) {
            HistoryDeviceScreen.Menu -> {
                if (current.trusted) {
                    perform {
                        val code = access.startPair(owner)
                        current.move(HistoryDeviceScreen.ShowPair).copy(secret = code.code, expiresAt = code.expiresAt)
                    }
                } else {
                    _state.value = current.move(HistoryDeviceScreen.EnterPair)
                }
            }
            HistoryDeviceScreen.EnterPair -> {
                if (!text.isAsciiCode(8..8)) return invalid(current)
                perform {
                    val attempt = pairAttempt?.takeIf { it.code == text }
                        ?: access.preparePair(owner, text).also { pairAttempt = it }
                    access.claimPair(owner, attempt)
                    clearInputs()
                    current.move(HistoryDeviceScreen.Complete)
                }
            }
            HistoryDeviceScreen.Email -> {
                if (activeWindow(current.emailWindow) != null) return
                perform(forbidden = R.string.history_device_recovery_email_unavailable) {
                    val destination = current.maskedEmail ?: access.recoveryEmailDestination(owner)
                    val window = activeWindow(access.startRecoveryEmail(owner))
                        ?: throw HistoryDeviceException(503)
                    val next = if (window.canClaim) HistoryDeviceScreen.ConfirmEmail else HistoryDeviceScreen.Email
                    current.move(next).copy(maskedEmail = destination, emailWindow = window)
                }
            }
            HistoryDeviceScreen.ConfirmEmail -> {
                if (activeWindow(current.emailWindow) == null) return
                if (!text.isAsciiCode(4..12)) return invalid(current)
                perform {
                    val code = access.confirmRecoveryEmail(owner, text)
                    clearInputs()
                    current.move(HistoryDeviceScreen.ShowRecovery).copy(secret = code.code)
                }
            }
            HistoryDeviceScreen.EnterRecovery -> {
                if (!savedCodeFormat.matches(text)) return invalid(current)
                perform {
                    val attempt = recoveryAttempt?.takeIf { it.recoveryCode == text }
                        ?: access.prepareSavedRecovery(owner, text).also { recoveryAttempt = it }
                    access.claimRecovery(owner, attempt)
                    clearInputs()
                    current.move(HistoryDeviceScreen.Complete)
                }
            }
            HistoryDeviceScreen.RecoverByEmail -> {
                val window = activeWindow(current.emailWindow)
                if (window == null) {
                    if (current.emailWindow != null) return
                    perform {
                        val status = activeWindow(access.startRecovery(owner))
                            ?: throw HistoryDeviceException(503)
                        current.copy(draft = "", emailWindow = status, emailCodeExpired = false)
                    }
                } else {
                    if (!window.canClaim) return
                    if (!text.isAsciiCode(8..8)) return invalid(current)
                    perform {
                        val attempt = recoveryAttempt?.takeIf { it.code == text }
                            ?: access.prepareEmailRecovery(owner, text).also { recoveryAttempt = it }
                        access.claimRecovery(owner, attempt)
                        clearInputs()
                        current.move(HistoryDeviceScreen.Complete)
                    }
                }
            }
            else -> Unit
        }
    }

    fun chooseSavedRecovery() {
        val current = _state.value
        if (!current.busy && current.screen == HistoryDeviceScreen.Menu && !current.trusted) {
            publish(current.move(HistoryDeviceScreen.EnterRecovery))
        }
    }

    fun chooseEmailRecovery() {
        val current = _state.value
        if (current.busy || current.screen != HistoryDeviceScreen.Menu) return
        val owner = viewer ?: return
        perform(forbidden = R.string.history_device_recovery_email_unavailable) {
            if (current.trusted) {
                val destination = access.recoveryEmailDestination(owner)
                val window = activeWindow(access.recoveryEmailSetupStatus(owner))
                val next = if (window?.canClaim == true) HistoryDeviceScreen.ConfirmEmail else HistoryDeviceScreen.Email
                current.move(next).copy(maskedEmail = destination, emailWindow = window)
            } else {
                val window = activeWindow(access.recoveryEmailStatus(owner))
                current.move(HistoryDeviceScreen.RecoverByEmail).copy(emailWindow = window)
            }
        }
    }

    fun back() {
        val current = _state.value
        if (current.busy) return
        clearInputs()
        publish(
            when (current.screen) {
                HistoryDeviceScreen.Menu, HistoryDeviceScreen.Complete, HistoryDeviceScreen.ShowRecovery,
                HistoryDeviceScreen.Loading -> current.move(HistoryDeviceScreen.Closed)
                else -> current.move(HistoryDeviceScreen.Menu)
            },
        )
    }

    fun canCopy(): Boolean {
        val owner = viewer ?: return false
        if (!history.isCurrentViewer(owner)) return false
        val current = _state.value
        if (current.expiresAt?.let { it <= System.currentTimeMillis() } == true) {
            _state.value = current.copy(secret = null, error = R.string.history_device_expired_code)
            return false
        }
        return current.secret != null
    }

    private fun perform(
        @StringRes forbidden: Int = R.string.history_device_invalid_code,
        call: suspend () -> HistoryDeviceState,
    ) {
        val owner = viewer ?: return
        if (!history.isCurrentViewer(owner)) return
        val current = _state.value
        _state.value = current.copy(busy = true, error = null)
        action?.cancel()
        action = viewModelScope.launch {
            try {
                val next = call()
                if (history.isCurrentViewer(owner)) publish(next.copy(busy = false))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                if (!history.isCurrentViewer(owner)) return@launch
                val status = (failure as? HistoryDeviceException)?.status
                if (status != null && status in 400..499 && status != 429) {
                    pairAttempt = null
                    recoveryAttempt = null
                }
                val latest = _state.value
                publish(
                    latest.copy(
                        busy = false,
                        error = when {
                            latest.emailCodeExpired && !current.emailCodeExpired ->
                                R.string.history_device_email_recovery_code_expired
                            status == 410 -> R.string.history_device_expired_code
                            status == 429 -> R.string.history_device_rate_limited
                            status == 403 -> forbidden
                            status == 400 || status == 404 || status == 409 || status == 422 ->
                                R.string.history_device_invalid_code
                            else -> R.string.history_device_unavailable
                        },
                    ),
                )
            }
        }
    }

    private fun publish(next: HistoryDeviceState) {
        emailExpiry?.cancel()
        _state.value = next
        val deadline = next.emailWindow?.expiresAt ?: return
        emailExpiry = viewModelScope.launch {
            delay((deadline - System.currentTimeMillis()).coerceAtLeast(0L))
            val current = _state.value
            val window = current.emailWindow ?: return@launch
            if (window.expiresAt != deadline) return@launch
            if (current.screen == HistoryDeviceScreen.RecoverByEmail) recoveryAttempt = null
            _state.value = current.copy(
                screen = if (current.screen == HistoryDeviceScreen.ConfirmEmail) {
                    HistoryDeviceScreen.Email
                } else {
                    current.screen
                },
                draft = "",
                emailWindow = null,
                emailCodeExpired = true,
                error = if (window.canClaim) R.string.history_device_email_recovery_code_expired else null,
            )
        }
    }

    private fun activeWindow(window: HistoryRecoveryWindow?): HistoryRecoveryWindow? =
        window?.takeIf { (it.expiresAt ?: 0L) > System.currentTimeMillis() }

    private fun clearInputs() {
        pairAttempt = null
        recoveryAttempt = null
    }

    private fun invalid(current: HistoryDeviceState) {
        _state.value = current.copy(error = R.string.history_device_check_input)
    }

    private fun HistoryDeviceState.move(screen: HistoryDeviceScreen) =
        HistoryDeviceState(screen = screen, trusted = trusted)

    private fun String.isAsciiCode(length: IntRange): Boolean = this.length in length && all { it in '0'..'9' }
}
