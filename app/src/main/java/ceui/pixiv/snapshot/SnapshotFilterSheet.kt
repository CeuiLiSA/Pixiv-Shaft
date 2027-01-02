package ceui.pixiv.snapshot

import android.content.Context
import android.text.format.Formatter
import android.view.View
import android.widget.LinearLayout
import androidx.core.view.ViewCompat
import ceui.lisa.R
import ceui.lisa.databinding.SheetBookmarkFilterBinding
import ceui.pixiv.db.mirror.AgeFilter
import ceui.pixiv.db.mirror.BookmarkMirrorMapper
import ceui.pixiv.db.mirror.PageFilter
import ceui.pixiv.ui.library.BookmarkFilterSheet
import ceui.pixiv.ui.library.LibraryFilterViews
import ceui.pixiv.ui.library.configureLibraryFilterSurface
import com.google.android.material.bottomsheet.BottomSheetDialog

internal class SnapshotFilterSheet(
    private val context: Context,
    initialSearch: SnapshotSearch,
    private val cards: List<SnapshotCard>,
) {
    private val dialog = BottomSheetDialog(context, R.style.ThemeOverlay_App_BottomSheetDialog_EdgeToEdge)
    private val binding = SheetBookmarkFilterBinding.inflate(dialog.layoutInflater)
    private val parts = LibraryFilterViews(binding.root.context)
    private val refreshers = mutableListOf<() -> Unit>()
    private var search = initialSearch
    private val filters get() = search.filters

    fun show(toolbar: View, onChange: (SnapshotSearch) -> Unit, onDismiss: () -> Unit): BottomSheetDialog {
        dialog.setContentView(binding.root)
        ViewCompat.setAccessibilityHeading(binding.sheetTitle, true)
        parts.stylePrimaryAction(binding.applyButton)
        fun applySearch(next: SnapshotSearch) {
            if (search != next) {
                search = next
                onChange(next)
            }
            refresh()
        }
        buildSections { applySearch(search.copy(filters = it)) }
        binding.resetButton.setOnClickListener { applySearch(search.clearConditions()) }
        binding.applyButton.setOnClickListener { dialog.dismiss() }
        dialog.setOnDismissListener { onDismiss() }
        refresh()
        dialog.configureLibraryFilterSurface(toolbar)
        dialog.show()
        return dialog
    }

    private fun buildSections(update: (SnapshotFilters) -> Unit) {
        section(R.string.bookmark_filter_section_sort) {
            refreshers += parts.sortRows(
                this,
                listOf(
                    text(R.string.snapshot_sort_saved_time) to listOf(SnapshotSort.NEWEST, SnapshotSort.OLDEST),
                    text(R.string.snapshot_filter_size) to listOf(SnapshotSort.LARGEST, SnapshotSort.SMALLEST),
                    text(R.string.bookmark_chip_random) to listOf(SnapshotSort.RANDOM),
                ),
                current = { filters.sort },
                directionLabel = { text(it.directionLabel()) },
            ) { sort -> update(filters.withSort(sort)) }
        }
        section(R.string.bookmark_filter_group_works) {
            multiChoice(
                this,
                text(R.string.bookmark_filter_section_type),
                listOf(
                    "illust" to text(R.string.bookmark_filter_type_illust),
                    "manga" to text(R.string.bookmark_filter_type_manga),
                    "ugoira" to text(R.string.bookmark_filter_type_ugoira),
                ),
                SnapshotFilters::workTypes,
                update,
            ) { current, value -> current.copy(workTypes = value) }
            multiChoice(
                this,
                text(R.string.bookmark_filter_section_shape),
                listOf(
                    BookmarkMirrorMapper.ORIENTATION_LANDSCAPE to text(R.string.bookmark_filter_shape_landscape),
                    BookmarkMirrorMapper.ORIENTATION_PORTRAIT to text(R.string.bookmark_filter_shape_portrait),
                    BookmarkMirrorMapper.ORIENTATION_SQUARE to text(R.string.bookmark_filter_shape_square),
                ),
                SnapshotFilters::orientations,
                update,
            ) { current, value -> current.copy(orientations = value) }
            singleChoice(
                this,
                text(R.string.bookmark_filter_section_pages),
                listOf(
                    PageFilter.ANY to text(R.string.bookmark_filter_any),
                    PageFilter.SINGLE_PAGE to text(R.string.bookmark_filter_pages_single),
                    PageFilter.MULTI_PAGE to text(R.string.bookmark_filter_pages_multi),
                ),
                SnapshotFilters::pages,
                update,
            ) { current, value -> current.copy(pages = value) }
            singleChoice(
                this,
                text(R.string.bookmark_filter_section_age),
                listOf(
                    AgeFilter.ANY to text(R.string.bookmark_filter_any),
                    AgeFilter.ALL_AGES to text(R.string.bookmark_filter_age_all),
                    AgeFilter.R18 to text(R.string.bookmark_filter_age_r18),
                    AgeFilter.R18G to text(R.string.bookmark_filter_age_r18g),
                ),
                SnapshotFilters::age,
                update,
            ) { current, value -> current.copy(age = value) }
        }
        section(R.string.snapshot_filter_content) {
            singleChoice(
                this,
                text(R.string.snapshot_filter_source),
                listOf(
                    SnapshotSource.ANY to text(R.string.bookmark_filter_any),
                    SnapshotSource.FORMAL to text(R.string.snapshot_filter_formal),
                    SnapshotSource.AUTO to text(R.string.snapshot_filter_automatic),
                ),
                SnapshotFilters::source,
                update,
            ) { current, value -> current.copy(source = value) }
            val years = (cards.mapNotNull { it.savedYear() } + listOfNotNull(filters.savedYear)).distinct().sortedDescending()
            if (years.isNotEmpty()) {
                singleChoice(
                    this,
                    text(R.string.snapshot_filter_saved_year),
                    listOf(null to text(R.string.bookmark_filter_any)) + years.map { it to it.toString() },
                    SnapshotFilters::savedYear,
                    update,
                    scroll = true,
                ) { current, value -> current.copy(savedYear = value) }
            }
            singleChoice(
                this,
                text(R.string.snapshot_filter_size),
                listOf(0L to text(R.string.bookmark_filter_any)) + listOf(10_000_000L, 50_000_000L, 100_000_000L).map {
                    it to "≥ ${Formatter.formatShortFileSize(context, it)}"
                },
                SnapshotFilters::minimumBytes,
                update,
                preferChips = true,
            ) { current, value -> current.copy(minimumBytes = value) }
            val original = parts.switchRow(text(R.string.snapshot_filter_has_original)) {
                update(filters.copy(hasOriginal = it))
            }
            val comments = parts.switchRow(text(R.string.snapshot_include_comments)) {
                update(filters.copy(hasComments = it))
            }
            parts.row(this, title = null, control = original.first)
            parts.row(this, title = null, control = comments.first)
            refreshers += {
                original.second.isChecked = filters.hasOriginal
                comments.second.isChecked = filters.hasComments
            }
        }
    }

    private fun section(title: Int, populate: LinearLayout.() -> Unit) {
        val container = binding.sectionsContainer
        container.addView(parts.groupHeader(text(title), first = container.childCount == 0))
        container.addView(parts.group().apply(populate))
    }

    private fun <T> singleChoice(
        section: LinearLayout,
        title: CharSequence?,
        values: List<Pair<T, CharSequence>>,
        selected: (SnapshotFilters) -> T,
        update: (SnapshotFilters) -> Unit,
        scroll: Boolean = false,
        preferChips: Boolean = false,
        apply: (SnapshotFilters, T) -> SnapshotFilters,
    ) {
        val labels = values.map { it.second }
        val onSelect = { index: Int -> update(apply(filters, values[index].first)) }
        val group = if (preferChips || scroll || values.size > 4 || context.resources.configuration.fontScale >= 1.5f) {
            parts.choiceChips(labels, scroll, onSelect)
        } else {
            parts.connectedGroup(labels, onSelect = onSelect)
        }
        parts.row(section, title = title, control = group.view)
        refreshers += { group.select(values.indexOfFirst { it.first == selected(filters) }) }
    }

    private fun <T> multiChoice(
        section: LinearLayout,
        title: CharSequence,
        values: List<Pair<T, CharSequence>>,
        selected: (SnapshotFilters) -> Set<T>,
        update: (SnapshotFilters) -> Unit,
        apply: (SnapshotFilters, Set<T>) -> SnapshotFilters,
    ) {
        val flow = parts.newFlow()
        for ((value, label) in values) {
            val chip = parts.filterChip(label) {
                val current = selected(filters)
                update(apply(filters, if (value in current) current - value else current + value))
            }
            flow.addView(chip)
            refreshers += { parts.renderChip(chip, selected = value in selected(filters)) }
        }
        parts.row(section, title = title, control = flow)
    }

    private fun refresh() {
        refreshers.forEach { it() }
        val active = search.activeConditionCount
        val activeLabel = if (active == 0) {
            text(R.string.bookmark_filter_none_active)
        } else {
            context.getString(R.string.bookmark_filter_active_count, active)
        }
        val total = context.getString(R.string.bookmark_library_total_count, BookmarkFilterSheet.formatCount(cards.size))
        binding.summaryText.text = "$total · $activeLabel"
        parts.renderResetAction(binding.resetButton, search.hasConditions)
        val count = search.copy(filters = filters.copy(sort = SnapshotSort.NEWEST)).filter(cards).cards.size
        binding.applyButton.text = context.getString(R.string.snapshot_filter_show_results, BookmarkFilterSheet.formatCount(count))
    }

    private fun text(id: Int): String = context.getString(id)
}

internal fun SnapshotSort.toolbarLabel(context: Context): String {
    if (this == SnapshotSort.RANDOM) return context.getString(R.string.bookmark_sort_random)
    val key = when (this) {
        SnapshotSort.NEWEST, SnapshotSort.OLDEST -> R.string.snapshot_sort_saved_time
        else -> R.string.snapshot_filter_size
    }
    return "${context.getString(key)} · ${context.getString(directionLabel())}"
}

private fun SnapshotSort.directionLabel(): Int = when (this) {
    SnapshotSort.NEWEST -> R.string.bookmark_sort_dir_newest
    SnapshotSort.OLDEST -> R.string.bookmark_sort_dir_oldest
    SnapshotSort.LARGEST -> R.string.bookmark_sort_dir_high
    SnapshotSort.SMALLEST -> R.string.bookmark_sort_dir_low
    SnapshotSort.RANDOM -> R.string.bookmark_sort_random
}
