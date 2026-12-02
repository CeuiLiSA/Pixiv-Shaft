package ceui.lisa.http

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * 真机端到端直连验证（需真实网络且无系统 HTTP 代理介入时可验证 QUIC/h3 与黑洞节点自动容灾）。
 * 手动执行：
 * `./gradlew :app:connectedGithubDebugAndroidTest -Pandroid.testInstrumentationRunnerArguments.class=ceui.lisa.http.CronetDirectConnectInstrumentedTest`
 */
@RunWith(AndroidJUnit4::class)
class CronetDirectConnectInstrumentedTest {

    private companion object {
        const val TAG = "CronetDeviceVerify"
        const val UA = "PixivAndroidApp/5.0.234"
    }

    @Test
    fun allSixAllowlistedHostsWorkThroughCronet() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val client = OkHttpClient.Builder().apply {
            CronetInterceptor.installOn(this, context)
        }.build()

        // 1. app-api.pixiv.net
        client.newCall(
            Request.Builder()
                .url("https://app-api.pixiv.net/v1/walkthrough/illusts")
                .header("User-Agent", UA)
                .get()
                .build(),
        ).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            Log.i(TAG, "app-api.pixiv.net -> HTTP ${resp.code} proto=${resp.protocol} edge=${CronetInterceptor.getActiveEdgeIp()} len=${body.length}")
            assertEquals(200, resp.code)
            assertTrue(body.contains("illusts"))
        }

        // 2. www.pixiv.net
        client.newCall(
            Request.Builder()
                .url("https://www.pixiv.net/ajax/illust/107660015?lang=zh")
                .header("User-Agent", UA)
                .get()
                .build(),
        ).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            Log.i(TAG, "www.pixiv.net -> HTTP ${resp.code} proto=${resp.protocol} edge=${CronetInterceptor.getActiveEdgeIp()} len=${body.length}")
            assertEquals(200, resp.code)
            assertTrue(body.contains("\"error\":false"))
        }

        // 3. accounts.pixiv.net
        client.newCall(
            Request.Builder()
                .url("https://accounts.pixiv.net/cdn-cgi/trace")
                .header("User-Agent", UA)
                .get()
                .build(),
        ).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            Log.i(TAG, "accounts.pixiv.net -> HTTP ${resp.code} proto=${resp.protocol} edge=${CronetInterceptor.getActiveEdgeIp()} ${extractColo(body)}")
            assertEquals(200, resp.code)
            assertTrue(body.contains("colo="))
        }

        // 4. oauth.secure.pixiv.net
        client.newCall(
            Request.Builder()
                .url("https://oauth.secure.pixiv.net/cdn-cgi/trace")
                .header("User-Agent", UA)
                .get()
                .build(),
        ).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            Log.i(TAG, "oauth.secure.pixiv.net -> HTTP ${resp.code} proto=${resp.protocol} edge=${CronetInterceptor.getActiveEdgeIp()} ${extractColo(body)}")
            assertEquals(200, resp.code)
            assertTrue(body.contains("colo="))
        }

        // 5. comic.pixiv.net（未带 Bearer 时源站返回 403 Forbidden）
        client.newCall(
            Request.Builder()
                .url("https://comic.pixiv.net/api/app/top/v8")
                .header("User-Agent", UA)
                .get()
                .build(),
        ).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            Log.i(TAG, "comic.pixiv.net -> HTTP ${resp.code} proto=${resp.protocol} edge=${CronetInterceptor.getActiveEdgeIp()} body=${body.take(40)}")
            assertTrue("Expected 200 or origin 403, got ${resp.code}", resp.code == 200 || resp.code == 403)
        }

        // 6. api.fanbox.cc
        client.newCall(
            Request.Builder()
                .url("https://api.fanbox.cc/creator.listRecommended?limit=1")
                .header("Origin", "https://www.fanbox.cc")
                .header("Referer", "https://www.fanbox.cc/")
                .header("Accept", "application/json")
                .get()
                .build(),
        ).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            Log.i(TAG, "api.fanbox.cc -> HTTP ${resp.code} proto=${resp.protocol} edge=${CronetInterceptor.getActiveEdgeIp()} len=${body.length}")
            assertEquals(200, resp.code)
            assertTrue(body.contains("creators"))
        }
    }

    @Test
    fun probeFailoverRecoversExistingClientFromBlackholeEdgeIp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val sharedClient = OkHttpClient.Builder().apply {
            CronetInterceptor.installOn(this, context)
        }.build()

        assertTrue(CronetInterceptor.forceEdgeIpForTest(context, "192.0.2.1"))
        assertEquals("192.0.2.1", CronetInterceptor.getActiveEdgeIp())

        val summary = CronetInterceptor.probeAndSwitchEdgeIp(context, true)
        Log.i(
            TAG,
            "probeAndSwitch: ${summary.previousIp} -> ${summary.selectedIp} " +
                "switched=${summary.switched} proto=${summary.protocol} code=${summary.httpCode} ${summary.elapsedMs}ms",
        )
        summary.attemptLogs.forEach { Log.i(TAG, "  attempt: $it") }

        assertEquals("192.0.2.1", summary.previousIp)
        assertNotNull("Expected a healthy edge IP to be found", summary.selectedIp)
        assertNotEquals("192.0.2.1", summary.selectedIp)
        assertTrue(summary.switched)
        assertTrue(CronetEdgeRouter.isValidPublicIpv4(summary.selectedIp))
        assertEquals(summary.selectedIp, CronetInterceptor.getActiveEdgeIp())

        sharedClient.newCall(
            Request.Builder()
                .url("https://app-api.pixiv.net/v1/walkthrough/illusts")
                .header("User-Agent", UA)
                .get()
                .build(),
        ).execute().use { resp ->
            Log.i(TAG, "post-failover app-api -> HTTP ${resp.code} proto=${resp.protocol} edge=${CronetInterceptor.getActiveEdgeIp()}")
            assertEquals(200, resp.code)
        }

        sharedClient.newCall(
            Request.Builder()
                .url("https://api.fanbox.cc/creator.listRecommended?limit=1")
                .header("Origin", "https://www.fanbox.cc")
                .header("Referer", "https://www.fanbox.cc/")
                .get()
                .build(),
        ).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            Log.i(TAG, "post-failover api.fanbox.cc -> HTTP ${resp.code} proto=${resp.protocol} edge=${CronetInterceptor.getActiveEdgeIp()} len=${body.length}")
            assertEquals(200, resp.code)
            assertTrue(body.contains("creators"))
        }
    }

    @Test
    fun automaticFailoverTriggersOnTransportErrorsAndRetriesGet() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val client = OkHttpClient.Builder()
            .callTimeout(45, TimeUnit.SECONDS)
            .apply {
                CronetInterceptor.installOn(this, context)
            }
            .build()

        assertTrue(CronetInterceptor.forceEdgeIpForTest(context, "192.0.2.1"))
        assertEquals("192.0.2.1", CronetInterceptor.getActiveEdgeIp())

        val req = Request.Builder()
            .url("https://app-api.pixiv.net/v1/walkthrough/illusts")
            .header("User-Agent", UA)
            .get()
            .build()

        // 最多连续发起 2 次请求：若宿主进程无并发后台请求，call#1 累计失败 1 次后由 call#2
        // 触发自动探活切换并重试恢复；若宿主后台请求已并发达阈值并抢先切换，call#1 即自动重试恢复 200。
        var recovered = false
        for (attempt in 1..2) {
            try {
                client.newCall(req).execute().use { resp ->
                    val newEdge = CronetInterceptor.getActiveEdgeIp()
                    Log.i(TAG, "auto-failover call#$attempt recovered! HTTP ${resp.code} proto=${resp.protocol} edge=$newEdge")
                    assertEquals(200, resp.code)
                    assertEquals(Protocol.QUIC, resp.protocol)
                    assertNotEquals("192.0.2.1", newEdge)
                    assertTrue(CronetEdgeRouter.isValidPublicIpv4(newEdge))
                    recovered = true
                }
                break
            } catch (e: IOException) {
                Log.i(TAG, "auto-failover call#$attempt failed before failover threshold: ${e.message}")
            }
        }
        assertTrue("Expected automatic failover to recover within 2 attempts", recovered)
    }

    private fun extractColo(traceBody: String): String =
        traceBody.lineSequence().firstOrNull { it.startsWith("colo=") } ?: "-"
}
