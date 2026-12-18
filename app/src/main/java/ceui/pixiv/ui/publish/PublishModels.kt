package ceui.pixiv.ui.publish

import ceui.pixiv.api.model.Illust
import ceui.pixiv.api.model.UploadTagsResponse
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

object PublishLimits {
    const val MAX_IMAGES = 200
    const val MAX_SINGLE_IMAGE_BYTES = 32L * 1024L * 1024L
    const val MAX_TOTAL_BYTES = 200L * 1024L * 1024L
    const val MAX_TITLE_LENGTH = 32
    const val MAX_CAPTION_LENGTH = 3000
    const val MAX_TAGS = 10
    const val PIXIV_GUIDELINES_URL = "https://www.pixiv.net/terms/?page=guideline"
    const val PIXIV_TERMS_URL = "https://policies.pixiv.net/"
}

/**
 * 作品种类（对应 `POST /v2/upload/illust` 的 `type` 字段）：
 * - `illust`：插画
 * - `manga`：漫画
 */
enum class PublishWorkType(val apiValue: String) {
    ILLUST("illust"),
    MANGA("manga"),
    ;

    companion object {
        fun fromApi(value: String?): PublishWorkType =
            entries.firstOrNull { it.apiValue == value } ?: ILLUST
    }
}

enum class PublishAgeRating(val apiValue: String) {
    ALL_AGES("none"),
    R18("r18"),
    R18G("r18g"),
    ;

    companion object {
        fun fromApi(value: String?): PublishAgeRating =
            entries.firstOrNull { it.apiValue == value } ?: ALL_AGES
    }
}

enum class PublishSexualContent(val apiValue: String) {
    NONE("false"),
    CONTAINS("true"),
    ;

    companion object {
        fun fromApi(value: String?): PublishSexualContent =
            if (value == "true") CONTAINS else NONE
    }
}

enum class PublishAiType(val apiValue: String) {
    HUMAN("1"),
    AI_GENERATED("2"),
    ;

    companion object {
        fun fromApi(value: String?): PublishAiType =
            entries.firstOrNull { it.apiValue == value } ?: HUMAN
    }
}

/**
 * Pixiv AppAPI v2 `visibility_scope` 真实枚举映射：
 * - `0`: 向所有人公开
 * - `1`: 仅登录用户可见
 * - `3`: 仅好P友可见（2 为历史保留位）
 * - `4`: 私人（仅自己可见）
 */
enum class PublishVisibility(val apiValue: String) {
    PUBLIC("0"),
    LOGIN_ONLY("1"),
    MYPIXIV("3"),
    PRIVATE("4"),
    ;

    companion object {
        fun fromApi(value: String?): PublishVisibility =
            entries.firstOrNull { it.apiValue == value } ?: PUBLIC
    }
}

enum class PublishMediaError {
    UNSUPPORTED_FORMAT,
    ANIMATED_GIF_UNSUPPORTED,
    FILE_TOO_LARGE,
    UNREADABLE,
}

data class PublishMediaItem(
    val id: String,
    val uriString: String,
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long,
    val width: Int,
    val height: Int,
    val willTranscodeTo: String? = null,
    val error: PublishMediaError? = null,
) {
    val isValid: Boolean
        get() = error == null && sizeBytes > 0L

    val shortFormatLabel: String
        get() = when {
            willTranscodeTo != null -> willTranscodeTo
            mimeType.contains("png", ignoreCase = true) -> "PNG"
            mimeType.contains("gif", ignoreCase = true) -> "GIF"
            mimeType.contains("jpeg", ignoreCase = true) || mimeType.contains("jpg", ignoreCase = true) -> "JPG"
            else -> mimeType.substringAfter('/', "").uppercase(Locale.US).ifBlank { "IMG" }
        }
}

data class PublishTagItem(
    val name: String,
    val translatedName: String? = null,
    val workCount: Int? = null,
)

data class PublishDraftData(
    val media: List<PublishMediaItem> = emptyList(),
    val title: String = "",
    val caption: String = "",
    val tags: List<PublishTagItem> = emptyList(),
    val workType: PublishWorkType = PublishWorkType.ILLUST,
    val ageRating: PublishAgeRating = PublishAgeRating.ALL_AGES,
    val sfwSexualContent: PublishSexualContent = PublishSexualContent.NONE,
    val aiType: PublishAiType = PublishAiType.HUMAN,
    val visibility: PublishVisibility = PublishVisibility.PUBLIC,
    val commentsEnabled: Boolean = true,
    val allowCitationWork: Boolean = true,
    val allowOthersEditTags: Boolean = true,
    val isUserEvent: Boolean = false,
    val guidelinesAcknowledged: Boolean = false,
) {
    /** R-18 / R-18G 作品在 Pixiv 侧语义必然包含限制级内容声明，避免提交矛盾组合。 */
    val effectiveSexualContent: PublishSexualContent
        get() = if (ageRating != PublishAgeRating.ALL_AGES) {
            PublishSexualContent.CONTAINS
        } else {
            sfwSexualContent
        }

    val isSexualContentLockedByRating: Boolean
        get() = ageRating != PublishAgeRating.ALL_AGES

    /** `comment_access_control`: `0` = 允许评论，`1` = 关闭评论。 */
    val apiCommentAccessControl: String
        get() = if (commentsEnabled) "0" else "1"

    /** `tag_full_lock`: `0` = 允许他人编辑标签（未锁定），`1` = 禁止他人编辑（锁定）。 */
    val apiTagFullLock: String
        get() = if (allowOthersEditTags) "0" else "1"

    val apiIsAllowCitationWork: String
        get() = if (allowCitationWork) "true" else "false"

    val apiIsUserEvent: String
        get() = if (isUserEvent) "true" else "false"

    val totalSizeBytes: Long
        get() = media.sumOf { it.sizeBytes.coerceAtLeast(0L) }

    val hasMeaningfulContent: Boolean
        get() = media.isNotEmpty() || title.isNotBlank() || caption.isNotBlank() || tags.isNotEmpty()
}

enum class PublishReadinessIssue {
    NO_IMAGES,
    INVALID_IMAGE,
    IMAGE_COUNT_EXCEEDED,
    TOTAL_SIZE_EXCEEDED,
    TITLE_EMPTY,
    TITLE_TOO_LONG,
    CAPTION_TOO_LONG,
    NO_TAGS,
    TOO_MANY_TAGS,
    GUIDELINES_NOT_ACKNOWLEDGED,
}

sealed interface PublishStage {
    data object Editing : PublishStage
    data class Preparing(val currentIndex: Int, val total: Int) : PublishStage
    data class Uploading(val bytesSent: Long, val totalBytes: Long, val percent: Int) : PublishStage
    data class Processing(val convertKey: String, val attempt: Int, val elapsedSeconds: Int) : PublishStage
    data class Succeeded(val illustId: Long, val illust: Illust?) : PublishStage
    data class Failed(val message: String) : PublishStage
}

val PublishStage.isInFlight: Boolean
    get() = this is PublishStage.Preparing || this is PublishStage.Uploading || this is PublishStage.Processing

object PublishValidator {
    fun validate(draft: PublishDraftData): List<PublishReadinessIssue> {
        val issues = mutableListOf<PublishReadinessIssue>()
        if (draft.media.isEmpty()) {
            issues += PublishReadinessIssue.NO_IMAGES
        } else {
            if (draft.media.any { !it.isValid }) {
                issues += PublishReadinessIssue.INVALID_IMAGE
            }
            if (draft.media.size > PublishLimits.MAX_IMAGES) {
                issues += PublishReadinessIssue.IMAGE_COUNT_EXCEEDED
            }
            if (draft.totalSizeBytes > PublishLimits.MAX_TOTAL_BYTES) {
                issues += PublishReadinessIssue.TOTAL_SIZE_EXCEEDED
            }
        }
        val trimmedTitle = draft.title.trim()
        if (trimmedTitle.isEmpty()) {
            issues += PublishReadinessIssue.TITLE_EMPTY
        } else if (trimmedTitle.length > PublishLimits.MAX_TITLE_LENGTH) {
            issues += PublishReadinessIssue.TITLE_TOO_LONG
        }
        if (draft.caption.length > PublishLimits.MAX_CAPTION_LENGTH) {
            issues += PublishReadinessIssue.CAPTION_TOO_LONG
        }
        if (draft.tags.isEmpty()) {
            issues += PublishReadinessIssue.NO_TAGS
        } else if (draft.tags.size > PublishLimits.MAX_TAGS) {
            issues += PublishReadinessIssue.TOO_MANY_TAGS
        }
        if (!draft.guidelinesAcknowledged) {
            issues += PublishReadinessIssue.GUIDELINES_NOT_ACKNOWLEDGED
        }
        return issues
    }
}

object PublishFormFields {
    /**
     * 生成与 Pixiv 官方 iOS `POST /v2/upload/illust` 抓包完全对齐的文本表单字段序列（不含 `files[]`）。
     */
    fun buildTextFields(draft: PublishDraftData): List<Pair<String, String>> {
        val out = mutableListOf(
            "type" to draft.workType.apiValue,
            "title" to draft.title.trim(),
            "caption" to draft.caption,
            "visibility_scope" to draft.visibility.apiValue,
            "x_restrict" to draft.ageRating.apiValue,
            "is_sexual" to draft.effectiveSexualContent.apiValue,
            "illust_ai_type" to draft.aiType.apiValue,
            "comment_access_control" to draft.apiCommentAccessControl,
            "is_allow_citation_work" to draft.apiIsAllowCitationWork,
            "tag_full_lock" to draft.apiTagFullLock,
            "is_user_event" to draft.apiIsUserEvent,
        )
        draft.tags.forEach { tag ->
            val clean = PublishTagNormalizer.normalize(tag.name)
            if (clean.isNotEmpty()) {
                out += "tags[]" to clean
            }
        }
        return out
    }
}

object PublishTagNormalizer {
    fun normalize(raw: String): String =
        raw.replace('\n', ' ')
            .replace('\r', ' ')
            .trim()
            .trimStart('#', '＃')
            .trim()
}

object PublishTagParser {
    fun parse(response: UploadTagsResponse?): List<PublishTagItem> {
        val raw = response?.tags ?: return emptyList()
        val seen = LinkedHashSet<String>()
        val result = ArrayList<PublishTagItem>(raw.size)
        for (element in raw) {
            val item = when {
                element.isJsonPrimitive -> {
                    val name = PublishTagNormalizer.normalize(runCatching { element.asString }.getOrDefault(""))
                    if (name.isNotEmpty()) PublishTagItem(name = name) else null
                }
                element.isJsonObject -> {
                    val obj = element.asJsonObject
                    val rawName = obj.get("name")?.takeIf { !it.isJsonNull }?.let {
                        runCatching { it.asString }.getOrNull()
                    }.orEmpty()
                    val name = PublishTagNormalizer.normalize(rawName)
                    if (name.isEmpty()) {
                        null
                    } else {
                        val translated = obj.get("translated_name")?.takeIf { !it.isJsonNull }?.let {
                            runCatching { it.asString }.getOrNull()
                        }?.takeIf { it.isNotBlank() && it != name }
                        val count = obj.get("work_count")?.takeIf { !it.isJsonNull }?.let {
                            runCatching { it.asInt }.getOrNull()
                        }?.takeIf { it >= 0 }
                        PublishTagItem(name = name, translatedName = translated, workCount = count)
                    }
                }
                else -> null
            }
            if (item != null && seen.add(item.name.lowercase(Locale.ROOT))) {
                result += item
            }
        }
        return result
    }
}

/**
 * 纯 `org.json` 编解码：零 Gson 反射、R8 full mode 安全、支持纯 JVM 单测。
 */
object PublishDraftCodec {
    private const val VERSION = 1

    fun encode(draft: PublishDraftData): String {
        val root = JSONObject()
        root.put("v", VERSION)
        root.put("title", draft.title)
        root.put("caption", draft.caption)
        root.put("work_type", draft.workType.apiValue)
        root.put("age_rating", draft.ageRating.apiValue)
        root.put("sfw_sexual", draft.sfwSexualContent.apiValue)
        root.put("ai_type", draft.aiType.apiValue)
        root.put("visibility", draft.visibility.apiValue)
        root.put("comments_enabled", draft.commentsEnabled)
        root.put("allow_citation", draft.allowCitationWork)
        root.put("allow_tag_edit", draft.allowOthersEditTags)
        root.put("is_user_event", draft.isUserEvent)
        root.put("guidelines_ack", draft.guidelinesAcknowledged)

        val mediaArray = JSONArray()
        draft.media.forEach { item ->
            mediaArray.put(
                JSONObject().apply {
                    put("id", item.id)
                    put("uri", item.uriString)
                    put("name", item.displayName)
                    put("mime", item.mimeType)
                    put("size", item.sizeBytes)
                    put("w", item.width)
                    put("h", item.height)
                    if (item.willTranscodeTo != null) put("transcode", item.willTranscodeTo)
                },
            )
        }
        root.put("media", mediaArray)

        val tagsArray = JSONArray()
        draft.tags.forEach { tag ->
            tagsArray.put(
                JSONObject().apply {
                    put("name", tag.name)
                    if (tag.translatedName != null) put("tr", tag.translatedName)
                    if (tag.workCount != null) put("cnt", tag.workCount)
                },
            )
        }
        root.put("tags", tagsArray)
        return root.toString()
    }

    fun decode(json: String?): PublishDraftData? {
        if (json.isNullOrBlank()) return null
        return runCatching {
            val root = JSONObject(json)
            val media = mutableListOf<PublishMediaItem>()
            val mediaArray = root.optJSONArray("media")
            if (mediaArray != null) {
                for (i in 0 until mediaArray.length()) {
                    val obj = mediaArray.optJSONObject(i) ?: continue
                    val uri = obj.optString("uri", "")
                    if (uri.isBlank()) continue
                    media += PublishMediaItem(
                        id = obj.optString("id", "draft_$i"),
                        uriString = uri,
                        displayName = obj.optString("name", "image.jpg"),
                        mimeType = obj.optString("mime", "image/jpeg"),
                        sizeBytes = obj.optLong("size", 0L),
                        width = obj.optInt("w", 0),
                        height = obj.optInt("h", 0),
                        willTranscodeTo = obj.optString("transcode", "").takeIf { it.isNotBlank() },
                    )
                }
            }
            val tags = mutableListOf<PublishTagItem>()
            val tagsArray = root.optJSONArray("tags")
            if (tagsArray != null) {
                for (i in 0 until tagsArray.length()) {
                    val obj = tagsArray.optJSONObject(i) ?: continue
                    val name = PublishTagNormalizer.normalize(obj.optString("name", ""))
                    if (name.isEmpty()) continue
                    tags += PublishTagItem(
                        name = name,
                        translatedName = obj.optString("tr", "").takeIf { it.isNotBlank() },
                        workCount = if (obj.has("cnt")) obj.optInt("cnt").takeIf { it >= 0 } else null,
                    )
                }
            }
            PublishDraftData(
                media = media,
                title = root.optString("title", ""),
                caption = root.optString("caption", ""),
                tags = tags.take(PublishLimits.MAX_TAGS),
                workType = PublishWorkType.fromApi(root.optString("work_type", null)),
                ageRating = PublishAgeRating.fromApi(root.optString("age_rating", null)),
                sfwSexualContent = PublishSexualContent.fromApi(root.optString("sfw_sexual", null)),
                aiType = PublishAiType.fromApi(root.optString("ai_type", null)),
                visibility = PublishVisibility.fromApi(root.optString("visibility", null)),
                commentsEnabled = root.optBoolean("comments_enabled", true),
                allowCitationWork = root.optBoolean("allow_citation", true),
                allowOthersEditTags = root.optBoolean("allow_tag_edit", true),
                isUserEvent = root.optBoolean("is_user_event", false),
                guidelinesAcknowledged = root.optBoolean("guidelines_ack", false),
            )
        }.getOrNull()
    }
}

object PublishFormatters {
    fun formatFileSize(bytes: Long): String {
        if (bytes <= 0L) return "0 KB"
        val kb = bytes / 1024.0
        return when {
            kb < 1024.0 -> String.format(Locale.US, "%.0f KB", kb.coerceAtLeast(1.0))
            else -> String.format(Locale.US, "%.1f MB", kb / 1024.0)
        }
    }

    fun formatWorkCount(count: Int): String = when {
        count >= 1_000_000 -> String.format(Locale.US, "%.1fM", count / 1_000_000.0)
        count >= 10_000 -> String.format(Locale.US, "%.1fK", count / 1_000.0)
        count >= 1_000 -> String.format(Locale.US, "%.1fK", count / 1_000.0)
        else -> count.toString()
    }
}
