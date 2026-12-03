package ceui.pixiv.ui.yearreview

import android.database.Cursor
import androidx.sqlite.db.SimpleSQLiteQuery
import androidx.sqlite.db.SupportSQLiteDatabase
import ceui.lisa.database.AppDatabase
import ceui.lisa.utils.SearchTypeUtil
import ceui.pixiv.chat.data.ChatDatabase
import ceui.pixiv.db.RecordType
import ceui.pixiv.db.mirror.BookmarkShelf
import ceui.pixiv.db.mirror.MirrorContentType
import ceui.pixiv.db.mirror.MirrorRestrict
import ceui.pixiv.shaftapi.YearInReviewArtist
import ceui.pixiv.shaftapi.YearInReviewDayCount
import ceui.pixiv.shaftapi.YearInReviewItem
import ceui.pixiv.shaftapi.YearInReviewTag
import ceui.pixiv.shaftapi.YearInReviewYearCount
import dagger.Lazy
import java.util.Calendar
import java.util.TimeZone
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

@Singleton
internal class YearInReviewLocalStatsCollector @Inject constructor(
    private val appDatabase: Lazy<AppDatabase>,
    private val chatDatabase: Lazy<ChatDatabase>,
) {
    suspend fun collect(
        uid: Long,
        year: Int,
        startAt: Long,
        asOf: Long,
        hideR18: Boolean,
    ): YearInReviewLocalStats = withContext(Dispatchers.IO) {
        val ctx = currentCoroutineContext()
        ctx.ensureActive()
        val db = runCatching { appDatabase.get().openHelper.readableDatabase }.getOrNull()
        val chatDb = runCatching { chatDatabase.get().openHelper.readableDatabase }.getOrNull()
        if (db == null) return@withContext YearInReviewLocalStats()

        val library = runNonFatal { collectLibrary(db, uid, year, hideR18) }
        ctx.ensureActive()
        val following = runNonFatal { collectFollowing(db, uid) }
        ctx.ensureActive()
        val reading = runNonFatal { collectReading(db, year, startAt, asOf) }
        ctx.ensureActive()
        val downloads = runNonFatal { collectDownloads(db, startAt, asOf, ctx::ensureActive) }
        ctx.ensureActive()
        val habits = runNonFatal { collectHabits(db, chatDb, uid, startAt, asOf) }

        YearInReviewLocalStats(
            library = library,
            following = following,
            reading = reading,
            downloads = downloads,
            habits = habits,
        )
    }

    private inline fun <T> runNonFatal(block: () -> T): T? = try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        null
    }

    private fun collectLibrary(
        db: SupportSQLiteDatabase,
        uid: Long,
        year: Int,
        hideR18: Boolean,
    ): LocalLibraryStats? {
        if (uid <= 0L) return null
        val shelves = listOf(
            BookmarkShelf(uid, MirrorContentType.ILLUST, MirrorRestrict.PUBLIC).key,
            BookmarkShelf(uid, MirrorContentType.ILLUST, MirrorRestrict.PRIVATE).key,
            BookmarkShelf(uid, MirrorContentType.NOVEL, MirrorRestrict.PUBLIC).key,
            BookmarkShelf(uid, MirrorContentType.NOVEL, MirrorRestrict.PRIVATE).key,
        )
        val shelfPlaceholders = shelves.joinToString(",") { "?" }
        val args = shelves.toTypedArray<Any>()

        val summarySql = """
            SELECT COUNT(*),
                   COALESCE(SUM(CASE WHEN restrictCode = 0 THEN 1 ELSE 0 END), 0),
                   COALESCE(SUM(CASE WHEN restrictCode = 1 THEN 1 ELSE 0 END), 0),
                   COALESCE(SUM(CASE WHEN workType = 'illust' THEN 1 ELSE 0 END), 0),
                   COALESCE(SUM(CASE WHEN workType = 'manga' THEN 1 ELSE 0 END), 0),
                   COALESCE(SUM(CASE WHEN workType = 'ugoira' THEN 1 ELSE 0 END), 0),
                   COALESCE(SUM(CASE WHEN workType = 'novel' THEN 1 ELSE 0 END), 0),
                   COALESCE(SUM(CASE WHEN aiType = 1 THEN 1 ELSE 0 END), 0),
                   COALESCE(SUM(CASE WHEN aiType = 2 THEN 1 ELSE 0 END), 0),
                   COALESCE(SUM(CASE WHEN xRestrict = 0 THEN 1 ELSE 0 END), 0),
                   COALESCE(SUM(CASE WHEN xRestrict = 1 THEN 1 ELSE 0 END), 0),
                   COALESCE(SUM(CASE WHEN xRestrict = 2 THEN 1 ELSE 0 END), 0),
                   COALESCE(SUM(CASE WHEN orientation = 2 THEN 1 ELSE 0 END), 0),
                   COALESCE(SUM(CASE WHEN orientation = 1 THEN 1 ELSE 0 END), 0),
                   COALESCE(SUM(CASE WHEN orientation = 3 THEN 1 ELSE 0 END), 0),
                   COALESCE(SUM(CASE WHEN width >= 2000 OR height >= 2000 THEN 1 ELSE 0 END), 0),
                   COALESCE(SUM(CASE WHEN contentType = 0 AND pageCount = 1 THEN 1 ELSE 0 END), 0),
                   COALESCE(SUM(CASE WHEN contentType = 0 AND pageCount > 1 THEN 1 ELSE 0 END), 0),
                   COALESCE(SUM(CASE WHEN contentType = 0 AND pageCount > 0 THEN pageCount ELSE 0 END), 0),
                   COALESCE(MAX(CASE WHEN contentType = 0 THEN pageCount ELSE 0 END), 0),
                   COALESCE(SUM(CASE WHEN contentType = 1 AND textLength > 0 THEN textLength ELSE 0 END), 0),
                   COALESCE(MAX(CASE WHEN contentType = 1 THEN textLength ELSE 0 END), 0),
                   COALESCE(SUM(CASE WHEN seriesId > 0 THEN 1 ELSE 0 END), 0),
                   COALESCE(SUM(CASE WHEN isVisible = 0 THEN 1 ELSE 0 END), 0),
                   COALESCE(SUM(CASE WHEN totalBookmarks < 100 THEN 1 ELSE 0 END), 0),
                   COALESCE(SUM(CASE WHEN totalBookmarks >= 100 AND totalBookmarks < 1000 THEN 1 ELSE 0 END), 0),
                   COALESCE(SUM(CASE WHEN totalBookmarks >= 1000 AND totalBookmarks < 10000 THEN 1 ELSE 0 END), 0),
                   COALESCE(SUM(CASE WHEN totalBookmarks >= 10000 THEN 1 ELSE 0 END), 0),
                   COALESCE(AVG(totalBookmarks), 0)
            FROM bookmark_mirror_table
            WHERE shelfKey IN ($shelfPlaceholders)
        """.trimIndent()

        var totalWorks = 0
        var publicCount = 0
        var privateCount = 0
        var illustCount = 0
        var mangaCount = 0
        var ugoiraCount = 0
        var novelCount = 0
        var handDrawnCount = 0
        var aiCount = 0
        var allAgesCount = 0
        var r18Count = 0
        var r18gCount = 0
        var portraitCount = 0
        var landscapeCount = 0
        var squareCount = 0
        var hdCount = 0
        var singlePageCount = 0
        var multiPageCount = 0
        var totalPages = 0L
        var maxPages = 0
        var totalNovelChars = 0L
        var maxNovelChars = 0
        var seriesWorksCount = 0
        var invisibleCount = 0
        var popUnder100 = 0
        var pop100To999 = 0
        var pop1kTo9k = 0
        var popOver10k = 0
        var avgBookmarks = 0

        db.query(SimpleSQLiteQuery(summarySql, args)).use { c ->
            if (!c.moveToFirst()) return null
            totalWorks = c.getInt(0)
            if (totalWorks <= 0) return null
            publicCount = c.getInt(1)
            privateCount = c.getInt(2)
            illustCount = c.getInt(3)
            mangaCount = c.getInt(4)
            ugoiraCount = c.getInt(5)
            novelCount = c.getInt(6)
            handDrawnCount = c.getInt(7)
            aiCount = c.getInt(8)
            allAgesCount = c.getInt(9)
            r18Count = c.getInt(10)
            r18gCount = c.getInt(11)
            portraitCount = c.getInt(12)
            landscapeCount = c.getInt(13)
            squareCount = c.getInt(14)
            hdCount = c.getInt(15)
            singlePageCount = c.getInt(16)
            multiPageCount = c.getInt(17)
            totalPages = c.getLong(18)
            maxPages = c.getInt(19)
            totalNovelChars = c.getLong(20)
            maxNovelChars = c.getInt(21)
            seriesWorksCount = c.getInt(22)
            invisibleCount = c.getInt(23)
            popUnder100 = c.getInt(24)
            pop100To999 = c.getInt(25)
            pop1kTo9k = c.getInt(26)
            popOver10k = c.getInt(27)
            avgBookmarks = c.getDouble(28).toInt()
        }

        val r18Clause = if (hideR18) " AND xRestrict = 0" else ""
        val highlightVisibilityClause = " AND isVisible = 1 AND isMuted = 0"

        val longestWork = querySingleMirrorWork(
            db,
            """
            SELECT workType, targetId, title, authorName, pageCount, textLength, totalBookmarks
            FROM bookmark_mirror_table
            WHERE shelfKey IN ($shelfPlaceholders) AND contentType = 0 AND pageCount > 1$highlightVisibilityClause$r18Clause
            ORDER BY pageCount DESC, targetId ASC LIMIT 1
            """.trimIndent(),
            args,
        )

        val longestNovel = querySingleMirrorWork(
            db,
            """
            SELECT workType, targetId, title, authorName, pageCount, textLength, totalBookmarks
            FROM bookmark_mirror_table
            WHERE shelfKey IN ($shelfPlaceholders) AND contentType = 1 AND textLength > 0$highlightVisibilityClause$r18Clause
            ORDER BY textLength DESC, targetId ASC LIMIT 1
            """.trimIndent(),
            args,
        )

        val mostPopularWork = querySingleMirrorWork(
            db,
            """
            SELECT workType, targetId, title, authorName, pageCount, textLength, totalBookmarks
            FROM bookmark_mirror_table
            WHERE shelfKey IN ($shelfPlaceholders) AND totalBookmarks > 0$highlightVisibilityClause$r18Clause
            ORDER BY totalBookmarks DESC, targetId ASC LIMIT 1
            """.trimIndent(),
            args,
        )

        val mostNicheWork = querySingleMirrorWork(
            db,
            """
            SELECT workType, targetId, title, authorName, pageCount, textLength, totalBookmarks
            FROM bookmark_mirror_table
            WHERE shelfKey IN ($shelfPlaceholders) AND totalBookmarks >= 0$highlightVisibilityClause$r18Clause
            ORDER BY totalBookmarks ASC, targetId ASC LIMIT 1
            """.trimIndent(),
            args,
        )?.takeIf { it.id != mostPopularWork?.id }

        val years = mutableListOf<YearInReviewYearCount>()
        var currentYearWorks = 0
        var classicWorks = 0
        val yearSql = """
            SELECT CAST(strftime('%Y', (createDateMs + 28800000) / 1000, 'unixepoch') AS INTEGER) AS y, COUNT(*)
            FROM bookmark_mirror_table
            WHERE shelfKey IN ($shelfPlaceholders) AND createDateMs > 0
            GROUP BY y
            HAVING y >= 2007 AND y <= 2100
            ORDER BY y ASC
        """.trimIndent()
        db.query(SimpleSQLiteQuery(yearSql, args)).use { c ->
            while (c.moveToNext()) {
                val y = c.getInt(0)
                val cnt = c.getInt(1)
                years += YearInReviewYearCount(y, cnt)
                if (y == year) currentYearWorks += cnt
                if (y <= year - 5) classicWorks += cnt
            }
        }

        val topArtists = mutableListOf<YearInReviewArtist>()
        val artistsSql = """
            SELECT authorId, MAX(authorName), COUNT(DISTINCT targetId) AS cnt
            FROM bookmark_mirror_table
            WHERE shelfKey IN ($shelfPlaceholders) AND authorId > 0
            GROUP BY authorId
            ORDER BY cnt DESC, authorId ASC
            LIMIT 8
        """.trimIndent()
        db.query(SimpleSQLiteQuery(artistsSql, args)).use { c ->
            while (c.moveToNext()) {
                val name = c.getString(1)?.takeIf(String::isNotBlank)
                topArtists += YearInReviewArtist(id = c.getLong(0), name = name, works = c.getInt(2))
            }
        }

        val rawTags = mutableListOf<YearInReviewTag>()
        val tagsSql = """
            SELECT MAX(displayName), MAX(NULLIF(translatedName, '')), COUNT(DISTINCT targetId) AS cnt
            FROM bookmark_mirror_tag_table
            WHERE shelfKey IN ($shelfPlaceholders)
            GROUP BY tagName
            ORDER BY cnt DESC, tagName ASC
            LIMIT 24
        """.trimIndent()
        db.query(SimpleSQLiteQuery(tagsSql, args)).use { c ->
            while (c.moveToNext()) {
                val name = c.getString(0)?.takeIf(String::isNotBlank) ?: continue
                val trans = c.getString(1)?.takeIf(String::isNotBlank)
                rawTags += YearInReviewTag(name = name, translation = trans, works = c.getInt(2))
            }
        }
        val topTags = deduplicateTagsByLabel(rawTags, limit = 12)

        return LocalLibraryStats(
            totalWorks = totalWorks,
            publicCount = publicCount,
            privateCount = privateCount,
            illustCount = illustCount,
            mangaCount = mangaCount,
            ugoiraCount = ugoiraCount,
            novelCount = novelCount,
            handDrawnCount = handDrawnCount,
            aiCount = aiCount,
            allAgesCount = allAgesCount,
            r18Count = r18Count,
            r18gCount = r18gCount,
            portraitCount = portraitCount,
            landscapeCount = landscapeCount,
            squareCount = squareCount,
            hdCount = hdCount,
            singlePageCount = singlePageCount,
            multiPageCount = multiPageCount,
            totalPages = totalPages,
            maxPages = maxPages,
            longestWork = longestWork,
            totalNovelChars = totalNovelChars,
            maxNovelChars = maxNovelChars,
            longestNovel = longestNovel,
            seriesWorksCount = seriesWorksCount,
            invisibleCount = invisibleCount,
            popularityUnder100 = popUnder100,
            popularity100To999 = pop100To999,
            popularity1kTo9k = pop1kTo9k,
            popularityOver10k = popOver10k,
            avgBookmarks = avgBookmarks,
            mostPopularWork = mostPopularWork,
            mostNicheWork = mostNicheWork,
            oldestYear = years.firstOrNull()?.year,
            currentYearWorks = currentYearWorks,
            classicWorks = classicWorks,
            publicationYears = years,
            topArtists = topArtists,
            topTags = topTags,
        )
    }

    private fun querySingleMirrorWork(
        db: SupportSQLiteDatabase,
        sql: String,
        args: Array<Any>,
    ): YearInReviewItem? = db.query(SimpleSQLiteQuery(sql, args)).use { c ->
        if (!c.moveToFirst()) return@use null
        val rawType = c.getString(0) ?: "illust"
        val normalizedType = when (rawType) {
            "novel" -> "novel"
            "manga" -> "manga"
            else -> "illust"
        }
        YearInReviewItem(
            type = normalizedType,
            id = c.getLong(1),
            title = c.getString(2)?.takeIf(String::isNotBlank),
            name = c.getString(3)?.takeIf(String::isNotBlank),
            pageCount = c.getInt(4).takeIf { it > 0 },
            textLength = c.getInt(5).takeIf { it > 0 },
            totalBookmarks = c.getInt(6),
        )
    }

    private fun collectFollowing(db: SupportSQLiteDatabase, uid: Long): LocalFollowingStats? {
        if (uid <= 0L) return null
        val pubShelf = BookmarkShelf(uid, MirrorContentType.USER, MirrorRestrict.PUBLIC).key
        val privShelf = BookmarkShelf(uid, MirrorContentType.USER, MirrorRestrict.PRIVATE).key
        var total = 0
        var pub = 0
        var priv = 0
        var invalid = 0
        db.query(
            SimpleSQLiteQuery(
                """
                SELECT COUNT(*),
                       COALESCE(SUM(CASE WHEN restrictCode = 0 THEN 1 ELSE 0 END), 0),
                       COALESCE(SUM(CASE WHEN restrictCode = 1 THEN 1 ELSE 0 END), 0),
                       COALESCE(SUM(CASE WHEN isVisible = 0 THEN 1 ELSE 0 END), 0)
                FROM bookmark_mirror_table
                WHERE shelfKey IN (?, ?)
                """.trimIndent(),
                arrayOf<Any>(pubShelf, privShelf),
            ),
        ).use { c ->
            if (!c.moveToFirst()) return null
            total = c.getInt(0)
            if (total <= 0) return null
            pub = c.getInt(1)
            priv = c.getInt(2)
            invalid = c.getInt(3)
        }

        var profiles = 0
        var illustArtists = 0
        var mangaArtists = 0
        var ugoiraArtists = 0
        var novelArtists = 0
        var handDrawnArtists = 0
        var aiArtists = 0
        db.query(
            SimpleSQLiteQuery(
                """
                SELECT COUNT(*),
                       COALESCE(SUM(CASE WHEN hasIllust != 0 THEN 1 ELSE 0 END), 0),
                       COALESCE(SUM(CASE WHEN hasManga != 0 THEN 1 ELSE 0 END), 0),
                       COALESCE(SUM(CASE WHEN hasUgoira != 0 THEN 1 ELSE 0 END), 0),
                       COALESCE(SUM(CASE WHEN hasNovel != 0 THEN 1 ELSE 0 END), 0),
                       COALESCE(SUM(CASE WHEN hasHandDrawn != 0 THEN 1 ELSE 0 END), 0),
                       COALESCE(SUM(CASE WHEN hasAi != 0 THEN 1 ELSE 0 END), 0)
                FROM following_artist_profile_table
                WHERE ownerUid = ?
                """.trimIndent(),
                arrayOf<Any>(uid),
            ),
        ).use { c ->
            if (c.moveToFirst()) {
                profiles = c.getInt(0)
                illustArtists = c.getInt(1)
                mangaArtists = c.getInt(2)
                ugoiraArtists = c.getInt(3)
                novelArtists = c.getInt(4)
                handDrawnArtists = c.getInt(5)
                aiArtists = c.getInt(6)
            }
        }

        val topTags = mutableListOf<YearInReviewTag>()
        db.query(
            SimpleSQLiteQuery(
                """
                SELECT MAX(displayName), MAX(NULLIF(translatedName, '')), COUNT(DISTINCT artistId) AS cnt
                FROM following_artist_tag_table
                WHERE ownerUid = ?
                GROUP BY tagName
                ORDER BY cnt DESC, tagName ASC
                LIMIT 10
                """.trimIndent(),
                arrayOf<Any>(uid),
            ),
        ).use { c ->
            while (c.moveToNext()) {
                val name = c.getString(0)?.takeIf(String::isNotBlank) ?: continue
                topTags += YearInReviewTag(
                    name = name,
                    translation = c.getString(1)?.takeIf(String::isNotBlank),
                    works = c.getInt(2),
                )
            }
        }

        return LocalFollowingStats(
            totalFollowing = total,
            publicFollowing = pub,
            privateFollowing = priv,
            invalidFollowing = invalid,
            cachedProfiles = profiles,
            illustArtists = illustArtists,
            mangaArtists = mangaArtists,
            ugoiraArtists = ugoiraArtists,
            novelArtists = novelArtists,
            handDrawnArtists = handDrawnArtists,
            aiArtists = aiArtists,
            topTags = topTags,
        )
    }

    private fun collectReading(
        db: SupportSQLiteDatabase,
        year: Int,
        startAt: Long,
        asOf: Long,
    ): LocalReadingStats? {
        val novel = collectNovelReading(db, year, startAt, asOf)
        val comic = collectComicReading(db, startAt, asOf)
        if (novel == null && comic == null) return null
        return LocalReadingStats(novel = novel, comic = comic)
    }

    private fun collectNovelReading(
        db: SupportSQLiteDatabase,
        year: Int,
        startAt: Long,
        asOf: Long,
    ): LocalNovelReadingStats? {
        val tz = TimeZone.getDefault()
        val calStart = Calendar.getInstance(tz).apply {
            clear()
            set(year, Calendar.JANUARY, 1, 0, 0, 0)
        }
        val calEnd = Calendar.getInstance(tz).apply {
            clear()
            set(year + 1, Calendar.JANUARY, 1, 0, 0, 0)
        }
        val startEpochDay = ((calStart.timeInMillis + tz.getOffset(calStart.timeInMillis)) / DAY_MS).toInt()
        val endEpochDayExclusive = ((calEnd.timeInMillis + tz.getOffset(calEnd.timeInMillis)) / DAY_MS).toInt()

        var totalDurationMs = 0L
        var totalCharsRead = 0L
        var totalFlips = 0L
        var streak = 0
        var longestStreak = 0
        var prevDay = Int.MIN_VALUE
        var busiestDay: YearInReviewDayCount? = null
        val daily = mutableListOf<YearInReviewDayCount>()

        db.query(
            SimpleSQLiteQuery(
                """
                SELECT dayEpoch, durationMs, charsRead, flipCount
                FROM novel_daily_reading_stats_table
                WHERE dayEpoch >= ? AND dayEpoch < ? AND (durationMs > 0 OR charsRead > 0 OR flipCount > 0)
                ORDER BY dayEpoch ASC
                """.trimIndent(),
                arrayOf<Any>(startEpochDay, endEpochDayExclusive),
            ),
        ).use { c ->
            while (c.moveToNext()) {
                val day = c.getInt(0)
                val dur = c.getLong(1).coerceAtLeast(0L)
                val chars = c.getLong(2).coerceAtLeast(0L)
                val flips = c.getLong(3).coerceAtLeast(0L)
                totalDurationMs += dur
                totalCharsRead += chars
                totalFlips += flips
                streak = if (day - prevDay == 1) streak + 1 else 1
                if (streak > longestStreak) longestStreak = streak
                prevDay = day
                val minutes = ((dur + 30_000L) / 60_000L).toInt().coerceAtLeast(1)
                val dateStr = epochDayToIsoDate(day)
                daily += YearInReviewDayCount(date = dateStr, count = minutes)
                if (busiestDay == null || minutes > busiestDay.count) {
                    busiestDay = YearInReviewDayCount(date = dateStr, count = minutes)
                }
            }
        }

        var novelsOpened = 0
        var novelsCompleted = 0
        var totalOpens = 0
        var fallbackDuration = 0L
        var fallbackChars = 0L
        var fallbackFlips = 0L
        db.query(
            SimpleSQLiteQuery(
                """
                SELECT COUNT(*),
                       COALESCE(SUM(CASE WHEN completed != 0 THEN 1 ELSE 0 END), 0),
                       COALESCE(SUM(openCount), 0),
                       COALESCE(SUM(totalDurationMs), 0),
                       COALESCE(SUM(totalCharsRead), 0),
                       COALESCE(SUM(totalFlips), 0)
                FROM novel_reading_stats_table
                WHERE lastReadTime >= ? AND lastReadTime < ?
                """.trimIndent(),
                arrayOf<Any>(startAt, asOf),
            ),
        ).use { c ->
            if (c.moveToFirst()) {
                novelsOpened = c.getInt(0)
                novelsCompleted = c.getInt(1)
                totalOpens = c.getInt(2)
                fallbackDuration = c.getLong(3)
                fallbackChars = c.getLong(4)
                fallbackFlips = c.getLong(5)
            }
        }

        if (totalDurationMs == 0L) totalDurationMs = fallbackDuration
        if (totalCharsRead == 0L) totalCharsRead = fallbackChars
        if (totalFlips == 0L) totalFlips = fallbackFlips

        var topNovelId: Long? = null
        var topNovelDuration = 0L
        var topNovelChars = 0L
        db.query(
            SimpleSQLiteQuery(
                """
                SELECT novelId, totalDurationMs, totalCharsRead
                FROM novel_reading_stats_table
                WHERE lastReadTime >= ? AND lastReadTime < ? AND totalDurationMs > 0
                ORDER BY totalDurationMs DESC, totalCharsRead DESC, novelId ASC
                LIMIT 1
                """.trimIndent(),
                arrayOf<Any>(startAt, asOf),
            ),
        ).use { c ->
            if (c.moveToFirst()) {
                topNovelId = c.getLong(0)
                topNovelDuration = c.getLong(1)
                topNovelChars = c.getLong(2)
            }
        }

        val bookmarksInYear = queryScalarInt(
            db,
            "SELECT COUNT(*) FROM novel_bookmark_table WHERE createdTime >= ? AND createdTime < ?",
            arrayOf(startAt, asOf),
        )
        var annotationsInYear = 0
        var notesInYear = 0
        db.query(
            SimpleSQLiteQuery(
                """
                SELECT COUNT(*),
                       COALESCE(SUM(CASE WHEN TRIM(note) != '' THEN 1 ELSE 0 END), 0)
                FROM novel_annotation_table
                WHERE createdTime >= ? AND createdTime < ?
                """.trimIndent(),
                arrayOf<Any>(startAt, asOf),
            ),
        ).use { c ->
            if (c.moveToFirst()) {
                annotationsInYear = c.getInt(0)
                notesInYear = c.getInt(1)
            }
        }

        if (daily.isEmpty() && novelsOpened == 0 && bookmarksInYear == 0 && annotationsInYear == 0) {
            return null
        }
        return LocalNovelReadingStats(
            totalDurationMs = totalDurationMs,
            totalCharsRead = totalCharsRead,
            totalFlips = totalFlips,
            activeDays = daily.size,
            longestStreak = longestStreak,
            busiestDay = busiestDay,
            daily = daily,
            novelsOpened = novelsOpened,
            novelsCompleted = novelsCompleted,
            totalOpens = totalOpens,
            topNovelId = topNovelId,
            topNovelDurationMs = topNovelDuration,
            topNovelChars = topNovelChars,
            bookmarksInYear = bookmarksInYear,
            annotationsInYear = annotationsInYear,
            notesInYear = notesInYear,
        )
    }

    private fun collectComicReading(
        db: SupportSQLiteDatabase,
        startAt: Long,
        asOf: Long,
    ): LocalComicReadingStats? {
        var opened = 0
        var completed = 0
        var duration = 0L
        var flips = 0L
        var opens = 0
        db.query(
            SimpleSQLiteQuery(
                """
                SELECT COUNT(*),
                       COALESCE(SUM(CASE WHEN completed != 0 THEN 1 ELSE 0 END), 0),
                       COALESCE(SUM(totalDurationMs), 0),
                       COALESCE(SUM(totalFlips), 0),
                       COALESCE(SUM(openCount), 0)
                FROM comic_reading_stats_table
                WHERE lastReadTime >= ? AND lastReadTime < ?
                """.trimIndent(),
                arrayOf<Any>(startAt, asOf),
            ),
        ).use { c ->
            if (c.moveToFirst()) {
                opened = c.getInt(0)
                completed = c.getInt(1)
                duration = c.getLong(2)
                flips = c.getLong(3)
                opens = c.getInt(4)
            }
        }
        var topComicId: Long? = null
        var topComicDuration = 0L
        db.query(
            SimpleSQLiteQuery(
                """
                SELECT illustId, totalDurationMs
                FROM comic_reading_stats_table
                WHERE lastReadTime >= ? AND lastReadTime < ? AND totalDurationMs > 0
                ORDER BY totalDurationMs DESC, totalFlips DESC, illustId ASC
                LIMIT 1
                """.trimIndent(),
                arrayOf<Any>(startAt, asOf),
            ),
        ).use { c ->
            if (c.moveToFirst()) {
                topComicId = c.getLong(0)
                topComicDuration = c.getLong(1)
            }
        }
        val bookmarksInYear = queryScalarInt(
            db,
            "SELECT COUNT(*) FROM comic_bookmark_table WHERE createdTime >= ? AND createdTime < ?",
            arrayOf(startAt, asOf),
        )
        if (opened == 0 && bookmarksInYear == 0) return null
        return LocalComicReadingStats(
            comicsOpened = opened,
            comicsCompleted = completed,
            totalDurationMs = duration,
            totalFlips = flips,
            totalOpens = opens,
            topComicId = topComicId,
            topComicDurationMs = topComicDuration,
            bookmarksInYear = bookmarksInYear,
        )
    }

    private fun collectDownloads(
        db: SupportSQLiteDatabase,
        startAt: Long,
        asOf: Long,
        checkActive: () -> Unit = {},
    ): LocalDownloadStats? {
        val limit = 50_000
        val byHour = IntArray(24)
        val byMonth = IntArray(12)
        val byDay = linkedMapOf<Int, Int>()
        val works = HashSet<Long>()
        var totalFiles = 0
        var truncated = false
        val cal = Calendar.getInstance(SHANGHAI_TZ)

        db.query(
            SimpleSQLiteQuery(
                """
                SELECT downloadTime, illustId
                FROM illust_download_table
                WHERE downloadTime >= ? AND downloadTime < ?
                ORDER BY downloadTime DESC
                LIMIT ?
                """.trimIndent(),
                arrayOf<Any>(startAt, asOf, limit + 1),
            ),
        ).use { c ->
            while (c.moveToNext()) {
                if ((totalFiles and 0xFF) == 0) checkActive()
                if (totalFiles >= limit) {
                    truncated = true
                    break
                }
                totalFiles++
                val ts = c.getLong(0)
                val illustId = c.getLong(1)
                if (illustId > 0L) works.add(illustId)
                cal.timeInMillis = ts
                byHour[cal.get(Calendar.HOUR_OF_DAY)]++
                byMonth[cal.get(Calendar.MONTH)]++
                val day = ((ts + SHANGHAI_OFFSET_MS) / DAY_MS).toInt()
                byDay[day] = (byDay[day] ?: 0) + 1
            }
        }

        if (totalFiles == 0) return null
        val sortedDays = byDay.keys.sorted()
        var streak = 0
        var longestStreak = 0
        var prevDay = Int.MIN_VALUE
        var busiestDay: YearInReviewDayCount? = null
        for (day in sortedDays) {
            val count = byDay[day] ?: 0
            streak = if (day - prevDay == 1) streak + 1 else 1
            if (streak > longestStreak) longestStreak = streak
            prevDay = day
            if (busiestDay == null || count > busiestDay.count) {
                busiestDay = YearInReviewDayCount(epochDayToIsoDate(day), count)
            }
        }
        val peakHour = byHour.indices.maxByOrNull { byHour[it] }
        return LocalDownloadStats(
            totalFiles = totalFiles,
            distinctWorks = works.size,
            activeDays = sortedDays.size,
            longestStreak = longestStreak,
            busiestDay = busiestDay,
            busiestHour = peakHour,
            byHour = byHour.toList(),
            byMonth = byMonth.toList(),
            truncated = truncated,
        )
    }

    private fun collectHabits(
        db: SupportSQLiteDatabase,
        chatDb: SupportSQLiteDatabase?,
        uid: Long,
        startAt: Long,
        asOf: Long,
    ): LocalHabitsStats? {
        var searchesInYear = 0
        var keywordSearches = 0
        var idSearches = 0
        var urlSearches = 0
        val searchDays = HashSet<Int>()
        db.query(
            SimpleSQLiteQuery(
                """
                SELECT searchTime, searchType
                FROM search_table
                WHERE searchTime >= ? AND searchTime < ?
                """.trimIndent(),
                arrayOf<Any>(startAt, asOf),
            ),
        ).use { c ->
            while (c.moveToNext()) {
                searchesInYear++
                val ts = c.getLong(0)
                val type = c.getInt(1)
                searchDays.add(((ts + SHANGHAI_OFFSET_MS) / DAY_MS).toInt())
                when (type) {
                    SearchTypeUtil.SEARCH_TYPE_DB_KEYWORD,
                    SearchTypeUtil.SEARCH_TYPE_DB_USERKEYWORD -> keywordSearches++
                    SearchTypeUtil.SEARCH_TYPE_DB_ILLUSTSID,
                    SearchTypeUtil.SEARCH_TYPE_DB_USERID,
                    SearchTypeUtil.SEARCH_TYPE_DB_NOVELID -> idSearches++
                    SearchTypeUtil.SEARCH_TYPE_DB_URL -> urlSearches++
                }
            }
        }

        val pinnedKeywords = mutableListOf<String>()
        var pinnedQueriesCount = 0
        db.query(
            SimpleSQLiteQuery("SELECT keyword FROM search_table WHERE pinned = 1 ORDER BY searchTime DESC"),
        ).use { c ->
            while (c.moveToNext()) {
                pinnedQueriesCount++
                if (pinnedKeywords.size < 8) {
                    c.getString(0)?.trim()?.takeIf(String::isNotBlank)?.let(pinnedKeywords::add)
                }
            }
        }

        val watchLaterIllusts = queryScalarInt(
            db,
            "SELECT COUNT(*) FROM general_table WHERE recordType = ?",
            arrayOf(RecordType.WATCH_LATER),
        )
        val watchLaterNovels = queryScalarInt(
            db,
            "SELECT COUNT(*) FROM general_table WHERE recordType = ?",
            arrayOf(RecordType.WATCH_LATER_NOVEL),
        )
        val pinnedUsers = queryScalarInt(
            db,
            "SELECT COUNT(*) FROM general_table WHERE recordType = ?",
            arrayOf(RecordType.PINNED_USER),
        )

        var mutedTags = 0
        var mutedWorks = 0
        var mutedUsers = 0
        db.query(SimpleSQLiteQuery("SELECT type, COUNT(*) FROM tag_mute_table GROUP BY type")).use { c ->
            while (c.moveToNext()) {
                when (c.getInt(0)) {
                    0 -> mutedTags = c.getInt(1)
                    1, 2 -> mutedWorks += c.getInt(1)
                    3, 4 -> mutedUsers += c.getInt(1)
                }
            }
        }

        val synonymTargets = queryScalarInt(db, "SELECT COUNT(*) FROM synonym_target_table")
        val synonymAliases = queryScalarInt(db, "SELECT COUNT(*) FROM synonym_tag_table")

        var localIllustHistory = queryScalarInt(
            db,
            "SELECT COUNT(*) FROM general_table WHERE recordType = ? AND updatedTime >= ? AND updatedTime < ?",
            arrayOf(RecordType.VIEW_ILLUST_HISTORY, startAt, asOf),
        )
        var localNovelHistory = queryScalarInt(
            db,
            "SELECT COUNT(*) FROM general_table WHERE recordType = ? AND updatedTime >= ? AND updatedTime < ?",
            arrayOf(RecordType.VIEW_NOVEL_HISTORY, startAt, asOf),
        )
        val localUserHistory = queryScalarInt(
            db,
            "SELECT COUNT(*) FROM general_table WHERE recordType = ? AND updatedTime >= ? AND updatedTime < ?",
            arrayOf(RecordType.VIEW_USER_HISTORY, startAt, asOf),
        )
        if (localIllustHistory == 0 && localNovelHistory == 0) {
            db.query(
                SimpleSQLiteQuery(
                    "SELECT type, COUNT(*) FROM illust_table WHERE time >= ? AND time < ? GROUP BY type",
                    arrayOf<Any>(startAt, asOf),
                ),
            ).use { c ->
                while (c.moveToNext()) {
                    if (c.getInt(0) == 1) {
                        localNovelHistory = c.getInt(1)
                    } else {
                        localIllustHistory = c.getInt(1)
                    }
                }
            }
        }
        val localHistoryInYear = localIllustHistory + localNovelHistory + localUserHistory

        var chatMessagesSent = 0
        var chatWorksShared = 0
        val chatDays = HashSet<Int>()
        val chatRooms = HashSet<String>()
        if (chatDb != null && uid > 0L) {
            runCatching {
                chatDb.query(
                    SimpleSQLiteQuery(
                        """
                        SELECT room, illust_id, ts
                        FROM chat_messages
                        WHERE uid = ? AND ts >= ? AND ts < ? AND state = 'Delivered'
                        """.trimIndent(),
                        arrayOf<Any>(uid, startAt, asOf),
                    ),
                ).use { c ->
                    while (c.moveToNext()) {
                        chatMessagesSent++
                        c.getString(0)?.let(chatRooms::add)
                        if (!c.isNull(1) && c.getLong(1) > 0L) chatWorksShared++
                        chatDays.add(((c.getLong(2) + SHANGHAI_OFFSET_MS) / DAY_MS).toInt())
                    }
                }
            }
        }

        val hasAny = searchesInYear > 0 || pinnedQueriesCount > 0 || watchLaterIllusts > 0 ||
            watchLaterNovels > 0 || pinnedUsers > 0 || mutedTags > 0 || mutedWorks > 0 ||
            mutedUsers > 0 || synonymTargets > 0 || localHistoryInYear > 0 || chatMessagesSent > 0
        if (!hasAny) return null

        return LocalHabitsStats(
            searchesInYear = searchesInYear,
            pinnedQueriesCount = pinnedQueriesCount,
            keywordSearches = keywordSearches,
            idSearches = idSearches,
            urlSearches = urlSearches,
            searchActiveDays = searchDays.size,
            pinnedKeywords = pinnedKeywords,
            watchLaterIllusts = watchLaterIllusts,
            watchLaterNovels = watchLaterNovels,
            pinnedUsers = pinnedUsers,
            mutedTags = mutedTags,
            mutedWorks = mutedWorks,
            mutedUsers = mutedUsers,
            synonymTargets = synonymTargets,
            synonymAliases = synonymAliases,
            localHistoryInYear = localHistoryInYear,
            localIllustHistory = localIllustHistory,
            localNovelHistory = localNovelHistory,
            localUserHistory = localUserHistory,
            chatMessagesSent = chatMessagesSent,
            chatWorksShared = chatWorksShared,
            chatActiveDays = chatDays.size,
            chatRooms = chatRooms.size,
        )
    }

    private fun queryScalarInt(
        db: SupportSQLiteDatabase,
        sql: String,
        args: Array<Any> = emptyArray(),
    ): Int = db.query(SimpleSQLiteQuery(sql, args)).use { c: Cursor ->
        if (c.moveToFirst()) c.getInt(0) else 0
    }

    companion object {
        private const val DAY_MS = 86_400_000L
        private const val SHANGHAI_OFFSET_MS = 8L * 3_600_000L
        private val SHANGHAI_TZ: TimeZone = TimeZone.getTimeZone("Asia/Shanghai")

        internal fun epochDayToIsoDate(epochDay: Int): String {
            val cal = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
                timeInMillis = epochDay.toLong() * DAY_MS
            }
            val y = cal.get(Calendar.YEAR)
            val m = cal.get(Calendar.MONTH) + 1
            val d = cal.get(Calendar.DAY_OF_MONTH)
            return "%04d-%02d-%02d".format(y, m, d)
        }

        internal fun deduplicateTagsByLabel(tags: List<YearInReviewTag>, limit: Int): List<YearInReviewTag> {
            val merged = LinkedHashMap<String, YearInReviewTag>()
            for (tag in tags) {
                val label = tag.displayLabel().trim()
                if (label.isEmpty()) continue
                val key = label.lowercase(java.util.Locale.ROOT)
                val existing = merged[key]
                if (existing == null) {
                    merged[key] = tag
                } else {
                    merged[key] = existing.copy(works = existing.works + tag.works)
                }
            }
            return merged.values.sortedByDescending { it.works }.take(limit)
        }
    }
}
