package ceui.pixiv.download

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.IntentFilter
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.DocumentsContract
import ceui.pixiv.download.backend.SafBackend
import ceui.pixiv.download.model.RelativePath
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SafBackendLookupTest {

    private val app get() = RuntimeEnvironment.getApplication()

    private fun registerDocumentsProvider(authority: String): FakeDocumentsProvider {
        val info = ProviderInfo().apply {
            this.authority = authority
            packageName = app.packageName
            name = FakeDocumentsProvider::class.java.name
        }
        val provider = Robolectric.buildContentProvider(FakeDocumentsProvider::class.java)
            .create(info)
            .get()
        shadowOf(app.packageManager).addOrUpdateProvider(info)
        shadowOf(app.packageManager).addIntentFilterForProvider(
            android.content.ComponentName(app.packageName, info.name),
            IntentFilter(DocumentsContract.PROVIDER_INTERFACE),
        )
        return provider
    }

    @Test
    fun `external storage lookup queries target document directly in one IPC for hits and misses`() {
        val authority = "com.android.externalstorage.documents"
        val provider = registerDocumentsProvider(authority)
        val treeUri = DocumentsContract.buildTreeDocumentUri(authority, "primary:Pictures/Shaft")
        val existingDocId = "primary:Pictures/Shaft/ShaftImages/art_123.png"
        val dirDocId = "primary:Pictures/Shaft/ShaftImages/folder"
        provider.mimeByDocId[existingDocId] = "image/png"
        provider.mimeByDocId[dirDocId] = DocumentsContract.Document.MIME_TYPE_DIR

        val backend = SafBackend(app, treeUri)

        val hit = backend.findExistingUri(RelativePath.parse("ShaftImages/art_123.png"))
        assertEquals(DocumentsContract.buildDocumentUriUsingTree(treeUri, existingDocId), hit)
        assertEquals(1, provider.queriedUris.size)
        assertTrue(provider.queriedUris.none { it.path?.contains("/children") == true })

        provider.queriedUris.clear()
        assertNull(backend.findExistingUri(RelativePath.parse("ShaftImages/missing_456.png")))
        assertEquals(1, provider.queriedUris.size)
        assertTrue(provider.queriedUris.none { it.path?.contains("/children") == true })

        provider.queriedUris.clear()
        assertNull(backend.findExistingUri(RelativePath.parse("ShaftImages/folder")))
        assertEquals(1, provider.queriedUris.size)
    }

    @Test
    fun `external storage root tree with trailing colon builds clean docId`() {
        val authority = "com.android.externalstorage.documents"
        val provider = registerDocumentsProvider(authority)
        val treeUri = DocumentsContract.buildTreeDocumentUri(authority, "primary:")
        val existingDocId = "primary:ShaftImages/art_1.jpg"
        provider.mimeByDocId[existingDocId] = "image/jpeg"

        val hit = SafBackend(app, treeUri).findExistingUri(RelativePath.parse("ShaftImages/art_1.jpg"))

        assertEquals(DocumentsContract.buildDocumentUriUsingTree(treeUri, existingDocId), hit)
        assertEquals(1, provider.queriedUris.size)
    }

    @Test
    fun `opaque SAF provider traverses via one children query per segment without per-file IPC`() {
        val authority = "com.example.opaque.documents"
        val provider = registerDocumentsProvider(authority)
        val treeUri = DocumentsContract.buildTreeDocumentUri(authority, "root-id")
        provider.childrenByParentId["root-id"] = listOf(
            ChildRow("other-file", "noise.png", "image/png"),
            ChildRow("dir-id", "ShaftImages", DocumentsContract.Document.MIME_TYPE_DIR),
        )
        provider.childrenByParentId["dir-id"] = listOf(
            ChildRow("sub-dir", "as_dir.png", DocumentsContract.Document.MIME_TYPE_DIR),
            ChildRow("file-id", "art_99.png", "image/png"),
        )

        val backend = SafBackend(app, treeUri)

        val hit = backend.findExistingUri(RelativePath.parse("ShaftImages/art_99.png"))
        assertEquals(DocumentsContract.buildDocumentUriUsingTree(treeUri, "file-id"), hit)
        assertEquals(2, provider.queriedUris.size)

        provider.queriedUris.clear()
        assertNull(backend.findExistingUri(RelativePath.parse("ShaftImages/as_dir.png")))
        assertEquals(2, provider.queriedUris.size)

        provider.queriedUris.clear()
        assertNull(backend.findExistingUri(RelativePath.parse("ShaftImages/missing.png")))
        assertEquals(2, provider.queriedUris.size)
    }

    data class ChildRow(val docId: String, val displayName: String, val mimeType: String)

    class FakeDocumentsProvider : ContentProvider() {
        val queriedUris = mutableListOf<Uri>()
        val mimeByDocId = mutableMapOf<String, String>()
        val childrenByParentId = mutableMapOf<String, List<ChildRow>>()

        override fun onCreate(): Boolean = true

        override fun query(
            uri: Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): Cursor? {
            queriedUris += uri
            val segments = uri.pathSegments
            if (segments.lastOrNull() == "children") {
                val parentId = DocumentsContract.getDocumentId(uri)
                val rows = childrenByParentId[parentId].orEmpty()
                val cursor = MatrixCursor(
                    arrayOf(
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                        DocumentsContract.Document.COLUMN_MIME_TYPE,
                    ),
                )
                for (row in rows) {
                    cursor.addRow(arrayOf(row.docId, row.displayName, row.mimeType))
                }
                return cursor
            }
            val docId = DocumentsContract.getDocumentId(uri)
            val mime = mimeByDocId[docId] ?: throw java.io.FileNotFoundException(docId)
            return MatrixCursor(arrayOf(DocumentsContract.Document.COLUMN_MIME_TYPE)).apply {
                addRow(arrayOf(mime))
            }
        }

        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
    }
}
