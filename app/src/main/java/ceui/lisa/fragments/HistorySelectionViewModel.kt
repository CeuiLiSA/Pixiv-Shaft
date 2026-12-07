package ceui.lisa.fragments

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.ViewModel

import ceui.pixiv.db.HistoryTarget

class HistorySelectionViewModel : ViewModel() {

    private val _selectionMode = MutableLiveData(false)
    val selectionMode: LiveData<Boolean> = _selectionMode

    private val _selectedIds = MutableLiveData<Set<HistoryTarget>>(emptySet())
    val selectedIds: LiveData<Set<HistoryTarget>> = _selectedIds

    private val _selectedCount = MutableLiveData(0)
    val selectedCount: LiveData<Int> = _selectedCount

    fun setSelectionMode(enabled: Boolean) {
        if (_selectionMode.value == enabled) return
        _selectionMode.value = enabled
        if (!enabled) setSelected(emptySet())
    }

    fun toggle(id: HistoryTarget) {
        val current = _selectedIds.value.orEmpty()
        setSelected(if (id in current) current - id else current + id)
    }

    fun setSelected(ids: Set<HistoryTarget>) {
        _selectedIds.value = ids
        _selectedCount.value = ids.size
    }

    fun clear() = setSelected(emptySet())
}
