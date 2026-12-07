package ceui.pixiv.ui.artlist

import android.app.Application
import android.content.Context
import androidx.lifecycle.MutableLiveData
import ceui.lisa.activities.Shaft
import ceui.lisa.utils.Settings
import ceui.loxia.User
import ceui.pixiv.api.model.AccountResponse
import ceui.pixiv.session.SessionManager
import com.google.gson.Gson
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import retrofit2.Response
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ArtlistBridgeTest {
    private lateinit var account: MutableLiveData<AccountResponse>
    private var oldAccount: AccountResponse? = null
    private var oldApi: ArtlistApi? = null
    private var oldSettings: Settings? = null
    private var oldContext: Context? = null

    @Before
    fun setUp() {
        account = ReflectionHelpers.getField(SessionManager, "_loggedInAccount")
        oldAccount = account.value
        account.value = AccountResponse(user = User(id = 42L))
        oldSettings = Shaft.sSettings
        Shaft.sSettings = Settings()
        oldContext = ReflectionHelpers.getStaticField(Shaft::class.java, "sContext")
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", RuntimeEnvironment.getApplication())
        oldApi = ArtlistRepository.apiOverride
    }

    @After
    fun tearDown() {
        ArtlistRepository.apiOverride = oldApi
        account.value = oldAccount
        Shaft.sSettings = oldSettings
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", oldContext)
    }

    @Test
    fun `artlist json parses overlapCount defaulting to zero`() {
        val gson = Gson()
        val legacy = gson.fromJson(
            """{"id":1,"uid":2,"name":"Test","description":"","ownerName":"A","workCount":3,"saveCount":1,"saved":false,"cover":null}""",
            Artlist::class.java,
        )
        val overlapped = gson.fromJson(
            """{"id":1,"uid":2,"name":"Test","description":"","ownerName":"A","workCount":3,"saveCount":1,"saved":false,"cover":null,"overlapCount":4}""",
            Artlist::class.java,
        )
        assertEquals(0, legacy.overlapCount)
        assertEquals(4, overlapped.overlapCount)
    }

    @Test
    fun `byWork related and unified workCommunity forward expected arguments`() = runTest {
        val calls = mutableListOf<String>()
        val sample = Artlist(7L, 99L, "Curated", "", "Owner", 10, 5, false, null, overlapCount = 3)
        val post = ceui.pixiv.plaza.PlazaPost(
            id = 88L, uid = 42L, displayName = "Bob", text = "hi", createdAt = 1L,
            objectId = 555L, objectType = "illust", replyTo = null, likeCount = 1, replyCount = 0,
            liked = false, images = emptyList(), title = "",
        )
        ArtlistRepository.apiOverride = Proxy.newProxyInstance(
            ArtlistApi::class.java.classLoader,
            arrayOf(ArtlistApi::class.java),
        ) { _, method, args ->
            calls += "${method.name}:${args?.toList()}"
            when (method.name) {
                "byWork" -> Response.success(ArtlistByWorkPage(totalCount = 1, items = listOf(sample)))
                "related" -> Response.success(ArtlistRelatedPage(items = listOf(sample)))
                "workCommunity" -> Response.success(
                    WorkCommunityResponse(
                        artlists = ArtlistByWorkPage(totalCount = 1, items = listOf(sample)),
                        plazaPosts = listOf(post),
                    )
                )
                else -> error("unexpected ${method.name}")
            }
        } as ArtlistApi

        val byWork = ArtlistRepository.byWork(42L, 555L, limit = 6)
        assertEquals(1, byWork.totalCount)
        assertEquals(7L, byWork.items.single().id)

        val related = ArtlistRepository.related(42L, 7L, limit = 6)
        assertEquals(3, related.items.single().overlapCount)

        val community = ArtlistRepository.workCommunity(42L, 555L, objectType = "illust", artlistLimit = 6, plazaLimit = 3)
        assertEquals(1, community.artlists.totalCount)
        assertEquals(88L, community.plazaPosts.single().id)
        assertTrue(calls.any { it.startsWith("byWork:[555, 6,") })
        assertTrue(calls.any { it.startsWith("related:[7, 6,") })
        assertTrue(calls.any { it.startsWith("workCommunity:[555, illust, 6, 3,") })
    }
}
