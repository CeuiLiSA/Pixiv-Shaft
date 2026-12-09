package ceui.pixiv.community

import androidx.annotation.Keep
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.PUT
import retrofit2.http.Path
import retrofit2.http.Query

@Keep
data class UserCommunitySummary(
    val uid: Long = 0L,
    val artlistCount: Int = 0,
    val artlistSaveTotal: Int = 0,
    val plazaPostCount: Int = 0,
    val followerCount: Int = 0,
    val followingCount: Int = 0,
    val following: Boolean = false,
    val followedBy: Boolean = false,
    val degraded: Boolean = false,
)

@Keep
data class CommunityUnreadByCategory(
    val reply: Int = 0,
    val like: Int = 0,
    val artlist: Int = 0,
    val follow: Int = 0,
)

@Keep
data class CommunityUnreadSummary(
    val unreadCount: Int = 0,
    val byCategory: CommunityUnreadByCategory = CommunityUnreadByCategory(),
    val latestAt: Long? = null,
    val partial: Boolean = false,
) {
    fun countFor(category: String): Int = when (category) {
        CATEGORY_ALL -> unreadCount
        CATEGORY_REPLY -> byCategory.reply
        CATEGORY_LIKE -> byCategory.like
        CATEGORY_ARTLIST -> byCategory.artlist
        CATEGORY_FOLLOW -> byCategory.follow
        else -> 0
    }

    companion object {
        const val CATEGORY_ALL = "all"
        const val CATEGORY_REPLY = "reply"
        const val CATEGORY_LIKE = "like"
        const val CATEGORY_ARTLIST = "artlist"
        const val CATEGORY_FOLLOW = "follow"

        val EMPTY = CommunityUnreadSummary()
    }
}

@Keep
data class CommunityNotificationActor(
    val uid: Long = 0L,
    val name: String = "",
    val avatarUrl: String? = null,
)

@Keep
data class CommunityNotificationItem(
    val id: String = "",
    val source: String = "",
    val type: String = "",
    val category: String = "",
    val actorUid: Long = 0L,
    val actorName: String = "",
    val actorAvatarUrl: String? = null,
    val actorFollowing: Boolean = false,
    val actorCount: Int = 1,
    val extraActors: List<CommunityNotificationActor> = emptyList(),
    val groupedIds: List<String> = emptyList(),
    val postId: Long? = null,
    val replyId: Long? = null,
    val artlistId: Long? = null,
    val reactionKey: String? = null,
    val snippet: String = "",
    val targetTitle: String = "",
    val targetThumbUrl: String? = null,
    val targetXRestrict: Int = 0,
    val createdAt: Long = 0L,
    val read: Boolean = false,
) {
    val effectiveGroupedIds: List<String>
        get() = groupedIds.ifEmpty { if (id.isNotBlank()) listOf(id) else emptyList() }
}

@Keep
data class CommunityNotificationPage(
    val items: List<CommunityNotificationItem> = emptyList(),
    val nextCursor: String? = null,
    val unreadCount: Int = 0,
    val byCategory: CommunityUnreadByCategory = CommunityUnreadByCategory(),
    val latestAt: Long? = null,
    val partial: Boolean = false,
) {
    fun toUnreadSummary(): CommunityUnreadSummary = CommunityUnreadSummary(
        unreadCount = unreadCount,
        byCategory = byCategory,
        latestAt = latestAt,
        partial = partial,
    )
}

@Keep
data class CommunityMarkReadRequest(
    val category: String? = null,
    val ids: List<String>? = null,
)

@Keep
data class CommunityActorMeta(
    val displayName: String? = null,
    val avatarUrl: String? = null,
)

@Keep
data class CommunityFollowResult(
    val uid: Long = 0L,
    val postCount: Int = 0,
    val followerCount: Int = 0,
    val followingCount: Int = 0,
    val following: Boolean = false,
    val followedBy: Boolean = false,
)

@Keep
data class CommunityFollowEntry(
    val uid: Long = 0L,
    val displayName: String = "",
    val avatarUrl: String? = null,
    val followedAt: Long = 0L,
    val following: Boolean = false,
    val followedBy: Boolean = false,
)

object CommunityFollowKind {
    const val FOLLOWING = "following"
    const val FOLLOWERS = "followers"

    fun normalize(raw: String?): String =
        if (raw == FOLLOWERS) FOLLOWERS else FOLLOWING
}

@Keep
data class CommunityFollowPage(
    val items: List<CommunityFollowEntry> = emptyList(),
    val nextBefore: Long? = null,
)

/** Primary (`https://pixshaft.com`) community inbox and aggregated user profile summary API. */
interface CommunityApi {
    @GET("v1/users/{uid}/community")
    suspend fun userCommunity(@Path("uid") uid: Long): Response<UserCommunitySummary>

    @GET("v1/community/notifications")
    suspend fun notifications(
        @Query("category") category: String = CommunityUnreadSummary.CATEGORY_ALL,
        @Query("cursor") cursor: String? = null,
        @Query("limit") limit: Int = 20,
    ): Response<CommunityNotificationPage>

    @GET("v1/community/notifications/unread")
    suspend fun unreadNotifications(): Response<CommunityUnreadSummary>

    @POST("v1/community/notifications/read")
    suspend fun markNotificationsRead(
        @Body body: CommunityMarkReadRequest,
    ): Response<CommunityUnreadSummary>
}

/** Tokyo (`https://api.pixshaft.com`) community social graph API (follows / followers). */
interface CommunityPlazaApi {
    @PUT("v1/plaza/follows/{uid}")
    suspend fun follow(
        @Path("uid") uid: Long,
        @Body body: CommunityActorMeta = CommunityActorMeta(),
    ): Response<CommunityFollowResult>

    @DELETE("v1/plaza/follows/{uid}")
    suspend fun unfollow(@Path("uid") uid: Long): Response<CommunityFollowResult>

    @GET("v1/plaza/follows")
    suspend fun follows(
        @Query("kind") kind: String = "following",
        @Query("before") before: Long? = null,
        @Query("limit") limit: Int = 30,
    ): Response<CommunityFollowPage>
}
