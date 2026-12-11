package ceui.pixiv.sync

import android.content.Context
import ceui.pixiv.api.Client
import ceui.pixiv.sync.adapters.MutesSyncAdapter
import ceui.pixiv.sync.adapters.PinnedSyncAdapter
import ceui.pixiv.sync.adapters.PreferencesSyncAdapter
import ceui.pixiv.sync.adapters.ReadingMarksSyncAdapter
import ceui.pixiv.sync.adapters.ReadingProgressSyncAdapter
import ceui.pixiv.sync.adapters.SynonymsSyncAdapter
import ceui.pixiv.sync.adapters.WatchLaterSyncAdapter
import ceui.pixiv.sync.internal.db.RoomSyncStore
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object CloudSyncModule {

    @Provides
    fun cloudSyncApi(): CloudSyncApi = Client.cloudSync

    @Provides
    @Singleton
    fun syncStore(@ApplicationContext context: Context): SyncStore =
        RoomSyncStore.open(context)

    @Provides
    @Singleton
    fun syncEngine(
        store: SyncStore,
        transport: CloudSyncTransport,
        mutesAdapter: MutesSyncAdapter,
        synonymsAdapter: SynonymsSyncAdapter,
        pinnedAdapter: PinnedSyncAdapter,
        watchLaterAdapter: WatchLaterSyncAdapter,
        readingProgressAdapter: ReadingProgressSyncAdapter,
        readingMarksAdapter: ReadingMarksSyncAdapter,
        preferencesAdapter: PreferencesSyncAdapter,
    ): SyncEngine = SyncEngine(
        store = store,
        transport = transport,
        adapters = listOf(
            mutesAdapter,
            synonymsAdapter,
            pinnedAdapter,
            watchLaterAdapter,
            readingProgressAdapter,
            readingMarksAdapter,
            preferencesAdapter,
        ),
    )
}
