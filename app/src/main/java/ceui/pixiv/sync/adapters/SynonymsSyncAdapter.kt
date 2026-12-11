package ceui.pixiv.sync.adapters

import androidx.annotation.Keep
import ceui.pixiv.db.synonym.SynonymDao
import ceui.pixiv.db.synonym.SynonymTagEntity
import ceui.pixiv.db.synonym.SynonymTargetEntity
import ceui.pixiv.sync.CloudSyncJson
import ceui.pixiv.sync.SyncCollectionAdapter
import ceui.pixiv.sync.SyncCollections
import ceui.pixiv.sync.SyncRecord
import dagger.Lazy
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

@Keep
internal data class SynonymSyncPayload(
    val kind: String = "",
    val name: String? = null,
    val targetName: String? = null,
    val remark: String? = null,
    val createdAt: Long? = null,
    val lastUsedAt: Long? = null,
)

@Singleton
class SynonymsSyncAdapter internal constructor(
    private val synonymDaoProvider: () -> SynonymDao,
) : SyncCollectionAdapter {

    @Inject
    constructor(
        synonymDao: Lazy<SynonymDao>,
    ) : this(
        synonymDaoProvider = { synonymDao.get() },
    )

    override val collection: String = SyncCollections.SYNONYMS

    override fun canonicalizePayload(payloadJson: String?): String? =
        CloudSyncJson.canonicalize(payloadJson)

    override suspend fun readAllLocal(): List<SyncRecord> {
        val dao = synonymDaoProvider()
        val out = LinkedHashMap<String, SyncRecord>()

        for (entry in dao.getAllWithSynonyms()) {
            val targetName = entry.target.name.trim()
            if (targetName.isEmpty()) continue
            val tKey = targetKey(targetName)
            val tPayload = SynonymSyncPayload(
                kind = KIND_TARGET,
                name = targetName,
                createdAt = entry.target.createdAt.takeIf { it > 0L },
                lastUsedAt = entry.target.lastUsedAt.takeIf { it > 0L },
            )
            out[tKey] = SyncRecord(
                collection = collection,
                entityKey = tKey,
                deleted = false,
                updatedAt = maxOf(entry.target.createdAt, entry.target.lastUsedAt),
                payloadJson = CloudSyncJson.toCanonicalJson(tPayload),
            )

            for (syn in entry.synonyms) {
                val synName = syn.name.trim()
                if (synName.isEmpty()) continue
                val sKey = synonymKey(targetName, synName)
                val sPayload = SynonymSyncPayload(
                    kind = KIND_SYNONYM,
                    targetName = targetName,
                    name = synName,
                    remark = syn.remark?.trim()?.takeIf { it.isNotEmpty() },
                    createdAt = syn.createdAt.takeIf { it > 0L },
                )
                out[sKey] = SyncRecord(
                    collection = collection,
                    entityKey = sKey,
                    deleted = false,
                    updatedAt = syn.createdAt,
                    payloadJson = CloudSyncJson.toCanonicalJson(sPayload),
                )
            }
        }
        return out.values.toList()
    }

    override suspend fun applyRemote(records: List<SyncRecord>) {
        if (records.isEmpty()) return
        val dao = synonymDaoProvider()

        // Apply targets first so child synonyms always find their parent target id.
        val targets = records.filter { it.entityKey.startsWith(PREFIX_TARGET) }
        val synonyms = records.filter { it.entityKey.startsWith(PREFIX_SYN) }

        val existingTargetsByNorm = dao.getAllWithSynonyms()
            .associateBy { it.target.name.trim().lowercase(Locale.ROOT) }
            .toMutableMap()

        for (record in targets) {
            val norm = record.entityKey.removePrefix(PREFIX_TARGET)
            if (record.deleted) {
                existingTargetsByNorm.remove(norm)?.let { dao.deleteTargetWithSynonyms(it.target.id) }
                continue
            }
            val payload = CloudSyncJson.fromJsonOrNull(record.payloadJson, SynonymSyncPayload::class.java) ?: continue
            val name = payload.name?.trim().orEmpty()
            if (name.isEmpty() || name.contains(' ') || name.contains('　')) continue
            val existing = existingTargetsByNorm[norm]?.target ?: dao.getTargetByName(name)
            if (existing == null) {
                val now = payload.createdAt ?: record.updatedAt.takeIf { it > 0L } ?: System.currentTimeMillis()
                val lastUsed = payload.lastUsedAt ?: now
                dao.insertTarget(SynonymTargetEntity(name = name, createdAt = now, lastUsedAt = lastUsed))
            } else {
                if (existing.name != name) {
                    dao.renameTarget(existing.id, name)
                }
                val incomingUsed = payload.lastUsedAt ?: 0L
                if (incomingUsed > existing.lastUsedAt) {
                    dao.touchTarget(existing.id, incomingUsed)
                }
            }
        }

        // Refresh targets map after target mutations.
        val refreshedByNorm = dao.getAllWithSynonyms()
            .associateBy { it.target.name.trim().lowercase(Locale.ROOT) }

        for (record in synonyms) {
            if (record.deleted) {
                val (targetNorm, synNorm) = parseSynKey(record.entityKey) ?: continue
                val bundle = refreshedByNorm[targetNorm] ?: continue
                bundle.synonyms
                    .filter { it.name.trim().lowercase(Locale.ROOT) == synNorm }
                    .forEach { dao.deleteSynonymById(it.id) }
                continue
            }

            val payload = CloudSyncJson.fromJsonOrNull(record.payloadJson, SynonymSyncPayload::class.java) ?: continue
            val targetName = payload.targetName?.trim().orEmpty()
            val synName = payload.name?.trim().orEmpty()
            if (targetName.isEmpty() || synName.isEmpty()) continue
            if (targetName.contains(' ') || targetName.contains('　')) continue

            val targetNorm = targetName.lowercase(Locale.ROOT)
            val synNorm = synName.lowercase(Locale.ROOT)
            if (targetNorm == synNorm) continue

            val targetId = ensureTargetId(dao, targetName, payload.createdAt ?: record.updatedAt)
            if (targetId <= 0L) continue

            val existingSyn = dao.getSynonymsOfTarget(targetId)
                .firstOrNull { it.name.trim().lowercase(Locale.ROOT) == synNorm }
            val remark = payload.remark?.trim()?.takeIf { it.isNotEmpty() }
            if (existingSyn == null) {
                dao.insertSynonym(
                    SynonymTagEntity(
                        targetId = targetId,
                        name = synName,
                        remark = remark,
                        createdAt = payload.createdAt ?: record.updatedAt.takeIf { it > 0L } ?: System.currentTimeMillis(),
                    ),
                )
            } else if (existingSyn.name != synName || existingSyn.remark != remark) {
                dao.updateSynonym(existingSyn.id, synName, remark)
            }
        }
    }

    override suspend fun reconcileReset(
        activeRemote: List<SyncRecord>,
        preservedOutboxKeys: Set<String>,
    ) {
        val remoteKeys = activeRemote.mapTo(HashSet()) { it.entityKey }
        val local = readAllLocal()
        val deletes = local
            .filter { it.entityKey !in remoteKeys && it.entityKey !in preservedOutboxKeys }
            .map { SyncRecord(collection = collection, entityKey = it.entityKey, deleted = true) }
        val upserts = activeRemote.filter { it.entityKey !in preservedOutboxKeys }
        // Delete orphaned synonyms first, then targets, then apply active remote upserts.
        val synDeletes = deletes.filter { it.entityKey.startsWith(PREFIX_SYN) }
        val targetDeletes = deletes.filter { it.entityKey.startsWith(PREFIX_TARGET) }
        applyRemote(synDeletes)
        applyRemote(targetDeletes)
        applyRemote(upserts)
    }

    private fun ensureTargetId(dao: SynonymDao, targetName: String, createdAt: Long): Long {
        dao.getTargetByName(targetName)?.let { return it.id }
        val norm = targetName.lowercase(Locale.ROOT)
        dao.getAllWithSynonyms().firstOrNull { it.target.name.trim().lowercase(Locale.ROOT) == norm }?.let {
            return it.target.id
        }
        val ts = createdAt.takeIf { it > 0L } ?: System.currentTimeMillis()
        val inserted = dao.insertTarget(SynonymTargetEntity(name = targetName, createdAt = ts, lastUsedAt = ts))
        return if (inserted > 0L) inserted else dao.getTargetByName(targetName)?.id ?: -1L
    }

    companion object {
        private const val KIND_TARGET = "target"
        private const val KIND_SYNONYM = "synonym"
        private const val PREFIX_TARGET = "target:"
        private const val PREFIX_SYN = "syn:"

        fun targetKey(name: String): String =
            "$PREFIX_TARGET${name.trim().lowercase(Locale.ROOT)}"

        fun synonymKey(targetName: String, synonymName: String): String =
            "$PREFIX_SYN${targetName.trim().lowercase(Locale.ROOT)}:${synonymName.trim().lowercase(Locale.ROOT)}"

        private fun parseSynKey(key: String): Pair<String, String>? {
            if (!key.startsWith(PREFIX_SYN)) return null
            val body = key.removePrefix(PREFIX_SYN)
            val sep = body.indexOf(':')
            if (sep <= 0 || sep >= body.lastIndex) return null
            return body.substring(0, sep) to body.substring(sep + 1)
        }
    }
}
