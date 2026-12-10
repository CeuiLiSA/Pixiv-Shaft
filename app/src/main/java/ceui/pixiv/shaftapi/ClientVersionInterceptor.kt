package ceui.pixiv.shaftapi

import ceui.lisa.BuildConfig
import ceui.lisa.network.ShaftApiV2Client
import ceui.lisa.update.UpgradeRequiredPrompt
import com.google.gson.JsonParser
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.Response
import retrofit2.HttpException
import timber.log.Timber

/** Installed only on first-party API clients; never on Pixiv or COS transfers. */
internal class ClientVersionInterceptor(
    // Resolve the UI singleton only when a 426 actually needs a prompt.
    private val onUpgradeRequired: (String?) -> Unit = { UpgradeRequiredPrompt.notifyRequired(it) },
    private val isTrustedUrl: (HttpUrl) -> Boolean = ::isPixshaftHost,
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (!isTrustedUrl(request.url)) return chain.proceed(request)
        val response = chain.proceed(
            request.newBuilder().header(VERSION_HEADER, BuildConfig.VERSION_CODE.toString()).build()
        )
        if (response.code == UPGRADE_REQUIRED_STATUS && isTrustedUrl(response.request.url)) {
            // Peek, do not consume: Retrofit and callers returning Response<T> still need the
            // original status and error body. Even an empty/malformed 426 must offer an upgrade.
            val version = runCatching {
                parseMinVersionName(response.peekBody(4096).string())
            }.getOrNull()
            runCatching { onUpgradeRequired(version) }
                .onFailure { Timber.w(it, "Could not queue upgrade prompt") }
        }
        return response
    }

    companion object {
        const val VERSION_HEADER = "X-Shaft-App-Version"
        const val UPGRADE_REQUIRED_STATUS = 426

        /**
         * 为指定自有后端 origin（scheme + host + port）构造拦截器，如 [ShaftApiV2Client.BASE_URL]。
         * 非同源（或重定向到外站）的请求一律不发送版本头，也不会触发应用更新引导。
         */
        fun forOrigin(
            baseUrl: String,
            onUpgradeRequired: (String?) -> Unit = { UpgradeRequiredPrompt.notifyRequired(it) },
        ): ClientVersionInterceptor {
            val origin = baseUrl.toHttpUrlOrNull()
            return ClientVersionInterceptor(
                onUpgradeRequired = onUpgradeRequired,
                isTrustedUrl = { url ->
                    origin != null &&
                        url.scheme == origin.scheme &&
                        url.host == origin.host &&
                        url.port == origin.port
                },
            )
        }

        fun isPixshaftHost(url: HttpUrl): Boolean =
            url.host == "pixshaft.com" || url.host == "api.pixshaft.com"

        /** 判断 URL 是否属于任意第一方后端（`pixshaft.com`、`api.pixshaft.com` 或 `ShaftApiV2Client` 源站）。 */
        fun isTrustedFirstPartyUrl(url: HttpUrl): Boolean {
            if (isPixshaftHost(url)) return true
            val v2Origin = ShaftApiV2Client.BASE_URL.toHttpUrlOrNull() ?: return false
            return url.scheme == v2Origin.scheme &&
                url.host == v2Origin.host &&
                url.port == v2Origin.port
        }

        /** 识别来自第一方后端的 HTTP 426（Upgrade Required），避免第三方接口误触更新引导。 */
        fun isFirstPartyUpgradeRequired(throwable: Throwable): Boolean {
            val http = throwable as? HttpException ?: return false
            if (http.code() != UPGRADE_REQUIRED_STATUS) return false
            val url = http.response()?.raw()?.request?.url ?: return false
            return isTrustedFirstPartyUrl(url)
        }

        /**
         * 解析 426 响应体中的可选 `minVersionName` 字段（同时兼容 `pixshaft-api` 扁平错误体与
         * `shaft-api-v2` 带 `error.user_message` 的双兼容错误体）。
         */
        fun parseMinVersionName(body: String?): String? {
            if (body.isNullOrBlank()) return null
            return runCatching {
                val json = JsonParser.parseString(body).asJsonObject
                json.get("minVersionName")
                    ?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }
                    ?.asString
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() && it.length <= 64 }
            }.getOrNull()
        }
    }
}
