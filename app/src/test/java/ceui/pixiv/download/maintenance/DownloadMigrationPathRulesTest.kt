package ceui.pixiv.download.maintenance

import android.app.Application
import android.net.Uri
import ceui.pixiv.download.config.StorageChoice
import ceui.pixiv.download.maintenance.DownloadMigrationPathRules.ActionKind
import ceui.pixiv.download.maintenance.DownloadMigrationPathRules.CurrentLocation
import ceui.pixiv.download.maintenance.DownloadMigrationPathRules.Decision
import ceui.pixiv.download.maintenance.DownloadMigrationPathRules.MediaStoreTable
import ceui.pixiv.download.maintenance.DownloadMigrationPathRules.StorageKind
import ceui.pixiv.download.model.RelativePath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DownloadMigrationPathRulesTest {

    private val extRoot = "/storage/emulated/0"
    private val docsDir = "/storage/emulated/0/Documents"
    private val imagesStorage = StorageChoice.MediaStore(StorageChoice.MediaStore.Collection.Images)
    private val downloadsStorage = StorageChoice.MediaStore(StorageChoice.MediaStore.Collection.Downloads)

    @Test
    fun `MediaStore Q+ decides matching, in-place rename, in-place move and cross-collection migrate`() {
        val src = CurrentLocation(
            uriString = "content://media/external/images/media/42",
            storageKind = StorageKind.MEDIA_IMAGES,
            displayName = "art_100.jpg",
            mediaStoreRelativePath = "Pictures/ShaftImages/",
            mediaStoreTable = MediaStoreTable.IMAGES,
            directory = listOf("ShaftImages"),
            canonicalPhysicalPath = "$extRoot/Pictures/ShaftImages/art_100.jpg",
        )

        // 完全匹配（含目录大小写不敏感）
        val matchingPath = RelativePath(listOf("shaftimages", "art_100.jpg"))
        assertEquals(
            Decision.AlreadyMatching,
            DownloadMigrationPathRules.decideAction(
                current = src,
                targetStorage = imagesStorage,
                targetRelPath = matchingPath,
                mime = "image/jpeg",
                oldDbFileName = "art_100.jpg",
                newDbFileName = "art_100.jpg",
                targetPhysicalPath = "$extRoot/Pictures/shaftimages/art_100.jpg",
                sdkInt = 34,
            ),
        )

        // 磁盘已匹配但 DB 主键落后 -> 仅同步 DB
        assertEquals(
            Decision.Execute(ActionKind.SYNC_DB_ONLY),
            DownloadMigrationPathRules.decideAction(
                current = src,
                targetStorage = imagesStorage,
                targetRelPath = RelativePath(listOf("ShaftImages", "art_100.jpg")),
                mime = "image/jpeg",
                oldDbFileName = "legacy_old_key.jpg",
                newDbFileName = "art_100.jpg",
                targetPhysicalPath = "$extRoot/Pictures/ShaftImages/art_100.jpg",
                sdkInt = 34,
            ),
        )

        // 同目录仅改文件名 -> RENAME_IN_PLACE
        assertEquals(
            Decision.Execute(ActionKind.RENAME_IN_PLACE),
            DownloadMigrationPathRules.decideAction(
                current = src,
                targetStorage = imagesStorage,
                targetRelPath = RelativePath(listOf("ShaftImages", "new_100.jpg")),
                mime = "image/jpeg",
                oldDbFileName = "art_100.jpg",
                newDbFileName = "new_100.jpg",
                targetPhysicalPath = "$extRoot/Pictures/ShaftImages/new_100.jpg",
                sdkInt = 34,
            ),
        )

        // 同 Pictures 集合改为按作者分组子目录 -> MOVE_IN_PLACE
        assertEquals(
            Decision.Execute(ActionKind.MOVE_IN_PLACE),
            DownloadMigrationPathRules.decideAction(
                current = src,
                targetStorage = imagesStorage,
                targetRelPath = RelativePath(listOf("Shaft", "Author (7)", "art_100.jpg")),
                mime = "image/jpeg",
                oldDbFileName = "art_100.jpg",
                newDbFileName = "art_100.jpg",
                targetPhysicalPath = "$extRoot/Pictures/Shaft/Author (7)/art_100.jpg",
                sdkInt = 34,
            ),
        )

        // Pictures -> Downloads 跨集合 -> MIGRATE_CROSS_STORAGE
        assertEquals(
            Decision.Execute(ActionKind.MIGRATE_CROSS_STORAGE),
            DownloadMigrationPathRules.decideAction(
                current = src,
                targetStorage = downloadsStorage,
                targetRelPath = RelativePath(listOf("ShaftImages", "art_100.jpg")),
                mime = "image/jpeg",
                oldDbFileName = "art_100.jpg",
                newDbFileName = "art_100.jpg",
                targetPhysicalPath = "$extRoot/Download/ShaftImages/art_100.jpg",
                sdkInt = 34,
            ),
        )
    }

    @Test
    fun `mp4 ugoira uses VIDEO table in Pictures and cross-migrates from Downloads`() {
        val videoInPictures = CurrentLocation(
            uriString = "content://media/external/video/media/99",
            storageKind = StorageKind.MEDIA_IMAGES,
            displayName = "anim_1.mp4",
            mediaStoreRelativePath = "Pictures/ShaftGIFs/",
            mediaStoreTable = MediaStoreTable.VIDEO,
            directory = listOf("ShaftGIFs"),
            canonicalPhysicalPath = "$extRoot/Pictures/ShaftGIFs/anim_1.mp4",
        )
        assertEquals(
            Decision.Execute(ActionKind.MOVE_IN_PLACE),
            DownloadMigrationPathRules.decideAction(
                current = videoInPictures,
                targetStorage = imagesStorage,
                targetRelPath = RelativePath(listOf("Shaft", "Author (1)", "anim_1.mp4")),
                mime = "video/mp4",
                oldDbFileName = "anim_1.mp4",
                newDbFileName = "anim_1.mp4",
                targetPhysicalPath = "$extRoot/Pictures/Shaft/Author (1)/anim_1.mp4",
                sdkInt = 34,
            ),
        )

        val mp4InDownloads = CurrentLocation(
            uriString = "content://media/external/downloads/88",
            storageKind = StorageKind.MEDIA_DOWNLOADS,
            displayName = "anim_1.mp4",
            mediaStoreRelativePath = "Download/ShaftGIFs/",
            mediaStoreTable = MediaStoreTable.DOWNLOADS,
            directory = listOf("ShaftGIFs"),
            canonicalPhysicalPath = "$extRoot/Download/ShaftGIFs/anim_1.mp4",
        )
        assertEquals(
            Decision.Execute(ActionKind.MIGRATE_CROSS_STORAGE),
            DownloadMigrationPathRules.decideAction(
                current = mp4InDownloads,
                targetStorage = imagesStorage,
                targetRelPath = RelativePath(listOf("ShaftGIFs", "anim_1.mp4")),
                mime = "video/mp4",
                oldDbFileName = "anim_1.mp4",
                newDbFileName = "anim_1.mp4",
                targetPhysicalPath = "$extRoot/Pictures/ShaftGIFs/anim_1.mp4",
                sdkInt = 34,
            ),
        )
    }

    @Test
    fun `overlapping physical path between MediaStore and SAF never triggers cross-storage copy-delete`() {
        val safPicturesTree = Uri.parse(
            "content://com.android.externalstorage.documents/tree/primary%3APictures",
        )
        val safStorage = StorageChoice.Saf(safPicturesTree)
        val mediaSrc = CurrentLocation(
            uriString = "content://media/external/images/media/7",
            storageKind = StorageKind.MEDIA_IMAGES,
            displayName = "art_7.jpg",
            mediaStoreRelativePath = "Pictures/ShaftImages/",
            mediaStoreTable = MediaStoreTable.IMAGES,
            directory = listOf("ShaftImages"),
            canonicalPhysicalPath = "$extRoot/Pictures/ShaftImages/art_7.jpg",
        )
        val targetRelPath = RelativePath(listOf("ShaftImages", "art_7.jpg"))
        val targetPhysical = DownloadMigrationPathRules.resolveTargetPhysicalPath(
            storage = safStorage,
            relPath = targetRelPath,
            externalStorageRoot = extRoot,
            documentsDir = docsDir,
            safTreeAuthority = DownloadMigrationPathRules.EXTERNAL_STORAGE_AUTHORITY,
            safTreeDocId = "primary:Pictures",
        )
        assertEquals("$extRoot/Pictures/ShaftImages/art_7.jpg", targetPhysical)

        // 同一物理路径：只能同步 DB URI，绝不能走 MIGRATE_CROSS_STORAGE 拷完把自身删掉
        assertEquals(
            Decision.Execute(ActionKind.SYNC_DB_ONLY),
            DownloadMigrationPathRules.decideAction(
                current = mediaSrc,
                targetStorage = safStorage,
                targetRelPath = targetRelPath,
                mime = "image/jpeg",
                oldDbFileName = "art_7.jpg",
                newDbFileName = "art_7.jpg",
                targetPhysicalPath = targetPhysical,
                targetTreeDocId = "primary:Pictures",
                sdkInt = 34,
            ),
        )

        // 仅文件名大小写变化：走 RENAME_IN_PLACE，不走拷贝删源
        val caseDiffPath = RelativePath(listOf("ShaftImages", "Art_7.jpg"))
        val caseDiffPhysical = "$extRoot/Pictures/ShaftImages/Art_7.jpg"
        assertEquals(
            Decision.Execute(ActionKind.RENAME_IN_PLACE),
            DownloadMigrationPathRules.decideAction(
                current = mediaSrc,
                targetStorage = safStorage,
                targetRelPath = caseDiffPath,
                mime = "image/jpeg",
                oldDbFileName = "art_7.jpg",
                newDbFileName = "Art_7.jpg",
                targetPhysicalPath = caseDiffPhysical,
                targetTreeDocId = "primary:Pictures",
                sdkInt = 34,
            ),
        )
    }

    @Test
    fun `SAF ExternalStorage distinguishes matching, in-tree rename, in-tree move and cross-tree migrate`() {
        val treeA = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3APixiv")
        val treeB = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AArchive")
        val safSrc = CurrentLocation(
            uriString = "content://com.android.externalstorage.documents/tree/primary%3APixiv/document/primary%3APixiv%2FShaft%2Fa.jpg",
            storageKind = StorageKind.SAF,
            displayName = "a.jpg",
            canonicalPhysicalPath = "$extRoot/Pixiv/Shaft/a.jpg",
            safAuthority = DownloadMigrationPathRules.EXTERNAL_STORAGE_AUTHORITY,
            safTreeUri = treeA,
            safDocId = "primary:Pixiv/Shaft/a.jpg",
        )

        // 同树同路径
        assertEquals(
            Decision.AlreadyMatching,
            DownloadMigrationPathRules.decideAction(
                current = safSrc,
                targetStorage = StorageChoice.Saf(treeA),
                targetRelPath = RelativePath(listOf("Shaft", "a.jpg")),
                mime = "image/jpeg",
                oldDbFileName = "a.jpg",
                newDbFileName = "a.jpg",
                targetPhysicalPath = "$extRoot/Pixiv/Shaft/a.jpg",
                targetTreeDocId = "primary:Pixiv",
                sdkInt = 34,
            ),
        )

        // 同树同目录改名
        assertEquals(
            Decision.Execute(ActionKind.RENAME_IN_PLACE),
            DownloadMigrationPathRules.decideAction(
                current = safSrc,
                targetStorage = StorageChoice.Saf(treeA),
                targetRelPath = RelativePath(listOf("Shaft", "b.jpg")),
                mime = "image/jpeg",
                oldDbFileName = "a.jpg",
                newDbFileName = "b.jpg",
                targetPhysicalPath = "$extRoot/Pixiv/Shaft/b.jpg",
                targetTreeDocId = "primary:Pixiv",
                sdkInt = 34,
            ),
        )

        // 同树换子目录（按作者分组）
        assertEquals(
            Decision.Execute(ActionKind.MOVE_IN_PLACE),
            DownloadMigrationPathRules.decideAction(
                current = safSrc,
                targetStorage = StorageChoice.Saf(treeA),
                targetRelPath = RelativePath(listOf("Shaft", "Author (9)", "a.jpg")),
                mime = "image/jpeg",
                oldDbFileName = "a.jpg",
                newDbFileName = "a.jpg",
                targetPhysicalPath = "$extRoot/Pixiv/Shaft/Author (9)/a.jpg",
                targetTreeDocId = "primary:Pixiv",
                sdkInt = 34,
            ),
        )

        // 换了另一棵 SAF 树
        assertEquals(
            Decision.Execute(ActionKind.MIGRATE_CROSS_STORAGE),
            DownloadMigrationPathRules.decideAction(
                current = safSrc,
                targetStorage = StorageChoice.Saf(treeB),
                targetRelPath = RelativePath(listOf("Shaft", "a.jpg")),
                mime = "image/jpeg",
                oldDbFileName = "a.jpg",
                newDbFileName = "a.jpg",
                targetPhysicalPath = "$extRoot/Archive/Shaft/a.jpg",
                targetTreeDocId = "primary:Archive",
                sdkInt = 34,
            ),
        )
    }

    @Test
    fun `parentExternalStorageDocId and isDocIdUnderTree protect tree root from deletion`() {
        assertEquals(
            "primary:Pixiv/Author",
            DownloadMigrationPathRules.parentExternalStorageDocId("primary:Pixiv/Author/a.jpg"),
        )
        assertEquals(
            "primary:",
            DownloadMigrationPathRules.parentExternalStorageDocId("primary:a.jpg"),
        )
        assertNull(DownloadMigrationPathRules.parentExternalStorageDocId("primary:"))

        assertTrue(
            DownloadMigrationPathRules.isDocIdUnderTree(
                docId = "primary:Pixiv/Author",
                treeDocId = "primary:Pixiv",
                allowEqual = false,
            ),
        )
        assertFalse(
            DownloadMigrationPathRules.isDocIdUnderTree(
                docId = "primary:Pixiv",
                treeDocId = "primary:Pixiv",
                allowEqual = false,
            ),
        )
        assertTrue(
            DownloadMigrationPathRules.isDocIdUnderTree(
                docId = "primary:Pixiv",
                treeDocId = "primary:Pixiv",
                allowEqual = true,
            ),
        )
        assertFalse(
            DownloadMigrationPathRules.isDocIdUnderTree(
                docId = "primary:Pixiv2/Author",
                treeDocId = "primary:Pixiv",
                allowEqual = true,
            ),
        )
    }

    @Test
    fun `templateUsesVariable detects series_order inside conditionals and literals`() {
        assertTrue(
            DownloadMigrationPathRules.templateUsesVariable(
                "Shaft/Novels/[?series:{series}/{series_order} ]{title} {id}.txt",
                "series_order",
            ),
        )
        assertFalse(
            DownloadMigrationPathRules.templateUsesVariable(
                "Shaft/{author} ({author_id})/{title} {id}.txt",
                "series_order",
            ),
        )
        assertEquals("epub", DownloadMigrationPathRules.extractNovelExtension("story_123.EPUB"))
        assertNull(DownloadMigrationPathRules.extractNovelExtension("pixiv_shaft_novel_123"))
    }
}
