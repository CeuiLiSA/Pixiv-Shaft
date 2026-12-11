package ceui.pixiv.sync.adapters

import androidx.annotation.Keep
import ceui.lisa.utils.Local
import ceui.lisa.utils.Settings
import ceui.pixiv.events.AppEventBus
import ceui.pixiv.services.SettingsProvider
import ceui.pixiv.sync.CloudSyncJson
import ceui.pixiv.sync.SyncCollectionAdapter
import ceui.pixiv.sync.SyncCollections
import ceui.pixiv.sync.SyncRecord
import dagger.Lazy
import javax.inject.Inject
import javax.inject.Singleton

@Keep
internal data class PreferenceSyncPayload(
    val type: String = "",
    val boolValue: Boolean? = null,
    val intValue: Int? = null,
    val stringValue: String? = null,
)

/**
 * 跨端通用偏好白名单同步 Adapter（逐 key LWW，零密钥、零平台路径、实时生效无需重启进程）。
 */
@Singleton
class PreferencesSyncAdapter internal constructor(
    private val settingsProvider: SettingsProvider,
    private val persistSettings: (Settings) -> Unit,
    private val onR18DefaultChanged: () -> Unit,
) : SyncCollectionAdapter {

    @Inject
    constructor(
        settingsProvider: SettingsProvider,
        appEventBus: Lazy<AppEventBus>,
    ) : this(
        settingsProvider = settingsProvider,
        persistSettings = { Local.setSettings(it) },
        onR18DefaultChanged = { appEventBus.get().publishR18FilterChanged() },
    )

    override val collection: String = SyncCollections.PREFERENCES

    override fun canonicalizePayload(payloadJson: String?): String? =
        CloudSyncJson.canonicalize(payloadJson)

    override suspend fun readAllLocal(): List<SyncRecord> {
        val settings = settingsProvider.current() ?: return emptyList()
        return listOf(
            boolRecord(KEY_R18_DEFAULT, settings.isR18FilterDefaultEnable),
            boolRecord(KEY_AI_EXCLUDE, settings.isDeleteAIIllust),
            intRecord(KEY_AI_BLOCK_STRENGTH, settings.aiBlockStrength),
            boolRecord(KEY_AI_EXEMPT_FOLLOWED, settings.isAiBlockExemptFollowedAuthors),
            intRecord(KEY_NOVEL_MIN_LENGTH, settings.novelFilterMinTextLength),
            intRecord(KEY_NOVEL_MAX_LENGTH, settings.novelFilterMaxTextLength),
            intRecord(KEY_NOVEL_MAX_TAG_LENGTH, settings.novelFilterMaxTagNameLength),
            stringRecord(KEY_TRANSLATE_TARGET_LANG, settings.translateTargetLanguage),
            intRecord(KEY_DISPLAY_LINE_COUNT, settings.lineCount),
            boolRecord(KEY_DISPLAY_SHOW_LIKE_BUTTON, settings.isShowLikeButton),
        )
    }

    override suspend fun applyRemote(records: List<SyncRecord>) {
        if (records.isEmpty()) return
        val settings = settingsProvider.current() ?: return
        var dirty = false
        var r18Changed = false

        for (record in records) {
            if (record.deleted) continue
            val payload = CloudSyncJson.fromJsonOrNull(record.payloadJson, PreferenceSyncPayload::class.java)
                ?: continue
            when (record.entityKey) {
                KEY_R18_DEFAULT -> payload.boolValue?.let { v ->
                    if (settings.isR18FilterDefaultEnable != v) {
                        settings.isR18FilterDefaultEnable = v
                        settings.isR18FilterTempEnable = v
                        dirty = true
                        r18Changed = true
                    }
                }
                KEY_AI_EXCLUDE -> payload.boolValue?.let { v ->
                    if (settings.isDeleteAIIllust != v) {
                        settings.isDeleteAIIllust = v
                        dirty = true
                    }
                }
                KEY_AI_BLOCK_STRENGTH -> payload.intValue?.let { v ->
                    val clamped = v.coerceIn(0, 1)
                    if (settings.aiBlockStrength != clamped) {
                        settings.aiBlockStrength = clamped
                        dirty = true
                    }
                }
                KEY_AI_EXEMPT_FOLLOWED -> payload.boolValue?.let { v ->
                    if (settings.isAiBlockExemptFollowedAuthors != v) {
                        settings.isAiBlockExemptFollowedAuthors = v
                        dirty = true
                    }
                }
                KEY_NOVEL_MIN_LENGTH -> payload.intValue?.let { v ->
                    val clamped = v.coerceAtLeast(0)
                    if (settings.novelFilterMinTextLength != clamped) {
                        settings.novelFilterMinTextLength = clamped
                        dirty = true
                    }
                }
                KEY_NOVEL_MAX_LENGTH -> payload.intValue?.let { v ->
                    val clamped = v.coerceAtLeast(0)
                    if (settings.novelFilterMaxTextLength != clamped) {
                        settings.novelFilterMaxTextLength = clamped
                        dirty = true
                    }
                }
                KEY_NOVEL_MAX_TAG_LENGTH -> payload.intValue?.let { v ->
                    val clamped = v.coerceAtLeast(0)
                    if (settings.novelFilterMaxTagNameLength != clamped) {
                        settings.novelFilterMaxTagNameLength = clamped
                        dirty = true
                    }
                }
                KEY_TRANSLATE_TARGET_LANG -> payload.stringValue?.let { v ->
                    if (settings.translateTargetLanguage != v) {
                        settings.translateTargetLanguage = v
                        dirty = true
                    }
                }
                KEY_DISPLAY_LINE_COUNT -> payload.intValue?.let { v ->
                    val clamped = v.coerceIn(2, 4)
                    if (settings.lineCount != clamped) {
                        settings.lineCount = clamped
                        dirty = true
                    }
                }
                KEY_DISPLAY_SHOW_LIKE_BUTTON -> payload.boolValue?.let { v ->
                    if (settings.isShowLikeButton != v) {
                        settings.isShowLikeButton = v
                        dirty = true
                    }
                }
            }
        }

        if (dirty) {
            persistSettings(settings)
        }
        if (r18Changed) {
            onR18DefaultChanged()
        }
    }

    override suspend fun reconcileReset(
        activeRemote: List<SyncRecord>,
        preservedOutboxKeys: Set<String>,
    ) {
        applyRemote(activeRemote.filter { it.entityKey !in preservedOutboxKeys })
    }

    private fun boolRecord(key: String, value: Boolean): SyncRecord = SyncRecord(
        collection = collection,
        entityKey = key,
        deleted = false,
        payloadJson = CloudSyncJson.toCanonicalJson(PreferenceSyncPayload(type = TYPE_BOOL, boolValue = value)),
    )

    private fun intRecord(key: String, value: Int): SyncRecord = SyncRecord(
        collection = collection,
        entityKey = key,
        deleted = false,
        payloadJson = CloudSyncJson.toCanonicalJson(PreferenceSyncPayload(type = TYPE_INT, intValue = value)),
    )

    private fun stringRecord(key: String, value: String): SyncRecord = SyncRecord(
        collection = collection,
        entityKey = key,
        deleted = false,
        payloadJson = CloudSyncJson.toCanonicalJson(PreferenceSyncPayload(type = TYPE_STRING, stringValue = value)),
    )

    companion object {
        private const val TYPE_BOOL = "bool"
        private const val TYPE_INT = "int"
        private const val TYPE_STRING = "string"

        const val KEY_R18_DEFAULT = "filter.r18_default"
        const val KEY_AI_EXCLUDE = "filter.ai_exclude"
        const val KEY_AI_BLOCK_STRENGTH = "filter.ai_block_strength"
        const val KEY_AI_EXEMPT_FOLLOWED = "filter.ai_exempt_followed"
        const val KEY_NOVEL_MIN_LENGTH = "filter.novel_min_length"
        const val KEY_NOVEL_MAX_LENGTH = "filter.novel_max_length"
        const val KEY_NOVEL_MAX_TAG_LENGTH = "filter.novel_max_tag_length"
        const val KEY_TRANSLATE_TARGET_LANG = "translate.target_lang"
        const val KEY_DISPLAY_LINE_COUNT = "display.line_count"
        const val KEY_DISPLAY_SHOW_LIKE_BUTTON = "display.show_like_button"

        val WHITELIST_KEYS: Set<String> = setOf(
            KEY_R18_DEFAULT,
            KEY_AI_EXCLUDE,
            KEY_AI_BLOCK_STRENGTH,
            KEY_AI_EXEMPT_FOLLOWED,
            KEY_NOVEL_MIN_LENGTH,
            KEY_NOVEL_MAX_LENGTH,
            KEY_NOVEL_MAX_TAG_LENGTH,
            KEY_TRANSLATE_TARGET_LANG,
            KEY_DISPLAY_LINE_COUNT,
            KEY_DISPLAY_SHOW_LIKE_BUTTON,
        )
    }
}
