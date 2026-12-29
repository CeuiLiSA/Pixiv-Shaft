package ceui.pixiv.sticker

import ceui.lisa.http.FirstPartyCronetInterceptor
import ceui.lisa.http.GithubProxy
import java.io.IOException
import java.net.URI
import java.util.concurrent.TimeUnit
import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.OkHttpClient

/** Content-addressed release assets and first-party CDN archives; legacy COS URLs are never fetched. */
internal object StickerDownloadSource {
    const val RELEASE_BASE = "https://github.com/CeuiLiSA/Pixiv-Shaft/releases/download/sticker-assets/"

    /** GitHub 把公开 release 资产 302 到它自己的短时签名 CDN，这一跳必须放行。 */
    private const val RELEASE_CDN_HOST = "release-assets.githubusercontent.com"

    private val digest = Regex("[a-f0-9]{64}")

    fun url(pkg: StickerPackage): String {
        require(digest.matches(pkg.sha256)) { "Missing sticker ZIP checksum" }
        // 加速地址在这里插一次（「不使用」时原样返回）：插入后整串是
        // <加速站>/https://github.com/... ，[allows] 按同一套规则校验它。
        return GithubProxy.wrap("$RELEASE_BASE${pkg.sha256}.zip")
    }

    fun cdnUrl(pkg: StickerPackage): String {
        require(digest.matches(pkg.sha256)) { "Missing CDN sticker ZIP checksum" }
        require(StickerCatalog.isAllowedCdnPackageUri(URI(pkg.url))) { "Unexpected CDN sticker URL" }
        return pkg.url
    }

    fun allows(url: HttpUrl, proxyPrefix: String = GithubProxy.currentPrefix()): Boolean {
        if (!url.isHttps ||
            url.port != 443 ||
            url.username.isNotEmpty() ||
            url.password.isNotEmpty() ||
            url.fragment != null
        ) {
            return false
        }
        if (url.host == RELEASE_CDN_HOST) return true
        // 直连与「已插加速前缀」两种形态共用同一套校验：末段必须是内容寻址的 <sha256>.zip，
        // 且整串 URL 必须**正好等于**用当前加速前缀包出来的那条 —— 于是既不会因为前缀而误杀，
        // 也不会有别的主机靠 path 里塞一个 GitHub 地址混成合法下载源。
        val name = url.encodedPath.substringAfterLast('/')
        if (!name.endsWith(".zip") || !digest.matches(name.removeSuffix(".zip"))) return false
        if (url.toString() == GithubProxy.insert(proxyPrefix, RELEASE_BASE + name)) return true
        // 加速站自己还会再跳一次：hk. / edgeone.gh-proxy.com 302 到 *.gh-proxy.org，且把 path 里的
        // `https://` 折成 `https:/`。首跳固定是 [url]，之后每一跳都出自已被用户信任的加速站，
        // 所以这里不绑主机，只要求它仍指向同一个内容寻址资产。
        return GithubProxy.normalize(proxyPrefix) != null && url.query == null &&
            url.encodedPath.endsWith("/" + RELEASE_BASE.removePrefix("https://") + name)
    }

    /** First-party Cloudflare R2 CDN (`dl.pixshaft.com`) serves catalog JSON and ZIP bundles directly. */
    fun allowsCdn(url: HttpUrl): Boolean {
        if (!url.isHttps ||
            url.port != 443 ||
            url.username.isNotEmpty() ||
            url.password.isNotEmpty() ||
            url.query != null ||
            url.fragment != null
        ) {
            return false
        }
        if (url.host != StickerCatalog.CDN_HOST) return false
        val path = url.encodedPath
        return '%' !in path &&
            path.startsWith(StickerCatalog.SHAFT_CHAN_PATH_PREFIX) &&
            (path.endsWith(".zip") || path.endsWith(".json")) &&
            ".." !in path &&
            "//" !in path &&
            url.pathSegments.none { it.isEmpty() || it == "." || it == ".." }
    }

    fun client(base: OkHttpClient): OkHttpClient = base.newBuilder()
        .followRedirects(true)
        .followSslRedirects(false)
        .callTimeout(10, TimeUnit.MINUTES)
        .addNetworkInterceptor { chain ->
            if (!allows(chain.request().url)) throw IOException("Unexpected sticker download host")
            chain.proceed(chain.request())
        }
        .build()

    /**
     * Enforces [allowsCdn] ahead of any application interceptor (such as [FirstPartyCronetInterceptor])
     * and disables redirects on both Cronet and OkHttp fallback transports.
     */
    fun cdnClient(base: OkHttpClient): OkHttpClient {
        val builder = base.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .callTimeout(2, TimeUnit.MINUTES)
        val guard = Interceptor { chain ->
            if (!allowsCdn(chain.request().url)) throw IOException("Unexpected CDN sticker download host")
            chain.proceed(chain.request())
        }
        val existing = builder.interceptors()
        for (index in existing.indices) {
            if (existing[index] is FirstPartyCronetInterceptor) {
                existing[index] = FirstPartyCronetInterceptor(followRedirects = false)
            }
        }
        existing.add(0, guard)
        builder.addNetworkInterceptor(guard)
        return builder.build()
    }
}
