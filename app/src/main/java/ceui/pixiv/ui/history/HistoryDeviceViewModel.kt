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
    val emailAvailable: Boolean? = null,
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

    fun open(owner: HistoryViewer, openEmail: Boolean, emailRecoveryEnabled: Boolean = true) {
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
            val initial = HistoryDeviceState(
                screen = if (openEmail) HistoryDeviceScreen.RecoverByEmail else HistoryDeviceScreen.Menu,
                trusted = access.hasCredentials(owner),
                busy = openEmail,
                maskedEmail = maskedHistoryRecoveryEmail(owner),
            )
            if (!history.isCurrentViewer(owner)) return@launch
            publish(initial)
            if (openEmail || emailRecoveryEnabled) loadRecoveryStatus(owner, initial)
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
                        val status = activeWindow(access.startRecovery(owner)) ?: access.recoveryEmailStatus(owner)
                        val updated = current.withRecoveryStatus(status)
                        updated.copy(
                            draft = "",
                            emailCodeExpired = false,
                            error = emailUnavailableMessage(status).takeIf { updated.emailWindow == null },
                        )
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

    fun chooseEmailSetup() {
        val current = _state.value
        if (current.busy || !current.trusted || current.screen != HistoryDeviceScreen.Menu) return
        val owner = viewer ?: return
        perform(forbidden = R.string.history_device_recovery_email_unavailable) {
            val destination = access.recoveryEmailDestination(owner)
            val window = activeWindow(access.recoveryEmailSetupStatus(owner))
            val next = if (window?.canClaim == true) HistoryDeviceScreen.ConfirmEmail else HistoryDeviceScreen.Email
            current.move(next).copy(maskedEmail = destination, emailWindow = window)
        }
    }

    fun chooseEmailRecovery() {
        val current = _state.value
        if (current.busy || current.screen != HistoryDeviceScreen.Menu) return
        val owner = viewer ?: return
        val email = current.move(HistoryDeviceScreen.RecoverByEmail).copy(busy = true)
        publish(email)
        action?.cancel()
        action = viewModelScope.launch { loadRecoveryStatus(owner, email) }
    }

    private suspend fun loadRecoveryStatus(owner: HistoryViewer, current: HistoryDeviceState) {
        val setup = current.trusted && current.screen == HistoryDeviceScreen.Menu
        val status = try {
            if (setup) access.recoveryEmailSetupStatus(owner) else access.recoveryEmailStatus(owner)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        if (_state.value !== current || !history.isCurrentViewer(owner)) return
        if (status == null) {
            if (current.screen == HistoryDeviceScreen.RecoverByEmail) {
                publish(current.copy(busy = false, error = R.string.history_device_unavailable))
            }
            return
        }
        val active = activeWindow(status)
        if (setup) {
            if (active?.canClaim == true) {
                publish(current.move(HistoryDeviceScreen.ConfirmEmail).copy(emailWindow = active, maskedEmail = null))
            }
        } else if (current.screen == HistoryDeviceScreen.Menu && active?.canClaim == true) {
            publish(current.move(HistoryDeviceScreen.RecoverByEmail).withRecoveryStatus(status))
        } else {
            val updated = current.withRecoveryStatus(status)
            val needsNotice = current.screen == HistoryDeviceScreen.RecoverByEmail && active == null &&
                status.emailState != null && status.emailState != "ready"
            publish(updated.copy(busy = false, error = emailUnavailableMessage(status).takeIf { needsNotice }))
        }
    }

    private fun HistoryDeviceState.withRecoveryStatus(status: HistoryRecoveryWindow) = copy(
        emailAvailable = status.emailAvailable ?: emailAvailable,
        emailWindow = activeWindow(status).takeIf { screen == HistoryDeviceScreen.RecoverByEmail },
    )

    @StringRes
    private fun emailUnavailableMessage(status: HistoryRecoveryWindow): Int = when (status.emailState) {
        "unverified" -> R.string.history_device_email_recovery_verify_binding
        "missing" -> R.string.history_device_recovery_email_unavailable
        else -> R.string.history_device_unavailable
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
                            (failure as? HistoryDeviceException)?.reason == "history_recovery_send_failed" ->
                                R.string.history_device_email_recovery_send_failed
                            status == 429 -> R.string.history_device_rate_limited
                            current.screen == HistoryDeviceScreen.RecoverByEmail && current.emailWindow == null ->
                                R.string.history_device_unavailable
                            status == 410 -> R.string.history_device_expired_code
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
        HistoryDeviceState(
            screen = screen,
            trusted = trusted,
            maskedEmail = maskedEmail,
            emailAvailable = emailAvailable,
        )

    private fun String.isAsciiCode(length: IntRange): Boolean = this.length in length && all { it in '0'..'9' }
}
