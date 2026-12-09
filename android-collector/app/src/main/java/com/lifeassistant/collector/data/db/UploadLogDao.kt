package com.lifeassistant.collector.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface UploadLogDao {

    @Insert
    suspend fun insert(log: UploadLogEntity)

    @Query("SELECT * FROM upload_log ORDER BY created_at DESC LIMIT :limit")
    fun recentFlow(limit: Int): Flow<List<UploadLogEntity>>

    /** 仅查询指定时间戳（24 小时内）之后上传的记录。 */
    @Query("SELECT * FROM upload_log WHERE created_at >= :sinceMs ORDER BY created_at DESC LIMIT :limit")
    fun recentSinceFlow(sinceMs: Long, limit: Int = 300): Flow<List<UploadLogEntity>>

    @Query("SELECT * FROM upload_log ORDER BY created_at DESC LIMIT :limit")
    suspend fun recent(limit: Int): List<UploadLogEntity>

    @Query("DELETE FROM upload_log WHERE created_at < :cutoffMs")
    suspend fun deleteOlderThan(cutoffMs: Long)

    @Query("DELETE FROM upload_log WHERE local_date = :date")
    suspend fun deleteByDate(date: String)
}
