package ceui.pixiv.ui.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import ceui.pixiv.sync.CloudSyncManager
import ceui.pixiv.sync.CloudSyncSnapshot
import ceui.pixiv.sync.MoonImportResult
import ceui.pixiv.sync.SyncState
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

@HiltViewModel
class CloudSyncSettingsViewModel @Inject constructor(
    private val manager: CloudSyncManager,
) : ViewModel() {

    val snapshot: StateFlow<CloudSyncSnapshot> = manager.snapshot

    private val _importingLegacy = MutableStateFlow(false)
    val importingLegacy: StateFlow<Boolean> = _importingLegacy.asStateFlow()

    private val _effects = MutableSharedFlow<Effect>(extraBufferCapacity = 8)
    val effects: SharedFlow<Effect> = _effects.asSharedFlow()

    sealed interface Effect {
        data class LegacyImportDone(val result: MoonImportResult) : Effect
        data object LoginRequired : Effect
    }

    fun refresh() {
        manager.refreshUiSnapshot()
    }

    fun setMasterEnabled(enabled: Boolean) {
        if (enabled && snapshot.value.currentUid <= 0L) {
            _effects.tryEmit(Effect.LoginRequired)
            return
        }
        manager.setEnabled(enabled)
    }

    fun setCollectionEnabled(collection: String, enabled: Boolean) {
        manager.setCollectionEnabled(collection, enabled)
    }

    fun syncNow() {
        val snap = snapshot.value
        if (snap.currentUid <= 0L) {
            _effects.tryEmit(Effect.LoginRequired)
            return
        }
        if (!snap.enabled || snap.syncState is SyncState.AccountMismatch) {
            return
        }
        manager.syncNow(forcePull = true)
    }

    fun switchOwnerToCurrentAccount() {
        if (snapshot.value.currentUid <= 0L) {
            _effects.tryEmit(Effect.LoginRequired)
            return
        }
        manager.switchSyncOwnerToCurrentAccount()
    }

    fun importFromLegacyMoon() {
        if (_importingLegacy.value) return
        if (snapshot.value.currentUid <= 0L) {
            _effects.tryEmit(Effect.LoginRequired)
            return
        }
        viewModelScope.launch {
            _importingLegacy.value = true
            try {
                val result = manager.importFromLegacyMoonSync()
                _effects.emit(Effect.LegacyImportDone(result))
            } finally {
                _importingLegacy.value = false
            }
        }
    }
}
