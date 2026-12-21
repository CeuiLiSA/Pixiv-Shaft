package ceui.lisa.http

import android.content.Context
import ceui.lisa.R
import ceui.pixiv.banner.BannerCategory
import ceui.pixiv.banner.BannerRequest
import ceui.pixiv.banner.host.InAppBanners
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import timber.log.Timber

/** Checks the non-direct Cloudflare image route without delaying the image response. */
@Singleton
class ImageEdgeRouteNotice @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val probeStarted = AtomicBoolean()
    private val pendingNotice = AtomicBoolean()

    fun observe(client: OkHttpClient): OkHttpClient {
        val probeClient by lazy {
            client.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .callTimeout(4, TimeUnit.SECONDS)
                .build()
        }
        return client.newBuilder().addInterceptor { chain ->
            val request = chain.request()
            val response = chain.proceed(request)
            if (request.method == "GET" &&
                request.url.isHttps &&
                request.url.host == CronetEdgeRouter.PXIMG_I_HOST &&
                request.url.encodedPath != TRACE_PATH &&
                response.request.url == request.url &&
                response.isSuccessful &&
                !response.hasCloudflareHeaders() &&
                probeStarted.compareAndSet(false, true)
            ) {
                val url = request.url.newBuilder().encodedPath(TRACE_PATH).query(null).fragment(null).build()
                val probe = Request.Builder().url(url).cacheControl(CacheControl.FORCE_NETWORK).build()
                probeClient.newCall(probe).enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        Timber.tag(TAG).d(e, "Image edge trace unavailable")
                    }

                    override fun onResponse(call: Call, response: Response) {
                        response.use {
                            if (suggestsUnexpectedOrigin(it)) {
                                pendingNotice.set(true)
                                onBannerReady()
                            }
                        }
                    }
                })
            }
            response
        }.build()
    }

    fun onBannerReady() {
        if (!InAppBanners.isReady() || !pendingNotice.compareAndSet(true, false)) return
        InAppBanners.manager.enqueue(
            BannerRequest.Text(
                id = TAG,
                title = context.getString(R.string.image_edge_route_notice_title),
                message = context.getString(R.string.image_edge_route_notice_message),
                dedupKey = TAG,
                category = BannerCategory.System,
                autoDismissMillis = 8_000L,
            ),
        )
    }

    companion object {
        private const val TAG = "ImageEdgeRouteNotice"
        private const val TRACE_PATH = "/cdn-cgi/trace"

        // A successful image followed by a non-Cloudflare rejection of Trace is only a hint.
        internal fun suggestsUnexpectedOrigin(response: Response): Boolean =
            (response.code == 403 || response.code == 404) &&
                response.request.url.host == CronetEdgeRouter.PXIMG_I_HOST &&
                !response.hasCloudflareHeaders()

        private fun Response.hasCloudflareHeaders(): Boolean =
            !header("CF-Ray").isNullOrBlank() || header("Server").equals("cloudflare", ignoreCase = true)
    }
}
