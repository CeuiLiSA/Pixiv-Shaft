package ceui.lisa.fragments

import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class FragmentEditFileFormPartsTest {

    @Test
    fun `buildProfileFormParts tolerates null profile fields including birthday and country`() {
        val globalParts = FragmentEditFile.buildProfileFormParts(
            null,
            null,
            null,
            true,
            null,
            null,
            null,
            null,
            null,
            null,
        )

        val globalMap = globalParts.associate { part ->
            val disposition = requireNotNull(part.headers?.get("Content-Disposition"))
            val name = Regex("""name="([^"]+)"""").find(disposition)?.groupValues?.get(1).orEmpty()
            val body = Buffer().also { part.body.writeTo(it) }.readUtf8()
            name to body
        }

        assertEquals(
            mapOf(
                "gender" to "",
                "address" to "",
                "country" to "",
                "job" to "",
                "user_name" to "",
                "webpage" to "",
                "twitter" to "",
                "comment" to "",
                "birthday" to "",
            ),
            globalMap,
        )
    }

    @Test
    fun `buildProfileFormParts omits country when not global and preserves non-null values`() {
        val localParts = FragmentEditFile.buildProfileFormParts(
            "female",
            "13",
            null,
            false,
            "2",
            "artist",
            "https://example.com",
            "handle",
            "hello",
            "2000-01-02",
        )

        val localMap = localParts.associate { part ->
            val disposition = requireNotNull(part.headers?.get("Content-Disposition"))
            val name = Regex("""name="([^"]+)"""").find(disposition)?.groupValues?.get(1).orEmpty()
            val body = Buffer().also { part.body.writeTo(it) }.readUtf8()
            name to body
        }

        assertFalse(localMap.containsKey("country"))
        assertEquals("female", localMap["gender"])
        assertEquals("13", localMap["address"])
        assertEquals("2", localMap["job"])
        assertEquals("artist", localMap["user_name"])
        assertEquals("https://example.com", localMap["webpage"])
        assertEquals("handle", localMap["twitter"])
        assertEquals("hello", localMap["comment"])
        assertEquals("2000-01-02", localMap["birthday"])
    }
}
