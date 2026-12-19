package ceui.lisa.core

import java.io.IOException
import java.io.InputStream
import java.net.InetAddress
import java.net.Proxy
import okhttp3.Dns
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import timber.log.Timber

class PixivImageConnectionLogTest {
    @Test
    fun `body read timing separates blocked reads from consumer gaps and closing`() {
        var nowMs = 0L
        var bufferedBytes = 16L
        val bodyLog = PixivImageBodyReadLog("read-test", 4, bufferedBytes = { bufferedBytes }) { nowMs * 1_000_000 }
        val delegate = object : InputStream() {
            override fun read(): Int {
                nowMs += 120
                bufferedBytes = 15
                return 'a'.code
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                nowMs += if (len == 3) 180 else 5
                bufferedBytes = if (len == 3) 5 else 0
                return if (len == 3) 3 else -1
            }

            override fun close() {
                nowMs += 25
            }
        }
        val messages = mutableListOf<String>()
        val tree = object : Timber.Tree() {
            override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                if (tag == "PixivImageBodyRead") messages.add(message)
            }
        }

        Timber.plant(tree)
        try {
            val stream = LeakSafeOkHttpStreamFetcher.ReadCloseExclusiveInputStream(delegate, bodyLog)
            nowMs += 70
            assertEquals('a'.code, stream.read())
            nowMs += 130
            bufferedBytes = 0
            assertEquals(3, stream.read(ByteArray(3)))
            nowMs += 20
            assertEquals(-1, stream.read(ByteArray(1)))
            nowMs += 40
            stream.close()
            stream.close()

            val message = messages.single()
            assertTrue(message.contains("trace=read-test readCalls=3 skipCalls=0 readBytes=4"))
            assertTrue(message.contains("firstReadDelayMs=70 firstDataDelayMs=190"))
            assertTrue(message.contains("activeReadMs=305 consumerGapMs=150"))
            assertTrue(message.contains("lastReadToCloseMs=40 closeMs=25"))
            assertTrue(message.contains("eof=true"))
            assertTrue(message.contains("topReads=1:180:3,0:120:1 topGaps=1:130:0"))
            assertTrue(message.contains("topReadWindows=1:320:500:3:0:5,0:70:190:1:16:15"))
        } finally {
            Timber.uproot(tree)
        }
    }

    @Test
    fun `logs new and pooled connections only for the Pixiv image host`() {
        val messages = mutableListOf<String>()
        val tree = object : Timber.Tree() {
            override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
                if (tag == "PixivImageConnection") messages.add(message)
            }
        }
        Timber.plant(tree)
        try {
            MockWebServer().use { server ->
                val loopback = InetAddress.getByName("127.0.0.1")
                server.start(loopback, 0)
                repeat(3) { server.enqueue(MockResponse().setBody("image")) }
                val dns = object : Dns {
                    override fun lookup(hostname: String): List<InetAddress> = listOf(loopback)
                }
                val base = OkHttpClient.Builder().proxy(Proxy.NO_PROXY).dns(dns).build()
                val client = PixivImageConnectionLog.forGlide(base)
                assertSame(base.connectionPool, client.connectionPool)
                assertSame(base.dispatcher, client.dispatcher)

                val imageUrl = server.url("/private-image-url").newBuilder().host("i.pximg.net").build()
                val request = Request.Builder().url(imageUrl).build()
                repeat(2) { index ->
                    val taggedRequest = request.newBuilder()
                        .tag(GlideImageTraceId::class.java, GlideImageTraceId("test-$index"))
                        .build()
                    client.newCall(taggedRequest).execute().use { response ->
                        assertEquals("image", response.body?.string())
                    }
                }
                val otherHost = Request.Builder().url(server.url("/")).build()
                client.newCall(otherHost).execute().use { it.body?.string() }

                assertEquals(2, messages.size)
                assertTrue(messages[0].contains("route=dialed"))
                assertTrue(messages[0].contains("connectAttempts=1 connects=1"))
                assertTrue(messages[1].contains("route=pooled"))
                assertTrue(messages[1].contains("connectAttempts=0 connects=0"))
                assertTrue(messages.all { it.contains("bodyBytes=5 contentLength=5") })
                assertTrue(messages[0].contains("trace=test-0 startAtMs="))
                assertTrue(messages[0].contains("dnsStartAtMs="))
                assertTrue(messages[0].contains("connectEndAtMs="))
                assertTrue(messages[1].contains("trace=test-1 startAtMs="))
                assertFalse(messages[1].contains("connectStartAtMs="))
                assertTrue(messages.all { it.contains("headersAtMs=") && it.contains("bodyEndAtMs=") })
                val newPool = messages[0].substringAfter("poolSamples=")
                val reusedPool = messages[1].substringAfter("poolSamples=")
                assertTrue(Regex("""(?:^|,)start:\d+:0:0(?:,|$)""").containsMatchIn(newPool))
                assertTrue(Regex("""(?:^|,)dial:\d+:0:0(?:,|$)""").containsMatchIn(newPool))
                assertTrue(Regex("""(?:^|,)start:\d+:1:1(?:,|$)""").containsMatchIn(reusedPool))
                assertFalse(reusedPool.contains("dial:"))
                assertTrue(
                    listOf(newPool, reusedPool).all { samples ->
                        Regex("""(?:^|,)acquired:\d+:1:0(?:,|$)""").containsMatchIn(samples) &&
                            Regex("""(?:^|,)released:\d+:1:1(?:,|$)""").containsMatchIn(samples)
                    }
                )
                val flow = Regex("localIp=127[.]0[.]0[.]1 localPort=([0-9]+) peer=127[.]0[.]0[.]1 peerPort=${server.port}")
                val localPort = checkNotNull(flow.find(messages[0])).groupValues[1].toInt()
                assertTrue(localPort > 0)
                assertEquals(localPort.toString(), checkNotNull(flow.find(messages[1])).groupValues[1])
                assertTrue(messages.all { it.contains("startEpochMs=") && it.contains("contentEncoding=identity") })
                assertFalse(messages.any { it.contains("private-image-url") })
                assertEquals(
                    messages[0].substringAfter("conn=").substringBefore(' '),
                    messages[1].substringAfter("conn=").substringBefore(' '),
                )

                val canceled = client.newCall(request).apply { cancel() }
                assertThrows(IOException::class.java) { canceled.execute() }
                assertTrue(messages.last().contains("result=canceled route=none"))
            }
        } finally {
            Timber.uproot(tree)
        }
    }
}
