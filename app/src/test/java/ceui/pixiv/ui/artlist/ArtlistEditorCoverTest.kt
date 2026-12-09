package ceui.pixiv.ui.artlist

import android.app.Application
import android.content.Context
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.SavedStateHandle
import ceui.lisa.activities.Shaft
import ceui.lisa.utils.GlideUrlChild
import ceui.lisa.utils.Settings
import ceui.loxia.ImageUrls
import ceui.loxia.User
import ceui.pixiv.api.model.AccountResponse
import ceui.pixiv.api.model.Illust
import ceui.pixiv.session.SessionManager
import ceui.pixiv.shaftapi.MediaObject
import ceui.pixiv.shaftapi.MediaResource
import java.io.File
import java.lang.reflect.Proxy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], application = Application::class)
class ArtlistEditorCoverTest {
    private val testDispatcher = StandardTestDispatcher()
    private lateinit var account: MutableLiveData<AccountResponse>
    private var oldAccount: AccountResponse? = null
    private var oldApi: ArtlistApi? = null
    private var oldUploader: ArtlistCoverUploader? = null
    private var oldSettings: Settings? = null
    private var oldContext: Context? = null

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        account = ReflectionHelpers.getField(SessionManager, "_loggedInAccount")
        oldAccount = account.value
        account.value = AccountResponse(user = User(id = 42L, name = "Alice"))
        oldSettings = Shaft.sSettings
        Shaft.sSettings = Settings()
        oldContext = ReflectionHelpers.getStaticField(Shaft::class.java, "sContext")
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", RuntimeEnvironment.getApplication())
        oldApi = ArtlistRepository.apiOverride
        oldUploader = ArtlistEditorModel.coverUploaderOverride
    }

    @After
    fun tearDown() {
        ArtlistRepository.apiOverride = oldApi
        ArtlistEditorModel.coverUploaderOverride = oldUploader
        account.value = oldAccount
        Shaft.sSettings = oldSettings
        ReflectionHelpers.setStaticField(Shaft::class.java, "sContext", oldContext)
        Dispatchers.resetMain()
    }

    @Test
    fun `artlistCoverModel prefers custom coverImage and falls back to work cover when absent`() {
        val workCover = Illust(
            id = 100L,
            image_urls = ImageUrls(medium = "https://i.pximg.net/work-100.jpg"),
        )
        val customA = ArtlistCoverImage(
            mediaId = "11111111-1111-4111-8111-111111111111",
            width = 1080,
            height = 1080,
            contentType = "image/jpeg",
            url = "https://api.pixshaft.com/pixshaft-private/users/42/a.jpg?sig=1",
            expiresAt = 2_000_000_000_000L,
            resourceList = listOf(
                MediaResource("medium", "https://api.pixshaft.com/pixshaft-private/users/42/a.medium.webp?sig=1", 2_000_000_000_000L),
            ),
        )
        val customB = customA.copy(
            url = "https://api.pixshaft.com/pixshaft-private/users/42/a.jpg?sig=2",
            resourceList = listOf(
                MediaResource("medium", "https://api.pixshaft.com/pixshaft-private/users/42/a.medium.webp?sig=2", 2_000_000_000_000L),
            ),
        )

        val withCustom = Artlist(1L, 42L, "List", "", "Alice", 2, 0, false, workCover, coverMediaId = customA.mediaId, coverImage = customA)
        val modelA = artlistCoverModel(withCustom)
        assertTrue(modelA is ArtlistCoverMediaUrl)
        val urlA = modelA as ArtlistCoverMediaUrl
        assertEquals("artlist-cover-v1:${customA.mediaId}:medium", urlA.cacheKey)
        assertTrue(urlA.toStringUrl().contains("a.medium.webp?sig=1"))

        val modelB = artlistCoverModel(withCustom.copy(coverImage = customB)) as ArtlistCoverMediaUrl
        assertEquals("Stable disk cache key across rotated signatures", urlA.cacheKey, modelB.cacheKey)
        assertNotEquals("Distinct transport model per signed URL", urlA, modelB)

        val withoutCustom = withCustom.copy(coverMediaId = null, coverImage = null)
        val fallback = artlistCoverModel(withoutCustom)
        assertTrue(fallback is GlideUrlChild)
        assertEquals("https://i.pximg.net/work-100.jpg", (fallback as GlideUrlChild).toStringUrl())
    }

    @Test
    fun `editor uploads cropped cover, reuses uploaded mediaId on retry, and supports restoring default cover`() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val croppedFile = File(File(context.cacheDir, "artlist_covers").apply { mkdirs() }, "cover_test.jpg")
        croppedFile.writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xD9.toByte()))

        val mediaId = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        val existingCustom = ArtlistCoverImage(
            mediaId = "99999999-9999-4999-8999-999999999999",
            width = 1080,
            height = 1080,
            contentType = "image/jpeg",
            url = "https://api.pixshaft.com/pixshaft-private/users/42/old.jpg",
            expiresAt = 2_000_000_000_000L,
        )
        val detailItem = Artlist(
            id = 7L,
            uid = 42L,
            name = "Summer",
            description = "Nice",
            ownerName = "Alice",
            workCount = 2,
            saveCount = 1,
            saved = false,
            cover = Illust(id = 55L, image_urls = ImageUrls(medium = "https://i.pximg.net/55.jpg")),
            coverMediaId = existingCustom.mediaId,
            coverImage = existingCustom,
        )

        var uploadCalls = 0
        var failEditOnce = true
        val capturedEdits = mutableListOf<ArtlistEdit>()

        ArtlistEditorModel.coverUploaderOverride = { _, uri, _, _, onProgress, ownerUid ->
            uploadCalls++
            assertEquals(42L, ownerUid)
            assertEquals("file", uri.scheme)
            onProgress(50)
            onProgress(100)
            MediaObject(
                id = mediaId,
                objectKey = "users/42/$mediaId.jpg",
                contentType = "image/jpeg",
                size = croppedFile.length(),
                width = 1080,
                height = 1080,
                createdAt = "2026-12-09T00:00:00Z",
                url = "https://api.pixshaft.com/pixshaft-private/users/42/$mediaId.jpg",
                expiresAt = 2_000_000_000_000L,
            )
        }

        ArtlistRepository.apiOverride = Proxy.newProxyInstance(
            ArtlistApi::class.java.classLoader,
            arrayOf(ArtlistApi::class.java),
        ) { _, method, args ->
            when (method.name) {
                "detail" -> Response.success(detailItem)
                "edit" -> {
                    val body = args!![3] as ArtlistEdit
                    capturedEdits += body
                    if (failEditOnce) {
                        failEditOnce = false
                        Response.error<Artlist>(503, """{"error":"artlist_unavailable"}""".toResponseBody("application/json".toMediaType()))
                    } else {
                        Response.success(
                            detailItem.copy(
                                name = body.name ?: detailItem.name,
                                description = body.description ?: detailItem.description,
                                coverMediaId = when {
                                    body.clearCoverImage == true -> null
                                    body.coverMediaId != null -> body.coverMediaId
                                    else -> detailItem.coverMediaId
                                },
                                coverImage = when {
                                    body.clearCoverImage == true -> null
                                    body.coverMediaId != null -> existingCustom.copy(mediaId = body.coverMediaId)
                                    else -> detailItem.coverImage
                                },
                            ),
                        )
                    }
                }
                else -> error("Unexpected call ${method.name}")
            }
        } as ArtlistApi

        val saved = SavedStateHandle(mapOf(ArtlistNavigation.ID to 7L))
        val vm = ArtlistEditorModel(saved)
        advanceUntilIdle()
        assertTrue(vm.state.value.hasCustomCover)
        assertEquals(existingCustom.mediaId, vm.state.value.serverCoverMediaId)

        // Pick a newly cropped cover and save: first edit fails after upload completes
        vm.setCroppedCover(croppedFile.absolutePath)
        vm.save(context.contentResolver)
        advanceUntilIdle()
        assertEquals(1, uploadCalls)
        assertNotNull(vm.state.value.error)
        assertNull(vm.state.value.completed)

        // Retry save: must NOT upload again, should reuse uploaded mediaId and clean up cache file
        vm.save(context.contentResolver)
        advanceUntilIdle()
        assertEquals("Retry must reuse already uploaded mediaId", 1, uploadCalls)
        assertEquals(mediaId, capturedEdits.last().coverMediaId)
        assertNull(capturedEdits.last().clearCoverImage)
        assertEquals(mediaId, vm.state.value.completed?.coverMediaId)
        assertFalse("Temp cropped file should be cleaned up after save", croppedFile.exists())

        // Restore default cover on the same list -> sends clearCoverImage = true
        vm.consumeResult()
        vm.restoreDefaultCover()
        assertFalse(vm.state.value.hasCustomCover)
        vm.save(context.contentResolver)
        advanceUntilIdle()
        assertEquals(true, capturedEdits.last().clearCoverImage)
        assertNull(capturedEdits.last().coverMediaId)
        assertNull(vm.state.value.completed?.coverMediaId)
    }

    @Test
    fun `editing text only keeps existing custom cover untouched`() = runTest {
        val context = RuntimeEnvironment.getApplication()
        val existingMediaId = "55555555-5555-4555-8555-555555555555"
        val detailItem = Artlist(
            id = 9L,
            uid = 42L,
            name = "Old",
            description = "Desc",
            ownerName = "Alice",
            workCount = 1,
            saveCount = 0,
            saved = false,
            cover = null,
            coverMediaId = existingMediaId,
        )
        var lastEdit: ArtlistEdit? = null
        ArtlistRepository.apiOverride = Proxy.newProxyInstance(
            ArtlistApi::class.java.classLoader,
            arrayOf(ArtlistApi::class.java),
        ) { _, method, args ->
            when (method.name) {
                "detail" -> Response.success(detailItem)
                "edit" -> {
                    lastEdit = args!![3] as ArtlistEdit
                    Response.success(detailItem.copy(name = lastEdit!!.name ?: detailItem.name))
                }
                else -> error("Unexpected call ${method.name}")
            }
        } as ArtlistApi

        val vm = ArtlistEditorModel(SavedStateHandle(mapOf(ArtlistNavigation.ID to 9L)))
        advanceUntilIdle()
        vm.name = "Renamed"
        vm.save(context.contentResolver)
        advanceUntilIdle()

        assertEquals("Renamed", lastEdit?.name)
        assertNull(lastEdit?.coverMediaId)
        assertNull(lastEdit?.clearCoverImage)
        assertEquals(existingMediaId, vm.state.value.completed?.coverMediaId)
    }
}
