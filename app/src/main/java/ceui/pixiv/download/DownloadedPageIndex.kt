package ceui.pixiv.download

import android.content.Context
import android.net.Uri
import androidx.annotation.WorkerThread
import ceui.lisa.database.AppDatabase
import ceui.lisa.database.DownloadEntity
import ceui.lisa.database.DownloadIdExtractor
import ceui.lisa.download.FileCreator
import ceui.pixiv.api.model.Illust
import ceui.pixiv.download.config.DownloadItems
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber

/**
 * 「这一页本地有没有」的**唯一规则**。
 *
 * 在这之前同一套语义被抄了两份 —— IllustAdapter.scanLocalDownloads（批量，自己写了两段式 +
 * 增量缓存）与 FragmentImageDetail.findDownloadedPageUri（单页，同样两段式）；本次尝试产生的
 * 第三份还漏抄了第 2 段兜底。判定散在渲染流程里，抄写就不会停 —— 所以规则收在这里，形状按
 * **性能需求**保留两种（批量一条 IN 查询 vs 单页一条主键查询，这是性能差异，不是重复实现）。
 *
 * 两段式，两段都必要：
 * 1. `(illustId, page)` 复合索引（v41）—— 跟文件叫什么名字无关，用户换过命名模板、或记录是
 *    DownloadImporter 从旧版命名的文件扫进来的（issue #953），照样命中；
 * 2. 落空时退回 [FileCreator.customFileName] + fileName 主键查询 —— v41 之前的存量行 `page`
 *    还是 -1（DownloadPageBackfill 没跑完 / 文件名解析不出页码），只能靠这条兜。
 *
 * 两段都复用 [RecordedPageProbe] 验「文件确实还在」，孤儿记录不参与命中。
 *
 * **动图（ugoira）一律不命中**：它在库里记的是 `(illustId, page = 0)` 的成品 `.gif` / `.mp4`
 * （见 [UgoiraDownloadRecord]），不是任何一「页」的静态图。消费方拿 page 0 要的是首帧 jpg ——
 * 交出 mp4 会让超分 / 抠图 / 设壁纸拿视频当图片解码。一级详情页的批量扫描原本就对动图早退，
 * 规则收拢到这里时这条守卫必须跟着一起收进来。
 *
 * 详情页可在记录落空时用 [currentDestination] 查当前下载位置。批量扫描仍只查记录，
 * 以免折叠的多 P 作品也逐页访问系统下载目录。
 */
object DownloadedPageIndex {

    /**
     * 批量：给「一次要整页表」的场景（IllustAdapter.scanLocalDownloads）用，一条 IN 查询覆盖全作品。
     * 查 `0 until pageCount` 这些页。
     *
     * 同一页有重复记录时保留第一条仍能打开的（查询按 downloadTime 倒序），不让较新的孤儿行
     * 遮住仍完好的旧文件。返回的 Map 只含确实命中且文件可读的页。
     *
     * @param skip 调用方**已经确认可读**的页（增量缓存）。这些页不再重复查、也不再重复
     *   openFileDescriptor 验一遍 —— B 展开时会再扫一次以发现「构造后新下载」的页，不排掉它们
     *   就等于每次展开都把整部作品重验一遍。
     *
     * 主线程安全（内部切 IO）。
     */
    suspend fun pages(
        context: Context,
        illust: Illust,
        pageCount: Int,
        skip: Set<Int> = emptySet(),
    ): Map<Int, Uri> = withContext(Dispatchers.IO) { scan(context, illust, pageCount, skip) }

    /**
     * 阻塞版：Java 侧（IllustAdapter 的扫描线程池）没法直接调 suspend 函数，所以开这一个口子。
     * 与 [pages] 共用同一份规则实现，**只能在已经处于工作线程时调**。
     */
    @JvmStatic
    @WorkerThread
    fun pagesBlocking(
        context: Context,
        illust: Illust,
        pageCount: Int,
        skip: Set<Int>,
    ): Map<Int, Uri> = scan(context, illust, pageCount, skip)

    private fun scan(
        context: Context,
        illust: Illust,
        pageCount: Int,
        skip: Set<Int>,
    ): Map<Int, Uri> {
        if (illust.isGif()) return emptyMap()
        val appContext = context.applicationContext
        val found = HashMap<Int, Uri>()
        try {
            val dao = AppDatabase.getAppDatabase(appContext).downloadDao()

            // 第 1 段：复合索引。与文件叫什么名字无关。
            for (row in dao.getDownloadedPages(illust.id)) {
                val page = row.page
                if (page < 0 || page >= pageCount || page in skip || found.containsKey(page)) continue
                val path = row.filePath
                if (path.isNullOrEmpty()) continue
                RecordedPageProbe.usableUri(appContext, path)?.let { found[page] = it }
            }

            // 第 2 段：fileName 主键兜底。只补上面没查到的页。
            val fileNames = ArrayList<String>()
            val pageByFileName = HashMap<String, Int>()
            for (page in 0 until pageCount) {
                if (page in skip || found.containsKey(page)) continue
                val fileName = FileCreator.customFileName(illust, page)
                fileNames.add(fileName)
                pageByFileName[fileName] = page
            }
            if (fileNames.isNotEmpty()) {
                // 单次 IN 查询取代 N 次 Room 调用。Pixiv 多 P 上限远低于 SQLite 变量上限。
                for (row in dao.getDownloadsByFileNames(fileNames)) {
                    val page = pageByFileName[row.fileName] ?: continue
                    if (page in skip || found.containsKey(page) || !matchesPage(row, illust.id, page)) continue
                    val path = row.filePath
                    if (path.isNullOrEmpty()) continue
                    RecordedPageProbe.usableUri(appContext, path)?.let { found[page] = it }
                }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Timber.tag(TAG).w(error, "批量下载页索引失败 illust=%d", illust.id)
        }
        return found
    }

    /**
     * 单页：就是规则本身，批量版与 PageImageSourceResolver 都基于它。
     *
     * 返回 null 表示这页没下过 / 记录损坏 / 文件已被删，调用方回退网络。主线程安全（内部切 IO）。
     */
    suspend fun page(context: Context, illust: Illust, page: Int): Uri? =
        withContext(Dispatchers.IO) { recordedPage(context.applicationContext, illust, page) }

    /** 单页详情和大图入口：优先查下载记录，落空时才探当前下载位置。 */
    suspend fun pageForDisplay(context: Context, illust: Illust, page: Int): Uri? = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        recordedPage(appContext, illust, page) ?: currentDestination(appContext, illust, page)
    }

    /** 手机详情扫过记录后，只为正在绑定的缺失页探当前下载位置。 */
    @JvmStatic
    @WorkerThread
    fun currentDestination(context: Context, illust: Illust, page: Int): Uri? {
        if (illust.isGif()) return null
        return try {
            DownloadsRegistry.downloads.findUnrecordedIllustPage(DownloadItems.illustPage(illust, page))
                ?.let { RecordedPageProbe.usableUri(context, it) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Timber.tag(TAG).w(error, "当前下载位置查询失败 illust=%d page=%d", illust.id, page)
            null
        }
    }

    private fun recordedPage(context: Context, illust: Illust, page: Int): Uri? {
        if (illust.isGif()) return null
        return try {
            RecordedPageProbe.findUsableUri(context, illust.id, page)
                ?: AppDatabase.getAppDatabase(context)
                    .downloadDao()
                    .getDownloadByFileName(FileCreator.customFileName(illust, page))
                    ?.takeIf { matchesPage(it, illust.id, page) }
                    ?.filePath
                    ?.let { RecordedPageProbe.usableUri(context, it) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            Timber.tag(TAG).w(error, "单页下载记录查询失败 illust=%d page=%d", illust.id, page)
            null
        }
    }

    private fun matchesPage(row: DownloadEntity, illustId: Long, page: Int): Boolean {
        val owner = if (row.illustId == 0L) DownloadIdExtractor.extractIllustId(row.illustGson) else row.illustId
        return owner == illustId && (row.page < 0 || row.page == page)
    }

    private const val TAG = "DownloadedPageIndex"
}
