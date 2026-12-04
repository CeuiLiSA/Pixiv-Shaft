package ceui.pixiv.ui.synonym

import androidx.lifecycle.LiveData
import androidx.lifecycle.MutableLiveData
import ceui.pixiv.db.synonym.SynonymDao
import ceui.pixiv.db.synonym.SynonymTagEntity
import ceui.pixiv.db.synonym.SynonymTargetEntity
import ceui.pixiv.db.synonym.TargetWithSynonyms
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SynonymDictViewModelTest {

    private val mainDispatcher = StandardTestDispatcher()

    @Before
    fun setUp() {
        Dispatchers.setMain(mainDispatcher)
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `displayItems starts collapsed, expands on toggle, and filters by target, synonym, or remark`() = runTest(mainDispatcher) {
        val evaTarget = SynonymTargetEntity(id = 1L, name = "EVA", createdAt = 1L, lastUsedAt = 1L)
        val evaSyn1 = SynonymTagEntity(id = 11L, targetId = 1L, name = "Evangelion", remark = "新世纪福音战士", createdAt = 1L)
        val evaSyn2 = SynonymTagEntity(id = 12L, targetId = 1L, name = "エヴァ", remark = null, createdAt = 2L)
        val mikuTarget = SynonymTargetEntity(id = 2L, name = "初音未来", createdAt = 2L, lastUsedAt = 2L)
        val mikuSyn = SynonymTagEntity(id = 21L, targetId = 2L, name = "HatsuneMiku", remark = "Vocaloid", createdAt = 3L)

        val entriesFlow = MutableStateFlow(
            listOf(
                TargetWithSynonyms(evaTarget, listOf(evaSyn1, evaSyn2)),
                TargetWithSynonyms(mikuTarget, listOf(mikuSyn)),
            ),
        )
        val vm = SynonymDictViewModel(FakeSynonymDao(entriesFlow), mainDispatcher)

        // Before the first DB emission completes, displayItems stays null so emptyView does not flash.
        assertNull(vm.displayItems.value)

        val displayJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.displayItems.collect {}
        }
        val countJob = backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) {
            vm.totalCount.collect {}
        }
        advanceUntilIdle()

        assertEquals(2 to 3, vm.totalCount.value)
        val initialItems = requireNotNull(vm.displayItems.value)
        assertEquals(2, initialItems.size)
        assertTrue(initialItems.all { it is SynonymDictViewModel.DictItem.Target && !it.expanded })

        vm.toggleExpanded(1L)
        advanceUntilIdle()
        assertEquals(
            listOf(
                SynonymDictViewModel.DictItem.Target(evaTarget, 2, expanded = true),
                SynonymDictViewModel.DictItem.Synonym(evaSyn1),
                SynonymDictViewModel.DictItem.Synonym(evaSyn2),
                SynonymDictViewModel.DictItem.Target(mikuTarget, 1, expanded = false),
            ),
            vm.displayItems.value,
        )

        // Remark hit expands target and shows only matching synonym.
        vm.searchQuery.value = "福音"
        advanceUntilIdle()
        assertEquals(
            listOf(
                SynonymDictViewModel.DictItem.Target(evaTarget, 2, expanded = true),
                SynonymDictViewModel.DictItem.Synonym(evaSyn1),
            ),
            vm.displayItems.value,
        )

        // Target hit expands target and shows all its synonyms.
        vm.searchQuery.value = "eva"
        advanceUntilIdle()
        assertEquals(
            listOf(
                SynonymDictViewModel.DictItem.Target(evaTarget, 2, expanded = true),
                SynonymDictViewModel.DictItem.Synonym(evaSyn1),
                SynonymDictViewModel.DictItem.Synonym(evaSyn2),
            ),
            vm.displayItems.value,
        )

        assertFalse(vm.jumpToNovel.value)
        assertFalse(vm.jumpToPrivate.value)
        displayJob.cancel()
        countJob.cancel()
    }

    private class FakeSynonymDao(
        private val flow: MutableStateFlow<List<TargetWithSynonyms>>,
    ) : SynonymDao {
        override fun getAllWithSynonymsLive(): LiveData<List<TargetWithSynonyms>> = MutableLiveData(flow.value)
        override fun observeAllWithSynonyms(): Flow<List<TargetWithSynonyms>> = flow
        override fun getAllWithSynonyms(): List<TargetWithSynonyms> = flow.value
        override fun getTargetByName(name: String): SynonymTargetEntity? = null
        override fun getTargetById(id: Long): SynonymTargetEntity? = null
        override fun getSynonymsByName(name: String): List<SynonymTagEntity> = emptyList()
        override fun getSynonymsOfTarget(targetId: Long): List<SynonymTagEntity> = emptyList()
        override fun getRecentTargets(limit: Int): List<SynonymTargetEntity> = emptyList()
        override fun countTargets(): Int = flow.value.size
        override fun insertTarget(target: SynonymTargetEntity): Long = 0L
        override fun renameTarget(targetId: Long, newName: String) = Unit
        override fun touchTarget(targetId: Long, ts: Long) = Unit
        override fun deleteTargetOnly(targetId: Long) = Unit
        override fun deleteSynonymsOfTarget(targetId: Long) = Unit
        override fun insertSynonym(synonym: SynonymTagEntity): Long = 0L
        override fun updateSynonym(id: Long, newName: String, remark: String?) = Unit
        override fun updateSynonymRemark(id: Long, remark: String?) = Unit
        override fun moveSynonymToTarget(id: Long, newTargetId: Long) = Unit
        override fun deleteSynonymById(id: Long) = Unit
        override fun deleteSynonymsByIds(ids: List<Long>) = Unit
        override fun deleteAllTargets() = Unit
        override fun deleteAllSynonyms() = Unit
    }
}
