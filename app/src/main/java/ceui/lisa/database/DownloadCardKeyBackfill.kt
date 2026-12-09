package ceui.lisa.database

import android.content.Context
import ceui.lisa.activities.Shaft
import ceui.pixiv.db.DbCallTracker
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * v50 的 `cardKey` 列后台分批存量回填。
 *
 * 迁移阶段只做 `ADD COLUMN ... DEFAULT ''` 与建索引，不在开库事务里全表 `UPDATE` 重写
 * 数 GB 的 `illust_download_table`。回填完成前，[DownloadDao.getDoneCards] 通过
 * `hasRowNeedingCardKeyBackfill()` 退回表达式分组查询；全部回填完成后置 MMKV 标志，
 * 后续稳定走持久化 `cardKey` 覆盖索引。
 *
 * 与 [DownloadIdBackfill] 的顺序协调：未完成 `illustId` 回填的存量行由
 * `DownloadIdBackfill` 经 `setDownloadIllustId` 同步填入 `illustId` 与 `cardKey`。
 * 这里先等 [DownloadIdBackfill.isComplete] 再启动，避免并发抢跑把 `illustId = 0` 的行
 * 错写成 `anon:` 后再被整表重写第二遍。
 */
object DownloadCardKeyBackfill {

    private const val DONE_KEY = "download_cardkey_backfill_done_v1"
    private const val BATCH = 100
    private const val ID_BACKFILL_POLL_MS = 2_000L
    private const val MAX_WAIT_FOR_ID_BACKFILL_MS = 5 * 60 * 1000L

    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.IO + DbCallTracker.backgroundContextElement(),
    )
    private val running = AtomicBoolean(false)

    @JvmStatic
    fun isComplete(): Boolean =
        runCatching { Shaft.getMMKV().decodeBool(DONE_KEY, false) }.getOrDefault(false)

    @JvmStatic
    fun runIfNeeded(context: Context) {
        if (isComplete()) return
        if (!running.compareAndSet(false, true)) return
        val app = context.applicationContext
        scope.launch {
            try {
                if (!waitForIdBackfill()) {
                    Timber.tag("DL-BACKFILL").w("waiting for illustId backfill timed out, resume next launch")
                    return@launch
                }
                val db = AppDatabase.getAppDatabase(app)
                val total = backfillPendingRows(db)
                Shaft.getMMKV().encode(DONE_KEY, true)
                Timber.tag("DL-BACKFILL").i("cardKey backfill done, rows=%d", total)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Timber.tag("DL-BACKFILL").w(t, "cardKey backfill interrupted, resume next launch")
            } finally {
                running.set(false)
            }
        }
    }

    private suspend fun waitForIdBackfill(): Boolean {
        var waited = 0L
        while (!DownloadIdBackfill.isComplete()) {
            if (waited >= MAX_WAIT_FOR_ID_BACKFILL_MS) return false
            delay(ID_BACKFILL_POLL_MS)
            waited += ID_BACKFILL_POLL_MS
        }
        return true
    }

    internal fun backfillPendingRows(db: AppDatabase): Int {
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
        return total
    }
}
