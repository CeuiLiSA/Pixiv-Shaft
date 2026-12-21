package ceui.lisa.utils

import ceui.lisa.core.JavaAsync
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * 本地标签规则 / 画师屏蔽 / 搜索历史的串行 IO 队列。
 *
 * [PixivOperate] 的这些读写入口同步访问 Room 与 Gson，且同一主键上的连续操作必须按用户操作顺序
 * 落库（取消后立刻重新屏蔽、改名先插新行再删旧行、固定后取消固定），因此 UI 层的读写统一走这条
 * 单并发队列：既把阻塞工作移出主线程，也让紧接着的读取看到前一次写入的结果。
 */
object LocalRuleDb {
    private val dispatcher = Dispatchers.IO.limitedParallelism(1)

    suspend fun <T> execute(block: () -> T): T = withContext(dispatcher) { block() }

    /** 不需要等待结果的写入，供 Java 调用方复用同一条串行队列。 */
    @JvmStatic
    fun submit(block: Runnable) {
        JavaAsync.appScope.launch {
            try {
                withContext(dispatcher) { block.run() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Timber.w(e, "LocalRuleDb.submit failed")
            }
        }
    }
}
