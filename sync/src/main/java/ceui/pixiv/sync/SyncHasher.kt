package ceui.pixiv.sync

import java.nio.charset.StandardCharsets
import java.security.MessageDigest

public object SyncHasher {
    public fun hashRecord(deleted: Boolean, payloadJson: String?): String {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(if (deleted) 1.toByte() else 0.toByte())
        digest.update(':'.code.toByte())
        if (!deleted && payloadJson != null) {
            digest.update(payloadJson.toByteArray(StandardCharsets.UTF_8))
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
