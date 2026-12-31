package ceui.pixiv.chat.forward

import ceui.pixiv.chat.api.ShaftChatHttpClient
import ceui.pixiv.session.SessionManager
import ceui.pixiv.shaftapi.ShaftHmac
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

@Singleton
class ChatRecordRepository @Inject constructor() {
    /** Legacy cards are already local. Only small previews cross activity boundaries. */
    suspend fun load(preview: ChatForwardRecord, viewer: Long): ChatForwardRecord {
        check(viewer > 0 && viewer == SessionManager.loggedInUid)
        val id = preview.recordId ?: return preview
        return withContext(Dispatchers.IO) {
            val ts = System.currentTimeMillis().toString()
            val sig = ShaftHmac.signClientIdTs(viewer.toString(), ts)
            val json = ShaftChatHttpClient.api.record(id, sig, viewer, ts)
            val record = ChatForwardRecordCodec.fromJsonObject(json)
                ?: throw IOException("Invalid record")
            check(SessionManager.loggedInUid == viewer)
            record
        }
    }
}
