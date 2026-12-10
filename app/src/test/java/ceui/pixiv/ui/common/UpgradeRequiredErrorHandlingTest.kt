package ceui.pixiv.ui.common

import android.app.Application
import androidx.fragment.app.Fragment
import androidx.fragment.app.FragmentActivity
import ceui.lisa.R
import ceui.lisa.network.ShaftApiV2Client
import ceui.pixiv.feeds.host.ShaftFeedHost
import ceui.pixiv.shaftapi.ClientVersionInterceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import retrofit2.HttpException
import retrofit2.Response as RetrofitResponse

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class UpgradeRequiredErrorHandlingTest {

    private fun httpException(url: String, code: Int, body: String): HttpException {
        val raw = Response.Builder()
            .request(Request.Builder().url(url).build())
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message(if (code == 426) "Upgrade Required" else "Error")
            .build()
        val responseBody = body.toResponseBody("application/json".toMediaType())
        return HttpException(RetrofitResponse.error<Unit>(responseBody, raw))
    }

    @Test
    fun `first party HTTP 426 renders localized upgrade prompt instead of raw JSON`() {
        val ctx = RuntimeEnvironment.getApplication()

        val pixshaft426 = httpException(
            url = "https://pixshaft.com/v1/discover/tag-rank",
            code = 426,
            body = """{"error":"upgrade_required","feature":"tag_rank","minVersionCode":44100,"minVersionName":"4.9.14"}""",
        )
        assertTrue(ClientVersionInterceptor.isFirstPartyUpgradeRequired(pixshaft426))
        assertEquals(
            ctx.getString(R.string.upgrade_required_version_message, "4.9.14"),
            pixshaft426.getHumanReadableMessage(ctx),
        )

        val v2DualCompat426 = httpException(
            url = "${ShaftApiV2Client.BASE_URL}api/v1/discover/wallpapers",
            code = 426,
            body = """{"error":{"code":"upgrade_required","user_message":"旧版文案"},"minVersionCode":44100,"minVersionName":"4.9.14"}""",
        )
        assertTrue(ClientVersionInterceptor.isFirstPartyUpgradeRequired(v2DualCompat426))
        assertEquals(
            ctx.getString(R.string.upgrade_required_version_message, "4.9.14"),
            v2DualCompat426.getHumanReadableMessage(ctx),
        )

        val generic426 = httpException(
            url = "https://api.pixshaft.com/v1/probe/upgrade-required",
            code = 426,
            body = """{"error":"upgrade_required"}""",
        )
        assertEquals(
            ctx.getString(R.string.upgrade_required_message),
            generic426.getHumanReadableMessage(ctx),
        )
    }

    @Test
    fun `third party HTTP 426 is rejected and never triggers Shaft upgrade UI`() {
        val foreign426 = httpException(
            url = "https://app-api.pixiv.net/v1/illust/ranking",
            code = 426,
            body = """{"error":"upgrade_required","minVersionName":"9.9.9"}""",
        )
        assertFalse(ClientVersionInterceptor.isFirstPartyUpgradeRequired(foreign426))

        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val fragment = Fragment()
        controller.get().supportFragmentManager.beginTransaction().add(fragment, "f").commitNow()
        assertNull(ShaftFeedHost.errorAction(fragment, foreign426))
    }

    @Test
    fun `ShaftFeedHost exposes upgrade action hiding retry hint for first party 426 only`() {
        val controller = Robolectric.buildActivity(FragmentActivity::class.java).setup()
        val fragment = Fragment()
        controller.get().supportFragmentManager.beginTransaction().add(fragment, "f").commitNow()

        val firstParty426 = httpException(
            url = "${ShaftApiV2Client.BASE_URL}api/v1/discover/series",
            code = 426,
            body = """{"error":"upgrade_required","minVersionName":"4.9.14"}""",
        )
        val action = ShaftFeedHost.errorAction(fragment, firstParty426)
        assertNotNull(action)
        assertEquals(fragment.getString(R.string.upgrade_required_action), action!!.label)
        assertTrue(action.hideRetryHint)

        val server500 = httpException(
            url = "${ShaftApiV2Client.BASE_URL}api/v1/discover/series",
            code = 500,
            body = """{"error":"internal"}""",
        )
        assertNull(ShaftFeedHost.errorAction(fragment, server500))
    }

    @Test
    fun `ShaftApiV2Client installs ClientVersionInterceptor on its OkHttp client`() {
        val field = ShaftApiV2Client::class.java.getDeclaredField("httpClient").apply {
            isAccessible = true
        }
        val okHttp = field.get(ShaftApiV2Client) as okhttp3.OkHttpClient
        assertTrue(
            "ShaftApiV2Client must install ClientVersionInterceptor",
            okHttp.interceptors.any { it is ClientVersionInterceptor },
        )
    }
}
