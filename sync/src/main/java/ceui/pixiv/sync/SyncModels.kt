package ceui.pixiv.sync

public object SyncCollections {
    public const val MUTES: String = "mutes"
    public const val SYNONYMS: String = "synonyms"
    public const val PINNED: String = "pinned"
    public const val WATCH_LATER: String = "watch_later"
    public const val READING_PROGRESS: String = "reading_progress"
    public const val READING_MARKS: String = "reading_marks"
    public const val PREFERENCES: String = "preferences"

    public val ALL: List<String> = listOf(
        MUTES,
        SYNONYMS,
        PINNED,
        WATCH_LATER,
        READING_PROGRESS,
        READING_MARKS,
        PREFERENCES,
    )
}

public data class SyncRecord(
    val collection: String,
    val entityKey: String,
    val deleted: Boolean,
    val rev: Long = 0L,
    val seq: Long = 0L,
    val updatedAt: Long = 0L,
    val payloadJson: String? = null,
)

public data class SyncAccountState(
    val uid: Long,
    val generation: String = "",
    val cursorSeq: Long = 0L,
    val lastSyncAt: Long = 0L,
    val lastServerHeadSeq: Long = 0L,
    val bootstrapped: Boolean = false,
)

public data class SyncCollectionState(
    val uid: Long,
    val collection: String,
    val generation: String = "",
    val cursorSeq: Long = 0L,
    val bootstrapped: Boolean = false,
)

public data class SyncRecordState(
    val uid: Long,
    val collection: String,
    val entityKey: String,
    val rev: Long,
    val deleted: Boolean,
    val localHash: String,
    val updatedAt: Long,
)

public data class SyncOutboxItem(
    val uid: Long,
    val collection: String,
    val entityKey: String,
    val opId: String,
    val deleted: Boolean,
    val clientUpdatedAt: Long,
    val baseRev: Long,
    val payloadJson: String?,
    val enqueuedAt: Long,
    val attempts: Int = 0,
    val nextRetryAt: Long = 0L,
)

public data class SyncMeta(
    val enabled: Boolean,
    val generation: String,
    val tombstoneRetentionDays: Int = 90,
    val maxBatchSize: Int = 50,
    val serverTime: Long = 0L,
    val collections: Map<String, Long> = emptyMap(),
) {
    public fun maxHeadSeq(selectedCollections: Set<String>): Long =
        selectedCollections.maxOfOrNull { collections[it] ?: 0L } ?: 0L
}

public data class SyncChangesPage(
    val generation: String,
    val fromSeq: Long,
    val throughSeq: Long,
    val hasMore: Boolean,
    val resetRequired: Boolean,
    val serverTime: Long = 0L,
    val items: List<SyncRecord> = emptyList(),
)

public data class SyncMutationInput(
    val opId: String,
    val collection: String,
    val entityKey: String,
    val deleted: Boolean,
    val clientUpdatedAt: Long,
    val baseRev: Long,
    val payloadJson: String?,
)

public enum class SyncMutationStatus {
    APPLIED,
    MERGED,
    STALE_IGNORED,
    INVALID,
}

public data class SyncMutationResult(
    val opId: String,
    val collection: String,
    val entityKey: String,
    val status: SyncMutationStatus,
    val rev: Long = 0L,
    val seq: Long = 0L,
    val authoritativeItem: SyncRecord? = null,
)

public data class SyncMutationBatchResponse(
    val generation: String,
    val throughSeq: Long,
    val serverTime: Long = 0L,
    val results: List<SyncMutationResult> = emptyList(),
)

public class SyncHttpException(
    public val statusCode: Int,
    public val retryAfterSeconds: Long? = null,
    message: String = "Sync HTTP $statusCode",
) : Exception(message)

public data class SyncPolicy(
    val debounceMs: Long = 2_500L,
    val defaultMaxBatchSize: Int = 50,
    val pageLimit: Int = 200,
    val baseRetryMs: Long = 5_000L,
    val maxRetryMs: Long = 300_000L,
    val maxPagesPerCycle: Int = 200,
) {
    public fun retryDelayMs(attempts: Int, retryAfterSeconds: Long? = null): Long {
        if (retryAfterSeconds != null && retryAfterSeconds > 0L) {
            return (retryAfterSeconds * 1_000L).coerceAtMost(maxRetryMs)
        }
        val shift = attempts.coerceIn(0, 10)
        val raw = baseRetryMs * (1L shl shift)
        return raw.coerceIn(baseRetryMs, maxRetryMs)
    }
}

public enum class SyncPhase {
    CHECKING_META,
    PULLING,
    PUSHING,
}

public sealed interface SyncState {
    public val pendingCount: Int

    public data class Idle(
        val uid: Long,
        val lastSyncAt: Long,
        override val pendingCount: Int,
    ) : SyncState

    public data class Disabled(
        val uid: Long,
        val reason: String,
        override val pendingCount: Int,
    ) : SyncState

    public data class Syncing(
        val uid: Long,
        val phase: SyncPhase,
        override val pendingCount: Int,
    ) : SyncState

    public data class Synced(
        val uid: Long,
        val lastSyncAt: Long,
        override val pendingCount: Int,
    ) : SyncState

    public data class AccountMismatch(
        val ownerUid: Long,
        val currentUid: Long,
        override val pendingCount: Int,
    ) : SyncState

    public data class Error(
        val uid: Long,
        val message: String,
        val retryAtMs: Long?,
        override val pendingCount: Int,
    ) : SyncState
}
