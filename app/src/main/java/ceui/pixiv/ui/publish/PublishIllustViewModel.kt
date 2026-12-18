package ceui.pixiv.ui.publish

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import ceui.pixiv.api.model.Illust
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

data class PublishUiState(
    val draft: PublishDraftData = PublishDraftData(),
    val selectedPreviewIndex: Int = 0,
    val inspectingMediaCount: Int = 0,
    val tagQuery: String = "",
    val tagSuggestions: List<PublishTagItem> = emptyList(),
    val isLoadingSuggestions: Boolean = false,
    val recommendedTags: List<PublishTagItem> = emptyList(),
    val advancedExpanded: Boolean = false,
    val hasRestorableDraft: Boolean = false,
    val stage: PublishStage = PublishStage.Editing,
) {
    val issues: List<PublishReadinessIssue>
        get() = PublishValidator.validate(draft)

    val isReadyToPublish: Boolean
        get() = issues.isEmpty() && inspectingMediaCount == 0 && !stage.isInFlight

    val isInputLocked: Boolean
        get() = stage.isInFlight || stage is PublishStage.Succeeded

    val safePreviewIndex: Int
        get() = if (draft.media.isEmpty()) 0 else selectedPreviewIndex.coerceIn(0, draft.media.lastIndex)

    val currentPreviewMedia: PublishMediaItem?
        get() = draft.media.getOrNull(safePreviewIndex)
}

sealed interface PublishEffect {
    data class ScrollToIssue(val issue: PublishReadinessIssue) : PublishEffect
    data class ShowMediaRemovedUndo(val displayName: String) : PublishEffect
    data class ShowMessage(val reason: PublishMessageReason) : PublishEffect
    data class OpenPublishedIllust(val illustId: Long, val illust: Illust?) : PublishEffect
    data object CloseScreen : PublishEffect
}

enum class PublishMessageReason {
    DUPLICATE_TAG,
    MAX_TAGS_REACHED,
    MAX_IMAGES_REACHED,
    SOME_IMAGES_SKIPPED_DUPLICATE,
    DRAFT_SAVED,
    DRAFT_RESTORED,
    DRAFT_CLEARED,
}

@OptIn(FlowPreview::class)
@HiltViewModel
class PublishIllustViewModel @Inject constructor(
    private val repository: PublishRepository,
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        PublishUiState(
            draft = PublishDraftData(
                guidelinesAcknowledged = repository.isGuidelinesAcknowledged(),
            ),
            hasRestorableDraft = repository.hasSavedDraft(),
        ),
    )
    val uiState: StateFlow<PublishUiState> = _uiState.asStateFlow()

    private val _effects = MutableSharedFlow<PublishEffect>(extraBufferCapacity = 16)
    val effects: SharedFlow<PublishEffect> = _effects.asSharedFlow()

    private val tagQueryFlow = MutableStateFlow("")
    private var publishJob: Job? = null
    private var draftEpoch: Long = 0L
    private val inspectJobs = mutableListOf<Job>()
    private var lastRemovedMedia: Pair<Int, PublishMediaItem>? = null

    private fun cancelActiveInspectionsAndAdvanceEpoch(): Long {
        draftEpoch++
        inspectJobs.forEach { it.cancel() }
        inspectJobs.clear()
        return draftEpoch
    }

    init {
        loadRecommendedTags()
        observeTagSuggestions()
    }

    private fun loadRecommendedTags() {
        viewModelScope.launch {
            val tags = repository.fetchRecommendedTags()
            if (tags.isNotEmpty()) {
                _uiState.update { it.copy(recommendedTags = tags) }
            }
        }
    }

    private fun observeTagSuggestions() {
        viewModelScope.launch {
            tagQueryFlow
                .debounce(250L)
                .distinctUntilChanged()
                .collectLatest { rawQuery ->
                    val normalized = PublishTagNormalizer.normalize(rawQuery)
                    if (normalized.isEmpty()) {
                        _uiState.update { it.copy(tagSuggestions = emptyList(), isLoadingSuggestions = false) }
                        return@collectLatest
                    }
                    _uiState.update { it.copy(isLoadingSuggestions = true) }
                    val suggestions = repository.suggestTags(normalized)
                    // 仅当输入框尚未变更时写回联想结果，防止旧请求覆盖新输入。
                    if (PublishTagNormalizer.normalize(_uiState.value.tagQuery) == normalized) {
                        _uiState.update {
                            it.copy(tagSuggestions = suggestions, isLoadingSuggestions = false)
                        }
                    }
                }
        }
    }

    fun shouldInterceptBack(): Boolean {
        val state = _uiState.value
        if (state.stage is PublishStage.Succeeded) return false
        return state.stage.isInFlight || state.draft.hasMeaningfulContent
    }

    fun addMediaUriStrings(uriStrings: List<String>) {
        if (_uiState.value.isInputLocked || uriStrings.isEmpty()) return
        val existingUris = _uiState.value.draft.media.mapTo(HashSet()) { it.uriString }
        val remainingSlots = (PublishLimits.MAX_IMAGES - _uiState.value.draft.media.size).coerceAtLeast(0)
        if (remainingSlots == 0) {
            _effects.tryEmit(PublishEffect.ShowMessage(PublishMessageReason.MAX_IMAGES_REACHED))
            return
        }
        val freshUris = uriStrings.distinct().filter { it.isNotBlank() && it !in existingUris }
        if (freshUris.size < uriStrings.size) {
            _effects.tryEmit(PublishEffect.ShowMessage(PublishMessageReason.SOME_IMAGES_SKIPPED_DUPLICATE))
        }
        val accepted = freshUris.take(remainingSlots)
        if (freshUris.size > remainingSlots) {
            _effects.tryEmit(PublishEffect.ShowMessage(PublishMessageReason.MAX_IMAGES_REACHED))
        }
        if (accepted.isEmpty()) return

        val epoch = draftEpoch
        _uiState.update { it.copy(inspectingMediaCount = it.inspectingMediaCount + accepted.size) }
        lateinit var job: Job
        job = viewModelScope.launch {
            try {
                val inspected = accepted.map { uri ->
                    try {
                        repository.inspectMedia(uri)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Throwable) {
                        PublishMediaItem(
                            id = UUID.randomUUID().toString(),
                            uriString = uri,
                            displayName = "image",
                            mimeType = "",
                            sizeBytes = 0L,
                            width = 0,
                            height = 0,
                            error = PublishMediaError.UNREADABLE,
                        )
                    }
                }
                _uiState.update { state ->
                    if (draftEpoch != epoch || state.isInputLocked) return@update state
                    val currentUris = state.draft.media.mapTo(HashSet()) { it.uriString }
                    val uniqueInspected = inspected.filter { it.uriString !in currentUris }
                    val merged = (state.draft.media + uniqueInspected).take(PublishLimits.MAX_IMAGES)
                    state.copy(
                        draft = state.draft.copy(media = merged),
                        hasRestorableDraft = false,
                        stage = if (state.stage is PublishStage.Failed) PublishStage.Editing else state.stage,
                    )
                }
            } finally {
                inspectJobs.remove(job)
                _uiState.update { state ->
                    state.copy(inspectingMediaCount = (state.inspectingMediaCount - accepted.size).coerceAtLeast(0))
                }
            }
        }
        inspectJobs += job
    }

    fun removeMedia(mediaId: String) {
        if (_uiState.value.isInputLocked) return
        val list = _uiState.value.draft.media
        val index = list.indexOfFirst { it.id == mediaId }
        if (index < 0) return
        val removed = list[index]
        lastRemovedMedia = index to removed
        val updated = list.toMutableList().apply { removeAt(index) }
        _uiState.update { state ->
            val nextPreview = when {
                updated.isEmpty() -> 0
                state.selectedPreviewIndex >= updated.size -> updated.lastIndex
                else -> state.selectedPreviewIndex
            }
            state.copy(
                draft = state.draft.copy(media = updated),
                selectedPreviewIndex = nextPreview,
                stage = if (state.stage is PublishStage.Failed) PublishStage.Editing else state.stage,
            )
        }
        _effects.tryEmit(PublishEffect.ShowMediaRemovedUndo(removed.displayName))
    }

    fun undoRemoveMedia() {
        if (_uiState.value.isInputLocked) return
        val (index, item) = lastRemovedMedia ?: return
        lastRemovedMedia = null
        _uiState.update { state ->
            if (state.draft.media.size >= PublishLimits.MAX_IMAGES) return@update state
            if (state.draft.media.any { it.id == item.id }) return@update state
            val restored = state.draft.media.toMutableList().apply {
                add(index.coerceIn(0, size), item)
            }
            state.copy(
                draft = state.draft.copy(media = restored),
                selectedPreviewIndex = index.coerceIn(0, restored.lastIndex),
            )
        }
    }

    fun moveMedia(fromIndex: Int, toIndex: Int) {
        if (_uiState.value.isInputLocked) return
        val list = _uiState.value.draft.media
        if (fromIndex !in list.indices || toIndex !in list.indices || fromIndex == toIndex) return
        val reordered = list.toMutableList()
        val moved = reordered.removeAt(fromIndex)
        reordered.add(toIndex, moved)
        _uiState.update { state ->
            val selectedId = list.getOrNull(state.safePreviewIndex)?.id
            val nextIndex = reordered.indexOfFirst { it.id == selectedId }.coerceAtLeast(0)
            state.copy(
                draft = state.draft.copy(media = reordered),
                selectedPreviewIndex = nextIndex,
            )
        }
    }

    fun promoteToCover(index: Int) {
        if (index <= 0) return
        moveMedia(index, 0)
        _uiState.update { it.copy(selectedPreviewIndex = 0) }
    }

    fun selectPreviewIndex(index: Int) {
        _uiState.update { state ->
            if (state.draft.media.isEmpty()) return@update state
            state.copy(selectedPreviewIndex = index.coerceIn(0, state.draft.media.lastIndex))
        }
    }

    fun updateTitle(value: String) {
        if (_uiState.value.isInputLocked) return
        if (value == _uiState.value.draft.title) return
        _uiState.update { state ->
            state.copy(
                draft = state.draft.copy(title = value),
                hasRestorableDraft = false,
                stage = if (state.stage is PublishStage.Failed) PublishStage.Editing else state.stage,
            )
        }
    }

    fun updateCaption(value: String) {
        if (_uiState.value.isInputLocked) return
        if (value == _uiState.value.draft.caption) return
        _uiState.update { state ->
            state.copy(
                draft = state.draft.copy(caption = value),
                hasRestorableDraft = false,
                stage = if (state.stage is PublishStage.Failed) PublishStage.Editing else state.stage,
            )
        }
    }

    fun updateTagQuery(query: String) {
        if (_uiState.value.isInputLocked) return
        _uiState.update { it.copy(tagQuery = query) }
        tagQueryFlow.value = query
    }

    fun addCustomTagFromQuery(): Boolean {
        val normalized = PublishTagNormalizer.normalize(_uiState.value.tagQuery)
        if (normalized.isEmpty()) return false
        return addTag(PublishTagItem(name = normalized))
    }

    fun addTag(item: PublishTagItem): Boolean {
        if (_uiState.value.isInputLocked) return false
        val normalized = PublishTagNormalizer.normalize(item.name)
        if (normalized.isEmpty()) return false
        val currentTags = _uiState.value.draft.tags
        if (currentTags.any { it.name.equals(normalized, ignoreCase = true) }) {
            _effects.tryEmit(PublishEffect.ShowMessage(PublishMessageReason.DUPLICATE_TAG))
            return false
        }
        if (currentTags.size >= PublishLimits.MAX_TAGS) {
            _effects.tryEmit(PublishEffect.ShowMessage(PublishMessageReason.MAX_TAGS_REACHED))
            return false
        }
        val cleanItem = item.copy(
            name = normalized,
            translatedName = item.translatedName?.takeIf { it.isNotBlank() && !it.equals(normalized, ignoreCase = true) },
        )
        _uiState.update { state ->
            state.copy(
                draft = state.draft.copy(tags = state.draft.tags + cleanItem),
                tagQuery = "",
                tagSuggestions = emptyList(),
                isLoadingSuggestions = false,
                hasRestorableDraft = false,
                stage = if (state.stage is PublishStage.Failed) PublishStage.Editing else state.stage,
            )
        }
        tagQueryFlow.value = ""
        return true
    }

    fun removeTag(tagName: String) {
        if (_uiState.value.isInputLocked) return
        val key = tagName.lowercase(Locale.ROOT)
        _uiState.update { state ->
            state.copy(
                draft = state.draft.copy(
                    tags = state.draft.tags.filterNot { it.name.lowercase(Locale.ROOT) == key },
                ),
                stage = if (state.stage is PublishStage.Failed) PublishStage.Editing else state.stage,
            )
        }
    }

    fun selectWorkType(workType: PublishWorkType) {
        if (_uiState.value.isInputLocked) return
        _uiState.update { state ->
            state.copy(draft = state.draft.copy(workType = workType))
        }
    }

    fun selectAgeRating(rating: PublishAgeRating) {
        if (_uiState.value.isInputLocked) return
        _uiState.update { state ->
            state.copy(draft = state.draft.copy(ageRating = rating))
        }
    }

    fun selectSexualContent(content: PublishSexualContent) {
        if (_uiState.value.isInputLocked) return
        if (_uiState.value.draft.isSexualContentLockedByRating) return
        _uiState.update { state ->
            state.copy(draft = state.draft.copy(sfwSexualContent = content))
        }
    }

    fun selectAiType(aiType: PublishAiType) {
        if (_uiState.value.isInputLocked) return
        _uiState.update { state ->
            state.copy(draft = state.draft.copy(aiType = aiType))
        }
    }

    fun selectVisibility(visibility: PublishVisibility) {
        if (_uiState.value.isInputLocked) return
        _uiState.update { state ->
            state.copy(draft = state.draft.copy(visibility = visibility))
        }
    }

    fun setCommentsEnabled(enabled: Boolean) {
        if (_uiState.value.isInputLocked) return
        _uiState.update { state ->
            state.copy(draft = state.draft.copy(commentsEnabled = enabled))
        }
    }

    fun setAllowCitationWork(enabled: Boolean) {
        if (_uiState.value.isInputLocked) return
        _uiState.update { state ->
            state.copy(draft = state.draft.copy(allowCitationWork = enabled))
        }
    }

    fun setAllowOthersEditTags(enabled: Boolean) {
        if (_uiState.value.isInputLocked) return
        _uiState.update { state ->
            state.copy(draft = state.draft.copy(allowOthersEditTags = enabled))
        }
    }

    fun setUserEvent(enabled: Boolean) {
        if (_uiState.value.isInputLocked) return
        _uiState.update { state ->
            state.copy(draft = state.draft.copy(isUserEvent = enabled))
        }
    }

    fun toggleAdvancedExpanded() {
        _uiState.update { it.copy(advancedExpanded = !it.advancedExpanded) }
    }

    fun setGuidelinesAcknowledged(acknowledged: Boolean) {
        if (_uiState.value.isInputLocked) return
        if (acknowledged) {
            repository.markGuidelinesAcknowledged()
        }
        _uiState.update { state ->
            state.copy(
                draft = state.draft.copy(guidelinesAcknowledged = acknowledged),
                stage = if (state.stage is PublishStage.Failed) PublishStage.Editing else state.stage,
            )
        }
    }

    fun restoreSavedDraft() {
        if (_uiState.value.isInputLocked) return
        val saved = repository.loadSavedDraft() ?: run {
            _uiState.update { it.copy(hasRestorableDraft = false) }
            return
        }
        val epoch = cancelActiveInspectionsAndAdvanceEpoch()
        _uiState.update { state ->
            state.copy(
                draft = saved.copy(
                    guidelinesAcknowledged = saved.guidelinesAcknowledged || repository.isGuidelinesAcknowledged(),
                ),
                selectedPreviewIndex = 0,
                inspectingMediaCount = 0,
                hasRestorableDraft = false,
                stage = PublishStage.Editing,
            )
        }
        // 重新校验草稿中的图片 URI 是否仍可读（防止相册照片已被删除或 Photo Picker 会话权限失效）；
        // 仅按 id 就地合并仍留存的条目，避免覆盖用户在校验期间的删除、排序或新选操作。
        if (saved.media.isNotEmpty()) {
            val count = saved.media.size
            _uiState.update { it.copy(inspectingMediaCount = it.inspectingMediaCount + count) }
            lateinit var job: Job
            job = viewModelScope.launch {
                try {
                    val recheckedById = saved.media.associate { old ->
                        val fresh = try {
                            repository.inspectMedia(old.uriString)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                            old.copy(error = PublishMediaError.UNREADABLE)
                        }
                        old.id to fresh.copy(id = old.id)
                    }
                    _uiState.update { state ->
                        if (draftEpoch != epoch || state.isInputLocked) return@update state
                        val merged = state.draft.media.map { currentItem ->
                            recheckedById[currentItem.id] ?: currentItem
                        }
                        state.copy(draft = state.draft.copy(media = merged))
                    }
                } finally {
                    inspectJobs.remove(job)
                    _uiState.update { state ->
                        state.copy(inspectingMediaCount = (state.inspectingMediaCount - count).coerceAtLeast(0))
                    }
                }
            }
            inspectJobs += job
        }
        _effects.tryEmit(PublishEffect.ShowMessage(PublishMessageReason.DRAFT_RESTORED))
    }

    fun dismissSavedDraftBanner() {
        repository.clearDraft()
        _uiState.update { it.copy(hasRestorableDraft = false) }
    }

    fun saveDraftAndClose() {
        if (_uiState.value.stage.isInFlight) return
        repository.saveDraft(_uiState.value.draft)
        _effects.tryEmit(PublishEffect.ShowMessage(PublishMessageReason.DRAFT_SAVED))
        _effects.tryEmit(PublishEffect.CloseScreen)
    }

    fun discardDraftAndClose() {
        if (_uiState.value.stage.isInFlight) return
        repository.clearDraft()
        _effects.tryEmit(PublishEffect.CloseScreen)
    }

    fun clearFormDraft() {
        if (_uiState.value.isInputLocked) return
        cancelActiveInspectionsAndAdvanceEpoch()
        repository.clearDraft()
        lastRemovedMedia = null
        _uiState.update { state ->
            state.copy(
                draft = PublishDraftData(
                    guidelinesAcknowledged = repository.isGuidelinesAcknowledged(),
                ),
                selectedPreviewIndex = 0,
                inspectingMediaCount = 0,
                tagQuery = "",
                tagSuggestions = emptyList(),
                isLoadingSuggestions = false,
                hasRestorableDraft = false,
                stage = PublishStage.Editing,
            )
        }
        tagQueryFlow.value = ""
        _effects.tryEmit(PublishEffect.ShowMessage(PublishMessageReason.DRAFT_CLEARED))
    }

    fun submitPublish() {
        val current = _uiState.value
        if (current.stage.isInFlight || current.stage is PublishStage.Succeeded) return
        if (current.inspectingMediaCount > 0) return
        val issues = current.issues
        if (issues.isNotEmpty()) {
            _effects.tryEmit(PublishEffect.ScrollToIssue(issues.first()))
            return
        }
        val draftSnapshot = current.draft
        publishJob?.cancel()
        publishJob = viewModelScope.launch {
            repository.publishIllust(draftSnapshot) { nextStage ->
                _uiState.update { it.copy(stage = nextStage) }
            }
        }
    }

    fun retryPublish() {
        submitPublish()
    }

    fun dismissFailure() {
        if (_uiState.value.stage is PublishStage.Failed) {
            _uiState.update { it.copy(stage = PublishStage.Editing) }
        }
    }

    fun openPublishedWork() {
        val stage = _uiState.value.stage as? PublishStage.Succeeded ?: return
        _effects.tryEmit(PublishEffect.OpenPublishedIllust(stage.illustId, stage.illust))
    }

    fun resetForAnotherPublish() {
        cancelActiveInspectionsAndAdvanceEpoch()
        lastRemovedMedia = null
        _uiState.update { state ->
            state.copy(
                draft = PublishDraftData(
                    guidelinesAcknowledged = repository.isGuidelinesAcknowledged(),
                ),
                selectedPreviewIndex = 0,
                inspectingMediaCount = 0,
                tagQuery = "",
                tagSuggestions = emptyList(),
                isLoadingSuggestions = false,
                advancedExpanded = false,
                hasRestorableDraft = false,
                stage = PublishStage.Editing,
            )
        }
        tagQueryFlow.value = ""
    }
}
