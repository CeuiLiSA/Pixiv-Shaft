package ceui.pixiv.ui.novel

import ceui.lisa.activities.Shaft
import ceui.lisa.fragments.WebNovelParser
import ceui.lisa.http.fromJson
import ceui.pixiv.api.API
import ceui.pixiv.api.model.NovelSeriesResp
import ceui.pixiv.api.model.WebNovel
import java.io.EOFException
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

interface NovelSeriesContentSource {
    suspend fun page(seriesId: Long, cursor: String?): NovelSeriesResp
    suspend fun chapter(novelId: Long): WebNovel?
    fun seriesUrl(seriesId: Long): String? = null
}

@Singleton
class PixivNovelSeriesContentSource @Inject constructor(
    private val api: Provider<API>,
) : NovelSeriesContentSource {
    override suspend fun page(seriesId: Long, cursor: String?): NovelSeriesResp =
        if (cursor == null) {
            api.get().getNovelSeries(seriesId)
        } else {
            withContext(Dispatchers.IO) {
                api.get().generalGet(cursor).fromJson(Shaft.sGson, NovelSeriesResp::class.java)
                    ?: throw EOFException("Empty novel series page for $seriesId")
            }
        }

    override fun seriesUrl(seriesId: Long): String = novelSeriesUrl(seriesId)

    override suspend fun chapter(novelId: Long): WebNovel? = withContext(Dispatchers.IO) {
        WebNovelParser.parsePixivObject(api.get().getNovelText(novelId))?.novel
    }
}
