package ceui.pixiv.download

import android.Manifest
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import ceui.lisa.R
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Singleton
class DownloadNotificationSettings @Inject constructor(
    @param:ApplicationContext private val app: Context,
) {
    internal enum class Access { CHECKING, AVAILABLE, REQUEST, APP_SETTINGS, CHANNEL_SETTINGS }

    internal data class State(
        val access: Access = Access.CHECKING,
        val progressEnabled: Boolean = true,
        val keepAlive: Boolean = true,
    ) {
        val ready get() = access != Access.CHECKING
        val showProgress get() = access == Access.AVAILABLE && progressEnabled
    }

    private val prefs by lazy { app.getSharedPreferences("download_notifications", Context.MODE_PRIVATE) }
    private val notificationManager by lazy { registerDownloadChannel(app) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val refreshes = Channel<Unit>(Channel.CONFLATED)
    private val mutableState = MutableStateFlow(State())
    internal val state = mutableState.asStateFlow()

    init {
        if (Build.VERSION.SDK_INT >= 28) {
            val filter = IntentFilter(NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED).apply {
                addAction(NotificationManager.ACTION_NOTIFICATION_CHANNEL_BLOCK_STATE_CHANGED)
            }
            ContextCompat.registerReceiver(
                app,
                object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) {
                        if (intent.action == NotificationManager.ACTION_APP_BLOCK_STATE_CHANGED ||
                            intent.getStringExtra(NotificationManager.EXTRA_NOTIFICATION_CHANNEL_ID) == CHANNEL_ID
                        ) {
                            refresh()
                        }
                    }
                },
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }
        scope.launch {
            for (ignored in refreshes) {
                val access = withContext(Dispatchers.IO) { readAccess() }
                val progress = prefs.getBoolean(PROGRESS_ENABLED, true)
                val keepAlive = prefs.getBoolean(KEEP_ALIVE, true)
                // A blocked download channel still has app-level notification permission.
                val authorized = access == Access.AVAILABLE || access == Access.CHANNEL_SETTINGS
                val previous = prefs.getBoolean(WAS_AUTHORIZED, prefs.getBoolean(WAS_AVAILABLE, false))
                val pending = prefs.getBoolean(LOSS_PENDING, false)
                val showLoss = !authorized && (previous || pending)
                if (!prefs.contains(WAS_AUTHORIZED) || authorized != previous || showLoss != pending) {
                    prefs.edit {
                        putBoolean(WAS_AUTHORIZED, authorized)
                        putBoolean(LOSS_PENDING, showLoss)
                        if (authorized) putBoolean(INTRO_HANDLED, true)
                    }
                }
                mutableState.value = State(access, progress, keepAlive)
            }
        }
        refresh()
    }

    fun refresh() {
        refreshes.trySend(Unit)
    }

    internal fun setProgressEnabled(enabled: Boolean) {
        prefs.edit { putBoolean(PROGRESS_ENABLED, enabled) }
        mutableState.value = state.value.copy(progressEnabled = enabled)
    }

    internal fun setKeepAlive(enabled: Boolean) {
        prefs.edit { putBoolean(KEEP_ALIVE, enabled) }
        mutableState.value = state.value.copy(keepAlive = enabled)
    }

    internal fun shouldShowIntroduction(): Boolean =
        state.value.access == Access.REQUEST && state.value.progressEnabled &&
            !prefs.getBoolean(INTRO_HANDLED, false) && !prefs.getBoolean("requested", false)

    fun finishIntroduction() {
        prefs.edit { putBoolean(INTRO_HANDLED, true) }
    }

    internal fun hasPendingLossNotice(): Boolean =
        state.value.ready && prefs.getBoolean(LOSS_PENDING, false)

    internal fun finishLossNotice() {
        prefs.edit { putBoolean(LOSS_PENDING, false) }
    }

    @JvmOverloads
    fun onPermissionResult(
        granted: Boolean,
        rationaleBefore: Boolean,
        rationaleAfter: Boolean,
        enableProgressOnGrant: Boolean = true,
    ) {
        if (granted && enableProgressOnGrant) setProgressEnabled(true)
        // 初次划走系统弹窗也会返回 false。只有经历过可再次申请的拒绝才记住永久拒绝。
        if (!granted && rationaleBefore && !rationaleAfter) {
            prefs.edit { putBoolean(OPEN_SETTINGS, true) }
        }
        refresh()
    }

    internal fun openSystemSettings(activity: Activity, access: Access) {
        val intent = when {
            access == Access.CHANNEL_SETTINGS && Build.VERSION.SDK_INT >= 26 ->
                Intent(Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, app.packageName)
                    .putExtra(Settings.EXTRA_CHANNEL_ID, CHANNEL_ID)
            Build.VERSION.SDK_INT >= 26 -> Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                .putExtra(Settings.EXTRA_APP_PACKAGE, app.packageName)
            else -> Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
                .setData(android.net.Uri.fromParts("package", app.packageName, null))
        }
        activity.startActivity(intent)
    }

    private fun readAccess(): Access {
        // Register the channel during the first refresh so users can find it before any download.
        val manager = notificationManager
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(app, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return if (prefs.getBoolean(OPEN_SETTINGS, false)) Access.APP_SETTINGS else Access.REQUEST
        }

        if (prefs.getBoolean(OPEN_SETTINGS, false)) prefs.edit { remove(OPEN_SETTINGS) }
        if (!manager.areNotificationsEnabled()) return Access.APP_SETTINGS
        if (Build.VERSION.SDK_INT >= 26 &&
            manager.getNotificationChannel(CHANNEL_ID)?.importance == NotificationManager.IMPORTANCE_NONE
        ) {
            return Access.CHANNEL_SETTINGS
        }
        return Access.AVAILABLE
    }

    internal companion object {
        const val CHANNEL_ID = "artwork_downloads"
        private const val PROGRESS_ENABLED = "progress_enabled"
        private const val KEEP_ALIVE = "keep_alive"
        private const val INTRO_HANDLED = "introduction_handled"
        private const val WAS_AVAILABLE = "was_available"
        private const val WAS_AUTHORIZED = "was_authorized"
        private const val LOSS_PENDING = "loss_pending"
        private const val OPEN_SETTINGS = "open_settings"

        fun registerDownloadChannel(context: Context): NotificationManager =
            context.getSystemService(NotificationManager::class.java)!!.apply {
                if (Build.VERSION.SDK_INT >= 26) {
                    createNotificationChannel(
                        NotificationChannel(
                            CHANNEL_ID,
                            context.getString(R.string.dlmgr_title),
                            NotificationManager.IMPORTANCE_LOW,
                        ),
                    )
                }
            }
    }
}
