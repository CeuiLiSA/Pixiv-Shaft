package ceui.pixiv.ui.artlist

import android.app.Application
import android.content.Context
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.SavedStateHandle
import ceui.lisa.activities.Shaft
import ceui.lisa.model.ListIllust
import ceui.lisa.utils.Settings
import ceui.loxia.ImageUrls
import ceui.loxia.User
import ceui.pixiv.api.model.AccountResponse
import ceui.pixiv.api.model.Illust
import ceui.pixiv.cache.ObjectPool
import ceui.pixiv.community.CommunityApi
import ceui.pixiv.community.CommunityCenter
import ceui.pixiv.community.CommunityFollowPage
import ceui.pixiv.community.CommunityFollowResult
import ceui.pixiv.community.CommunityMarkReadRequest
import ceui.pixiv.community.CommunityNotificationPage
import ceui.pixiv.community.CommunityPlazaApi
import ceui.pixiv.community.CommunityUnreadSummary
import ceui.pixiv.community.UserCommunitySummary
import ceui.pixiv.plaza.PlazaCommentSummary
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.common.IllustFeedItem
import com.google.gson.Gson
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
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
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import retrofit2.Response
import java.io.IOException
import java.lang.reflect.Proxy
import javax.inject.Provider

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ArtlistDetailRequestBudgetTest {
    private val dispatcher = StandardTestDispatcher()
    private lateinit var account: MutableLiveData<AccountResponse>
    private var oldAccount: AccountResponse? = null
    private var oldSettings: Settings? = null
    private var oldGson: Gson? = null
    private var oldContext: Context? = null
    private var oldArtlistApi: ArtlistApi? = null

    @Before
    fun setUp() {
        Dispatchers.setMain(dispatcher)
        account = ReflectionHelpers.getField(SessionManager, "_loggedInAccount")
        oldAccount = account.value
        account.value = AccountResponse(
            user = User(
                id = 42L,
                name = "Viewer",
                profile_image_urls = ImageUrls(medium = "https://i.pximg.net/u/42.jpg"),
            ),
        )
        oldSettings = Shaft.sSettings
        Shaft.sSettings = Settings()
        oldGson = Shaft.sGson
        if (Shaft.sGson == null) Shaft.sGson = Gson()
        oldContext = ReflectionHelpers.getStaticField(Shaft::class.java, "sContext")
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", RuntimeEnvironment.getApplication())
        oldArtlistApi = ArtlistRepository.apiOverride
    }

    @After
    fun tearDown() {
        ArtlistRepository.apiOverride = oldArtlistApi
        account.value = oldAccount
        Shaft.sSettings = oldSettings
        Shaft.sGson = oldGson
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", oldContext)
        Dispatchers.resetMain()
    }

    private fun sampleArtlist(
        id: Long = 77L,
        uid: Long = 9001L,
        commentCount: Int = 0,
    ) = Artlist(
        id = id,
        uid = uid,
        name = "Summer Collection",
        description = "Curated",
        ownerName = "Curator",
        workCount = 2,
        saveCount = 5,
        saved = false,
        cover = null,
        commentCount = commentCount,
    )

    private fun sampleIllust(id: Long, artistId: Long = 500L) = Illust(
        id = id,
        title = "Work #$id",
        visible = true,
        is_bookmarked = true,
        user = User(
            id = artistId,
            name = "Artist$artistId",
            profile_image_urls = ImageUrls(medium = "https://i.pximg.net/u/$artistId.jpg"),
        ),
        image_urls = ImageUrls(medium = "https://i.pximg.net/w/$id.jpg"),
    )

    private fun newCommunityCenter(onUserCommunity: (Long) -> UserCommunitySummary): CommunityCenter {
        val communityApi = object : CommunityApi {
            override suspend fun userCommunity(uid: Long) = Response.success(onUserCommunity(uid))
            override suspend fun notifications(category: String, cursor: String?, limit: Int) =
                Response.success(CommunityNotificationPage())
            override suspend fun unreadNotifications() = Response.success(CommunityUnreadSummary.EMPTY)
            override suspend fun markNotificationsRead(body: CommunityMarkReadRequest) =
                Response.success(CommunityUnreadSummary.EMPTY)
        }
        val plazaApi = object : CommunityPlazaApi {
            override suspend fun follow(uid: Long, body: ceui.pixiv.community.CommunityActorMeta) =
                Response.success(CommunityFollowResult(uid = uid, following = true))
            override suspend fun unfollow(uid: Long) =
                Response.success(CommunityFollowResult(uid = uid, following = false))
            override suspend fun follows(kind: String, before: Long?, limit: Int) =
                Response.success(CommunityFollowPage())
        }
        return CommunityCenter(
            communityApiProvider = Provider { communityApi },
            communityPlazaApiProvider = Provider { plazaApi },
            sessionManager = SessionManager,
        ).apply {
            isLiteOverride = false
        }
    }

    @Test
    fun `works first page loads detail and works concurrently and never calls related`() = runTest(dispatcher) {
        val detailStarted = CompletableDeferred<Unit>()
        val worksStarted = CompletableDeferred<Unit>()
        val releaseDetail = CompletableDeferred<Unit>()
        val releaseWorks = CompletableDeferred<Unit>()
        var relatedCalls = 0

        ArtlistRepository.apiOverride = object : ArtlistApi {
            override suspend fun detail(id: Long, r18: Int): Response<Artlist> {
                detailStarted.complete(Unit)
                releaseDetail.await()
                return Response.success(sampleArtlist(id = id))
            }

            override suspend fun works(id: Long, r18: Int, artist: Long?, type: String?, tag: String?): Response<ListIllust> {
                worksStarted.complete(Unit)
                releaseWorks.await()
                return Response.success(
                    ListIllust().apply {
                        illusts = listOf(sampleIllust(1L), sampleIllust(2L))
                        next_url = null // single-page artlist
                    },
                )
            }

            override suspend fun related(id: Long, limit: Int, r18: Int): Response<ArtlistRelatedPage> {
                relatedCalls++
                return Response.success(ArtlistRelatedPage(listOf(sampleArtlist(id = 999L))))
            }

            override suspend fun lists(
                scope: String,
                before: Long?,
                r18: Int,
                contains: Long?,
                author: Long?,
                q: String?,
                groupId: Long?,
                rating: String?,
                sort: String?,
                offset: Int?,
            ) = error("unused")
            override suspend fun groups(scope: String) = error("unused")
            override suspend fun createGroup(uid: Long, body: ArtlistGroupCreate) = error("unused")
            override suspend fun updateGroup(groupId: Long, uid: Long, body: ArtlistGroupEdit) = error("unused")
            override suspend fun deleteGroup(groupId: Long, uid: Long) = error("unused")
            override suspend fun assignGroup(id: Long, uid: Long, r18: Int, body: ArtlistGroupAssign) = error("unused")
            override suspend fun discover(r18: Int, limit: Int) = error("unused")
            override suspend fun byWork(workId: Long, limit: Int, r18: Int) = error("unused")
            override suspend fun workCommunity(workId: Long, objectType: String, artlistLimit: Int, plazaLimit: Int, r18: Int) = error("unused")
            override suspend fun workIds(id: Long, r18: Int) = error("unused")
            override suspend fun nextWorks(url: String) = error("unused")
            override suspend fun create(uid: Long, body: ArtlistCreate) = error("unused")
            override suspend fun edit(id: Long, uid: Long, r18: Int, body: ArtlistEdit) = error("unused")
            override suspend fun delete(id: Long, uid: Long) = error("unused")
            override suspend fun add(id: Long, uid: Long, r18: Int, body: ArtlistAdd) = error("unused")
            override suspend fun addBatch(id: Long, uid: Long, r18: Int, body: ArtlistBatchAddRequest) = error("unused")
            override suspend fun remove(id: Long, workId: Long, uid: Long, r18: Int) = error("unused")
            override suspend fun save(id: Long, uid: Long, r18: Int, body: ArtlistSaveActor) = error("unused")
            override suspend fun unsave(id: Long, uid: Long, r18: Int) = error("unused")
        }

        val model = ArtlistModel(SavedStateHandle(mapOf(ArtlistNavigation.ID to 77L)))
        val pageDeferred = async { model.works.load(null) }
        advanceUntilIdle()

        // Both detail and works must have been launched concurrently before either finished.
        assertTrue("detail should start concurrently", detailStarted.isCompleted)
        assertTrue("works should start concurrently with detail", worksStarted.isCompleted)

        releaseDetail.complete(Unit)
        releaseWorks.complete(Unit)
        val page = pageDeferred.await()

        assertEquals("works FeedSource must never call related", 0, relatedCalls)
        assertNull(page.nextCursor)
        assertTrue(page.items.first() is ArtlistHeaderItem)
        assertEquals(2, page.items.filterIsInstance<IllustFeedItem>().size)
        assertFalse(page.items.any { it is ArtlistRelatedItem })
    }

    @Test
    fun `enrichment reuses cached profile and community, writes ObjectPool, and skips redundant commentSummary`() = runTest(dispatcher) {
        val curatorUid = 880_001L
        var communityCalls = 0
        var profileCalls = 0
        var commentSummaryCalls = 0
        var relatedCalls = 0

        ArtlistRepository.apiOverride = Proxy.newProxyInstance(
            ArtlistApi::class.java.classLoader,
            arrayOf(ArtlistApi::class.java),
        ) { _, method, _ ->
            if (method.name == "related") {
                relatedCalls++
                Response.success(ArtlistRelatedPage(emptyList()))
            } else {
                error("unexpected ${method.name}")
            }
        } as ArtlistApi

        val center = newCommunityCenter { uid ->
            communityCalls++
            UserCommunitySummary(uid = uid, artlistCount = 6, artlistSaveTotal = 80, followerCount = 12)
        }

        // 1. First visit to stranger's artlist (commentCount = 0): fetches community, profile, commentSummary; NO related!
        val firstModel = ArtlistModel(SavedStateHandle(mapOf(ArtlistNavigation.ID to 101L))).apply {
            isLiteOverride = false
            userProfileFetcher = { uid ->
                profileCalls++
                User(
                    id = uid,
                    name = "Curator",
                    profile_image_urls = ImageUrls(medium = "https://i.pximg.net/u/$uid.jpg"),
                )
            }
            commentSummaryFetcher = { id ->
                commentSummaryCalls++
                PlazaCommentSummary("artlist", id, totalCount = 4, rootCount = 2)
            }
        }
        firstModel.ensureEnrichmentLoaded(sampleArtlist(id = 101L, uid = curatorUid, commentCount = 0), center)
        advanceUntilIdle()

        assertEquals(1, communityCalls)
        assertEquals(1, profileCalls)
        assertEquals(1, commentSummaryCalls)
        assertEquals(0, relatedCalls)
        assertEquals("https://i.pximg.net/u/$curatorUid.jpg", firstModel.ownerAvatarUrl.value)
        assertEquals(6, firstModel.ownerCommunity.value?.artlistCount)
        assertEquals(4, firstModel.commentCount.value)
        // Profile must be cached back into ObjectPool for reuse
        assertEquals(
            "https://i.pximg.net/u/$curatorUid.jpg",
            ObjectPool.current<User>(curatorUid)?.profile_image_urls?.findMaxSizeUrl(),
        )

        // 2. Second visit to another artlist by same curator (with server commentCount = 7): ZERO network calls!
        val secondModel = ArtlistModel(SavedStateHandle(mapOf(ArtlistNavigation.ID to 102L))).apply {
            isLiteOverride = false
            userProfileFetcher = {
                profileCalls++
                null
            }
            commentSummaryFetcher = { id ->
                commentSummaryCalls++
                PlazaCommentSummary("artlist", id, totalCount = 99, rootCount = 99)
            }
        }
        secondModel.ensureEnrichmentLoaded(sampleArtlist(id = 102L, uid = curatorUid, commentCount = 7), center)
        // Synchronous cache hits must be applied immediately before coroutine dispatch
        assertEquals("https://i.pximg.net/u/$curatorUid.jpg", secondModel.ownerAvatarUrl.value)
        assertEquals(6, secondModel.ownerCommunity.value?.artlistCount)
        assertEquals(7, secondModel.commentCount.value)
        advanceUntilIdle()

        assertEquals(1, communityCalls)
        assertEquals(1, profileCalls)
        assertEquals(1, commentSummaryCalls)
        assertEquals(0, relatedCalls)

        // 3. Direct entry into COMMENTS tab skips commentSummary even when list.commentCount == 0
        val commentsTabModel = ArtlistModel(
            SavedStateHandle(
                mapOf(
                    ArtlistNavigation.ID to 103L,
                    ArtlistNavigation.TAB to ArtlistDetailTab.COMMENTS.key,
                ),
            ),
        ).apply {
            isLiteOverride = false
            userProfileFetcher = {
                profileCalls++
                null
            }
            commentSummaryFetcher = { id ->
                commentSummaryCalls++
                PlazaCommentSummary("artlist", id, totalCount = 1, rootCount = 1)
            }
        }
        commentsTabModel.ensureEnrichmentLoaded(sampleArtlist(id = 103L, uid = curatorUid, commentCount = 0), center)
        advanceUntilIdle()
        assertEquals(1, commentSummaryCalls)

        // 4. Own artlist resolves avatar from SessionManager.loggedInUser without hitting getUserProfile
        val selfModel = ArtlistModel(SavedStateHandle(mapOf(ArtlistNavigation.ID to 104L))).apply {
            isLiteOverride = false
            userProfileFetcher = {
                profileCalls++
                null
            }
            commentSummaryFetcher = { id -> PlazaCommentSummary("artlist", id, 0, 0) }
        }
        selfModel.ensureEnrichmentLoaded(sampleArtlist(id = 104L, uid = 42L, commentCount = 1), center)
        assertEquals("https://i.pximg.net/u/42.jpg", selfModel.ownerAvatarUrl.value)
        advanceUntilIdle()
        assertEquals(1, profileCalls)

        // 5. Curator appearing in loadedWorks resolves avatar in memory without hitting getUserProfile
        val authorCuratorUid = 880_002L
        val fromWorksModel = ArtlistModel(SavedStateHandle(mapOf(ArtlistNavigation.ID to 105L))).apply {
            isLiteOverride = false
            userProfileFetcher = {
                profileCalls++
                null
            }
            commentSummaryFetcher = { id -> PlazaCommentSummary("artlist", id, 0, 0) }
        }
        fromWorksModel.ensureEnrichmentLoaded(
            list = sampleArtlist(id = 105L, uid = authorCuratorUid, commentCount = 1),
            communityCenter = center,
            loadedWorks = listOf(IllustFeedItem(sampleIllust(50L, artistId = authorCuratorUid))),
        )
        assertEquals("https://i.pximg.net/u/$authorCuratorUid.jpg", fromWorksModel.ownerAvatarUrl.value)
        advanceUntilIdle()
        assertEquals(1, profileCalls)
    }

    @Test
    fun `switching to COMMENTS tab cancels in-flight commentSummary`() = runTest(dispatcher) {
        val summaryStarted = CompletableDeferred<Unit>()
        val summaryCancelled = CompletableDeferred<Unit>()
        val center = newCommunityCenter { uid -> UserCommunitySummary(uid = uid) }

        val model = ArtlistModel(SavedStateHandle(mapOf(ArtlistNavigation.ID to 201L))).apply {
            isLiteOverride = false
            userProfileFetcher = { null }
            commentSummaryFetcher = { id ->
                summaryStarted.complete(Unit)
                try {
                    CompletableDeferred<PlazaCommentSummary>().await()
                } finally {
                    summaryCancelled.complete(Unit)
                }
            }
        }
        model.ensureEnrichmentLoaded(sampleArtlist(id = 201L, uid = 42L, commentCount = 0), center)
        advanceUntilIdle()
        assertTrue(summaryStarted.isCompleted)

        model.setActiveTab(ArtlistDetailTab.COMMENTS)
        advanceUntilIdle()
        assertTrue("in-flight commentSummary must be cancelled on switching to COMMENTS", summaryCancelled.isCompleted)
    }

    @Test
    fun `ensureRelatedLoaded is single-flight and only retries after resetRelatedIfFailed`() = runTest(dispatcher) {
        var relatedCalls = 0
        var shouldFail = true

        ArtlistRepository.apiOverride = object : ArtlistApi {
            override suspend fun related(id: Long, limit: Int, r18: Int): Response<ArtlistRelatedPage> {
                relatedCalls++
                if (shouldFail) throw IOException("transient failure")
                return Response.success(ArtlistRelatedPage(listOf(sampleArtlist(id = 555L))))
            }

            override suspend fun lists(
                scope: String,
                before: Long?,
                r18: Int,
                contains: Long?,
                author: Long?,
                q: String?,
                groupId: Long?,
                rating: String?,
                sort: String?,
                offset: Int?,
            ) = error("unused")
            override suspend fun groups(scope: String) = error("unused")
            override suspend fun createGroup(uid: Long, body: ArtlistGroupCreate) = error("unused")
            override suspend fun updateGroup(groupId: Long, uid: Long, body: ArtlistGroupEdit) = error("unused")
            override suspend fun deleteGroup(groupId: Long, uid: Long) = error("unused")
            override suspend fun assignGroup(id: Long, uid: Long, r18: Int, body: ArtlistGroupAssign) = error("unused")
            override suspend fun discover(r18: Int, limit: Int) = error("unused")
            override suspend fun byWork(workId: Long, limit: Int, r18: Int) = error("unused")
            override suspend fun workCommunity(workId: Long, objectType: String, artlistLimit: Int, plazaLimit: Int, r18: Int) = error("unused")
            override suspend fun detail(id: Long, r18: Int) = error("unused")
            override suspend fun workIds(id: Long, r18: Int) = error("unused")
            override suspend fun works(id: Long, r18: Int, artist: Long?, type: String?, tag: String?) = error("unused")
            override suspend fun nextWorks(url: String) = error("unused")
            override suspend fun create(uid: Long, body: ArtlistCreate) = error("unused")
            override suspend fun edit(id: Long, uid: Long, r18: Int, body: ArtlistEdit) = error("unused")
            override suspend fun delete(id: Long, uid: Long) = error("unused")
            override suspend fun add(id: Long, uid: Long, r18: Int, body: ArtlistAdd) = error("unused")
            override suspend fun addBatch(id: Long, uid: Long, r18: Int, body: ArtlistBatchAddRequest) = error("unused")
            override suspend fun remove(id: Long, workId: Long, uid: Long, r18: Int) = error("unused")
            override suspend fun save(id: Long, uid: Long, r18: Int, body: ArtlistSaveActor) = error("unused")
            override suspend fun unsave(id: Long, uid: Long, r18: Int) = error("unused")
        }

        val model = ArtlistModel(SavedStateHandle(mapOf(ArtlistNavigation.ID to 301L))).apply {
            computeDispatcher = dispatcher
        }
        model.ensureRelatedLoaded(301L)
        model.ensureRelatedLoaded(301L)
        advanceUntilIdle()
        assertEquals(1, relatedCalls)
        assertTrue(model.relatedLists.value.isEmpty())

        // Without explicit reset, scroll ticks must not spam retries
        model.ensureRelatedLoaded(301L)
        advanceUntilIdle()
        assertEquals(1, relatedCalls)

        // Explicit refresh resets failed gate and retries once
        shouldFail = false
        model.resetRelatedIfFailed()
        model.ensureRelatedLoaded(301L)
        model.ensureRelatedLoaded(301L)
        advanceUntilIdle()
        assertEquals(2, relatedCalls)
        assertEquals(listOf(555L), model.relatedLists.value.map { it.id })

        // Once succeeded, resetRelatedIfFailed is a no-op
        model.resetRelatedIfFailed()
        model.ensureRelatedLoaded(301L)
        advanceUntilIdle()
        assertEquals(2, relatedCalls)
    }

    @Test
    fun `shouldAllowArtlistLoadMore blocks non-works tabs, active filters, and stale overview or comments adapter lists`() {
        val header = ArtlistHeaderItem(sampleArtlist(id = 59L))
        val worksList = listOf(header, IllustFeedItem(sampleIllust(1L)))
        val overviewList = listOf(
            header,
            ArtlistOverviewItem(
                list = header.list,
                insights = ArtlistDetailInsights.EMPTY,
                ownerAvatarUrl = null,
                ownerCommunity = null,
                followingOwner = null,
                followBusy = false,
            ),
        )
        val commentsList = listOf(header, ArtlistCommentsHeaderItem(3), ArtlistCommentsStateItem(empty = true))

        val emptyList = listOf(header, ArtlistEmptyItem(message = "Empty", canResetFilter = true))

        assertTrue(shouldAllowArtlistLoadMore(ArtlistDetailTab.WORKS, hasActiveFilter = false, adapterItems = worksList))
        assertFalse(shouldAllowArtlistLoadMore(ArtlistDetailTab.OVERVIEW, hasActiveFilter = false, adapterItems = worksList))
        assertFalse(shouldAllowArtlistLoadMore(ArtlistDetailTab.COMMENTS, hasActiveFilter = false, adapterItems = worksList))
        assertFalse(shouldAllowArtlistLoadMore(ArtlistDetailTab.WORKS, hasActiveFilter = true, adapterItems = worksList))
        assertFalse(shouldAllowArtlistLoadMore(ArtlistDetailTab.WORKS, hasActiveFilter = false, adapterItems = emptyList()))
        assertFalse(shouldAllowArtlistLoadMore(ArtlistDetailTab.WORKS, hasActiveFilter = false, adapterItems = null))
        assertFalse(
            "clearing an empty filter state must not loadMore before async diff commits",
            shouldAllowArtlistLoadMore(ArtlistDetailTab.WORKS, hasActiveFilter = false, adapterItems = emptyList),
        )
        assertFalse(
            "switching from Overview back to Works must not loadMore before async diff commits",
            shouldAllowArtlistLoadMore(ArtlistDetailTab.WORKS, hasActiveFilter = false, adapterItems = overviewList),
        )
        assertFalse(
            "switching from Comments back to Works must not loadMore before async diff commits",
            shouldAllowArtlistLoadMore(ArtlistDetailTab.WORKS, hasActiveFilter = false, adapterItems = commentsList),
        )
    }

    @Test
    fun `resolveArtlistInsights stays fixed to server full-list data across pagination and ownerAvatarUrl skips Pixiv profile fetch`() = runTest(dispatcher) {
        val serverInsights = ArtlistServerInsights(
            totalWorks = 120,
            illustCount = 100,
            mangaCount = 15,
            ugoiraCount = 5,
            distinctArtistCount = 42,
            totalPages = 210,
            totalBookmarks = 500_000L,
            artists = listOf(
                ArtlistInsightsArtist(uid = 101L, name = "TopArtist", avatarUrl = "https://i.pximg.net/u/101.jpg", workCount = 14, totalBookmarks = 90_000L),
                ArtlistInsightsArtist(uid = 202L, name = "SecondArtist", avatarUrl = "https://i.pximg.net/u/202.jpg", workCount = 9, totalBookmarks = 50_000L),
            ),
            topTags = listOf(ArtlistInsightsTag(name = "Summer", translatedName = "夏日", count = 35)),
        )

        val page1 = listOf(sampleIllust(1L, artistId = 999L))
        val page1And2 = listOf(sampleIllust(1L, artistId = 999L), sampleIllust(2L, artistId = 999L), sampleIllust(3L, artistId = 999L))

        val resolvedPage1 = resolveArtlistInsights(serverInsights, page1, coverUrlProvider = { it.image_urls?.medium }, spotlightCoverProvider = { it.image_urls?.medium })
        val resolvedPage2 = resolveArtlistInsights(serverInsights, page1And2, coverUrlProvider = { it.image_urls?.medium }, spotlightCoverProvider = { it.image_urls?.medium })

        assertTrue(resolvedPage1.isServerFull)
        assertEquals(42, resolvedPage1.distinctArtistCount)
        assertEquals(120, resolvedPage1.loadedCount)
        assertEquals(resolvedPage1.topArtists, resolvedPage2.topArtists)
        assertEquals(resolvedPage1.topTags, resolvedPage2.topTags)
        assertEquals(resolvedPage1.distinctArtistCount, resolvedPage2.distinctArtistCount)
        assertEquals(listOf(101L to 14, 202L to 9), resolvedPage2.topArtists.map { it.uid to it.workCount })

        // Server-supplied ownerAvatarUrl skips Pixiv v2/user/detail completely
        var profileCalls = 0
        val center = newCommunityCenter { uid -> UserCommunitySummary(uid = uid) }
        val model = ArtlistModel(SavedStateHandle(mapOf(ArtlistNavigation.ID to 401L))).apply {
            isLiteOverride = false
            userProfileFetcher = {
                profileCalls++
                null
            }
            commentSummaryFetcher = { id -> PlazaCommentSummary("artlist", id, 0, 0) }
        }
        val listWithAvatar = sampleArtlist(id = 401L, uid = 777_001L, commentCount = 2)
            .copy(ownerAvatarUrl = "https://i.pximg.net/u/server-avatar.jpg", insights = serverInsights)
        model.ensureEnrichmentLoaded(listWithAvatar, center)
        assertEquals("https://i.pximg.net/u/server-avatar.jpg", model.ownerAvatarUrl.value)
        advanceUntilIdle()
        assertEquals(0, profileCalls)
    }

    @Test
    fun `syncFilteredWorks queries server only for multi-page artlists with insights, paginates, and restores cleanly`() = runTest(dispatcher) {
        val capturedCalls = mutableListOf<String>()
        ArtlistRepository.apiOverride = object : ArtlistApi {
            override suspend fun works(id: Long, r18: Int, artist: Long?, type: String?, tag: String?): Response<ListIllust> {
                capturedCalls += "works:artist=$artist:type=$type:tag=$tag"
                return Response.success(
                    ListIllust().apply {
                        illusts = listOf(sampleIllust(10L, artistId = artist ?: 1L))
                        next_url = "https://pixshaft.com/v1/artlists/$id/works?after=10&limit=30&r18=$r18&artist=$artist"
                    },
                )
            }

            override suspend fun nextWorks(url: String): Response<ListIllust> {
                capturedCalls += "next:$url"
                return Response.success(
                    ListIllust().apply {
                        illusts = listOf(sampleIllust(20L, artistId = 101L))
                        next_url = null
                    },
                )
            }

            override suspend fun lists(
                scope: String,
                before: Long?,
                r18: Int,
                contains: Long?,
                author: Long?,
                q: String?,
                groupId: Long?,
                rating: String?,
                sort: String?,
                offset: Int?,
            ) = error("unused")
            override suspend fun groups(scope: String) = error("unused")
            override suspend fun createGroup(uid: Long, body: ArtlistGroupCreate) = error("unused")
            override suspend fun updateGroup(groupId: Long, uid: Long, body: ArtlistGroupEdit) = error("unused")
            override suspend fun deleteGroup(groupId: Long, uid: Long) = error("unused")
            override suspend fun assignGroup(id: Long, uid: Long, r18: Int, body: ArtlistGroupAssign) = error("unused")
            override suspend fun discover(r18: Int, limit: Int) = error("unused")
            override suspend fun byWork(workId: Long, limit: Int, r18: Int) = error("unused")
            override suspend fun workCommunity(workId: Long, objectType: String, artlistLimit: Int, plazaLimit: Int, r18: Int) = error("unused")
            override suspend fun related(id: Long, limit: Int, r18: Int) = error("unused")
            override suspend fun detail(id: Long, r18: Int) = error("unused")
            override suspend fun workIds(id: Long, r18: Int) = error("unused")
            override suspend fun create(uid: Long, body: ArtlistCreate) = error("unused")
            override suspend fun edit(id: Long, uid: Long, r18: Int, body: ArtlistEdit) = error("unused")
            override suspend fun delete(id: Long, uid: Long) = error("unused")
            override suspend fun add(id: Long, uid: Long, r18: Int, body: ArtlistAdd) = error("unused")
            override suspend fun addBatch(id: Long, uid: Long, r18: Int, body: ArtlistBatchAddRequest) = error("unused")
            override suspend fun remove(id: Long, workId: Long, uid: Long, r18: Int) = error("unused")
            override suspend fun save(id: Long, uid: Long, r18: Int, body: ArtlistSaveActor) = error("unused")
            override suspend fun unsave(id: Long, uid: Long, r18: Int) = error("unused")
        }

        val listWithInsights = sampleArtlist(id = 59L).copy(insights = ArtlistServerInsights(totalWorks = 100))
        val model = ArtlistModel(SavedStateHandle(mapOf(ArtlistNavigation.ID to 59L))).apply {
            computeDispatcher = dispatcher
        }

        // Single-page (unfilteredReachedEnd = true) stays purely local with 0 requests
        model.toggleArtistFilter(101L)
        model.syncFilteredWorks(listWithInsights, unfilteredReachedEnd = true)
        advanceUntilIdle()
        assertTrue(capturedCalls.isEmpty())

        // Multi-page (unfilteredReachedEnd = false) fetches filtered page from server
        model.syncFilteredWorks(listWithInsights, unfilteredReachedEnd = false)
        advanceUntilIdle()
        assertEquals(listOf("works:artist=101:type=null:tag=null"), capturedCalls)
        assertEquals(listOf(10L), model.filteredWorks.value.items.map { it.illust.id })

        // Bookmark updates apply cleanly to server-filtered items
        model.applyFilteredBookmark(10L, false)
        assertEquals(false, model.filteredWorks.value.items.single().illust.is_bookmarked)

        // Pagination follows next_url
        model.loadMoreFilteredWorks()
        advanceUntilIdle()
        assertEquals(listOf(10L, 20L), model.filteredWorks.value.items.map { it.illust.id })
        assertNull(model.filteredWorks.value.nextUrl)

        // Clearing filter immediately drops server-filtered state without extra requests
        model.clearFilters()
        assertTrue(model.filteredWorks.value.items.isEmpty())
        assertNull(model.filteredWorks.value.key)
        assertEquals(2, capturedCalls.size)
    }

    @Test
    fun `syncFilteredWorks invalidates on new refreshGeneration and hops over client-filtered empty pages`() = runTest(dispatcher) {
        var worksCalls = 0
        val nextUrls = mutableListOf<String>()
        ArtlistRepository.apiOverride = object : ArtlistApi {
            override suspend fun works(id: Long, r18: Int, artist: Long?, type: String?, tag: String?): Response<ListIllust> {
                worksCalls++
                return Response.success(
                    ListIllust().apply {
                        // First generation's page 1 is all unavailable -> client-filtered to empty, with next_url.
                        illusts = if (worksCalls == 1) {
                            listOf(sampleIllust(10L, artistId = 101L).copy(visible = false))
                        } else {
                            listOf(sampleIllust(30L, artistId = 101L))
                        }
                        next_url = if (worksCalls == 1) {
                            "https://pixshaft.com/v1/artlists/$id/works?after=10&limit=30&r18=$r18&artist=$artist"
                        } else {
                            null
                        }
                    },
                )
            }

            override suspend fun nextWorks(url: String): Response<ListIllust> {
                nextUrls += url
                return Response.success(
                    ListIllust().apply {
                        illusts = listOf(sampleIllust(20L, artistId = 101L))
                        next_url = null
                    },
                )
            }

            override suspend fun lists(
                scope: String,
                before: Long?,
                r18: Int,
                contains: Long?,
                author: Long?,
                q: String?,
                groupId: Long?,
                rating: String?,
                sort: String?,
                offset: Int?,
            ) = error("unused")
            override suspend fun groups(scope: String) = error("unused")
            override suspend fun createGroup(uid: Long, body: ArtlistGroupCreate) = error("unused")
            override suspend fun updateGroup(groupId: Long, uid: Long, body: ArtlistGroupEdit) = error("unused")
            override suspend fun deleteGroup(groupId: Long, uid: Long) = error("unused")
            override suspend fun assignGroup(id: Long, uid: Long, r18: Int, body: ArtlistGroupAssign) = error("unused")
            override suspend fun discover(r18: Int, limit: Int) = error("unused")
            override suspend fun byWork(workId: Long, limit: Int, r18: Int) = error("unused")
            override suspend fun workCommunity(workId: Long, objectType: String, artlistLimit: Int, plazaLimit: Int, r18: Int) = error("unused")
            override suspend fun related(id: Long, limit: Int, r18: Int) = error("unused")
            override suspend fun detail(id: Long, r18: Int) = error("unused")
            override suspend fun workIds(id: Long, r18: Int) = error("unused")
            override suspend fun create(uid: Long, body: ArtlistCreate) = error("unused")
            override suspend fun edit(id: Long, uid: Long, r18: Int, body: ArtlistEdit) = error("unused")
            override suspend fun delete(id: Long, uid: Long) = error("unused")
            override suspend fun add(id: Long, uid: Long, r18: Int, body: ArtlistAdd) = error("unused")
            override suspend fun addBatch(id: Long, uid: Long, r18: Int, body: ArtlistBatchAddRequest) = error("unused")
            override suspend fun remove(id: Long, workId: Long, uid: Long, r18: Int) = error("unused")
            override suspend fun save(id: Long, uid: Long, r18: Int, body: ArtlistSaveActor) = error("unused")
            override suspend fun unsave(id: Long, uid: Long, r18: Int) = error("unused")
        }

        val listWithInsights = sampleArtlist(id = 59L).copy(insights = ArtlistServerInsights(totalWorks = 100))
        val model = ArtlistModel(SavedStateHandle(mapOf(ArtlistNavigation.ID to 59L))).apply {
            computeDispatcher = dispatcher
        }

        model.toggleArtistFilter(101L)
        model.syncFilteredWorks(listWithInsights, unfilteredReachedEnd = false, refreshGeneration = 1)
        advanceUntilIdle()
        // Empty first page must automatically hop to page 2 instead of showing a false empty state
        assertEquals(1, worksCalls)
        assertEquals(1, nextUrls.size)
        assertEquals(listOf(20L), model.filteredWorks.value.items.map { it.illust.id })

        // Same refreshGeneration is idempotent (no duplicate request)
        model.syncFilteredWorks(listWithInsights, unfilteredReachedEnd = false, refreshGeneration = 1)
        advanceUntilIdle()
        assertEquals(1, worksCalls)

        // Incremented refreshGeneration (after artlist mutation or pull-to-refresh) re-fetches fresh filtered results
        model.syncFilteredWorks(listWithInsights, unfilteredReachedEnd = false, refreshGeneration = 2)
        advanceUntilIdle()
        assertEquals(2, worksCalls)
        assertEquals(listOf(30L), model.filteredWorks.value.items.map { it.illust.id })
    }

    @Test
    fun `ensureRelatedLoaded filters related covers off the main dispatcher`() = runTest(dispatcher) {
        var dispatchedToCompute = 0
        val trackingComputeDispatcher = object : kotlinx.coroutines.CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                dispatchedToCompute++
                dispatcher.dispatch(context, block)
            }
        }
        ArtlistRepository.apiOverride = object : ArtlistApi {
            override suspend fun related(id: Long, limit: Int, r18: Int): Response<ArtlistRelatedPage> =
                Response.success(
                    ArtlistRelatedPage(
                        listOf(
                            sampleArtlist(id = 601L).copy(cover = sampleIllust(1L)),
                            sampleArtlist(id = 602L).copy(cover = sampleIllust(2L).copy(visible = false)),
                        ),
                    ),
                )

            override suspend fun lists(
                scope: String,
                before: Long?,
                r18: Int,
                contains: Long?,
                author: Long?,
                q: String?,
                groupId: Long?,
                rating: String?,
                sort: String?,
                offset: Int?,
            ) = error("unused")
            override suspend fun groups(scope: String) = error("unused")
            override suspend fun createGroup(uid: Long, body: ArtlistGroupCreate) = error("unused")
            override suspend fun updateGroup(groupId: Long, uid: Long, body: ArtlistGroupEdit) = error("unused")
            override suspend fun deleteGroup(groupId: Long, uid: Long) = error("unused")
            override suspend fun assignGroup(id: Long, uid: Long, r18: Int, body: ArtlistGroupAssign) = error("unused")
            override suspend fun discover(r18: Int, limit: Int) = error("unused")
            override suspend fun byWork(workId: Long, limit: Int, r18: Int) = error("unused")
            override suspend fun workCommunity(workId: Long, objectType: String, artlistLimit: Int, plazaLimit: Int, r18: Int) = error("unused")
            override suspend fun detail(id: Long, r18: Int) = error("unused")
            override suspend fun workIds(id: Long, r18: Int) = error("unused")
            override suspend fun works(id: Long, r18: Int, artist: Long?, type: String?, tag: String?) = error("unused")
            override suspend fun nextWorks(url: String) = error("unused")
            override suspend fun create(uid: Long, body: ArtlistCreate) = error("unused")
            override suspend fun edit(id: Long, uid: Long, r18: Int, body: ArtlistEdit) = error("unused")
            override suspend fun delete(id: Long, uid: Long) = error("unused")
            override suspend fun add(id: Long, uid: Long, r18: Int, body: ArtlistAdd) = error("unused")
            override suspend fun addBatch(id: Long, uid: Long, r18: Int, body: ArtlistBatchAddRequest) = error("unused")
            override suspend fun remove(id: Long, workId: Long, uid: Long, r18: Int) = error("unused")
            override suspend fun save(id: Long, uid: Long, r18: Int, body: ArtlistSaveActor) = error("unused")
            override suspend fun unsave(id: Long, uid: Long, r18: Int) = error("unused")
        }

        val model = ArtlistModel(SavedStateHandle(mapOf(ArtlistNavigation.ID to 600L))).apply {
            computeDispatcher = trackingComputeDispatcher
        }
        model.ensureRelatedLoaded(600L)
        advanceUntilIdle()

        assertEquals(1, dispatchedToCompute)
        assertEquals(2, model.relatedLists.value.size)
        assertEquals(1L, model.relatedLists.value[0].cover?.id)
        assertNull(model.relatedLists.value[1].cover)
    }
}
