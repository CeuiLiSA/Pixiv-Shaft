package ceui.pixiv.testing

import android.app.Application
import ceui.lisa.database.AppDatabase
import ceui.pixiv.db.LocalHistoryMetadata
import ceui.pixiv.db.WatchLaterRepository
import ceui.pixiv.download.DownloadMetadata
import ceui.pixiv.workmeta.WorkMetadataStore
import dagger.hilt.internal.GeneratedComponent
import dagger.hilt.internal.GeneratedComponentManager

class HistoryBackupTestApplication : Application(), GeneratedComponentManager<GeneratedComponent> {
    private val store by lazy { WorkMetadataStore(this) }
    private var component: BackupComponent? = null

    override fun generatedComponent(): GeneratedComponent {
        // Device transfer tests replace the Room instance when switching to the destination phone.
        val db = AppDatabase.getAppDatabase(this)
        return component?.takeIf { it.db === db } ?: BackupComponent(db, store).also { component = it }
    }

    private class BackupComponent(val db: AppDatabase, store: WorkMetadataStore) :
        GeneratedComponent, LocalHistoryMetadata.LegacyEntryPoint, WatchLaterRepository.Dependencies {
        private val metadata = LocalHistoryMetadata(store)
        private val repository by lazy { WatchLaterRepository(db, store, DownloadMetadata(store, db.downloadDao())) }

        override fun localHistoryMetadata() = metadata
        override fun watchLater() = repository
    }
}
