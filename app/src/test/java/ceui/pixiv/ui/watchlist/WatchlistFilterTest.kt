package ceui.pixiv.ui.watchlist

import ceui.loxia.User
import ceui.pixiv.api.model.WatchlistSeries
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchlistFilterTest {

    private val normalManga = WatchlistSeries(
        id = 101L,
        title = "Starlight Journey",
        url = "https://example.com/cover.jpg",
        user = User(id = 11L, name = "AliceAuthor"),
    )

    private val maskedSeries = WatchlistSeries(
        id = 202L,
        title = "",
        url = null,
        mask_text = "该系列已被作者删除或设为私密",
        user = User(id = 0L, name = ""),
    )

    @Test
    fun matchesWatchlistFilter_handlesTitleAuthorAndMaskText() {
        assertTrue(normalManga.matchesWatchlistFilter(WatchlistFilterState()))
        assertTrue(normalManga.matchesWatchlistFilter(WatchlistFilterState(query = "starlight")))
        assertTrue(normalManga.matchesWatchlistFilter(WatchlistFilterState(query = "alice")))
        assertFalse(normalManga.matchesWatchlistFilter(WatchlistFilterState(query = "bob")))

        assertTrue(maskedSeries.matchesWatchlistFilter(WatchlistFilterState(query = "私密")))
        assertFalse(maskedSeries.matchesWatchlistFilter(WatchlistFilterState(query = "alice")))
    }

    @Test
    fun matchesWatchlistFilter_onlyInvalidFiltersOutNormalSeries() {
        val onlyInvalid = WatchlistFilterState(onlyInvalid = true)
        assertFalse(normalManga.matchesWatchlistFilter(onlyInvalid))
        assertTrue(maskedSeries.matchesWatchlistFilter(onlyInvalid))

        val combined = WatchlistFilterState(query = "删除", onlyInvalid = true)
        assertFalse(normalManga.matchesWatchlistFilter(combined))
        assertTrue(maskedSeries.matchesWatchlistFilter(combined))
    }

    @Test
    fun mergeUniqueSeries_preservesOrderAndDeduplicatesById() {
        val another = WatchlistSeries(id = 303L, title = "Another")
        val duplicate = WatchlistSeries(id = 101L, title = "Duplicate")
        val merged = mergeUniqueSeries(listOf(normalManga, maskedSeries), listOf(duplicate, another))
        assertEquals(listOf(101L, 202L, 303L), merged.map { it.id })
    }

    @Test
    fun filterViewModel_trimsQueryAndTogglesOnlyInvalid() {
        val vm = WatchlistFilterViewModel()
        vm.setQuery("  hello  ")
        assertEquals("hello", vm.state.value.query)
        assertTrue(vm.state.value.isActive)

        assertTrue(vm.toggleOnlyInvalid())
        assertTrue(vm.state.value.onlyInvalid)

        vm.setQuery("")
        assertTrue(vm.state.value.isActive)

        assertFalse(vm.toggleOnlyInvalid())
        assertFalse(vm.state.value.isActive)
    }
}
