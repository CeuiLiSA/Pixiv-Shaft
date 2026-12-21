package ceui.lisa.http

import android.content.Context
import android.graphics.Rect
import ceui.lisa.R
import ceui.pixiv.banner.BannerCategory
import ceui.pixiv.banner.BannerRequest
import ceui.pixiv.banner.host.InAppBanners
import com.bumptech.glide.load.DataSource
import com.bumptech.glide.load.engine.GlideException
import com.bumptech.glide.load.model.GlideUrl
import com.bumptech.glide.request.RequestListener
import com.bumptech.glide.request.target.Target
import com.bumptech.glide.request.target.ViewTarget
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.function.BooleanSupplier
import java.util.function.Supplier
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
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
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    fun displayListener(client: Supplier<OkHttpClient>, isBusy: BooleanSupplier): RequestListener<Any> =
        object : RequestListener<Any> {
            override fun onLoadFailed(
                error: GlideException?,
                model: Any?,
                target: Target<Any>,
                isFirstResource: Boolean,
            ): Boolean = false

            override fun onResourceReady(
                resource: Any,
                model: Any,
                target: Target<Any>?,
                dataSource: DataSource,
                isFirstResource: Boolean,
            ): Boolean {
                if (probeStarted.get() || model !is GlideUrl || target !is ViewTarget<*, *>) return false
                val url = model.toStringUrl().toHttpUrlOrNull() ?: return false
                if (!url.isHttps || url.host != CronetEdgeRouter.PXIMG_I_HOST) return false
                val view = target.view
                val displayedRequest = target.request
                view.postOnAnimation {
                    if (target.request === displayedRequest && view.isShown && view.getGlobalVisibleRect(Rect()) &&
                        probeStarted.compareAndSet(false, true)
                    ) {
                        Timber.tag(TAG).d("First visible Pixiv image source=%s, waiting up to 3000ms for idle", dataSource)
                        scope.launch {
                            val idle = awaitIdleWindow { isBusy.asBoolean }
                            val trace = url.newBuilder().encodedPath(TRACE_PATH).query(null).fragment(null).build()
                            runProbe(client.get(), Request.Builder().url(trace).cacheControl(CacheControl.FORCE_NETWORK).build(), idle)
                        }
                    }
                }
                return false
            }
        }

    private fun runProbe(client: OkHttpClient, probe: Request, idle: Boolean) {
        Timber.tag(TAG).i("GET %s%s idle=%s", probe.url.host, probe.url.encodedPath, idle)
        client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .callTimeout(4, TimeUnit.SECONDS)
            .build()
            .newCall(probe).enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    Timber.tag(TAG).d(e, "Image edge trace unavailable")
                }

                override fun onResponse(call: Call, response: Response) {
                    response.use {
                        val unexpected = suggestsUnexpectedOrigin(it)
                        Timber.tag(TAG).i(
                            "Trace HTTP %d cloudflareHeaders=%s unexpectedOrigin=%s",
                            it.code,
                            it.hasCloudflareHeaders(),
                            unexpected,
                        )
                        if (unexpected) {
                            pendingNotice.set(true)
                            onBannerReady()
                        }
                    }
                }
            })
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

        internal suspend fun awaitIdleWindow(isBusy: () -> Boolean): Boolean =
            withTimeoutOrNull(3_000L) {
                while (isBusy()) delay(100L)
                true
            } ?: false

        // A successful image followed by a non-Cloudflare rejection of Trace is only a hint.
        internal fun suggestsUnexpectedOrigin(response: Response): Boolean =
            (response.code == 403 || response.code == 404) &&
                response.request.url.host == CronetEdgeRouter.PXIMG_I_HOST &&
                !response.hasCloudflareHeaders()

        private fun Response.hasCloudflareHeaders(): Boolean =
            !header("CF-Ray").isNullOrBlank() || header("Server").equals("cloudflare", ignoreCase = true)
    }
}
