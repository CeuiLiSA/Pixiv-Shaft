package ceui.pixiv.api.model

import com.google.gson.JsonElement
import com.google.gson.annotations.SerializedName

/**
 * GET /v1/illust/tags/recommended 与 GET /v1/illust/tags/suggest 响应。
 *
 * `tags` 字段兼容对象列表（`{"name":"...","translated_name":"...","work_count":123}`）
 * 与纯字符串列表，避免不同账号/接口版本返回差异导致反序列化失败。
 */
data class UploadTagsResponse(
    @SerializedName("tags")
    val tags: List<JsonElement> = emptyList(),
)

/**
 * POST /v2/upload/illust 响应：服务端接收原图后返回异步转码键，
 * 客户端随后轮询 POST /v1/upload/status 直到完成。
 */
data class UploadIllustResponse(
    @SerializedName("convert_key")
    val convert_key: String? = null,
)

/**
 * POST /v1/upload/status 响应。
 * `status` 常见取值：`RUNNING`、`COMPLETE`、`FAILURE`（不区分大小写兼容处理）。
 */
data class UploadStatusResponse(
    @SerializedName("illust_id")
    val illust_id: Long = 0L,
    @SerializedName("status")
    val status: String? = null,
    @SerializedName("error_message")
    val error_message: String? = null,
)
