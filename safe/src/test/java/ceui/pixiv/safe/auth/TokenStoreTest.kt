package ceui.pixiv.safe.auth

import com.google.gson.Gson
import java.io.IOException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class TokenStoreTest {

    @Test
    fun `refresh attempt is stable for one token generation`() {
        val values = FakeAuthKeyValueStore()
        val store = TokenStore(values, Gson())

        val first = store.refreshAttempt("session-1", 3L)
        val second = store.refreshAttempt("session-1", 3L)

        assertEquals(first, second)
        assertEquals(1, values.values.size)
    }

    @Test
    fun `refresh attempt changes with its token generation`() {
        val store = TokenStore(FakeAuthKeyValueStore(), Gson())

        val first = store.refreshAttempt("session-1", 3L)
        val second = store.refreshAttempt("session-1", 4L)

        assertNotEquals(first, second)
    }

    @Test
    fun `clearing one account leaves other refresh attempts intact`() {
        val store = TokenStore(FakeAuthKeyValueStore(), Gson())
        val first = store.forAccount(1)
        val second = store.forAccount(2)
        val legacyAttempt = store.refreshAttempt("session", 3L)
        val firstAttempt = first.refreshAttempt("session", 3L)
        val secondAttempt = second.refreshAttempt("session", 3L)

        assertNotEquals(firstAttempt, secondAttempt)
        first.clear()
        assertNotEquals(firstAttempt, store.forAccount(1).refreshAttempt("session", 3L))
        assertEquals(secondAttempt, store.forAccount(2).refreshAttempt("session", 3L))
        assertEquals(legacyAttempt, store.refreshAttempt("session", 3L))
    }

    @Test
    fun `failed persistence never returns a new refresh attempt`() {
        val values = FakeAuthKeyValueStore()
        val store = TokenStore(values, Gson())
        val durable = store.refreshAttempt("session-1", 3L)
        values.rejectWrites = true

        assertThrows(IOException::class.java) {
            store.refreshAttempt("session-1", 4L)
        }

        values.rejectWrites = false
        assertEquals(durable, store.refreshAttempt("session-1", 3L))
    }

    private class FakeAuthKeyValueStore : AuthKeyValueStore {
        val values = mutableMapOf<String, String>()
        var rejectWrites: Boolean = false

        override fun decodeString(key: String): String? = values[key]

        override fun encodeString(key: String, value: String): Boolean {
            if (rejectWrites) return false
            values[key] = value
            return true
        }

        override fun removeValue(key: String) {
            values.remove(key)
        }

        override fun removeValues(keys: Array<String>) {
            keys.forEach(values::remove)
        }

        override fun sync() = Unit
    }
}
