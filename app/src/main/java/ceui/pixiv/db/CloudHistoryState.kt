package ceui.pixiv.db

import androidx.room.ColumnInfo
import androidx.room.Dao
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Transaction

data class HistoryCloudSummary(
    val targetType: String,
    val targetId: Long,
    val viewedAt: Long,
    val title: String? = null,
    val name: String? = null,
    val thumbUrl: String? = null,
    val rowVersion: Long,
) {
    val key get() = HistoryTarget(targetType, targetId)
    val cursor get() = HistoryCursor(viewedAt, targetType, targetId)
}

data class HistoryCloudDetail(
    val targetType: String,
    val targetId: Long,
    val viewedAt: Long,
    val rowVersion: Long,
    val payload: String,
    val metadataRevision: String? = null,
    val metadataViewerState: String? = null,
)

data class HistoryCloudChange(
    val seq: Long,
    val op: String,
    val targetType: String? = null,
    val targetId: Long? = null,
    val enabled: Boolean? = null,
)

@Entity(
    tableName = "browse_history_cloud_member",
    primaryKeys = ["viewer_uid", "target_type", "target_id"],
    indices = [
        Index(
            value = ["viewer_uid", "viewed_at", "target_type", "target_id"],
            orders = [Index.Order.ASC, Index.Order.DESC, Index.Order.ASC, Index.Order.DESC],
        )
    ],
)
data class HistoryCloudMember(
    @ColumnInfo(name = "viewer_uid") val viewerUid: Long,
    @ColumnInfo(name = "target_type") val targetType: String,
    @ColumnInfo(name = "target_id") val targetId: Long,
    @ColumnInfo(name = "viewed_at") val viewedAt: Long,
    val title: String?,
    val name: String?,
    @ColumnInfo(name = "thumb_url") val thumbUrl: String?,
    val payload: String?,
    @ColumnInfo(name = "row_version") val rowVersion: Long,
    @ColumnInfo(name = "observed_through") val observedThrough: Long,
    @ColumnInfo(name = "metadata_revision") val metadataRevision: String? = null,
    @ColumnInfo(name = "metadata_viewer_state") val metadataViewerState: String? = null,
)

@Entity(tableName = "browse_history_cloud_coverage", primaryKeys = ["viewer_uid", "scope_types"])
data class HistoryCloudCoverage(
    @ColumnInfo(name = "viewer_uid") val viewerUid: Long,
    @ColumnInfo(name = "scope_types") val scopeTypes: String,
    @ColumnInfo(name = "next_cursor") val nextCursor: String?,
    @ColumnInfo(name = "end_of_cloud") val endOfCloud: Boolean,
    @ColumnInfo(name = "boundary_time") val boundaryTime: Long?,
    @ColumnInfo(name = "boundary_type") val boundaryType: String?,
    @ColumnInfo(name = "boundary_id") val boundaryId: Long?,
    @ColumnInfo(name = "observed_through") val observedThrough: Long,
    @ColumnInfo(name = "checked_at") val checkedAt: Long,
    val dirty: Boolean,
) {
    val boundary: HistoryCursor?
        get() = if (boundaryTime != null && boundaryType != null && boundaryId != null) {
            HistoryCursor(boundaryTime, boundaryType, boundaryId)
        } else {
            null
        }
}

@Entity(tableName = "browse_history_cloud_sync")
data class HistoryCloudSyncState(
    @PrimaryKey @ColumnInfo(name = "viewer_uid") val viewerUid: Long,
    val generation: String,
    @ColumnInfo(name = "changes_cursor") val changesCursor: String,
    val through: Long,
    @ColumnInfo(name = "mutation_base") val mutationBase: String,
    @ColumnInfo(name = "mutation_through") val mutationThrough: Long,
    @ColumnInfo(name = "cloud_enabled") val cloudEnabled: Boolean?,
)

@Entity(tableName = "browse_history_cloud_delete", primaryKeys = ["viewer_uid", "target_type", "target_id"])
data class HistoryCloudDeleteMark(
    @ColumnInfo(name = "viewer_uid") val viewerUid: Long,
    @ColumnInfo(name = "target_type") val targetType: String,
    @ColumnInfo(name = "target_id") val targetId: Long,
    val seq: Long,
)

@Entity(tableName = "browse_history_cloud_ack", primaryKeys = ["viewer_uid", "target_type", "target_id"])
data class HistoryCloudVisitAck(
    @ColumnInfo(name = "viewer_uid") val viewerUid: Long,
    @ColumnInfo(name = "target_type") val targetType: String,
    @ColumnInfo(name = "target_id") val targetId: Long,
    @ColumnInfo(name = "viewed_at") val viewedAt: Long,
    val seq: Long,
)

@Entity(
    tableName = "browse_history_cloud_attempt",
    foreignKeys = [
        ForeignKey(
            entity = HistoryOperation::class,
            parentColumns = ["order_id"],
            childColumns = ["order_id"],
            onDelete = ForeignKey.CASCADE,
        )
    ],
)
data class HistoryCloudAttempt(
    @PrimaryKey @ColumnInfo(name = "order_id") val orderId: Long,
    val generation: String,
    val base: String,
    @ColumnInfo(name = "bound_through") val boundThrough: Long,
    val attempted: Boolean,
    @ColumnInfo(name = "payload_mode") val payloadMode: String? = null,
)

@Entity(
    tableName = "browse_history_work_meta_queue",
    primaryKeys = ["viewer_uid", "target_type", "target_id"],
    indices = [Index(value = ["viewer_uid", "order_id"])],
)
data class HistoryWorkMetaTask(
    @ColumnInfo(name = "viewer_uid") val viewerUid: Long,
    @ColumnInfo(name = "target_type") val targetType: String,
    @ColumnInfo(name = "target_id") val targetId: Long,
    @ColumnInfo(name = "operation_id") val operationId: String,
    @ColumnInfo(name = "order_id") val orderId: Long,
    @ColumnInfo(name = "created_at") val createdAt: Long,
    @ColumnInfo(name = "viewed_at") val viewedAt: Long,
    val payload: String,
    @ColumnInfo(name = "needs_submit") val needsSubmit: Boolean = false,
    @ColumnInfo(name = "metadata_revision") val metadataRevision: String? = null,
)

sealed interface HistoryOperationPreparation {
    data class Ready(
        val operation: HistoryOperation,
        val base: String,
        val generation: String,
        val payloadMode: String? = null,
    ) : HistoryOperationPreparation

    data class Expired(val operation: HistoryOperation) : HistoryOperationPreparation

    data object Quarantined : HistoryOperationPreparation
}

internal sealed interface HistoryQueueHead {
    data class Ready(val prepared: HistoryOperationPreparation.Ready) : HistoryQueueHead

    data class NeedsPrecheck(val operation: HistoryOperation) : HistoryQueueHead

    data class Expired(val operation: HistoryOperation) : HistoryQueueHead

    data object Quarantined : HistoryQueueHead
}

internal const val CLOUD_KEY_VISIBLE = """
    NOT EXISTS (
        SELECT 1 FROM browse_history_operation q
        WHERE q.viewer_uid = c.viewer_uid
          AND q.op IN ('clear_all', 'clear_cloud', 'clear_type', 'delete_one') AND (
            q.op IN ('clear_all', 'clear_cloud')
            OR (q.target_type = c.target_type AND (
                q.op = 'clear_type' OR (q.op = 'delete_one' AND q.target_id = c.target_id)
            ))
        )
    )
"""

data class HistoryCloudKey(
    @ColumnInfo(name = "target_type") val type: String,
    @ColumnInfo(name = "target_id") val id: Long,
) {
    val key get() = HistoryTarget(type, id)
}

@Dao
abstract class HistoryCloudDao {
    @Query("SELECT * FROM browse_history_cloud_sync WHERE viewer_uid = :uid")
    abstract fun syncState(uid: Long): HistoryCloudSyncState?

    @Query("SELECT * FROM browse_history_cloud_coverage WHERE viewer_uid = :uid AND scope_types = :scope")
    abstract fun coverage(uid: Long, scope: String): HistoryCloudCoverage?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    protected abstract fun putSyncState(state: HistoryCloudSyncState)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    protected abstract fun putCoverage(coverage: HistoryCloudCoverage)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    protected abstract fun putMember(member: HistoryCloudMember)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    protected abstract fun putDeleteMark(mark: HistoryCloudDeleteMark)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    protected abstract fun putAck(ack: HistoryCloudVisitAck)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    protected abstract fun putAttempt(attempt: HistoryCloudAttempt)

    @Query("SELECT * FROM browse_history_cloud_attempt WHERE order_id = :orderId")
    protected abstract fun attempt(orderId: Long): HistoryCloudAttempt?

    @Query(
        """
        SELECT * FROM browse_history_operation
        WHERE viewer_uid = :uid AND (:allowVisits OR op IN ('sync_pref', 'clear_cloud'))
        ORDER BY order_id LIMIT 1
    """
    )
    protected abstract fun nextOperation(uid: Long, allowVisits: Boolean): HistoryOperation?

    @Query(
        """
        SELECT order_id FROM browse_history_operation
        WHERE viewer_uid = :uid AND order_id > :previousId AND op = 'upsert'
          AND (:type = '*' OR target_type = :type) AND (:id = 0 OR target_id = :id)
    """
    )
    protected abstract fun laterVisits(uid: Long, previousId: Long, type: String, id: Long): List<Long>

    @Query(
        """
        SELECT EXISTS (SELECT 1 FROM browse_history WHERE viewer_uid = :uid
          AND target_type = :type AND target_id = :id AND viewed_at = :viewedAt)
    """
    )
    protected abstract fun hasExactLocalVisit(uid: Long, type: String, id: Long, viewedAt: Long): Boolean

    @Query("SELECT * FROM browse_history_operation WHERE viewer_uid = :uid AND order_id = :orderId AND operation_id = :operationId")
    protected abstract fun matchingOperation(uid: Long, operationId: String, orderId: Long): HistoryOperation?

    @Query("DELETE FROM browse_history_operation WHERE viewer_uid = :uid AND order_id = :orderId AND operation_id = :operationId")
    abstract fun discardOperation(uid: Long, operationId: String, orderId: Long): Int

    @Query("UPDATE browse_history_operation SET payload = :payload, metadata_revision = CASE WHEN :clearMetadata THEN NULL ELSE metadata_revision END WHERE order_id = :orderId")
    protected abstract fun updateUnsentPayload(orderId: Long, payload: String?, clearMetadata: Boolean = false)

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    protected abstract fun insertDeadLetter(deadLetter: HistoryDeadLetter)

    @Transaction
    open fun quarantineOperation(uid: Long, operationId: String, orderId: Long, stage: String, error: String) {
        val operation = matchingOperation(uid, operationId, orderId) ?: return
        insertDeadLetter(operation.toDeadLetter(stage, error))
        discardOperation(uid, operationId, orderId)
    }

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    protected abstract fun putWorkMeta(task: HistoryWorkMetaTask)

    @Query("SELECT * FROM browse_history_work_meta_queue WHERE viewer_uid = :uid ORDER BY order_id LIMIT 1")
    abstract fun nextWorkMeta(uid: Long): HistoryWorkMetaTask?

    @Query("UPDATE browse_history_work_meta_queue SET needs_submit = 1 WHERE viewer_uid = :uid AND order_id = :orderId")
    abstract fun markWorkMetaNeeded(uid: Long, orderId: Long): Int

    @Query("DELETE FROM browse_history_work_meta_queue WHERE viewer_uid = :uid AND order_id = :orderId")
    abstract fun discardWorkMeta(uid: Long, orderId: Long): Int

    @Query("DELETE FROM browse_history_work_meta_queue WHERE viewer_uid = :uid AND created_at < :notBefore")
    abstract fun expireWorkMeta(uid: Long, notBefore: Long)

    @Query("DELETE FROM browse_history_work_meta_queue WHERE viewer_uid = :uid")
    abstract fun clearWorkMeta(uid: Long)

    @Query("DELETE FROM browse_history_work_meta_queue WHERE viewer_uid = :uid AND target_type = :type AND target_id = :id")
    abstract fun eraseWorkMetaKey(uid: Long, type: String, id: Long)

    @Transaction
    open fun quarantineWorkMeta(task: HistoryWorkMetaTask, stage: String, error: String) {
        if (discardWorkMeta(task.viewerUid, task.orderId) == 0) return
        insertDeadLetter(
            HistoryDeadLetter(
                task.viewerUid, task.operationId, "upsert", task.targetType, task.targetId,
                task.viewedAt, stage, error, System.currentTimeMillis(),
            ),
        )
    }

    @Query("DELETE FROM browse_history_cloud_member WHERE viewer_uid = :uid AND target_type = :type AND target_id = :id")
    abstract fun eraseCloudKey(uid: Long, type: String, id: Long)

    @Query("DELETE FROM browse_history_cloud_member WHERE viewer_uid = :uid")
    abstract fun eraseCloudAccount(uid: Long)

    @Query("DELETE FROM browse_history_cloud_coverage WHERE viewer_uid = :uid")
    abstract fun invalidateCoverage(uid: Long)

    @Query("DELETE FROM browse_history_cloud_delete WHERE viewer_uid = :uid")
    protected abstract fun eraseDeleteMarks(uid: Long)

    @Query("DELETE FROM browse_history_cloud_ack WHERE viewer_uid = :uid")
    protected abstract fun eraseAcks(uid: Long)

    @Query(
        """
        UPDATE browse_history_cloud_coverage SET dirty = 1
        WHERE viewer_uid = :uid AND observed_through < :seq
            AND (:type = '*' OR instr(',' || scope_types || ',', ',' || :type || ',') > 0)
    """
    )
    protected abstract fun dirtyCoverage(uid: Long, type: String, seq: Long)

    @Query(
        """
        SELECT * FROM browse_history_cloud_member
        WHERE viewer_uid = :uid AND target_type = :type AND target_id = :id
    """
    )
    protected abstract fun member(uid: Long, type: String, id: Long): HistoryCloudMember?

    @Query(
        """
        SELECT MAX(seq) FROM browse_history_cloud_delete WHERE viewer_uid = :uid
        AND ((target_type = '*' AND target_id = 0)
             OR (target_type = :type AND target_id IN (0, :id)))
    """
    )
    protected abstract fun newestDelete(uid: Long, type: String, id: Long): Long?

    /** A null row version ignores delete marks from a different generation and still checks pending deletes. */
    @Query(
        """
        SELECT NOT EXISTS (
            SELECT 1 FROM browse_history_cloud_delete WHERE viewer_uid = :uid AND seq >= :rowVersion
              AND ((target_type = '*' AND target_id = 0) OR (target_type = :type AND target_id IN (0, :id)))
        ) AND NOT EXISTS (
            SELECT 1 FROM browse_history_operation
            WHERE viewer_uid = :uid AND op IN ('clear_all', 'clear_cloud', 'clear_type', 'delete_one') AND (
                op IN ('clear_all', 'clear_cloud') OR (target_type = :type AND
                    (op = 'clear_type' OR (op = 'delete_one' AND target_id = :id)))
            )
        )
    """
    )
    abstract fun isCloudVisible(uid: Long, type: String, id: Long, rowVersion: Long?): Boolean

    @Query("SELECT EXISTS (SELECT 1 FROM browse_history_operation WHERE viewer_uid = :uid AND op = 'clear_cloud')")
    protected abstract fun hasPendingCloudClear(uid: Long): Boolean

    @Query(
        """
        DELETE FROM browse_history_cloud_member WHERE viewer_uid = :uid AND row_version <= :seq
        AND (:type = '*' OR target_type = :type) AND (:id = 0 OR target_id = :id)
    """
    )
    protected abstract fun eraseDeletedMembers(uid: Long, type: String, id: Long, seq: Long)

    @Query(
        """
        DELETE FROM browse_history WHERE viewer_uid = :uid
        AND (:type = '*' OR target_type = :type) AND (:id = 0 OR target_id = :id)
        AND EXISTS (
            SELECT 1 FROM browse_history_cloud_ack a
            WHERE a.viewer_uid = browse_history.viewer_uid AND a.target_type = browse_history.target_type
              AND a.target_id = browse_history.target_id AND a.viewed_at = browse_history.viewed_at AND a.seq <= :seq
        )
    """
    )
    protected abstract fun eraseConfirmedLocal(uid: Long, type: String, id: Long, seq: Long)

    @Query(
        """
        DELETE FROM browse_history_cloud_ack WHERE viewer_uid = :uid AND seq <= :seq
        AND (:type = '*' OR target_type = :type) AND (:id = 0 OR target_id = :id)
    """
    )
    protected abstract fun eraseDeletedAcks(uid: Long, type: String, id: Long, seq: Long)

    @Query(
        """
        SELECT target_type, target_id FROM browse_history_cloud_member
        WHERE viewer_uid = :uid AND target_type IN (:types) AND observed_through <= :observedThrough
        AND (:beforeTime IS NULL OR viewed_at < :beforeTime OR (viewed_at = :beforeTime AND (
            target_type > :beforeType OR (target_type = :beforeType AND target_id < :beforeId)
        )))
        AND (:endTime IS NULL OR viewed_at > :endTime OR (viewed_at = :endTime AND (
            target_type < :endType OR (target_type = :endType AND target_id >= :endId)
        )))
    """
    )
    protected abstract fun intervalKeys(
        uid: Long,
        types: List<String>,
        observedThrough: Long,
        beforeTime: Long?,
        beforeType: String?,
        beforeId: Long?,
        endTime: Long?,
        endType: String?,
        endId: Long?,
    ): List<HistoryCloudKey>

    @Query(
        """
        SELECT c.target_type, c.target_id FROM browse_history_cloud_member c
        WHERE c.viewer_uid = :uid AND c.target_type IN (:types) AND c.target_id IN (:ids)
          AND c.metadata_revision IS NULL AND (c.payload IS NULL OR trim(c.payload) IN ('', 'null', '{}'))
          AND NOT EXISTS (
              SELECT 1 FROM browse_history p
              WHERE p.viewer_uid = c.viewer_uid AND p.target_type = c.target_type AND p.target_id = c.target_id
                AND (p.metadata_revision IS NOT NULL OR trim(p.payload) NOT IN ('', 'null', '{}'))
          )
          AND """ + CLOUD_KEY_VISIBLE
    )
    protected abstract fun missingSnapshotCandidates(uid: Long, types: List<String>, ids: List<Long>): List<HistoryCloudKey>

    fun missingSnapshots(uid: Long, keys: List<HistoryTarget>): List<HistoryTarget> {
        if (keys.isEmpty()) return emptyList()
        val unique = keys.distinct()
        val missing = missingSnapshotCandidates(uid, unique.map { it.type }.distinct(), unique.map { it.id }.distinct())
            .mapTo(hashSetOf()) { it.key }
        return unique.filter { it in missing }
    }

    @Transaction
    open fun seedMutationBaseline(uid: Long, generation: String, base: String, through: Long) {
        require(uid > 0 && generation.isNotEmpty() && base.isNotEmpty() && through >= 0)
        val current = syncState(uid)
        if (current?.generation == generation) {
            if (through >= current.mutationThrough) putSyncState(current.copy(mutationBase = base, mutationThrough = through))
            return
        }
        // Queue initialization never imports cloud records or advances the change reader.
        putSyncState(HistoryCloudSyncState(uid, generation, "", 0, base, through, null))
    }

    @Transaction
    open fun applyChanges(
        uid: Long,
        generation: String,
        expectedCursor: String?,
        nextCursor: String,
        through: Long,
        mutationBase: String,
        reset: Boolean,
        changes: List<HistoryCloudChange>,
    ): Boolean {
        val previous = syncState(uid)
        val previousCursor = previous?.changesCursor?.takeIf { it.isNotEmpty() }
        if (uid <= 0 || through < 0 || previousCursor != expectedCursor?.takeIf { it.isNotEmpty() }) return false
        val sameGeneration = previous?.generation == generation
        val sameChangeGeneration = sameGeneration && previousCursor != null
        if (!reset && !sameChangeGeneration) return false
        if (sameChangeGeneration && previous != null && through < previous.through) return false
        if (reset) {
            eraseCloudAccount(uid)
            invalidateCoverage(uid)
            if (!sameChangeGeneration) {
                eraseDeleteMarks(uid)
                eraseAcks(uid)
            }
        } else if (previous != null) {
            // The log is contiguous for this account, including preference and delete events.
            var next = previous.through
            for (change in changes) {
                if (next == Long.MAX_VALUE || change.seq != ++next || next > through) return false
                if (!validChange(change)) return false
            }
            if (next != through) return false
        }
        val acceptedChanges = if (reset) emptyList() else changes
        for (change in acceptedChanges) {
            when (change.op) {
                "upsert" -> dirtyCoverage(uid, requireNotNull(change.targetType), change.seq)
                "delete_one", "clear_type", "clear_all" -> applyDelete(uid, change)
            }
        }
        val retainBase = sameGeneration && previous != null && previous.mutationThrough > through
        val preference = acceptedChanges.lastOrNull { it.op == "sync_pref" }?.enabled
            ?: previous?.takeIf { sameGeneration }?.cloudEnabled
        putSyncState(
            HistoryCloudSyncState(
                uid,
                generation,
                nextCursor,
                through,
                if (retainBase) requireNotNull(previous).mutationBase else mutationBase,
                if (retainBase) requireNotNull(previous).mutationThrough else through,
                preference,
            ),
        )
        return true
    }

    @Transaction
    open fun applyWindow(
        uid: Long,
        generation: String,
        scope: String,
        types: List<String>,
        beforeCursor: String?,
        before: HistoryCursor?,
        nextCursor: String?,
        observedThrough: Long,
        complete: Boolean,
        items: List<HistoryCloudSummary>,
        checkedAt: Long,
    ): Boolean {
        if (!complete || !canRead(uid, generation, observedThrough)) return false
        if (types.isEmpty() || scope != types.distinct().sorted().joinToString(",")) return false
        val current = coverage(uid, scope)
        if (current != null && (current.observedThrough > observedThrough || current.checkedAt > checkedAt)) return false
        if (beforeCursor != null && (
                before == null || current == null ||
                    current.nextCursor != beforeCursor || current.boundary != before || current.dirty
                )
        ) {
            return false
        }
        if (beforeCursor == null && before != null) return false
        if (items.size > 30 || items.any { it.targetType !in types || it.targetId <= 0 || it.viewedAt <= 0 || it.rowVersion !in 0..observedThrough }) return false
        var prior = before
        for (item in items) {
            if (prior != null && compareTimeline(prior, item.cursor) >= 0) return false
            prior = item.cursor
        }
        val returnedKeys = items.mapTo(hashSetOf()) { it.key }
        if (returnedKeys.size != items.size || (nextCursor != null && items.isEmpty())) return false

        val last = items.lastOrNull()?.cursor ?: before
        val intervalEnd = last.takeIf { nextCursor != null }
        for (existing in intervalKeys(
            uid, types, observedThrough, before?.time, before?.type, before?.id,
            intervalEnd?.time, intervalEnd?.type, intervalEnd?.id
        )) {
            if (existing.key !in returnedKeys) eraseCloudKey(uid, existing.type, existing.id)
        }
        for (item in items) {
            if (!isCloudVisible(uid, item.targetType, item.targetId, item.rowVersion)) continue
            val old = member(uid, item.targetType, item.targetId)
            if (old != null && old.observedThrough > observedThrough) continue
            val previousDetail = old?.takeIf { it.rowVersion == item.rowVersion && it.viewedAt == item.viewedAt }
            putMember(
                HistoryCloudMember(
                    uid, item.targetType, item.targetId, item.viewedAt, item.title, item.name, item.thumbUrl,
                    previousDetail?.payload, item.rowVersion, observedThrough,
                    previousDetail?.metadataRevision, previousDetail?.metadataViewerState,
                ),
            )
        }
        putCoverage(
            HistoryCloudCoverage(
                uid, scope, nextCursor, nextCursor == null, last?.time, last?.type, last?.id,
                observedThrough, checkedAt, dirty = false
            ),
        )
        return true
    }

    @Transaction
    open fun applyDetails(uid: Long, generation: String, observedThrough: Long, items: List<HistoryCloudDetail>): Int {
        if (!canRead(uid, generation, observedThrough)) return 0
        var updated = 0
        for (detail in items) {
            if (detail.metadataRevision == null && !isUsablePayload(detail.payload)) continue
            if (!isCloudVisible(uid, detail.targetType, detail.targetId, detail.rowVersion)) continue
            val existing = member(uid, detail.targetType, detail.targetId) ?: continue
            if (existing.observedThrough > observedThrough || existing.viewedAt != detail.viewedAt ||
                existing.rowVersion != detail.rowVersion ||
                (
                    existing.payload == detail.payload && existing.metadataRevision == detail.metadataRevision &&
                        existing.metadataViewerState == detail.metadataViewerState
                    )
            ) {
                continue
            }
            putMember(
                existing.copy(
                    payload = detail.payload,
                    metadataRevision = detail.metadataRevision,
                    metadataViewerState = detail.metadataViewerState
                )
            )
            updated++
        }
        return updated
    }

    @Transaction
    internal open fun inspectNextOperation(
        uid: Long,
        notBefore: Long,
        allowVisits: Boolean = true,
    ): HistoryQueueHead? {
        val operation = nextOperation(uid, allowVisits) ?: return null
        val baseline = attempt(operation.orderId)
        if (operation.createdAt < notBefore || (operation.op == "upsert" && baseline == null)) {
            return HistoryQueueHead.Expired(operation)
        }
        val state = syncState(uid) ?: return null
        if (baseline != null && baseline.generation != state.generation) return HistoryQueueHead.Expired(operation)
        // Also clean rows queued before this upgrade. A possibly committed request must replay unchanged.
        val readyOperation = if (operation.payload != null && baseline?.attempted != true) {
            when (val upload = cleanHistoryUploadPayload(operation.payload)) {
                is HistoryUploadPayload.Rejected -> {
                    quarantineOperation(uid, operation.operationId, operation.orderId, "prepare", upload.error)
                    return HistoryQueueHead.Quarantined
                }
                is HistoryUploadPayload.Cleaned -> {
                    if (upload.json != operation.payload) updateUnsentPayload(operation.orderId, upload.json)
                    operation.copy(payload = upload.json)
                }
            }
        } else {
            operation
        }
        if (baseline != null && !baseline.attempted &&
            readyOperation.op == "upsert" && readyOperation.payload != null &&
            readyOperation.targetType != null && readyOperation.targetId != null
        ) {
            return HistoryQueueHead.NeedsPrecheck(readyOperation)
        }
        // A visit's first attempt uses the sequence known when it was queued.
        // Persist the exact cursor so a lost receipt can be recovered with the same request.
        val ready = baseline ?: HistoryCloudAttempt(
            readyOperation.orderId,
            state.generation,
            state.mutationBase,
            state.mutationThrough,
            attempted = true,
        )
        if (baseline == null || !baseline.attempted) putAttempt(ready.copy(attempted = true))
        return HistoryQueueHead.Ready(
            HistoryOperationPreparation.Ready(readyOperation, ready.base, ready.generation, ready.payloadMode),
        )
    }

    @Transaction
    internal open fun commitPrecheckedOperation(
        uid: Long,
        operationId: String,
        orderId: Long,
        viewerStatePayload: String?,
        useViewerState: Boolean,
    ): HistoryOperationPreparation.Ready? {
        val operation = matchingOperation(uid, operationId, orderId) ?: return null
        val baseline = attempt(orderId) ?: return null
        val state = syncState(uid) ?: return null
        if (baseline.generation != state.generation) return null
        if (baseline.attempted) {
            return HistoryOperationPreparation.Ready(operation, baseline.base, baseline.generation, baseline.payloadMode)
        }
        val finalOperation = if (useViewerState) {
            if (viewerStatePayload != operation.payload || operation.metadataRevision != null) {
                updateUnsentPayload(orderId, viewerStatePayload, clearMetadata = true)
            }
            operation.copy(payload = viewerStatePayload, metadataRevision = null)
        } else {
            operation
        }
        val mode = if (useViewerState) "viewer_state" else null
        putAttempt(baseline.copy(attempted = true, payloadMode = mode))
        return HistoryOperationPreparation.Ready(finalOperation, baseline.base, baseline.generation, mode)
    }

    @Transaction
    open fun prepareNextOperation(
        uid: Long,
        notBefore: Long,
        allowVisits: Boolean = true,
    ): HistoryOperationPreparation? = when (val head = inspectNextOperation(uid, notBefore, allowVisits)) {
        null -> null
        is HistoryQueueHead.Ready -> head.prepared
        is HistoryQueueHead.Expired -> HistoryOperationPreparation.Expired(head.operation)
        HistoryQueueHead.Quarantined -> HistoryOperationPreparation.Quarantined
        is HistoryQueueHead.NeedsPrecheck -> commitPrecheckedOperation(
            uid,
            head.operation.operationId,
            head.operation.orderId,
            viewerStatePayload = null,
            useViewerState = false,
        )
    }

    @Transaction
    open fun finishOperation(
        uid: Long,
        operationId: String,
        orderId: Long,
        generation: String,
        through: Long?,
        base: String?,
        accepted: Boolean,
        workMetaPayload: String? = null,
        workMetaNeedsSubmit: Boolean = false,
        workMetaRevision: String? = null,
    ): Boolean {
        val operation = matchingOperation(uid, operationId, orderId) ?: return false
        if (attempt(orderId)?.takeIf { it.attempted }?.generation != generation) return false
        val state = syncState(uid)?.takeIf { it.generation == generation } ?: return false
        if (accepted && (through == null || base == null)) return false
        if (through != null && base != null && through >= state.mutationThrough) {
            putSyncState(state.copy(mutationBase = base, mutationThrough = through))
        }
        if (accepted && through != null) {
            when (operation.op) {
                "upsert" -> {
                    val type = requireNotNull(operation.targetType)
                    val id = requireNotNull(operation.targetId)
                    val viewedAt = requireNotNull(operation.viewedAt)
                    val hasLocalVisit = hasExactLocalVisit(uid, type, id, viewedAt)
                    if (hasLocalVisit) putAck(HistoryCloudVisitAck(uid, type, id, viewedAt, through))
                    val deletedAt = newestDelete(uid, type, id)
                    if (deletedAt != null && deletedAt >= through) {
                        eraseConfirmedLocal(uid, type, id, deletedAt)
                        eraseDeletedAcks(uid, type, id, deletedAt)
                    } else if (hasLocalVisit && workMetaPayload != null) {
                        putWorkMeta(
                            HistoryWorkMetaTask(
                                viewerUid = uid,
                                targetType = type,
                                targetId = id,
                                operationId = operationId,
                                orderId = orderId,
                                createdAt = operation.createdAt,
                                viewedAt = viewedAt,
                                payload = workMetaPayload,
                                needsSubmit = workMetaNeedsSubmit,
                                metadataRevision = workMetaRevision,
                            ),
                        )
                    }
                    dirtyCoverage(uid, type, through)
                }
                "delete_one", "clear_type", "clear_all", "clear_cloud" -> {
                    val type = operation.targetType ?: "*"
                    val id = operation.targetId ?: 0
                    val action = if (operation.op == "clear_cloud") "clear_all" else operation.op
                    applyDelete(uid, HistoryCloudChange(through, action, operation.targetType, operation.targetId))
                    if (base != null) rebaseVisitsAfterOwnDelete(uid, orderId, type, id, generation, through, base)
                }
            }
        }
        return discardOperation(uid, operationId, orderId) != 0
    }

    private fun rebaseVisitsAfterOwnDelete(
        uid: Long,
        orderId: Long,
        type: String,
        id: Long,
        generation: String,
        through: Long,
        base: String,
    ) {
        for (laterId in laterVisits(uid, orderId, type, id)) {
            val previous = attempt(laterId)
            if (previous == null || (previous.generation == generation && !previous.attempted && previous.boundThrough < through)) {
                putAttempt(HistoryCloudAttempt(laterId, generation, base, through, attempted = false))
            }
        }
    }

    private fun canRead(uid: Long, generation: String, observedThrough: Long): Boolean {
        val state = syncState(uid) ?: return false
        return state.generation == generation && state.changesCursor.isNotEmpty() && observedThrough >= state.through
    }

    private fun applyDelete(uid: Long, change: HistoryCloudChange) {
        val type = change.targetType ?: "*"
        val id = change.targetId ?: 0
        if (change.seq > (newestDelete(uid, type, id) ?: -1)) {
            putDeleteMark(HistoryCloudDeleteMark(uid, type, id, change.seq))
        }
        eraseDeletedMembers(uid, type, id, change.seq)
        // A settings clear retains this device's own history, including when
        // its change event reaches the reader before the mutation receipt.
        if (change.op != "clear_all" || !hasPendingCloudClear(uid)) {
            eraseConfirmedLocal(uid, type, id, change.seq)
        }
        eraseDeletedAcks(uid, type, id, change.seq)
        dirtyCoverage(uid, type, change.seq)
    }

    private fun validChange(change: HistoryCloudChange): Boolean = when (change.op) {
        "upsert", "delete_one" -> change.targetType in BrowseHistory.TYPES && (change.targetId ?: 0) > 0
        "clear_type" -> change.targetType in BrowseHistory.TYPES && change.targetId == null
        "clear_all" -> change.targetType == null && change.targetId == null
        "sync_pref" -> change.enabled != null
        else -> false
    }

    private fun compareTimeline(left: HistoryCursor, right: HistoryCursor): Int =
        compareValues(right.time, left.time).takeIf { it != 0 }
            ?: compareValues(left.type, right.type).takeIf { it != 0 }
            ?: compareValues(right.id, left.id)

    private fun isUsablePayload(payload: String): Boolean = payload.trim() !in setOf("", "null", "{}")
}
