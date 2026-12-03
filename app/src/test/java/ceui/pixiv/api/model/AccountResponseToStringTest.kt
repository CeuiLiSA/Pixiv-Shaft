package ceui.pixiv.api.model

import ceui.loxia.User
import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AccountResponseToStringTest {

    @Test
    fun `toString redacts OAuth tokens, device token, and user credentials`() {
        val account = AccountResponse(
            access_token = "secret_access_token_12345",
            expires_in = 3600,
            refresh_token = "secret_refresh_token_67890",
            scope = "all",
            token_type = "bearer",
            user = User(
                id = 424242L,
                name = "tester",
                mail_address = "private@example.com",
                password = "legacy_password_xyz",
            ),
            device_token = "secret_device_token_abcde",
            local_user = "pixiv_shaft_local_user",
        )

        val rendered = account.toString()

        assertFalse(rendered.contains("secret_access_token_12345"))
        assertFalse(rendered.contains("secret_refresh_token_67890"))
        assertFalse(rendered.contains("secret_device_token_abcde"))
        assertFalse(rendered.contains("private@example.com"))
        assertFalse(rendered.contains("legacy_password_xyz"))
        assertTrue(rendered.contains("access_token=<redacted>"))
        assertTrue(rendered.contains("refresh_token=<redacted>"))
        assertTrue(rendered.contains("device_token=<redacted>"))
        assertTrue(rendered.contains("userId=424242"))
        assertTrue(rendered.contains("expires_in=3600"))
        assertTrue(rendered.contains("scope=all"))
        assertTrue(rendered.contains("token_type=bearer"))
    }

    @Test
    fun `toString handles null tokens and null user`() {
        val account = AccountResponse()

        val rendered = account.toString()

        assertTrue(rendered.contains("access_token=null"))
        assertTrue(rendered.contains("refresh_token=null"))
        assertTrue(rendered.contains("device_token=null"))
        assertTrue(rendered.contains("userId=null"))
    }

    @Test
    fun `overriding toString preserves data class equality and Gson round-trip`() {
        val gson = Gson()
        val original = AccountResponse(
            access_token = "tok_a",
            expires_in = 3600,
            refresh_token = "tok_r",
            scope = "",
            token_type = "bearer",
            user = User(id = 7L, name = "u"),
            device_token = "tok_d",
            local_user = "local",
        )

        val restored = gson.fromJson(gson.toJson(original), AccountResponse::class.java)

        assertEquals(original, restored)
        assertEquals(original.hashCode(), restored.hashCode())
        assertEquals("tok_a", restored.access_token)
        assertEquals("tok_r", restored.refresh_token)
        assertEquals("tok_d", restored.device_token)
    }
}
