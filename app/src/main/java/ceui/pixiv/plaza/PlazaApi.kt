package ceui.pixiv.plaza

import androidx.annotation.Keep
import ceui.pixiv.api.model.Illust
import ceui.pixiv.shaftapi.MediaResource
import retrofit2.http.*

data class PlazaImage(
    val mediaId: String,
    val width: Int,
    val height: Int,
    val contentType: String,
    val url: String,
    val expiresAt: Long,
    val resourceList: List<MediaResource>? = null,
) {
    val previewResource: MediaResource?
        get() = resourceList?.firstOrNull { it.type == "medium" && it.url.isNotBlank() }
    val previewUrl: String
        get() = previewResource?.url ?: url
}

/**
 * What a post carries about its linked Pixiv object beyond the id, so readers never fetch it.
 * Only the JSON travels: the pages inside are pximg URLs each reader loads on its own connection.
 * Absent on posts that link nothing, or a novel / user, or were made before this existed.
 */
data class PlazaObjectExtensions(val illust: Illust? = null)

data class PlazaReaction(val emoji: String, val count: Int, val selected: Boolean, val stickerId: Long? = null)

data class PlazaCommentPreview(
    val id: Long,
    val uid: Long,
    val displayName: String,
    val text: String,
    val avatarUrl: String? = null,
    val createdAt: Long = 0,
)

data class PlazaPost(
    val id: Long,
    val uid: Long,
    val displayName: String,
    val text: String,
    val createdAt: Long,
    val objectId: Long?,
    val objectType: String?,
    val replyTo: Long?,
    val likeCount: Int,
    val replyCount: Int,
    val liked: Boolean,
    val images: List<PlazaImage>,
    val title: String = "",
    val reactions: List<PlazaReaction> = emptyList(),
    val commentsPreview: List<PlazaCommentPreview> = emptyList(),
    val avatarUrl: String? = null,
    val objectExtensions: PlazaObjectExtensions? = null,
    // Nullable so legacy Room snapshots lacking "topic" remain readable through Gson.
    val topic: String? = null,
    val authorFollowing: Boolean = false,
) {
    val normalizedTopic: String
        get() = topic?.trim().orEmpty()
}

data class PlazaPage(val items: List<PlazaPost>, val nextBefore: Long?)

data class PlazaTopic(
    val id: String,
    val builtin: Boolean = false,
    val postCount: Int = 0,
)

data class PlazaTopicsPage(val items: List<PlazaTopic>)

data class CreatePost(
    val requestId: String,
    val text: String,
    val displayName: String,
    val mediaIds: List<String>,
    val objectId: Long? = null,
    val objectType: String? = null,
    val replyTo: Long? = null,
    val title: String = "",
    val avatarUrl: String? = null,
    val policyVersion: String = "2026-09-16",
    val objectExtensions: PlazaObjectExtensions? = null,
    val topic: String? = null,
)

data class DeletePost(val ok: Boolean)

@Keep
data class PlazaActorMeta(
    val displayName: String? = null,
    val avatarUrl: String? = null,
)

data class PlazaReportRequest(
    val targetType: String,
    val reason: String,
    val details: String,
    val mediaIds: List<String> = emptyList(),
)
data class PlazaReportReceipt(val id: Long, val status: String, val duplicate: Boolean)
data class PlazaBlockedUser(val uid: Long, val displayName: String)
data class PlazaBlocks(val items: List<PlazaBlockedUser>)

interface PlazaApi {
    @POST("v1/plaza/posts/{id}/reports")
    suspend fun report(@Path("id") id: Long, @Body body: PlazaReportRequest): PlazaReportReceipt

    @GET("v1/plaza/blocks") suspend fun blocks(): PlazaBlocks
    @PUT("v1/plaza/blocks/{uid}") suspend fun block(@Path("uid") uid: Long): DeletePost
    @DELETE("v1/plaza/blocks/{uid}") suspend fun unblock(@Path("uid") uid: Long): DeletePost

    @GET("v1/plaza/topics")
    suspend fun topics(): PlazaTopicsPage

    @GET("v1/plaza/posts")
    suspend fun feed(
        @Query("before") before: Long? = null,
        @Query("limit") limit: Int = 20,
        @Query("author") author: Long? = null,
        @Query("replyTo") replyTo: Long? = null,
        @Query("topic") topic: String? = null,
        @Query("objectId") objectId: Long? = null,
        @Query("objectType") objectType: String? = null,
        @Query("scope") scope: String? = null,
    ): PlazaPage

    @GET("v1/plaza/posts/{id}") suspend fun post(@Path("id") id: Long): PlazaPost

    @POST("v1/plaza/posts") suspend fun create(@Body request: CreatePost): PlazaPost

    @PUT("v1/plaza/posts/{id}/like")
    suspend fun like(@Path("id") id: Long, @Body meta: PlazaActorMeta = PlazaActorMeta()): PlazaPost

    @DELETE("v1/plaza/posts/{id}/like") suspend fun unlike(@Path("id") id: Long): PlazaPost

    @PUT("v1/plaza/posts/{id}/reactions/{emoji}")
    suspend fun react(
        @Path("id") id: Long,
        @Path("emoji") emoji: String,
        @Body meta: PlazaActorMeta = PlazaActorMeta(),
    ): PlazaPost

    @DELETE("v1/plaza/posts/{id}/reactions/{emoji}")
    suspend fun unreact(@Path("id") id: Long, @Path("emoji") emoji: String): PlazaPost

    @PUT("v1/plaza/posts/{id}/reactions/stickers/{stickerId}")
    suspend fun reactSticker(
        @Path("id") id: Long,
        @Path("stickerId") stickerId: Long,
        @Body meta: PlazaActorMeta = PlazaActorMeta(),
    ): PlazaPost

    @DELETE("v1/plaza/posts/{id}/reactions/stickers/{stickerId}")
    suspend fun unreactSticker(@Path("id") id: Long, @Path("stickerId") stickerId: Long): PlazaPost

    @DELETE("v1/plaza/posts/{id}") suspend fun delete(@Path("id") id: Long): DeletePost
}
