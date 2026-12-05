package ceui.lisa.database

import android.content.Context
import ceui.lisa.activities.Shaft
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * v49 的 `cardKey` 列后台分批存量回填。
 *
 * 迁移阶段只做 `ADD COLUMN ... DEFAULT ''` 与建索引，不在开库事务里全表 `UPDATE` 重写
 * 数 GB 的 `illust_download_table`。回填完成前，[DownloadDao.getDoneCards] 通过
 * `hasRowNeedingCardKeyBackfill()` 退回 legacy 分组查询；全部回填完成后置 MMKV 标志，
 * 后续稳定走持久化 `cardKey` 索引。
 */
object DownloadCardKeyBackfill {

    private const val DONE_KEY = "download_cardkey_backfill_done_v1"
    private const val BATCH = 100

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @JvmStatic
    fun isComplete(): Boolean =
        runCatching { Shaft.getMMKV().decodeBool(DONE_KEY, false) }.getOrDefault(false)

    @JvmStatic
    fun runIfNeeded(context: Context) {
        if (isComplete()) return
        val app = context.applicationContext
        scope.launch {
            try {
                val db = AppDatabase.getAppDatabase(app)
                val dao = db.downloadDao()
                var total = 0
                while (true) {
                    val batch = dao.getFileNamesNeedingCardKeyBackfill(BATCH)
                    if (batch.isEmpty()) break
                    db.runInTransaction {
                        for (fileName in batch) {
                            dao.backfillDownloadCardKey(fileName)
                        }
                    }
                    total += batch.size
                    if (batch.size < BATCH) break
                }
                Shaft.getMMKV().encode(DONE_KEY, true)
                Timber.tag("DL-BACKFILL").i("cardKey backfill done, rows=%d", total)
            } catch (t: Throwable) {
                Timber.tag("DL-BACKFILL").w(t, "cardKey backfill interrupted, resume next launch")
            }
        }
    }
}
