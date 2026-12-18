package ceui.pixiv.ui.novel.reader.tts

import android.content.Context
import android.content.Intent
import ceui.lisa.BuildConfig
import java.util.UUID
import timber.log.Timber

/** Small commands cross Binder; prepared text stays in this non-sticky service's process. */
object NovelTtsController {
    const val ACTION_START = "ceui.pixiv.novel.tts.START"
    const val ACTION_PAUSE = "ceui.pixiv.novel.tts.PAUSE"
    const val ACTION_RESUME = "ceui.pixiv.novel.tts.RESUME"
    const val ACTION_STOP = "ceui.pixiv.novel.tts.STOP"
    const val ACTION_SET_SPEED = "ceui.pixiv.novel.tts.SET_SPEED"
    const val ACTION_STATE = "ceui.pixiv.novel.tts.STATE"
    const val EXTRA_SPEED = "speed"
    const val EXTRA_STATE = "state"
    const val EXTRA_ERROR = "error"
    const val EXTRA_PAYLOAD_ID = "payload_id"
    const val EXTRA_SESSION_ID = "session_id"

    const val STATE_IDLE = "idle"
    const val STATE_PREPARING = "preparing"
    const val STATE_PLAYING = "playing"
    const val STATE_PAUSED = "paused"
    const val STATE_ERROR = "error"

    data class PlaybackState(
        val sessionId: String? = null,
        val state: String = STATE_IDLE,
        val sourceRange: IntRange? = null,
    ) {
        fun forSession(id: String): String = if (sessionId == id) state else STATE_IDLE
        val isActive: Boolean
            get() = state == STATE_PREPARING || state == STATE_PLAYING || state == STATE_PAUSED
    }

    // Only the service writes playback state. A delayed UI broadcast must not
    // overwrite newer state; menus read this snapshot even after view recreation.
    @Volatile
    var playbackState = PlaybackState()
        internal set

    /** Google Play (Lite) 不声明前台服务权限，TTS 仅在阅读页前台运行。 */
    fun usesForegroundService(isLite: Boolean = BuildConfig.IS_LITE): Boolean = !isLite

    fun start(
        context: Context,
        sessionId: String,
        title: String,
        segments: List<NovelTtsText.Segment>,
        speed: Float,
        pitch: Float,
        engine: String?,
        voice: String?,
        localeTag: String? = null,
    ) {
        val payloadId = NovelTtsPayloadStore.put(
            NovelTtsPayloadStore.Payload(sessionId, title, segments, speed, pitch, engine, voice, localeTag),
        )
        var sent = false
        try {
            val appContext = context.applicationContext
            val intent = Intent(appContext, NovelTtsService::class.java).apply {
                action = ACTION_START
                putExtra(EXTRA_PAYLOAD_ID, payloadId)
            }
            startNovelTtsService(appContext, intent)
            sent = true
        } finally {
            if (!sent) NovelTtsPayloadStore.take(payloadId)
        }
    }

    fun pause(context: Context, sessionId: String) = send(context, ACTION_PAUSE, sessionId)
    fun resume(context: Context, sessionId: String) = send(context, ACTION_RESUME, sessionId)
    fun stop(context: Context, sessionId: String) = send(context, ACTION_STOP, sessionId)
    fun setSpeed(context: Context, sessionId: String, speed: Float) =
        send(context, ACTION_SET_SPEED, sessionId, speed)

    /** 后台安全停止（使用 stopService，Android 8+ 退后台时绝不抛 IllegalStateException）。 */
    fun stopIfSession(context: Context, sessionId: String) {
        NovelTtsPayloadStore.clear(sessionId)
        val current = playbackState
        if (current.sessionId != sessionId || !current.isActive) return
        val appContext = context.applicationContext
        val stopped = appContext.stopService(Intent(appContext, NovelTtsService::class.java))
        if (!stopped && playbackState.sessionId == sessionId) {
            playbackState = PlaybackState(sessionId, STATE_IDLE, null)
        }
    }

    private fun send(context: Context, action: String, sessionId: String, speed: Float = 1f) {
        val appContext = context.applicationContext
        val intent = Intent(appContext, NovelTtsService::class.java).apply {
            this.action = action
            putExtra(EXTRA_SESSION_ID, sessionId)
            putExtra(EXTRA_SPEED, speed)
        }
        try {
            appContext.startService(intent)
        } catch (ex: IllegalStateException) {
            Timber.w(ex, "TTS service command rejected in background: %s", action)
            if (action == ACTION_STOP) {
                stopIfSession(appContext, sessionId)
            }
        }
    }
}

/** Only the latest pending start is retained, then consumed exactly once. */
internal object NovelTtsPayloadStore {
    data class Payload(
        val sessionId: String,
        val title: String,
        val segments: List<NovelTtsText.Segment>,
        val speed: Float,
        val pitch: Float,
        val engine: String?,
        val voice: String?,
        val localeTag: String? = null,
    )

    private var pending: Pair<String, Payload>? = null

    @Synchronized
    fun put(payload: Payload): String = UUID.randomUUID().toString().also {
        pending = it to payload
    }

    @Synchronized
    fun take(id: String): Payload? {
        val value = pending?.takeIf { it.first == id } ?: return null
        pending = null
        return value.second
    }

    @Synchronized
    fun clear(sessionId: String) {
        if (pending?.second?.sessionId == sessionId) {
            pending = null
        }
    }

    @Synchronized
    fun hasPending(): Boolean = pending != null
}
