package ceui.pixiv.db.folder

import androidx.annotation.Keep
import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.PATCH
import retrofit2.http.POST
import retrofit2.http.PUT
import retrofit2.http.Path
import retrofit2.http.Query

@Keep
data class FolderItemDto(
    val itemKey: String = "",
    val itemType: String = "",
    val targetId: String = "",
    val title: String = "",
    val subtitle: String = "",
    val avatarUrl: String = "",
    val previewImageUrl: String = "",
    val metaJson: String = "{}",
    val addedAt: Long = 0L,
)

@Keep
data class FolderDto(
    val id: Long = 0L,
    val uid: Long = 0L,
    val name: String = "",
    val description: String = "",
    val colorHex: String = "",
    val material: Int = 0,
    val sortOrder: Int = 0,
    val itemCount: Int = 0,
    val artistCount: Int = 0,
    val artlistCount: Int = 0,
    val bookmarkTagCount: Int = 0,
    val previewCards: List<FolderItemDto> = emptyList(),
    val items: List<FolderItemDto>? = null,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
)

@Keep
data class FolderListResponse(
    val folders: List<FolderDto> = emptyList(),
    val totalItems: Int = 0,
    val totalArtists: Int = 0,
    val totalArtlists: Int = 0,
    val totalBookmarkTags: Int = 0,
)

@Keep
data class FolderDetailResponse(
    val folder: FolderDto,
    val items: List<FolderItemDto> = emptyList(),
)

@Keep
data class FolderCreateRequest(
    val name: String,
    val description: String = "",
    val colorHex: String = "",
    val material: Int = 0,
    val requestId: String,
)

@Keep
data class FolderUpdateRequest(
    val name: String? = null,
    val description: String? = null,
    val colorHex: String? = null,
    val material: Int? = null,
    val sortOrder: Int? = null,
)

@Keep
data class FolderReorderRequest(
    val folderIds: List<Long>,
)

@Keep
data class FolderReorderResponse(
    val ok: Boolean = true,
    val folders: List<FolderDto> = emptyList(),
    val totalItems: Int = 0,
)

@Keep
data class FolderItemPayload(
    val itemKey: String? = null,
    val itemType: String,
    val targetId: String,
    val title: String = "",
    val subtitle: String = "",
    val avatarUrl: String = "",
    val previewImageUrl: String = "",
    val metaJson: String = "{}",
)

@Keep
data class FolderUpdateItemsRequest(
    val add: List<FolderItemPayload> = emptyList(),
    val removeKeys: List<String> = emptyList(),
)

@Keep
data class FolderRemoveItemResponse(
    val ok: Boolean = true,
    val itemCount: Int = 0,
    val artistCount: Int = 0,
    val artlistCount: Int = 0,
    val bookmarkTagCount: Int = 0,
)

@Keep
data class FolderItemMembershipsRequest(
    val item: FolderItemPayload? = null,
    val itemKey: String? = null,
    val folderIds: List<Long>,
)

@Keep
data class FolderItemMembershipsResponse(
    val itemKey: String = "",
    val itemType: String = "",
    val targetId: String = "",
    val folderIds: List<Long> = emptyList(),
)

@Keep
data class FolderOkResponse(
    val ok: Boolean = true,
)

/**
 * 统一自定义文件夹云端接口（`pixshaft-api` `/v1/folders*`，#1463）。
 * 所有写接口携带 `uid` 查询参数与 Auth V2 Bearer 绑定，防止切换账号期间串写。
 */
interface UserFolderApi {
    @GET("v1/folders")
    suspend fun list(
        @Query("uid") uid: Long,
        @Query("includeItems") includeItems: Int = 1,
    ): Response<FolderListResponse>

    @POST("v1/folders")
    suspend fun create(
        @Query("uid") uid: Long,
        @Body body: FolderCreateRequest,
    ): Response<FolderDto>

    @GET("v1/folders/{id}")
    suspend fun get(
        @Path("id") folderId: Long,
        @Query("uid") uid: Long,
    ): Response<FolderDetailResponse>

    @PATCH("v1/folders/{id}")
    suspend fun update(
        @Path("id") folderId: Long,
        @Query("uid") uid: Long,
        @Body body: FolderUpdateRequest,
    ): Response<FolderDto>

    @DELETE("v1/folders/{id}")
    suspend fun delete(
        @Path("id") folderId: Long,
        @Query("uid") uid: Long,
    ): Response<FolderOkResponse>

    @PUT("v1/folders/reorder")
    suspend fun reorder(
        @Query("uid") uid: Long,
        @Body body: FolderReorderRequest,
    ): Response<FolderReorderResponse>

    @PUT("v1/folders/{id}/items")
    suspend fun updateItems(
        @Path("id") folderId: Long,
        @Query("uid") uid: Long,
        @Body body: FolderUpdateItemsRequest,
    ): Response<FolderDetailResponse>

    @DELETE("v1/folders/{id}/items")
    suspend fun removeItem(
        @Path("id") folderId: Long,
        @Query("uid") uid: Long,
        @Query("itemKey") itemKey: String,
    ): Response<FolderRemoveItemResponse>

    @PUT("v1/folders/item-memberships")
    suspend fun setItemMemberships(
        @Query("uid") uid: Long,
        @Body body: FolderItemMembershipsRequest,
    ): Response<FolderItemMembershipsResponse>
}
