package ceui.pixiv.ui.artlist

import androidx.annotation.Keep
import ceui.lisa.model.ListIllust
import ceui.pixiv.api.model.Illust
import ceui.pixiv.plaza.PlazaPost
import ceui.pixiv.shaftapi.MediaResource
import retrofit2.Response
import retrofit2.http.*

@Keep
data class ArtlistCoverImage(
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

@Keep
data class ArtlistInsightsArtist(
    val uid: Long = 0L,
    val name: String = "",
    val avatarUrl: String? = null,
    val workCount: Int = 0,
    val totalBookmarks: Long = 0L,
    val previewUrls: List<String> = emptyList(),
)

@Keep
data class ArtlistInsightsTag(
    val name: String = "",
    val translatedName: String? = null,
    val count: Int = 0,
)

@Keep
data class ArtlistServerInsights(
    val totalWorks: Int = 0,
    val illustCount: Int = 0,
    val mangaCount: Int = 0,
    val ugoiraCount: Int = 0,
    val distinctArtistCount: Int = 0,
    val totalPages: Int = 0,
    val totalBookmarks: Long = 0L,
    val artists: List<ArtlistInsightsArtist> = emptyList(),
    val topTags: List<ArtlistInsightsTag> = emptyList(),
)

@Keep
data class Artlist(
    val id: Long,
    val uid: Long,
    val name: String,
    val description: String,
    val ownerName: String,
    val workCount: Int,
    val saveCount: Int,
    val saved: Boolean,
    val cover: Illust?,
    val containsWork: Boolean = false,
    val overlapCount: Int = 0,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    val commentCount: Int = 0,
    val coverMediaId: String? = null,
    val coverImage: ArtlistCoverImage? = null,
    val ownerAvatarUrl: String? = null,
    val insights: ArtlistServerInsights? = null,
    val previewWorks: List<Illust>? = null,
    val topTags: List<ArtlistInsightsTag>? = null,
    val distinctArtistCount: Int = 0,
    val highlightReason: String? = null,
    val isNsfw: Boolean = false,
    val explicitNsfw: Boolean = false,
    val nsfwWorkCount: Int = 0,
    val groupId: Long? = null,
    val groupName: String? = null,
    val groupNsfw: Boolean = false,
)

@Keep
data class ArtlistDiscoverStats(
    val totalArtlists: Int = 0,
    val totalWorks: Int = 0,
    val totalCurators: Int = 0,
    val viewerCreatedCount: Int = 0,
    val viewerSavedCount: Int = 0,
)

@Keep
data class ArtlistDiscoverResponse(
    val stats: ArtlistDiscoverStats = ArtlistDiscoverStats(),
    val featured: List<Artlist> = emptyList(),
    val recommended: List<Artlist> = emptyList(),
    val fresh: List<Artlist> = emptyList(),
)

@Keep
data class ArtlistPage(
    val items: List<Artlist>,
    val nextBefore: Long?,
    val nextOffset: Int? = null,
    val totalCount: Int? = null,
)
@Keep data class ArtlistByWorkPage(val totalCount: Int, val items: List<Artlist>)
@Keep data class ArtlistRelatedPage(val items: List<Artlist>)
@Keep data class WorkCommunityResponse(val artlists: ArtlistByWorkPage, val plazaPosts: List<PlazaPost> = emptyList())

@Keep
data class ArtlistGroup(
    val id: Long,
    val name: String,
    val isNsfw: Boolean = false,
    val sortOrder: Int = 0,
    val artlistCount: Int = 0,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
)

@Keep
data class ArtlistGroupsResponse(
    val groups: List<ArtlistGroup> = emptyList(),
    val ungroupedCount: Int = 0,
    val totalCount: Int = 0,
    val sfwCount: Int = 0,
    val nsfwCount: Int = 0,
)

@Keep
data class ArtlistGroupCreate(
    val name: String,
    val isNsfw: Boolean = false,
)

@Keep
data class ArtlistGroupEdit(
    val name: String? = null,
    val isNsfw: Boolean? = null,
    val sortOrder: Int? = null,
)

@Keep
data class ArtlistGroupAssign(
    val groupId: Long = 0L,
)

@Keep
data class ArtlistWorkIdsResponse(
    val workIds: List<Long> = emptyList(),
    val workCount: Int = 0,
)

@Keep
data class ArtlistBatchAddRequest(
    val illusts: List<Illust>,
)

@Keep
data class ArtlistBatchAddResponse(
    val artlist: Artlist,
    val addedCount: Int = 0,
    val skippedCount: Int = 0,
    val unavailableCount: Int = 0,
    val limitReached: Boolean = false,
    val addedIds: List<Long> = emptyList(),
    val skippedIds: List<Long> = emptyList(),
    val unavailableIds: List<Long> = emptyList(),
)

@Keep
data class ArtlistCreate(
    val name: String,
    val description: String,
    val ownerName: String,
    val requestId: String,
    val coverMediaId: String? = null,
    val isNsfw: Boolean? = null,
    val groupId: Long? = null,
)

@Keep
data class ArtlistEdit(
    val name: String? = null,
    val description: String? = null,
    val coverId: Long? = null,
    val coverMediaId: String? = null,
    val clearCoverImage: Boolean? = null,
    val isNsfw: Boolean? = null,
    val groupId: Long? = null,
    val clearGroup: Boolean? = null,
)
@Keep data class ArtlistAdd(val illust: Illust)
@Keep data class ArtlistSaveActor(val actorName: String? = null, val actorAvatarUrl: String? = null)

/** Artwork pages deliberately use the same ListIllust/next_url contract as existing feeds. */
interface ArtlistApi {
    @GET("v1/artlists")
    suspend fun lists(
        @Query("scope") scope: String,
        @Query("before") before: Long?,
        @Query("r18") r18: Int,
        @Query("contains") contains: Long?,
        @Query("author") author: Long? = null,
        @Query("q") q: String? = null,
        @Query("groupId") groupId: Long? = null,
        @Query("rating") rating: String? = null,
        @Query("sort") sort: String? = null,
        @Query("offset") offset: Int? = null,
    ): Response<ArtlistPage>

    @GET("v1/artlists/groups")
    suspend fun groups(@Query("scope") scope: String = "all"): Response<ArtlistGroupsResponse>

    @POST("v1/artlists/groups")
    suspend fun createGroup(@Query("uid") uid: Long, @Body body: ArtlistGroupCreate): Response<ArtlistGroup>

    @PATCH("v1/artlists/groups/{groupId}")
    suspend fun updateGroup(
        @Path("groupId") groupId: Long,
        @Query("uid") uid: Long,
        @Body body: ArtlistGroupEdit,
    ): Response<ArtlistGroup>

    @DELETE("v1/artlists/groups/{groupId}")
    suspend fun deleteGroup(@Path("groupId") groupId: Long, @Query("uid") uid: Long): Response<Unit>

    @PUT("v1/artlists/{id}/group")
    suspend fun assignGroup(
        @Path("id") id: Long,
        @Query("uid") uid: Long,
        @Query("r18") r18: Int,
        @Body body: ArtlistGroupAssign,
    ): Response<Artlist>

    @GET("v1/artlists/discover")
    suspend fun discover(
        @Query("r18") r18: Int,
        @Query("limit") limit: Int = 8,
    ): Response<ArtlistDiscoverResponse>

    @GET("v1/artlists/by-work/{workId}")
    suspend fun byWork(@Path("workId") workId: Long, @Query("limit") limit: Int = 6,
        @Query("r18") r18: Int): Response<ArtlistByWorkPage>

    @GET("v1/works/{workId}/community")
    suspend fun workCommunity(
        @Path("workId") workId: Long,
        @Query("objectType") objectType: String = "illust",
        @Query("artlistLimit") artlistLimit: Int = 6,
        @Query("plazaLimit") plazaLimit: Int = 3,
        @Query("r18") r18: Int,
    ): Response<WorkCommunityResponse>

    @GET("v1/artlists/{id}/related")
    suspend fun related(@Path("id") id: Long, @Query("limit") limit: Int = 6,
        @Query("r18") r18: Int): Response<ArtlistRelatedPage>

    @GET("v1/artlists/{id}")
    suspend fun detail(@Path("id") id: Long, @Query("r18") r18: Int): Response<Artlist>

    @GET("v1/artlists/{id}/work-ids")
    suspend fun workIds(@Path("id") id: Long, @Query("r18") r18: Int): Response<ArtlistWorkIdsResponse>

    @GET("v1/artlists/{id}/works")
    suspend fun works(
        @Path("id") id: Long,
        @Query("r18") r18: Int,
        @Query("artist") artist: Long? = null,
        @Query("type") type: String? = null,
        @Query("tag") tag: String? = null,
    ): Response<ListIllust>

    @GET
    suspend fun nextWorks(@Url url: String): Response<ListIllust>

    @POST("v1/artlists")
    suspend fun create(@Query("uid") uid: Long, @Body body: ArtlistCreate): Response<Artlist>

    @PATCH("v1/artlists/{id}")
    suspend fun edit(@Path("id") id: Long, @Query("uid") uid: Long, @Query("r18") r18: Int,
        @Body body: ArtlistEdit): Response<Artlist>

    @DELETE("v1/artlists/{id}")
    suspend fun delete(@Path("id") id: Long, @Query("uid") uid: Long): Response<Unit>

    @POST("v1/artlists/{id}/works")
    suspend fun add(@Path("id") id: Long, @Query("uid") uid: Long, @Query("r18") r18: Int,
        @Body body: ArtlistAdd): Response<Artlist>

    @POST("v1/artlists/{id}/works/batch")
    suspend fun addBatch(
        @Path("id") id: Long,
        @Query("uid") uid: Long,
        @Query("r18") r18: Int,
        @Body body: ArtlistBatchAddRequest,
    ): Response<ArtlistBatchAddResponse>

    @DELETE("v1/artlists/{id}/works/{workId}")
    suspend fun remove(@Path("id") id: Long, @Path("workId") workId: Long,
        @Query("uid") uid: Long, @Query("r18") r18: Int): Response<Artlist>

    @PUT("v1/artlists/{id}/save")
    suspend fun save(@Path("id") id: Long, @Query("uid") uid: Long, @Query("r18") r18: Int,
        @Body body: ArtlistSaveActor = ArtlistSaveActor()): Response<Artlist>

    @DELETE("v1/artlists/{id}/save")
    suspend fun unsave(@Path("id") id: Long, @Query("uid") uid: Long, @Query("r18") r18: Int): Response<Artlist>
}
