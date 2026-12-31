package ceui.pixiv.testing

import android.app.Application
import ceui.pixiv.db.LocalHistoryMetadata
import ceui.pixiv.workmeta.WorkMetadataStore
import dagger.hilt.internal.GeneratedComponent
import dagger.hilt.internal.GeneratedComponentManager

class HistoryBackupTestApplication : Application(), GeneratedComponentManager<GeneratedComponent> {
    private val component by lazy {
        object : GeneratedComponent, LocalHistoryMetadata.LegacyEntryPoint {
            private val metadata = LocalHistoryMetadata(WorkMetadataStore(this@HistoryBackupTestApplication))
            override fun localHistoryMetadata() = metadata
        }
    }

    override fun generatedComponent(): GeneratedComponent = component
}
