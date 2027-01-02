package ceui.pixiv.snapshot

import android.os.Parcelable
import ceui.pixiv.db.mirror.AgeFilter
import ceui.pixiv.db.mirror.BooleanQueryParser
import ceui.pixiv.db.mirror.BooleanQueryResult
import ceui.pixiv.db.mirror.PageFilter
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.random.Random
import kotlinx.parcelize.Parcelize

internal enum class SnapshotIdField { WORK, AUTHOR }

internal enum class SnapshotSort { NEWEST, OLDEST, LARGEST, SMALLEST, RANDOM }

internal enum class SnapshotSource { ANY, FORMAL, AUTO }

@Parcelize
internal data class SnapshotFilters(
    val sort: SnapshotSort = SnapshotSort.NEWEST,
    val source: SnapshotSource = SnapshotSource.ANY,
    val workTypes: Set<String> = emptySet(),
    val orientations: Set<Int> = emptySet(),
    val age: AgeFilter = AgeFilter.ANY,
    val pages: PageFilter = PageFilter.ANY,
    val savedYear: Int? = null,
    val minimumBytes: Long = 0,
    val hasOriginal: Boolean = false,
    val hasComments: Boolean = false,
    val randomSeed: Long = 0,
) : Parcelable {
    val activeCount: Int
        get() = listOf(
            source != SnapshotSource.ANY,
            workTypes.isNotEmpty(), orientations.isNotEmpty(),
            age != AgeFilter.ANY, pages != PageFilter.ANY,
            savedYear != null, minimumBytes != 0L, hasOriginal, hasComments,
        ).count { it }

    fun restrict(cards: List<SnapshotCard>): List<SnapshotCard> {
        val yearRange = savedYear?.let { year ->
            val zone = ZoneId.systemDefault()
            val start = LocalDate.of(year, 1, 1)
            start.atStartOfDay(zone).toInstant().toEpochMilli() until
                start.plusYears(1).atStartOfDay(zone).toInstant().toEpochMilli()
        }
        return cards.filter { card ->
            (workTypes.isEmpty() || card.type in workTypes) &&
                (orientations.isEmpty() || card.orientation in orientations) &&
                matchesSource(card) && matchesAge(card) && matchesPages(card) &&
                (yearRange == null || card.createdAt in yearRange) &&
                card.totalSize >= minimumBytes &&
                (!hasOriginal || card.originalCoverage != SnapshotOriginalCoverage.NONE) &&
                (!hasComments || card.includeComments)
        }
    }

    fun withSort(value: SnapshotSort): SnapshotFilters =
        copy(sort = value, randomSeed = if (value == SnapshotSort.RANDOM) Random.nextLong() else randomSeed)

    fun order(cards: List<SnapshotCard>): List<SnapshotCard> = when (sort) {
        SnapshotSort.NEWEST -> cards
        SnapshotSort.OLDEST -> cards.sortedBy { it.createdAt }
        SnapshotSort.LARGEST -> cards.sortedByDescending { it.totalSize }
        SnapshotSort.SMALLEST -> cards.sortedBy { it.totalSize }
        SnapshotSort.RANDOM -> cards.shuffled(Random(randomSeed))
    }

    private fun matchesSource(card: SnapshotCard) = when (source) {
        SnapshotSource.ANY -> true
        SnapshotSource.FORMAL -> !card.isAuto
        SnapshotSource.AUTO -> card.isAuto
    }

    private fun matchesAge(card: SnapshotCard) = when (age) {
        AgeFilter.ANY -> true
        AgeFilter.ALL_AGES -> card.xRestrict == 0
        AgeFilter.R18 -> card.xRestrict == 1
        AgeFilter.R18G -> card.xRestrict == 2
    }

    private fun matchesPages(card: SnapshotCard) = when (pages) {
        PageFilter.ANY -> true
        PageFilter.SINGLE_PAGE -> card.pageCount == 1
        PageFilter.MULTI_PAGE -> (card.pageCount ?: 0) > 1
    }
}

internal fun SnapshotCard.savedYear(): Int? =
    createdAt.takeIf { it > 0 }?.let { Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault()).year }

internal data class SnapshotSearch(
    val text: String = "",
    val idField: SnapshotIdField? = null,
    val filters: SnapshotFilters = SnapshotFilters(),
) {
    private val numeric = text.isNotEmpty() && text.all(Char::isDigit)
    private val parsed = if (numeric) BooleanQueryResult.Empty else BooleanQueryParser.parse(text)
    val queryError get() = (parsed as? BooleanQueryResult.Invalid)?.error
    val activeConditionCount get() = filters.activeCount + if (text.isNotEmpty()) 1 else 0
    val hasConditions get() = activeConditionCount > 0

    fun clearConditions() = SnapshotSearch(filters = SnapshotFilters(sort = filters.sort, randomSeed = filters.randomSeed))

    fun filter(cards: List<SnapshotCard>): SnapshotSearchResult {
        val candidates = if (filters.activeCount == 0) cards else filters.restrict(cards)
        val result = when {
            text.isEmpty() -> SnapshotSearchResult(candidates)
            numeric -> matchId(candidates)
            else -> matchText(candidates)
        }
        return result.copy(cards = filters.order(result.cards))
    }

    private fun matchText(cards: List<SnapshotCard>): SnapshotSearchResult {
        val expression = (parsed as? BooleanQueryResult.Parsed)?.expr ?: return SnapshotSearchResult(emptyList())
        return SnapshotSearchResult(
            cards.filter { card ->
                expression.evaluate { term ->
                    card.title?.contains(term, ignoreCase = true) == true ||
                        card.authorName?.contains(term, ignoreCase = true) == true
                }
            },
        )
    }

    private fun matchId(cards: List<SnapshotCard>): SnapshotSearchResult {
        val id = text.toLongOrNull()?.takeIf { it > 0 } ?: return SnapshotSearchResult(emptyList())
        val byWork = cards.filter { it.illustId == id }
        val byAuthor = cards.filter { it.authorId == id }
        val ambiguous = byWork.isNotEmpty() && byAuthor.isNotEmpty() && byWork != byAuthor
        val matches = when (idField) {
            SnapshotIdField.WORK -> byWork
            SnapshotIdField.AUTHOR -> byAuthor
            null -> if (ambiguous) cards.filter { it.illustId == id || it.authorId == id } else byWork.ifEmpty { byAuthor }
        }
        return SnapshotSearchResult(matches, ambiguous)
    }
}

internal data class SnapshotSearchResult(
    val cards: List<SnapshotCard>,
    val ambiguousId: Boolean = false,
)
