package ceui.pixiv.sticker

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class StickerDownloadSourceTest {
    private val checksum = "a".repeat(64)
    private val pkg = StickerPackage(64, 64,
        "https://${StickerCatalog.COS_HOST}/public/stickers/emoji/emoji-pkg-64.zip",
        "emoji/64", 123, checksum)

    @Test fun `saved COS catalogs resolve to content addressed GitHub assets`() {
        assertEquals("${StickerDownloadSource.RELEASE_BASE}$checksum.zip", StickerDownloadSource.url(pkg))
        assertEquals(StickerDownloadSource.url(pkg), StickerDownloadSource.url(pkg.copy(url = "unused")))
        assertThrows(IllegalArgumentException::class.java) {
            StickerDownloadSource.url(pkg.copy(sha256 = "../archive"))
        }
    }

    @Test fun `redirect policy permits release CDN but forbids COS and unrelated URLs`() {
        val release = StickerDownloadSource.url(pkg)
        for (url in listOf(release, "https://release-assets.githubusercontent.com/github-production-release-asset/123/abc?sig=xyz")) {
            assertTrue(url, StickerDownloadSource.allows(url.toHttpUrl()))
        }
        for (url in listOf(pkg.url, release.replace("https:", "http:"),
            release.replace("github.com/", "github.com:8443/"),
            release.replace("github.com/", "github.com.evil.test/"),
            release.replace("CeuiLiSA/", "someone/"),
            release.replace("sticker-assets/", "v4.9.4/"),
            release.replace(checksum, "unknown"), "$release?x=1", "$release#fragment",
            release.replace("github.com/", "user:password@github.com/"),
            "https://api.pixshaft.com/archive.zip", "https://objects.githubusercontent.com/archive.zip")) {
            assertFalse(url, StickerDownloadSource.allows(url.toHttpUrl()))
        }
    }

    @Test fun `proxied downloads permit the proxy's own redirect to the same asset`() {
        val direct = "${StickerDownloadSource.RELEASE_BASE}$checksum.zip"
        val proxy = "https://hk.gh-proxy.com"
        // hk. / edgeone.gh-proxy.com 实测会 302 到 .org，并把 path 里的 `//` 折成 `/`。
        for (url in listOf("$proxy/$direct",
            "https://hk.gh-proxy.org/${direct.replace("https://", "https:/")}",
            "https://hk.gh-proxy.org/$direct")) {
            assertTrue(url, StickerDownloadSource.allows(url.toHttpUrl(), proxy))
            assertFalse(url, StickerDownloadSource.allows(url.toHttpUrl(), ""))
        }
        for (url in listOf("https://hk.gh-proxy.org/${direct.replace(checksum, "unknown")}",
            "https://hk.gh-proxy.org/${direct.replace("CeuiLiSA/", "someone/")}",
            "https://hk.gh-proxy.org/$direct?x=1",
            "https://evil.test/$checksum.zip")) {
            assertFalse(url, StickerDownloadSource.allows(url.toHttpUrl(), proxy))
        }
    }

    @Test fun `only the sticker client follows HTTPS redirects`() {
        val base = OkHttpClient.Builder().followRedirects(false).build()
        val client = StickerDownloadSource.client(base)
        assertTrue(client.followRedirects)
        assertFalse(client.followSslRedirects)
        assertEquals(1, client.networkInterceptors.size)
        assertFalse(base.followRedirects)
        assertTrue(base.networkInterceptors.isEmpty())
    }

    @Test fun `first-party CDN policy permits dl pixshaft stickers and forbids redirects or foreign hosts`() {
        val cdnZip = "https://dl.pixshaft.com/stickers/shaft-chan/v1/packages/shaft-chan-v1-all.zip"
        val cdnPkg = StickerPackage(512, 512, cdnZip, "", 4108218L, checksum)
        assertEquals(cdnZip, StickerDownloadSource.cdnUrl(cdnPkg))
        assertThrows(IllegalArgumentException::class.java) {
            StickerDownloadSource.cdnUrl(cdnPkg.copy(url = "https://evil.test/stickers/shaft-chan/v1/all.zip"))
        }

        for (url in listOf(
            StickerCatalog.SHAFT_CHAN_CATALOG_URL,
            cdnZip,
            "https://dl.pixshaft.com/stickers/shaft-chan/v1/catalog.json",
        )) {
            assertTrue(url, StickerDownloadSource.allowsCdn(url.toHttpUrl()))
        }
        for (url in listOf(
            cdnZip.replace("https:", "http:"),
            cdnZip.replace("dl.pixshaft.com/", "dl.pixshaft.com:8443/"),
            cdnZip.replace("dl.pixshaft.com/", "dl.pixshaft.com.evil.test/"),
            "https://dl.pixshaft.com/releases/preview/v4.9.16/app.apk",
            "https://dl.pixshaft.com/stickers/shaft-chan/v1/512/01_reading.webp",
            "$cdnZip?sig=1",
            "$cdnZip#frag",
            cdnZip.replace("dl.pixshaft.com/", "u:p@dl.pixshaft.com/"),
            "https://dl.pixshaft.com/stickers/shaft-chan/v1//all.zip",
            "https://dl.pixshaft.com/stickers/shaft-chan/%2e%2e/releases/app.zip",
            "https://api.pixshaft.com/stickers/shaft-chan/catalog.json",
        )) {
            assertFalse(url, StickerDownloadSource.allowsCdn(url.toHttpUrl()))
        }

        val base = OkHttpClient.Builder()
            .followRedirects(true)
            .addInterceptor { chain ->
                fail("Downstream interceptor must not execute for blocked CDN URL: ${chain.request().url}")
                chain.proceed(chain.request())
            }
            .build()
        val cdnClient = StickerDownloadSource.cdnClient(base)
        assertFalse(cdnClient.followRedirects)
        assertFalse(cdnClient.followSslRedirects)
        assertEquals(2, cdnClient.interceptors.size)
        assertEquals(1, cdnClient.networkInterceptors.size)
        assertTrue(base.followRedirects)
        assertThrows(java.io.IOException::class.java) {
            cdnClient.newCall(okhttp3.Request.Builder().url("https://evil.test/stickers/shaft-chan/catalog.json").build()).execute()
        }
    }
}
