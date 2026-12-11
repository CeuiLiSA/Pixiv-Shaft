package ceui.pixiv.sync.internal.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        SyncMetaKvEntity::class,
        SyncAccountStateEntity::class,
        SyncCollectionStateEntity::class,
        SyncRecordStateEntity::class,
        SyncOutboxEntity::class,
    ],
    version = SyncDatabase.VERSION,
    exportSchema = true,
)
internal abstract class SyncDatabase : RoomDatabase() {
    abstract fun syncDao(): SyncDao

    companion object {
        const val VERSION: Int = 1
        const val DB_NAME: String = "pixiv_sync.db"

        fun create(context: Context, dbName: String = DB_NAME): SyncDatabase =
            Room.databaseBuilder(context.applicationContext, SyncDatabase::class.java, dbName)
                .build()
    }
}
