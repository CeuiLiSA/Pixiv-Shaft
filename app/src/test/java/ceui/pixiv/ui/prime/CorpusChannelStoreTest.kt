package ceui.pixiv.ui.prime

import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CorpusChannelStoreTest {

    @Test
    fun `channels are isolated per account, preserve spaces in tags, dedupe, and survive reload`() = runTest {
        val tempDir: File = Files.createTempDirectory("corpus_channels_test").toFile()
        try {
            var currentUid = 1001L
            val store = CorpusChannelStore.createForTest(tempDir) { currentUid }

            val created = store.createChannel(
                rawName = "  My Favorites  ",
                rawTags = listOf("Blue Archive", " 初音ミク ", "Blue Archive", "invalid\u0000tag", "   "),
                excludeAi = true,
                mutedTags = emptyList(),
                checkRisk = false,
            )
            assertNotNull(created)
            assertEquals("My Favorites", created!!.name)
            assertEquals(listOf("Blue Archive", "初音ミク"), created.tags)
            assertTrue(created.excludeAi)

            // Switch account: account 2002 must not see account 1001's channels
            currentUid = 2002L
            assertTrue(store.ensureLoaded().isEmpty())

            // Reload fresh store instance for account 1001: persisted intact
            val reloaded = CorpusChannelStore.createForTest(tempDir) { 1001L }
            val loaded = reloaded.ensureLoaded()
            assertEquals(1, loaded.size)
            assertEquals("My Favorites", loaded.single().name)
            assertEquals(listOf("Blue Archive", "初音ミク"), loaded.single().tags)
            assertTrue(loaded.single().excludeAi)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `channel caps tags at 12 and supports rename, delete, and undo restore`() = runTest {
        val tempDir: File = Files.createTempDirectory("corpus_channels_ops").toFile()
        try {
            val store = CorpusChannelStore.createForTest(tempDir) { 42L }
            val fifteen = (1..15).map { "Tag $it" }
            val ch = store.createChannel("Mix", fifteen, mutedTags = emptyList(), checkRisk = false)!!
            assertEquals(CorpusChannelStore.MAX_TAGS_PER_CHANNEL, ch.tags.size)
            assertEquals("Tag 1", ch.tags.first())
            assertEquals("Tag 12", ch.tags.last())

            val renamed = store.renameChannel(ch.id, "Renamed Mix")
            assertEquals("Renamed Mix", renamed?.name)

            val deleted = store.deleteChannel(ch.id)
            assertNotNull(deleted)
            assertTrue(store.channels.value.isEmpty())

            assertTrue(store.restoreChannel(deleted!!.second, deleted.first))
            assertEquals(1, store.channels.value.size)
            assertEquals("Renamed Mix", store.channels.value.single().name)
        } finally {
            tempDir.deleteRecursively()
        }
    }
}
