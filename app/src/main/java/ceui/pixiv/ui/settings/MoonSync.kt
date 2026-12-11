package ceui.pixiv.ui.settings

import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.asFlow
import androidx.lifecycle.lifecycleScope
import ceui.lisa.R
import ceui.lisa.activities.Shaft
import ceui.lisa.database.AppDatabase
import ceui.lisa.utils.BackupUtils
import ceui.lisa.utils.Common
import ceui.pixiv.api.Client
import ceui.pixiv.api.MoonAPI
import ceui.pixiv.auth.AuthSessionManager
import ceui.pixiv.db.RecordType
import ceui.pixiv.download.DownloadsRegistry
import ceui.pixiv.download.config.DownloadConfigBackup
import ceui.pixiv.session.SessionManager
import ceui.pixiv.witstudio.dialog.WitDialog
import ceui.pixiv.witstudio.dialog.WitDialogAction
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import retrofit2.HttpException
import timber.log.Timber
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal data class MoonRevision(val version: Int, val updatedAt: Long) {
    fun isNewerThan(local: MoonRevision): Boolean =
        when {
            local.updatedAt == 0L -> version > local.version
            updatedAt != local.updatedAt -> updatedAt > local.updatedAt
            else -> version > local.version
        }
}

/**
 * moonAPI(自建后端)上的设置同步:登录后拉取 / 用户主动上传。
 *
 * 详细日志走 Timber tag `MoonSync`,过滤命令:`adb logcat -s MoonSync:*`
 * 网络请求/响应不写日志，避免同步内容或认证材料进入 logcat。
 */
object MoonSync {

    private const val TAG = "MoonSync"
    private val writes = Mutex()

    /** 服务端返回 429 时,从 Retry-After 头提取秒数,默认 60。 */
    private fun retryAfterSeconds(e: HttpException): Int =
        e.response()?.headers()?.get("Retry-After")?.toIntOrNull() ?: 60

    // Keep the revision outside Settings so applying a backup cannot replace device history.
    private fun localRevision(uid: Long): MoonRevision {
        val saved = Shaft.sPreferences.getString("moon.revision.$uid", null)
        if (saved != null) {
            val version = saved.substringBefore(':').toIntOrNull()
            val updatedAt = saved.substringAfter(':', "").toLongOrNull()
            if (version != null && updatedAt != null) return MoonRevision(version, updatedAt)
        }
        return MoonRevision(Shaft.sSettings.moonAppliedVersions[uid.toString()] ?: 0, 0L)
    }

    private fun saveLocalRevision(uid: Long, revision: MoonRevision) {
        val saved =
            Shaft.sPreferences.edit()
                .putString("moon.revision.$uid", "${revision.version}:${revision.updatedAt}")
                .commit()
        if (!saved) {
            Timber.tag(TAG).w("Could not persist the applied MoonSync revision")
        }
    }

    private fun MoonAPI.MoonSettings.revision() = MoonRevision(version, updatedAt)

    /**
     * 登录成功后调用。云端快照更新时，询问用户是否应用并重启。无论结果如何(404/异常/用户取消),
     * 最终都会调一次 [onComplete] 由调用方继续后续登录流程,**除非**用户选择"应用"
     * 并触发了 restart——这种情况下进程会被重启,onComplete 不再调用。
     */
    @JvmStatic
    fun syncFromCloudOnLogin(
        activity: FragmentActivity,
        uid: Long,
        onComplete: Runnable,
    ) {
        Timber.tag(TAG).i("[sync] enter uid=%d", uid)
        if (uid <= 0L) {
            Timber.tag(TAG).w("[sync] skip: uid<=0")
            onComplete.run()
            return
        }
        activity.lifecycleScope.launch {
            // Some login entry points persist the account before posting it to SessionManager.
            val accountReady =
                SessionManager.loggedInUid == uid || withTimeoutOrNull(2_000L) {
                    SessionManager.loggedInAccount.asFlow().first { it.user?.id == uid }
                } != null
            if (!accountReady) {
                onComplete.run()
                return@launch
            }

            val cloud = try {
                Client.moonAPI.getSettings(uid, AuthSessionManager.forAccount(uid))
            } catch (e: HttpException) {
                if (e.code() == 404) {
                    Timber.tag(TAG).i("[sync] cloud 404 (no remote settings yet)")
                } else {
                    Timber.tag(TAG).w(e, "[sync] HTTP %d %s", e.code(), e.message())
                }
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "[sync] network/parse error")
                Common.showLog("moonAPI sync error: $e")
                null
            }

            if (cloud == null) {
                Timber.tag(TAG).d("[sync] no cloud data → onComplete")
                onComplete.run()
                return@launch
            }

            val payloadSize = cloud.payload.toString().toByteArray(Charsets.UTF_8).size
            Timber.tag(TAG).i(
                "[sync] cloud got: version=%d updatedAt=%s payload=%d bytes hasDC3=%b",
                cloud.version,
                prettyTime(cloud.updatedAt),
                payloadSize,
                cloud.payload.has("downloadConfigV3"),
            )

            val local = localRevision(uid)
            if (SessionManager.loggedInUid != uid || !cloud.revision().isNewerThan(local)) {
                onComplete.run()
                return@launch
            }

            if (activity.isFinishing || activity.isDestroyed) {
                Timber.tag(TAG).w("[sync] activity gone before dialog → onComplete")
                onComplete.run()
                return@launch
            }

            WitDialog.MessageDialogBuilder(activity)
                .setTitle(R.string.moon_sync_title)
                .setMessage(
                    activity.getString(
                        R.string.moon_sync_message,
                        cloud.version,
                        prettyTime(cloud.updatedAt),
                    )
                )
                .addAction(activity.getString(R.string.moon_sync_ignore)) { d, _ ->
                    Timber.tag(TAG).i("[sync] user dismissed (ignore)")
                    d.dismiss()
                    onComplete.run()
                }
                .addAction(0, activity.getString(R.string.moon_sync_apply_action), WitDialogAction.ACTION_PROP_POSITIVE) { d, _ ->
                    Timber.tag(TAG).i("[sync] user accepted → applying v%d", cloud.version)
                    d.dismiss()
                    activity.lifecycleScope.launch {
                        val ok = applyCloudPayload(activity, uid, cloud)
                        if (ok) {
                            Timber.tag(TAG).i("[sync] apply OK, restarting (skip onComplete)")
                            Common.showToast(activity.getString(R.string.moon_sync_apply_success))
                            Common.restart()
                            // restart 后流程由新进程 handle,这里不再调 onComplete
                            // 避免 OutWakeActivity 的 R18 弹窗与 restart 竞争。
                        } else {
                            Timber.tag(TAG).e("[sync] apply FAILED → onComplete to continue R18 flow")
                            Common.showToast(activity.getString(R.string.moon_sync_apply_failed))
                            onComplete.run()
                        }
                    }
                }
                .create()
                .show()
        }
    }

    /**
     * 用户主动点"上传配置到云端"按钮时调用。打包内容:
     * settings + 屏蔽记录 + 置顶作者(BackupEntity 形状)+ 整份 V3 下载配置(envelope 字段)。
     */
    @JvmStatic
    fun uploadToCloud(activity: FragmentActivity, uid: Long) {
        Timber.tag(TAG).i("[upload] enter uid=%d", uid)
        if (uid <= 0L) {
            Timber.tag(TAG).w("[upload] skip: uid<=0 (not logged in)")
            Common.showToast(activity.getString(R.string.moon_login_required))
            return
        }
        activity.lifecycleScope.launch {
            try {
                val ack = writes.withLock {
                    val payload =
                        withContext(Dispatchers.IO) {
                            val entity = BackupUtils.BackupEntity()
                            // 云端设置快照绝不携带第三方明文密钥（aiTranslateApiKey / aria2RpcSecret），
                            // 同时标明 deviceLocalSettings=true 避免还原端把本机已有密钥抹空。
                            entity.setDeviceLocalSettings(true)
                            entity.settings = BackupUtils.settingsWithoutSecrets()
                            val mutes = AppDatabase.getAppDatabase(activity).searchDao().allMuteEntities
                            entity.muteEntityList = mutes
                            entity.pinnedUserEntityList = AppDatabase.getAppDatabase(activity).generalDao()
                                .getByRecordType(RecordType.PINNED_USER, 0, Int.MAX_VALUE)
                            val cfg = DownloadsRegistry.store.loadOrFallback()
                            entity.downloadConfigV3 = DownloadConfigBackup.export(cfg)

                            Timber.tag(TAG).d(
                                "[upload] packed: muteCount=%d pinnedCount=%d v3Size=%d",
                                mutes.size,
                                entity.pinnedUserEntityList.size,
                                entity.downloadConfigV3.length,
                            )
                            Shaft.sGson.toJsonTree(entity).asJsonObject
                        }

                    val totalBytes = payload.toString().toByteArray(Charsets.UTF_8).size
                    Timber.tag(TAG).i("[upload] PUT /v1/settings/%d (%d bytes)", uid, totalBytes)
                    val response = Client.moonAPI.putSettings(
                        uid,
                        payload,
                        AuthSessionManager.forAccount(uid),
                    )
                    withContext(Dispatchers.IO) {
                        saveLocalRevision(uid, MoonRevision(response.version, response.updatedAt))
                    }
                    response
                }
                Timber.tag(TAG).i(
                    "[upload] ack: version=%d updatedAt=%s",
                    ack.version,
                    prettyTime(ack.updatedAt),
                )

                Common.showToast(activity.getString(R.string.moon_upload_success, ack.version))
            } catch (e: HttpException) {
                val errBody = try { e.response()?.errorBody()?.string() } catch (_: Throwable) { null }
                Timber.tag(TAG).e(e, "[upload] HTTP %d body=%s", e.code(), errBody ?: "<none>")
                val msg = if (e.code() == 429) {
                    activity.getString(R.string.moon_rate_limited, retryAfterSeconds(e))
                } else {
                    activity.getString(R.string.moon_upload_failed_http, e.code())
                }
                Common.showToast(msg)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).e(e, "[upload] failed")
                val reason = e.message ?: e.javaClass.simpleName
                Common.showToast(activity.getString(R.string.moon_upload_failed_other, reason))
            }
        }
    }

    /**
     * 用户在设置页主动触发"从云端同步"。与 [syncFromCloudOnLogin] 的区别是:
     * 所有结果都给用户即时反馈(404 / 已是最新 / 网络错误),而非静默 onComplete。
     */
    @JvmStatic
    fun manualSyncFromCloud(activity: FragmentActivity, uid: Long) {
        Timber.tag(TAG).i("[manual] enter uid=%d", uid)
        if (uid <= 0L) {
            Common.showToast(activity.getString(R.string.moon_login_required))
            return
        }
        activity.lifecycleScope.launch {
            val cloud = try {
                Client.moonAPI.getSettings(uid, AuthSessionManager.forAccount(uid))
            } catch (e: HttpException) {
                when (e.code()) {
                    404 -> {
                        Timber.tag(TAG).i("[manual] cloud 404")
                        Common.showToast(activity.getString(R.string.moon_sync_no_remote))
                    }
                    429 -> {
                        Timber.tag(TAG).w(e, "[manual] HTTP 429 rate limited")
                        Common.showToast(
                            activity.getString(R.string.moon_rate_limited, retryAfterSeconds(e))
                        )
                    }
                    else -> {
                        Timber.tag(TAG).w(e, "[manual] HTTP %d", e.code())
                        Common.showToast(
                            activity.getString(R.string.moon_upload_failed_http, e.code())
                        )
                    }
                }
                return@launch
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Timber.tag(TAG).w(e, "[manual] network/parse error")
                val reason = e.message ?: e.javaClass.simpleName
                Common.showToast(
                    activity.getString(R.string.moon_sync_fetch_error, reason)
                )
                return@launch
            }

            val local = localRevision(uid)
            if (SessionManager.loggedInUid != uid) return@launch
            if (!cloud.revision().isNewerThan(local)) {
                Common.showToast(
                    activity.getString(R.string.moon_sync_already_latest, local.version)
                )
                return@launch
            }

            if (activity.isFinishing || activity.isDestroyed) {
                Timber.tag(TAG).w("[manual] activity gone before dialog")
                return@launch
            }

            WitDialog.MessageDialogBuilder(activity)
                .setTitle(R.string.moon_sync_title)
                .setMessage(
                    activity.getString(
                        R.string.moon_sync_message,
                        cloud.version,
                        prettyTime(cloud.updatedAt),
                    )
                )
                .addAction(activity.getString(R.string.moon_sync_ignore)) { d, _ ->
                    Timber.tag(TAG).i("[manual] user dismissed")
                    d.dismiss()
                }
                .addAction(0, activity.getString(R.string.moon_sync_apply_action),
                    WitDialogAction.ACTION_PROP_POSITIVE) { d, _ ->
                    Timber.tag(TAG).i("[manual] user accepted → applying v%d", cloud.version)
                    d.dismiss()
                    activity.lifecycleScope.launch {
                        val ok = applyCloudPayload(activity, uid, cloud)
                        if (ok) {
                            Common.showToast(
                                activity.getString(R.string.moon_sync_apply_success)
                            )
                            Common.restart()
                        } else {
                            Common.showToast(
                                activity.getString(R.string.moon_sync_apply_failed)
                            )
                        }
                    }
                }
                .create()
                .show()
        }
    }

    /**
     * 把云端 payload 应用回本地:
     * - BackupEntity 部分(settings + muteEntityList + pinnedUserEntityList + downloadConfigV3)走
     *   [BackupUtils.restoreBackups];下载配置的 merge 语义见 [DownloadConfigBackup]
     *   (只 merge 模板/策略,本机用不了的 SAF treeUri 不会被盖上来)
     * - 最后记录当前设备应用的云端快照
     */
    private suspend fun applyCloudPayload(
        activity: FragmentActivity,
        uid: Long,
        cloud: MoonAPI.MoonSettings,
    ): Boolean = withContext(Dispatchers.IO) {
        writes.withLock {
            val revision = cloud.revision()
            if (SessionManager.loggedInUid != uid || !revision.isNewerThan(localRevision(uid))) {
                return@withLock false
            }
            Timber.tag(TAG).d("[apply] start: cloud v%d", cloud.version)
            val payloadObj = cloud.payload
            // 「浏览记录同意框是否已弹过」是按设备的隐私状态(见 Settings.cloudHistoryConsentShown
            // 注释:每台设备一次)。从云端 payload 里剔掉,否则应用别的设备上传的配置会把
            // consentShown=true 带过来,新设备进浏览历史就再也不弹同意框了。
            val settingsEl = payloadObj.get("settings")
            if (settingsEl != null && settingsEl.isJsonObject) {
                settingsEl.asJsonObject.remove("cloudHistoryConsentShown")
            }
            val payloadJson = payloadObj.toString()

            val ok = BackupUtils.restoreBackups(activity, payloadJson)
            Timber.tag(TAG).i("[apply] BackupUtils.restoreBackups → %b", ok)
            if (!ok) return@withLock false

            saveLocalRevision(uid, revision)
            Timber.tag(TAG).i("[apply] done; applied[uid=%d]=%d", uid, cloud.version)
            true
        }
    }

    private fun prettyTime(epochMs: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault()).format(Date(epochMs))
}
