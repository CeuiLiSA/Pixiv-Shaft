package ceui.lisa.utils

import android.util.Log
import ceui.loxia.User
import ceui.pixiv.api.model.AccountResponse
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import timber.log.Timber
import java.util.concurrent.atomic.AtomicInteger

class CommonShowLogTest {

    private data class LogEntry(val priority: Int, val tag: String?, val message: String)

    private class RecordingTree : Timber.Tree() {
        val entries = mutableListOf<LogEntry>()
        override fun log(priority: Int, tag: String?, message: String, t: Throwable?) {
            entries.add(LogEntry(priority, tag, message))
        }
    }

    @Before
    fun setUp() {
        Timber.uprootAll()
    }

    @After
    fun tearDown() {
        Timber.uprootAll()
    }

    @Test
    fun `showLog routes debug output through Timber with SHAFT tag and literal formatting`() {
        val tree = RecordingTree()
        Timber.plant(tree)

        Common.showLog("https://example.com/a%20b?x=%s&y=%d")
        Common.showLog(null)

        assertEquals(2, tree.entries.size)
        assertEquals(LogEntry(Log.DEBUG, "==SHAFT==>", "https://example.com/a%20b?x=%s&y=%d"), tree.entries[0])
        assertEquals(LogEntry(Log.DEBUG, "==SHAFT==>", "null"), tree.entries[1])
    }

    @Test
    fun `showLog is a silent no-op when debugMode is false even if a Timber tree is planted`() {
        val tree = RecordingTree()
        Timber.plant(tree)
        val toStringCalls = AtomicInteger(0)
        val payload = object {
            override fun toString(): String {
                toStringCalls.incrementAndGet()
                return "sensitive_payload"
            }
        }

        Common.showLog(payload, false)

        assertTrue(tree.entries.isEmpty())
        assertEquals(0, toStringCalls.get())
    }

    @Test
    fun `showLog skips string evaluation when no Timber tree is planted`() {
        val toStringCalls = AtomicInteger(0)
        val payload = object {
            override fun toString(): String {
                toStringCalls.incrementAndGet()
                return "unused"
            }
        }

        Common.showLog(payload, true)

        assertEquals(0, toStringCalls.get())
    }

    @Test
    fun `showLog with AccountResponse never emits OAuth tokens even in debug builds`() {
        val tree = RecordingTree()
        Timber.plant(tree)
        val account = AccountResponse(
            access_token = "live_access_token",
            refresh_token = "live_refresh_token",
            device_token = "live_device_token",
            user = User(id = 12345L, mail_address = "u@example.com", password = "pw"),
        )

        Common.showLog(account)

        assertEquals(1, tree.entries.size)
        val msg = tree.entries[0].message
        assertFalse(msg.contains("live_access_token"))
        assertFalse(msg.contains("live_refresh_token"))
        assertFalse(msg.contains("live_device_token"))
        assertFalse(msg.contains("u@example.com"))
        assertFalse(msg.contains("pw"))
        assertTrue(msg.contains("userId=12345"))
    }
}
