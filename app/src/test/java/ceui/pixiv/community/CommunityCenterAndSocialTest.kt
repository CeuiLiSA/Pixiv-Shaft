package ceui.pixiv.community

import android.app.Application
import android.content.Context
import android.content.res.Configuration
import android.view.View
import androidx.appcompat.view.ContextThemeWrapper
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.SavedStateHandle
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.utils.Settings
import ceui.loxia.User
import ceui.pixiv.api.model.AccountResponse
import ceui.pixiv.community.ui.CommunityFollowFeedItem
import ceui.pixiv.community.ui.CommunityFollowRowView
import ceui.pixiv.community.ui.CommunityFollowsFragment
import ceui.pixiv.community.ui.CommunityFollowsViewModel
import ceui.pixiv.community.ui.normalizeEpochMillis
import ceui.pixiv.plaza.PlazaApi
import ceui.pixiv.plaza.PlazaPage
import ceui.pixiv.plaza.ui.PlazaFeedController
import ceui.pixiv.plaza.ui.PlazaFeedSource
import ceui.pixiv.plaza.ui.PlazaRepository
import ceui.pixiv.plaza.ui.PlazaScope
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.artlist.Artlist
import ceui.pixiv.ui.artlist.ArtlistApi
import ceui.pixiv.ui.artlist.ArtlistPage
import ceui.pixiv.ui.artlist.ArtlistRepository
import ceui.pixiv.ui.artlist.ArtlistSaveActor
import ceui.pixiv.ui.notification.CommunityNotificationFeedItem
import ceui.pixiv.ui.notification.CommunityNotificationRowView
import ceui.pixiv.ui.notification.CommunityNotificationViewModel
import com.bumptech.glide.Glide
import com.google.gson.Gson
import java.lang.reflect.Proxy
import java.util.Locale
import javax.inject.Provider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28, 35], application = Application::class)
class CommunityCenterAndSocialTest {
    private lateinit var account: MutableLiveData<AccountResponse>
    private var oldAccount: AccountResponse? = null
    private var oldSettings: Settings? = null
    private var oldGson: Gson? = null
    private var oldContext: Context? = null
    private var oldArtlistApi: ArtlistApi? = null

    @Before
    fun setUp() {
        account = ReflectionHelpers.getField(SessionManager, "_loggedInAccount")
        oldAccount = account.value
        account.value = AccountResponse(user = User(id = 42L, name = "Alice"))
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
    }

    @Test
    fun `CommunityCenter throttles unread polling, clears state on account switch, and syncs follow states`() = runTest {
        var unreadCalls = 0
        var followCalls = 0
        var now = 1_000_000L

        val fakeCommunityApi = object : CommunityApi {
            override suspend fun userCommunity(uid: Long) = Response.success(
                UserCommunitySummary(uid = uid, artlistCount = 2, plazaPostCount = 5, followerCount = 9, following = true),
            )
            override suspend fun notifications(category: String, cursor: String?, limit: Int) = Response.success(
                CommunityNotificationPage(
                    items = listOf(
                        CommunityNotificationItem(
                            id = "plaza:10",
                            source = "plaza",
                            type = "community_follow",
                            category = "follow",
                            actorUid = 88L,
                            actorName = "Bob",
                            actorFollowing = false,
                            createdAt = now,
                            read = false,
                        ),
                    ),
                    nextCursor = null,
                    unreadCount = 3,
                    byCategory = CommunityUnreadByCategory(reply = 1, like = 1, artlist = 0, follow = 1),
                ),
            )
            override suspend fun unreadNotifications(): Response<CommunityUnreadSummary> {
                unreadCalls++
                return Response.success(
                    CommunityUnreadSummary(
                        unreadCount = 4,
                        byCategory = CommunityUnreadByCategory(reply = 2, like = 1, artlist = 1, follow = 0),
                    ),
                )
            }
            override suspend fun markNotificationsRead(body: CommunityMarkReadRequest) = Response.success(
                CommunityUnreadSummary.EMPTY,
            )
        }
        val fakePlazaSocialApi = object : CommunityPlazaApi {
            override suspend fun follow(uid: Long, body: CommunityActorMeta): Response<CommunityFollowResult> {
                followCalls++
                assertEquals("Alice", body.displayName)
                return Response.success(
                    CommunityFollowResult(uid = uid, followerCount = 10, following = true, followedBy = true),
                )
            }
            override suspend fun unfollow(uid: Long) = Response.success(
                CommunityFollowResult(uid = uid, followerCount = 9, following = false, followedBy = true),
            )
            override suspend fun follows(kind: String, before: Long?, limit: Int) = Response.success(CommunityFollowPage())
        }

        val center = CommunityCenter(
            communityApiProvider = Provider { fakeCommunityApi },
            communityPlazaApiProvider = Provider { fakePlazaSocialApi },
            sessionManager = SessionManager,
        ).apply {
            isLiteOverride = false
            clock = { now }
        }

        // First refresh hits network; second within 45s is throttled; forced refresh hits again
        assertEquals(4, center.refreshUnread(force = false)?.unreadCount)
        assertEquals(1, unreadCalls)
        now += 10_000L
        assertEquals(4, center.refreshUnread(force = false)?.unreadCount)
        assertEquals(1, unreadCalls)
        assertEquals(4, center.refreshUnread(force = true)?.unreadCount)
        assertEquals(2, unreadCalls)

        // Loading notifications syncs unread & seeds follow state for community_follow actor
        val page = center.loadNotifications(CommunityUnreadSummary.CATEGORY_ALL, null, 20)
        assertEquals(1, page.items.size)
        assertEquals(3, center.unread.value.unreadCount)
        assertEquals(false, center.isFollowingCached(88L))

        // Optimistic decrement updates immediately
        center.applyOptimisticUnreadDecrement(CommunityUnreadSummary.CATEGORY_FOLLOW, 1)
        assertEquals(2, center.unread.value.unreadCount)
        assertEquals(0, center.unread.value.byCategory.follow)

        // Following updates cached state; quiet sync skips already-followed user
        val followed = center.setCommunityFollow(88L, true)
        assertTrue(followed.following)
        assertEquals(true, center.isFollowingCached(88L))
        assertEquals(1, followCalls)
        center.syncFollowQuietly(88L)
        assertEquals(1, followCalls)

        // Account switch immediately clears unread and follow state
        account.value = AccountResponse(user = User(id = 99L, name = "Other"))
        assertNull(center.isFollowingCached(88L))
        assertEquals(0, center.unread.value.unreadCount)

        // Lite mode stays completely inert
        center.isLiteOverride = true
        assertNull(center.refreshUnread(force = true))
        assertNull(center.loadUserCommunity(88L))
    }

    @Test
    fun `PlazaFeedSource forwards following scope, composes topic, and cancels on scope switch`() = runTest {
        val capturedScopes = mutableListOf<Pair<String?, String?>>()
        var activeScope = PlazaScope.FOLLOWING
        val api = Proxy.newProxyInstance(
            PlazaApi::class.java.classLoader,
            arrayOf(PlazaApi::class.java),
        ) { _, method, args ->
            if (method.name == "feed") {
                capturedScopes += (args?.get(7) as? String) to (args?.get(4) as? String)
                PlazaPage(emptyList(), null)
            } else {
                error("unexpected ${method.name}")
            }
        } as PlazaApi

        val source = PlazaFeedSource(
            api = api,
            currentUid = { 42L },
            mine = { false },
            firstPageCache = { _, _ -> null },
            cacheWriteScope = TestScope(),
            topic = { "art_share" },
            scope = { activeScope },
        )
        source.load(null)
        assertEquals(listOf("following" to "art_share"), capturedScopes)

        // Switching scope mid-flight throws CancellationException
        val switchingApi = Proxy.newProxyInstance(
            PlazaApi::class.java.classLoader,
            arrayOf(PlazaApi::class.java),
        ) { _, method, _ ->
            if (method.name == "feed") {
                activeScope = PlazaScope.ALL
                PlazaPage(emptyList(), null)
            } else {
                error("unexpected ${method.name}")
            }
        } as PlazaApi
        val raceSource = PlazaFeedSource(
            api = switchingApi,
            currentUid = { 42L },
            mine = { false },
            firstPageCache = { _, _ -> null },
            cacheWriteScope = TestScope(),
            scope = { activeScope },
        )
        var cancelled = false
        try {
            raceSource.load(null)
        } catch (_: CancellationException) {
            cancelled = true
        }
        assertTrue(cancelled)
    }

    @Test
    fun `ArtlistRepository userLists forwards scope=user and author, save passes actor metadata`() = runTest {
        var capturedListCall: List<Any?>? = null
        var capturedActor: ArtlistSaveActor? = null
        val sample = Artlist(7L, 88L, "Sky", "", "Bob", 5, 2, true, null)
        ArtlistRepository.apiOverride = Proxy.newProxyInstance(
            ArtlistApi::class.java.classLoader,
            arrayOf(ArtlistApi::class.java),
        ) { _, method, args ->
            when (method.name) {
                "lists" -> {
                    capturedListCall = args?.toList()
                    Response.success(ArtlistPage(items = listOf(sample), nextBefore = null))
                }
                "save" -> {
                    capturedActor = args?.get(3) as? ArtlistSaveActor
                    Response.success(sample)
                }
                else -> error("unexpected ${method.name}")
            }
        } as ArtlistApi

        val page = ArtlistRepository.userLists(42L, 88L, null)
        assertEquals(1, page.items.size)
        assertEquals("user", capturedListCall?.get(0))
        assertEquals(88L, capturedListCall?.get(4))

        ArtlistRepository.save(42L, 7L, true)
        assertEquals("Alice", capturedActor?.actorName)
    }

    @Test
    fun `CommunityNotificationRowView lays out cleanly at 320dp 200 percent font scale in day and night`() {
        val app = RuntimeEnvironment.getApplication()
        for (night in listOf(Configuration.UI_MODE_NIGHT_NO, Configuration.UI_MODE_NIGHT_YES)) {
            val config = Configuration(app.resources.configuration).apply {
                setLocale(Locale.SIMPLIFIED_CHINESE)
                fontScale = 2.0f
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or night
            }
            val ctx = ContextThemeWrapper(app.createConfigurationContext(config), R.style.AppTheme)
            val glide = Glide.with(app)
            val widthPx = (320 * ctx.resources.displayMetrics.density).toInt()
            val widthSpec = View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY)
            val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)

            // Grouped like notification + follow notification
            val items = listOf(
                CommunityNotificationItem(
                    id = "plaza:1",
                    source = "plaza",
                    type = "plaza_like",
                    category = "like",
                    actorUid = 10L,
                    actorName = "超长用户名测试案例一",
                    actorCount = 5,
                    extraActors = listOf(CommunityNotificationActor(11L, "超长用户名测试案例二")),
                    postId = 100L,
                    targetTitle = "夏日海边黄昏插画分享合集",
                    createdAt = System.currentTimeMillis() - 120_000L,
                    read = false,
                ),
                CommunityNotificationItem(
                    id = "plaza:2",
                    source = "plaza",
                    type = "community_follow",
                    category = "follow",
                    actorUid = 12L,
                    actorName = "同好策展人",
                    actorFollowing = false,
                    createdAt = System.currentTimeMillis() - 3_600_000L,
                    read = false,
                ),
            )
            for (item in items) {
                val row = CommunityNotificationRowView(ctx)
                row.bind(
                    item = item,
                    isFollowingActor = item.actorFollowing,
                    followBusy = false,
                    blurR18 = true,
                    glide = glide,
                    onRowClick = {},
                    onAvatarClick = {},
                    onFollowClick = {},
                )
                row.measure(widthSpec, heightSpec)
                row.layout(0, 0, row.measuredWidth, row.measuredHeight)
                assertEquals(widthPx, row.measuredWidth)
                assertTrue("row height should be non-zero", row.measuredHeight > 0)
                assertFalse("row should not clip to zero", row.measuredHeight < 48)
                row.clear(glide)
            }
        }
    }

    @Test
    fun `CommunityCenter ignores stale refreshUnread response after markNotificationsRead`() = runTest {
        val unreadGate = CompletableDeferred<CommunityUnreadSummary>()
        val fakeCommunityApi = object : CommunityApi {
            override suspend fun userCommunity(uid: Long) = Response.success(UserCommunitySummary(uid = uid))
            override suspend fun notifications(category: String, cursor: String?, limit: Int) =
                Response.success(CommunityNotificationPage())
            override suspend fun unreadNotifications(): Response<CommunityUnreadSummary> =
                Response.success(unreadGate.await())
            override suspend fun markNotificationsRead(body: CommunityMarkReadRequest) =
                Response.success(CommunityUnreadSummary.EMPTY)
        }
        val fakePlazaSocialApi = object : CommunityPlazaApi {
            override suspend fun follow(uid: Long, body: CommunityActorMeta) = Response.success(CommunityFollowResult())
            override suspend fun unfollow(uid: Long) = Response.success(CommunityFollowResult())
            override suspend fun follows(kind: String, before: Long?, limit: Int) = Response.success(CommunityFollowPage())
        }
        val center = CommunityCenter(
            communityApiProvider = Provider { fakeCommunityApi },
            communityPlazaApiProvider = Provider { fakePlazaSocialApi },
            sessionManager = SessionManager,
        ).apply { isLiteOverride = false }

        // Start a slow unread poll before the user marks everything read
        val slowPoll = launch { center.refreshUnread(force = true) }
        testScheduler.runCurrent()

        center.markNotificationsRead(category = CommunityUnreadSummary.CATEGORY_ALL)
        assertEquals(0, center.unread.value.unreadCount)

        // Late response carrying stale pre-read count must not resurrect old badge
        unreadGate.complete(
            CommunityUnreadSummary(
                unreadCount = 5,
                byCategory = CommunityUnreadByCategory(reply = 5),
            ),
        )
        slowPoll.join()
        assertEquals(0, center.unread.value.unreadCount)
    }

    @Test
    fun `PlazaFeedController default cache resolves FOLLOWING slot`() {
        // Verify Kotlin function-reference equality (`==` vs broken `===`) on PlazaRepository::firstPageCache
        val refA: (Boolean, Long) -> Any? = PlazaRepository::firstPageCache
        val refB: (Boolean, Long) -> Any? = PlazaRepository::firstPageCache
        assertEquals(refA, refB)
        // Construct controller with default firstPageCache and verify FOLLOWING scope resolves a non-null cache
        val fakeApi = Proxy.newProxyInstance(
            PlazaApi::class.java.classLoader,
            arrayOf(PlazaApi::class.java),
        ) { _, method, _ -> error("unexpected ${method.name}") } as PlazaApi
        val controller = PlazaFeedController(
            saved = SavedStateHandle(),
            api = fakeApi,
            currentUid = { 42L },
        )
        controller.selectScope(PlazaScope.FOLLOWING)
        val scopedCache = ReflectionHelpers.getField<(PlazaScope, Long) -> Any?>(controller.source, "scopedCache")
        assertTrue(
            "FOLLOWING scope should resolve a scoped first-page cache store",
            scopedCache.invoke(PlazaScope.FOLLOWING, 42L) != null,
        )
    }

    @Test
    fun `CommunityCenter loadFollows forwards params, normalizes flags, seeds states, and tracks followRevision`() = runTest {
        val captured = mutableListOf<Triple<String, Long?, Int>>()
        val fakeCommunityApi = object : CommunityApi {
            override suspend fun userCommunity(uid: Long) = Response.success(UserCommunitySummary(uid = uid))
            override suspend fun notifications(category: String, cursor: String?, limit: Int) =
                Response.success(CommunityNotificationPage())
            override suspend fun unreadNotifications() = Response.success(CommunityUnreadSummary.EMPTY)
            override suspend fun markNotificationsRead(body: CommunityMarkReadRequest) =
                Response.success(CommunityUnreadSummary.EMPTY)
        }
        val fakePlazaSocialApi = object : CommunityPlazaApi {
            override suspend fun follow(uid: Long, body: CommunityActorMeta) = Response.success(
                CommunityFollowResult(uid = uid, followerCount = 2, following = true, followedBy = true),
            )
            override suspend fun unfollow(uid: Long) = Response.success(
                CommunityFollowResult(uid = uid, followerCount = 1, following = false, followedBy = true),
            )
            override suspend fun follows(kind: String, before: Long?, limit: Int): Response<CommunityFollowPage> {
                captured += Triple(kind, before, limit)
                return when (kind) {
                    CommunityFollowKind.FOLLOWING -> Response.success(
                        CommunityFollowPage(
                            items = listOf(
                                // Deliberately omit following=true to verify defensive normalization
                                CommunityFollowEntry(
                                    uid = 101L,
                                    displayName = "CuratorA",
                                    followedAt = 1_700_000_000L,
                                    following = false,
                                    followedBy = true,
                                ),
                            ),
                            nextBefore = 1_699_000_000L,
                        ),
                    )
                    else -> Response.success(
                        CommunityFollowPage(
                            items = listOf(
                                CommunityFollowEntry(
                                    uid = 202L,
                                    displayName = "FollowerB",
                                    followedAt = 1_700_000_500_000L,
                                    following = false,
                                    followedBy = false,
                                ),
                            ),
                            nextBefore = null,
                        ),
                    )
                }
            }
        }
        val center = CommunityCenter(
            communityApiProvider = Provider { fakeCommunityApi },
            communityPlazaApiProvider = Provider { fakePlazaSocialApi },
            sessionManager = SessionManager,
        ).apply { isLiteOverride = false }

        val initialRev = center.followRevision.value
        val followingPage = center.loadFollows(CommunityFollowKind.FOLLOWING, before = null, limit = 30)
        assertEquals(listOf(Triple("following", null, 30)), captured)
        assertEquals(1, followingPage.items.size)
        assertTrue(followingPage.items.first().following)
        assertTrue(followingPage.items.first().followedBy)
        assertEquals(1_699_000_000L, followingPage.nextBefore)
        assertEquals(true, center.isFollowingCached(101L))

        val followersPage = center.loadFollows(CommunityFollowKind.FOLLOWERS, before = 999L, limit = 20)
        assertEquals(Triple("followers", 999L, 20), captured.last())
        assertFalse(followersPage.items.first().following)
        assertTrue(followersPage.items.first().followedBy)
        assertEquals(false, center.isFollowingCached(202L))

        center.setCommunityFollow(202L, true)
        assertTrue(center.followRevision.value > initialRev)
        assertEquals(true, center.isFollowingCached(202L))

        // Lite mode rejects loadFollows
        center.isLiteOverride = true
        var failed = false
        try {
            center.loadFollows(CommunityFollowKind.FOLLOWING)
        } catch (_: java.io.IOException) {
            failed = true
        }
        assertTrue(failed)
    }

    @Test
    fun `CommunityFollowsViewModel respects initial kind, paginates, switches tabs, and detects account change`() = runTest {
        val fakeCommunityApi = object : CommunityApi {
            override suspend fun userCommunity(uid: Long) = Response.success(UserCommunitySummary(uid = uid))
            override suspend fun notifications(category: String, cursor: String?, limit: Int) =
                Response.success(CommunityNotificationPage())
            override suspend fun unreadNotifications() = Response.success(CommunityUnreadSummary.EMPTY)
            override suspend fun markNotificationsRead(body: CommunityMarkReadRequest) =
                Response.success(CommunityUnreadSummary.EMPTY)
        }
        val fakePlazaSocialApi = object : CommunityPlazaApi {
            override suspend fun follow(uid: Long, body: CommunityActorMeta) = Response.success(
                CommunityFollowResult(uid = uid, following = true, followedBy = true),
            )
            override suspend fun unfollow(uid: Long) = Response.success(
                CommunityFollowResult(uid = uid, following = false, followedBy = true),
            )
            override suspend fun follows(kind: String, before: Long?, limit: Int) = Response.success(
                CommunityFollowPage(
                    items = listOf(
                        CommunityFollowEntry(
                            uid = if (kind == CommunityFollowKind.FOLLOWERS) 303L else 404L,
                            displayName = "Member-$kind",
                            following = kind == CommunityFollowKind.FOLLOWING,
                            followedBy = kind == CommunityFollowKind.FOLLOWERS,
                        ),
                    ),
                    nextBefore = 12345L,
                ),
            )
        }
        val center = CommunityCenter(
            communityApiProvider = Provider { fakeCommunityApi },
            communityPlazaApiProvider = Provider { fakePlazaSocialApi },
            sessionManager = SessionManager,
        ).apply { isLiteOverride = false }

        val vm = CommunityFollowsViewModel(
            saved = SavedStateHandle(mapOf(CommunityFollowsFragment.EXTRA_INITIAL_KIND to CommunityFollowKind.FOLLOWERS)),
            center = center,
        )
        assertEquals(CommunityFollowKind.FOLLOWERS, vm.kind)

        val followersPage = vm.source.load(null)
        assertEquals(12345L, followersPage.nextCursor)
        val followerItem = followersPage.items.single() as CommunityFollowFeedItem
        assertEquals(303L, followerItem.entry.uid)
        assertEquals("followers:303", followerItem.feedKey)

        assertTrue(vm.selectKind(CommunityFollowKind.FOLLOWING))
        assertFalse(vm.selectKind(CommunityFollowKind.FOLLOWING))
        val followingPage = vm.source.load(null)
        val followingItem = followingPage.items.single() as CommunityFollowFeedItem
        assertEquals(404L, followingItem.entry.uid)
        assertEquals("following:404", followingItem.feedKey)
        assertTrue(followingItem.following)

        assertFalse(vm.consumeAccountChange())
        account.value = AccountResponse(user = User(id = 777L, name = "NewUser"))
        assertTrue(vm.consumeAccountChange())
        assertFalse(vm.consumeAccountChange())
    }

    @Test
    fun `CommunityFollowRowView lays out cleanly at 320dp 200 percent font scale and normalizes timestamps`() {
        assertEquals(0L, normalizeEpochMillis(0L))
        assertEquals(1_700_000_000_000L, normalizeEpochMillis(1_700_000_000L))
        assertEquals(1_700_000_000_123L, normalizeEpochMillis(1_700_000_000_123L))

        val app = RuntimeEnvironment.getApplication()
        for (night in listOf(Configuration.UI_MODE_NIGHT_NO, Configuration.UI_MODE_NIGHT_YES)) {
            val config = Configuration(app.resources.configuration).apply {
                setLocale(Locale.SIMPLIFIED_CHINESE)
                fontScale = 2.0f
                uiMode = (uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or night
            }
            val ctx = ContextThemeWrapper(app.createConfigurationContext(config), R.style.AppTheme)
            val glide = Glide.with(app)
            val widthPx = (320 * ctx.resources.displayMetrics.density).toInt()
            val widthSpec = View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY)
            val heightSpec = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)

            val entries = listOf(
                CommunityFollowEntry(
                    uid = 501L,
                    displayName = "超长社区同好昵称测试案例验证不挤压",
                    avatarUrl = null,
                    followedAt = System.currentTimeMillis() - 600_000L,
                    following = true,
                    followedBy = true,
                ),
                CommunityFollowEntry(
                    uid = 502L,
                    displayName = "CuratorTwo",
                    avatarUrl = "https://i.pximg.net/user-profile/img/avatar.jpg",
                    followedAt = 0L,
                    following = false,
                    followedBy = true,
                ),
            )
            for (entry in entries) {
                val row = CommunityFollowRowView(ctx)
                row.bind(
                    entry = entry,
                    isFollowing = entry.following,
                    followBusy = false,
                    isSelf = false,
                    glide = glide,
                    onRowClick = {},
                    onFollowClick = {},
                )
                row.measure(widthSpec, heightSpec)
                row.layout(0, 0, row.measuredWidth, row.measuredHeight)
                assertEquals(widthPx, row.measuredWidth)
                assertTrue("row height should be >= 48dp", row.measuredHeight >= 48)
                row.clear(glide)
            }
        }
    }

    @Test
    fun `CommunityCenter caches user community summary with TTL, skips degraded responses, patches on follow, and clears on account switch`() = runTest {
        var calls = 0
        var degradedNext = false
        var now = 2_000_000L

        val fakeCommunityApi = object : CommunityApi {
            override suspend fun userCommunity(uid: Long): Response<UserCommunitySummary> {
                calls++
                return Response.success(
                    UserCommunitySummary(
                        uid = uid,
                        artlistCount = 4,
                        artlistSaveTotal = 120,
                        plazaPostCount = 3,
                        followerCount = if (uid == 88L) 9 else 5,
                        followingCount = if (uid == 42L) 11 else 2,
                        following = false,
                        followedBy = false,
                        degraded = degradedNext,
                    ),
                )
            }

            override suspend fun notifications(category: String, cursor: String?, limit: Int) =
                Response.success(CommunityNotificationPage())

            override suspend fun unreadNotifications() =
                Response.success(CommunityUnreadSummary.EMPTY)

            override suspend fun markNotificationsRead(body: CommunityMarkReadRequest) =
                Response.success(CommunityUnreadSummary.EMPTY)
        }
        val fakePlazaSocialApi = object : CommunityPlazaApi {
            override suspend fun follow(uid: Long, body: CommunityActorMeta) = Response.success(
                CommunityFollowResult(uid = uid, followerCount = 10, following = true, followedBy = true),
            )

            override suspend fun unfollow(uid: Long) = Response.success(
                CommunityFollowResult(uid = uid, followerCount = 9, following = false, followedBy = true),
            )

            override suspend fun follows(kind: String, before: Long?, limit: Int) =
                Response.success(CommunityFollowPage())
        }

        val center = CommunityCenter(
            communityApiProvider = Provider { fakeCommunityApi },
            communityPlazaApiProvider = Provider { fakePlazaSocialApi },
            sessionManager = SessionManager,
        ).apply {
            isLiteOverride = false
            clock = { now }
        }

        // Initial load hits network and populates cache
        val first = center.loadUserCommunity(88L)
        assertEquals(9, first?.followerCount)
        assertEquals(1, calls)
        assertEquals(first, center.cachedUserCommunity(88L))

        // Repeat within TTL hits cache without network
        now += 30_000L
        val cached = center.loadUserCommunity(88L)
        assertEquals(9, cached?.followerCount)
        assertEquals(1, calls)

        // Load viewer's own community summary too
        assertEquals(11, center.loadUserCommunity(42L)?.followingCount)
        assertEquals(2, calls)
        assertEquals(11, center.cachedUserCommunity(42L)?.followingCount)

        // Following target patches target's cached summary and evicts viewer's summary
        center.setCommunityFollow(88L, true)
        val patched = center.cachedUserCommunity(88L)
        assertEquals(true, patched?.following)
        assertEquals(true, patched?.followedBy)
        assertEquals(10, patched?.followerCount)
        assertNull(center.cachedUserCommunity(42L))

        // Force refresh bypasses cache
        center.loadUserCommunity(88L, force = true)
        assertEquals(3, calls)

        // After TTL expires, cache returns null and load hits network
        now += CommunityCenter.USER_COMMUNITY_CACHE_TTL_MS
        assertNull(center.cachedUserCommunity(88L))
        center.loadUserCommunity(88L)
        assertEquals(4, calls)

        // Degraded responses must never be cached
        degradedNext = true
        val degraded = center.loadUserCommunity(77L)
        assertEquals(true, degraded?.degraded)
        assertNull(center.cachedUserCommunity(77L))
        assertEquals(5, calls)
        degradedNext = false
        center.loadUserCommunity(77L)
        assertEquals(6, calls)
        assertEquals(false, center.cachedUserCommunity(77L)?.degraded)

        // Account switch immediately clears cached summaries
        account.value = AccountResponse(user = User(id = 99L, name = "Other"))
        assertNull(center.cachedUserCommunity(88L))
        assertNull(center.cachedUserCommunity(77L))
    }

    @Test
    fun `CommunityNotificationViewModel auto-marks loaded unread page read when resumed while preserving row highlight and deduplicating taps`() = runTest {
        val readRequests = mutableListOf<CommunityMarkReadRequest>()
        val unreadSave = CommunityNotificationItem(
            id = "artlist:42",
            source = "artlist",
            type = "artlist_save",
            category = CommunityUnreadSummary.CATEGORY_ARTLIST,
            actorUid = 88L,
            actorName = "baimo",
            groupedIds = listOf("artlist:42"),
            artlistId = 7L,
            targetTitle = "桌面端壁纸",
            createdAt = 1_000_000L,
            read = false,
        )
        val fakeCommunityApi = object : CommunityApi {
            override suspend fun userCommunity(uid: Long) = Response.success(UserCommunitySummary(uid = uid))
            override suspend fun notifications(category: String, cursor: String?, limit: Int) = Response.success(
                CommunityNotificationPage(
                    items = listOf(unreadSave),
                    nextCursor = null,
                    unreadCount = 1,
                    byCategory = CommunityUnreadByCategory(artlist = 1),
                ),
            )
            override suspend fun unreadNotifications() = Response.success(
                CommunityUnreadSummary(unreadCount = 1, byCategory = CommunityUnreadByCategory(artlist = 1)),
            )
            override suspend fun markNotificationsRead(body: CommunityMarkReadRequest): Response<CommunityUnreadSummary> {
                readRequests += body
                return Response.success(CommunityUnreadSummary.EMPTY)
            }
        }
        val fakePlazaSocialApi = object : CommunityPlazaApi {
            override suspend fun follow(uid: Long, body: CommunityActorMeta) = Response.success(CommunityFollowResult())
            override suspend fun unfollow(uid: Long) = Response.success(CommunityFollowResult())
            override suspend fun follows(kind: String, before: Long?, limit: Int) = Response.success(CommunityFollowPage())
        }

        val center = CommunityCenter(
            communityApiProvider = Provider { fakeCommunityApi },
            communityPlazaApiProvider = Provider { fakePlazaSocialApi },
            sessionManager = SessionManager,
        ).apply {
            isLiteOverride = false
            writeScope = this@runTest
        }
        val vm = CommunityNotificationViewModel(SavedStateHandle(), center)

        // Loading page 1 keeps row highlighted and stages pendingAutoRead without clearing before resume
        val feedPage = vm.source.load(null)
        val firstRow = feedPage.items.single() as CommunityNotificationFeedItem
        assertFalse(firstRow.notification.read)
        assertEquals(1, center.unread.value.unreadCount)
        val pending = vm.pendingAutoRead.value
        assertNotNull(pending)
        assertEquals(listOf("artlist:42"), pending?.unreadIds)
        assertTrue(readRequests.isEmpty())

        // Once the tab resumes, auto-ack clears the external red badge synchronously and posts exact IDs
        vm.acknowledgeLoadedPage(pending!!)
        assertNull(vm.pendingAutoRead.value)
        assertEquals(0, center.unread.value.unreadCount)
        assertEquals(0, center.unread.value.byCategory.artlist)

        testScheduler.advanceUntilIdle()
        assertEquals(1, readRequests.size)
        assertEquals(listOf("artlist:42"), readRequests.single().ids)
        assertNull(readRequests.single().category)

        // Tapping the already-acknowledged row must not fire a duplicate POST /read
        vm.markItemRead(firstRow.notification)
        testScheduler.advanceUntilIdle()
        assertEquals(1, readRequests.size)
    }

    @Test
    fun `CommunityNotificationViewModel auto-mark falls back to category when unreads exceed page 1 and respects partial loads`() = runTest {
        val readRequests = mutableListOf<CommunityMarkReadRequest>()
        var nextPage = CommunityNotificationPage(
            items = listOf(
                CommunityNotificationItem(
                    id = "artlist:1",
                    source = "artlist",
                    type = "artlist_save",
                    category = CommunityUnreadSummary.CATEGORY_ARTLIST,
                    groupedIds = listOf("artlist:1"),
                    read = false,
                ),
            ),
            unreadCount = 5,
            byCategory = CommunityUnreadByCategory(reply = 2, artlist = 3),
            partial = false,
        )
        val fakeCommunityApi = object : CommunityApi {
            override suspend fun userCommunity(uid: Long) = Response.success(UserCommunitySummary(uid = uid))
            override suspend fun notifications(category: String, cursor: String?, limit: Int) = Response.success(nextPage)
            override suspend fun unreadNotifications() = Response.success(CommunityUnreadSummary.EMPTY)
            override suspend fun markNotificationsRead(body: CommunityMarkReadRequest): Response<CommunityUnreadSummary> {
                readRequests += body
                val remaining = if (body.category == CommunityUnreadSummary.CATEGORY_ARTLIST) {
                    CommunityUnreadSummary(unreadCount = 2, byCategory = CommunityUnreadByCategory(reply = 2))
                } else {
                    CommunityUnreadSummary.EMPTY
                }
                return Response.success(remaining)
            }
        }
        val fakePlazaSocialApi = object : CommunityPlazaApi {
            override suspend fun follow(uid: Long, body: CommunityActorMeta) = Response.success(CommunityFollowResult())
            override suspend fun unfollow(uid: Long) = Response.success(CommunityFollowResult())
            override suspend fun follows(kind: String, before: Long?, limit: Int) = Response.success(CommunityFollowPage())
        }

        val center = CommunityCenter(
            communityApiProvider = Provider { fakeCommunityApi },
            communityPlazaApiProvider = Provider { fakePlazaSocialApi },
            sessionManager = SessionManager,
        ).apply {
            isLiteOverride = false
            writeScope = this@runTest
        }
        val vm = CommunityNotificationViewModel(SavedStateHandle(), center)

        // Case A: 5 total unreads with only 1 on page 1 -> falls back to category="all"
        vm.source.load(null)
        vm.acknowledgeLoadedPage(vm.pendingAutoRead.value!!)
        assertEquals(0, center.unread.value.unreadCount)
        testScheduler.advanceUntilIdle()
        assertEquals(CommunityMarkReadRequest(category = CommunityUnreadSummary.CATEGORY_ALL, ids = null), readRequests.last())

        // Case B: partial degraded load -> marks only loaded IDs, never wipes unseen plaza unreads
        nextPage = CommunityNotificationPage(
            items = listOf(
                CommunityNotificationItem(
                    id = "artlist:2",
                    source = "artlist",
                    type = "artlist_save",
                    category = CommunityUnreadSummary.CATEGORY_ARTLIST,
                    groupedIds = listOf("artlist:2"),
                    read = false,
                ),
            ),
            unreadCount = 3,
            byCategory = CommunityUnreadByCategory(artlist = 3),
            partial = true,
        )
        vm.source.load(null)
        vm.acknowledgeLoadedPage(vm.pendingAutoRead.value!!)
        testScheduler.advanceUntilIdle()
        assertEquals(CommunityMarkReadRequest(category = null, ids = listOf("artlist:2")), readRequests.last())

        // Case C: single-category filter clears only the viewed category, keeping other categories intact
        assertTrue(vm.selectCategory(CommunityUnreadSummary.CATEGORY_ARTLIST))
        nextPage = CommunityNotificationPage(
            items = listOf(
                CommunityNotificationItem(
                    id = "artlist:3",
                    source = "artlist",
                    type = "artlist_save",
                    category = CommunityUnreadSummary.CATEGORY_ARTLIST,
                    groupedIds = listOf("artlist:3"),
                    read = false,
                ),
            ),
            unreadCount = 5,
            byCategory = CommunityUnreadByCategory(reply = 2, artlist = 3),
            partial = false,
        )
        vm.source.load(null)
        vm.acknowledgeLoadedPage(vm.pendingAutoRead.value!!)
        assertEquals(2, center.unread.value.unreadCount)
        assertEquals(2, center.unread.value.byCategory.reply)
        assertEquals(0, center.unread.value.byCategory.artlist)
        testScheduler.advanceUntilIdle()
        assertEquals(CommunityMarkReadRequest(category = CommunityUnreadSummary.CATEGORY_ARTLIST, ids = null), readRequests.last())
    }

    @Test
    fun `CommunityCenter durable mark-read blocks stale refreshUnread while in flight and rolls back on failure`() = runTest {
        val readGate = CompletableDeferred<Response<CommunityUnreadSummary>>()
        var unreadPollCalls = 0
        var failNextRead = false
        var now = 2_000_000L

        val fakeCommunityApi = object : CommunityApi {
            override suspend fun userCommunity(uid: Long) = Response.success(UserCommunitySummary(uid = uid))
            override suspend fun notifications(category: String, cursor: String?, limit: Int) =
                Response.success(CommunityNotificationPage())
            override suspend fun unreadNotifications(): Response<CommunityUnreadSummary> {
                unreadPollCalls++
                return Response.success(
                    CommunityUnreadSummary(unreadCount = 2, byCategory = CommunityUnreadByCategory(artlist = 2)),
                )
            }
            override suspend fun markNotificationsRead(body: CommunityMarkReadRequest): Response<CommunityUnreadSummary> {
                if (failNextRead) {
                    return Response.error(503, """{"error":"unavailable"}""".toResponseBody("application/json".toMediaType()))
                }
                return readGate.await()
            }
        }
        val fakePlazaSocialApi = object : CommunityPlazaApi {
            override suspend fun follow(uid: Long, body: CommunityActorMeta) = Response.success(CommunityFollowResult())
            override suspend fun unfollow(uid: Long) = Response.success(CommunityFollowResult())
            override suspend fun follows(kind: String, before: Long?, limit: Int) = Response.success(CommunityFollowPage())
        }

        val center = CommunityCenter(
            communityApiProvider = Provider { fakeCommunityApi },
            communityPlazaApiProvider = Provider { fakePlazaSocialApi },
            sessionManager = SessionManager,
        ).apply {
            isLiteOverride = false
            clock = { now }
            writeScope = this@runTest
        }

        // Seed 2 unread artlist notifications
        assertEquals(2, center.refreshUnread(force = true)?.unreadCount)
        assertEquals(1, unreadPollCalls)

        // Start durable read write -> badge clears synchronously to 0
        val inFlight = center.markNotificationsReadDurable(
            ids = listOf("artlist:10", "artlist:11"),
            optimisticCountsByCategory = mapOf(CommunityUnreadSummary.CATEGORY_ARTLIST to 2),
        )
        assertEquals(0, center.unread.value.unreadCount)

        // Returning to Artlists/MainActivity triggers refreshUnread while POST is still in flight ->
        // must NOT hit server or resurrect the old count of 2
        now += CommunityCenter.UNREAD_POLL_MIN_INTERVAL_MS + 1_000L
        assertEquals(0, center.refreshUnread(force = true)?.unreadCount)
        assertEquals(1, unreadPollCalls)
        assertEquals(0, center.unread.value.unreadCount)

        // Complete POST /read -> authoritative 0 sticks
        readGate.complete(Response.success(CommunityUnreadSummary.EMPTY))
        assertTrue(inFlight.await())
        assertEquals(0, center.unread.value.unreadCount)

        // Failure case: rollback restores previous summary and resets poll throttle
        now += CommunityCenter.UNREAD_POLL_MIN_INTERVAL_MS + 1_000L
        assertEquals(2, center.refreshUnread(force = false)?.unreadCount)
        assertEquals(2, unreadPollCalls)

        failNextRead = true
        val failed = center.markNotificationsReadDurable(category = CommunityUnreadSummary.CATEGORY_ALL)
        assertEquals(0, center.unread.value.unreadCount)
        assertFalse(failed.await())
        assertEquals(2, center.unread.value.unreadCount)
        // Throttle was reset on failure, so an immediate non-forced refresh hits network again
        assertEquals(2, center.refreshUnread(force = false)?.unreadCount)
        assertEquals(3, unreadPollCalls)
    }

    @Test
    fun `CommunityNotificationViewModel retries after failed auto-ack and drops pending auto-ack across account switch`() = runTest {
        var readCalls = 0
        var failFirst = true
        var currentItem = CommunityNotificationItem(
            id = "artlist:99",
            source = "artlist",
            type = "artlist_save",
            category = CommunityUnreadSummary.CATEGORY_ARTLIST,
            groupedIds = listOf("artlist:99"),
            read = false,
        )
        val fakeCommunityApi = object : CommunityApi {
            override suspend fun userCommunity(uid: Long) = Response.success(UserCommunitySummary(uid = uid))
            override suspend fun notifications(category: String, cursor: String?, limit: Int) = Response.success(
                CommunityNotificationPage(
                    items = listOf(currentItem),
                    unreadCount = 1,
                    byCategory = CommunityUnreadByCategory(artlist = 1),
                ),
            )
            override suspend fun unreadNotifications() = Response.success(CommunityUnreadSummary.EMPTY)
            override suspend fun markNotificationsRead(body: CommunityMarkReadRequest): Response<CommunityUnreadSummary> {
                readCalls++
                if (failFirst) {
                    failFirst = false
                    return Response.error(503, """{"error":"down"}""".toResponseBody("application/json".toMediaType()))
                }
                return Response.success(CommunityUnreadSummary.EMPTY)
            }
        }
        val fakePlazaSocialApi = object : CommunityPlazaApi {
            override suspend fun follow(uid: Long, body: CommunityActorMeta) = Response.success(CommunityFollowResult())
            override suspend fun unfollow(uid: Long) = Response.success(CommunityFollowResult())
            override suspend fun follows(kind: String, before: Long?, limit: Int) = Response.success(CommunityFollowPage())
        }

        val center = CommunityCenter(
            communityApiProvider = Provider { fakeCommunityApi },
            communityPlazaApiProvider = Provider { fakePlazaSocialApi },
            sessionManager = SessionManager,
        ).apply {
            isLiteOverride = false
            writeScope = this@runTest
        }
        val vm = CommunityNotificationViewModel(SavedStateHandle(), center)

        // First auto-ack fails -> rolls back unread count and releases tracked ID so tapping retries
        vm.source.load(null)
        vm.acknowledgeLoadedPage(vm.pendingAutoRead.value!!)
        testScheduler.advanceUntilIdle()
        assertEquals(1, readCalls)
        assertEquals(1, center.unread.value.unreadCount)

        vm.markItemRead(currentItem)
        testScheduler.advanceUntilIdle()
        assertEquals(2, readCalls)
        assertEquals(0, center.unread.value.unreadCount)

        // Pending auto-ack staged for a fresh item on account 42 must be ignored after switching to account 99
        currentItem = currentItem.copy(id = "artlist:100", groupedIds = listOf("artlist:100"))
        vm.source.load(null)
        val pendingFromOldAccount = vm.pendingAutoRead.value!!
        account.value = AccountResponse(user = User(id = 99L, name = "Other"))
        vm.acknowledgeLoadedPage(pendingFromOldAccount)
        testScheduler.advanceUntilIdle()
        assertEquals(2, readCalls)
    }
}
