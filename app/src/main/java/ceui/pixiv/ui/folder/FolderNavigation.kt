package ceui.pixiv.ui.folder

import android.content.Context
import android.content.Intent
import ceui.lisa.activities.TemplateActivity
import ceui.lisa.activities.UActivity
import ceui.lisa.utils.Params
import ceui.pixiv.db.folder.FolderItemKey
import ceui.pixiv.db.folder.FolderItemPreview
import ceui.pixiv.db.folder.FolderItemType
import ceui.pixiv.db.folder.UserFolderItemEntity
import ceui.pixiv.db.mirror.MirrorContentType
import ceui.pixiv.session.SessionManager
import ceui.pixiv.ui.artlist.ArtlistNavigation
import ceui.pixiv.ui.library.BookmarkLibraryUi
import ceui.pixiv.ui.navigation.TemplateRoute

/** 统一自定义文件夹系统导航入口（#1463）。 */
object FolderNavigation {
    const val EXTRA_FOLDER_ID = "folder_id"

    @JvmStatic
    fun openFolders(context: Context) {
        context.startActivity(
            Intent(context, TemplateActivity::class.java).apply {
                putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.FOLDERS.key)
            },
        )
    }

    @JvmStatic
    fun openFolderDetail(context: Context, folderId: Long) {
        if (folderId <= 0L) return
        context.startActivity(
            Intent(context, TemplateActivity::class.java).apply {
                putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.FOLDER_DETAIL.key)
                putExtra(EXTRA_FOLDER_ID, folderId)
            },
        )
    }

    @JvmStatic
    fun openUnfiledFollowingArtists(context: Context) {
        context.startActivity(
            Intent(context, TemplateActivity::class.java).apply {
                putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.BOOKMARK_LIBRARY.key)
                putExtra(BookmarkLibraryUi.ARG_CONTENT_TYPE, MirrorContentType.USER.code)
                putExtra(BookmarkLibraryUi.ARG_INITIAL_UNFILED, true)
            },
        )
    }

    @JvmStatic
    fun openFollowingInFolder(context: Context, folderId: Long) {
        if (folderId <= 0L) return
        context.startActivity(
            Intent(context, TemplateActivity::class.java).apply {
                putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.BOOKMARK_LIBRARY.key)
                putExtra(BookmarkLibraryUi.ARG_CONTENT_TYPE, MirrorContentType.USER.code)
                putExtra(BookmarkLibraryUi.ARG_INITIAL_FOLDER_ID, folderId)
            },
        )
    }

    fun openPreview(context: Context, preview: FolderItemPreview) {
        openItem(context, preview.itemType, preview.targetId, preview.metaJson)
    }

    fun openItem(context: Context, item: UserFolderItemEntity) {
        openItem(context, item.type, item.targetId, item.metaJson)
    }

    fun openItem(
        context: Context,
        itemType: FolderItemType,
        targetId: String,
        metaJson: String = "{}",
    ) {
        when (itemType) {
            FolderItemType.ARTIST -> {
                val artistId = targetId.toLongOrNull() ?: return
                context.startActivity(
                    Intent(context, UActivity::class.java).apply {
                        putExtra(Params.USER_ID, artistId)
                    },
                )
            }

            FolderItemType.ARTLIST -> {
                val artlistId = targetId.toLongOrNull() ?: return
                ArtlistNavigation.open(context, artlistId)
            }

            FolderItemType.BOOKMARK_TAG -> {
                val tagName = targetId.trim()
                if (tagName.isEmpty()) return
                val meta = FolderItemKey.parseBookmarkTagMeta(metaJson)
                val starType = if (meta.isPrivate) Params.TYPE_PRIVATE else Params.TYPE_PUBLIC
                if (meta.isPixivSource) {
                    val uid = SessionManager.loggedInUid
                    if (uid <= 0L) return
                    val route = if (meta.isNovel) {
                        TemplateRoute.NOVEL_BOOKMARKS
                    } else {
                        TemplateRoute.ILLUST_BOOKMARKS
                    }
                    context.startActivity(
                        Intent(context, TemplateActivity::class.java).apply {
                            putExtra(TemplateActivity.EXTRA_FRAGMENT, route.key)
                            putExtra(Params.USER_ID, uid)
                            putExtra(Params.STAR_TYPE, starType)
                            putExtra(Params.KEY_WORD, tagName)
                        },
                    )
                } else {
                    val contentType = if (meta.isNovel) MirrorContentType.NOVEL else MirrorContentType.ILLUST
                    context.startActivity(
                        Intent(context, TemplateActivity::class.java).apply {
                            putExtra(TemplateActivity.EXTRA_FRAGMENT, TemplateRoute.BOOKMARK_LIBRARY.key)
                            putExtra(BookmarkLibraryUi.ARG_CONTENT_TYPE, contentType.code)
                            putExtra(Params.STAR_TYPE, starType)
                            putExtra(BookmarkLibraryUi.ARG_INITIAL_TAG, tagName)
                        },
                    )
                }
            }
        }
    }
}
