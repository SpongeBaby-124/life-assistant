package com.lifeassistant.collector.data.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import java.io.File

@Database(
    entities = [OutboxEntity::class, UploadLogEntity::class, PhotoQueueEntity::class],
    version = 2,
    exportSchema = false
)
abstract class CollectorDatabase : RoomDatabase() {

    abstract fun outboxDao(): OutboxDao
    abstract fun uploadLogDao(): UploadLogDao
    abstract fun photoQueueDao(): PhotoQueueDao

    companion object {
        /** v1 → v2 无损迁移：为 upload_log 补充 detail_json 列，覆盖安装保留已有数据。 */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE upload_log ADD COLUMN detail_json TEXT NOT NULL DEFAULT ''")
            }
        }

        fun build(context: Context): CollectorDatabase {
            val appCtx = context.applicationContext
            return Room.databaseBuilder(
                appCtx,
                CollectorDatabase::class.java,
                "collector.db"
            )
                .addMigrations(MIGRATION_1_2)
                // 仅在异常降级时重建，杜绝升级漏写 Migration 静默清空待上传队列；重建时同步清理孤儿照片
                .fallbackToDestructiveMigrationOnDowngrade()
                .addCallback(object : Callback() {
                    override fun onDestructiveMigration(db: SupportSQLiteDatabase) {
                        runCatching {
                            File(appCtx.filesDir, "photos").listFiles()?.forEach { it.delete() }
                        }
                    }
                })
                .build()
        }
    }
}
