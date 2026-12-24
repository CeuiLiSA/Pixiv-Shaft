package ceui.pixiv.ui.detail

import ceui.loxia.User
import ceui.pixiv.api.model.COMMENT_ACCESS_CONTROL_DISABLED
import ceui.pixiv.api.model.COMMENT_ACCESS_CONTROL_ENABLED
import ceui.pixiv.api.model.Comment
import ceui.pixiv.api.model.CommentResponse
import ceui.pixiv.api.model.PIXIV_OFFICIAL_USER_ID
import ceui.pixiv.api.model.Stamp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtworkCommentPreviewTest {

    @Test
    fun `older preview response keeps locally acknowledged comments first`() {
        val local = comment(30L)
        val loaded = listOf(comment(20L), comment(10L))

        val merged = commentsItem()
            .prepend(local)
            .withComments(loaded)
            .comments.orEmpty()

        assertEquals(listOf(30L, 20L, 10L), merged.map { it.id })
    }

    @Test
    fun `preview merge orders newest local comment first and removes server duplicates`() {
        val olderLocal = comment(20L)
        val newerLocal = comment(30L)
        val loaded = listOf(comment(30L), comment(10L))

        val merged = commentsItem()
            .prepend(olderLocal)
            .prepend(newerLocal)
            .withComments(loaded)
            .comments.orEmpty()

        assertEquals(listOf(30L, 20L, 10L), merged.map { it.id })
    }

    @Test
    fun `disabled comments item is not loading and toggles cleanly`() {
        val disabled = commentsItem().copy(commentsDisabled = true)
        assertFalse(disabled.isLoading)
        assertSame(disabled, disabled.withCommentsDisabled(true))

        val fromLoading = commentsItem().withCommentsDisabled(true)
        assertTrue(fromLoading.commentsDisabled)
        assertTrue(fromLoading.fetched)
        assertFalse(fromLoading.isLoading)
        assertEquals(emptyList<Comment>(), fromLoading.comments)

        val reenabled = fromLoading.withCommentsDisabled(false)
        assertFalse(reenabled.commentsDisabled)
        assertFalse(reenabled.fetched)
        assertNull(reenabled.comments)
        assertTrue(reenabled.isLoading)
    }

    @Test
    fun `disabled comment response strips pixiv official placeholder but keeps real comments`() {
        val placeholder = Comment(
            id = 15L,
            comment = "この作品は作者によりコメントがオフにされています。",
            user = User(id = PIXIV_OFFICIAL_USER_ID, name = "pixiv事務局"),
        )
        val userComment = comment(101L)

        val disabledOnlyPlaceholder = CommentResponse(
            comments = listOf(placeholder),
            comment_access_control = COMMENT_ACCESS_CONTROL_DISABLED,
        )
        assertTrue(disabledOnlyPlaceholder.isCommentsDisabled)
        assertTrue(disabledOnlyPlaceholder.visibleComments().isEmpty())

        val disabledWithReal = CommentResponse(
            comments = listOf(placeholder, userComment),
            comment_access_control = COMMENT_ACCESS_CONTROL_DISABLED,
        )
        assertEquals(listOf(101L), disabledWithReal.visibleComments().map { it.id })

        val enabledWithOfficial = CommentResponse(
            comments = listOf(placeholder, Comment(id = 16L, stamp = Stamp(1L), user = User(id = PIXIV_OFFICIAL_USER_ID))),
            comment_access_control = COMMENT_ACCESS_CONTROL_ENABLED,
        )
        assertFalse(enabledWithOfficial.isCommentsDisabled)
        assertEquals(listOf(15L, 16L), enabledWithOfficial.visibleComments().map { it.id })
    }

    private fun commentsItem() = ArtworkCommentsItem(
        illustId = 1,
        illustTitle = "title",
        illustAuthorId = 2,
    )

    private fun comment(id: Long) = Comment(id = id, user = User(id = id))
}
