package com.lifeassistant.collector.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface PhotoQueueDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: PhotoQueueEntity)

    @Query("SELECT * FROM photo_queue WHERE status = 'pending' ORDER BY created_at ASC LIMIT :limit")
    suspend fun pending(limit: Int): List<PhotoQueueEntity>

    @Query("SELECT * FROM photo_queue ORDER BY created_at DESC LIMIT :limit")
    fun recentFlow(limit: Int): Flow<List<PhotoQueueEntity>>

    @Query("SELECT COUNT(*) FROM photo_queue WHERE status = 'pending'")
    fun pendingCountFlow(): Flow<Int>

    @Query("SELECT COUNT(*) FROM photo_queue WHERE status = 'pending'")
    suspend fun pendingCount(): Int

    @Query("SELECT * FROM photo_queue WHERE local_date = :date")
    suspend fun byDate(date: String): List<PhotoQueueEntity>

    @Query("UPDATE photo_queue SET status = :status, items_count = :itemsCount, updated_at = :updatedAt WHERE photo_id = :photoId")
    suspend fun updateStatus(photoId: String, status: String, itemsCount: Int, updatedAt: Long)

    @Query("UPDATE photo_queue SET attempts = attempts + 1, updated_at = :now WHERE photo_id = :photoId")
    suspend fun bumpAttempts(photoId: String, now: Long)

    @Query("UPDATE photo_queue SET status = 'failed', updated_at = :now WHERE photo_id = :photoId")
    suspend fun markFailed(photoId: String, now: Long)

    @Query("UPDATE photo_queue SET status = 'pending', attempts = 0, updated_at = :now WHERE photo_id = :photoId")
    suspend fun markRetry(photoId: String, now: Long)

    @Query("SELECT * FROM photo_queue WHERE status IN (:statuses) AND updated_at < :cutoffMs")
    suspend fun byStatusesOlderThan(statuses: List<String>, cutoffMs: Long): List<PhotoQueueEntity>

    @Query("SELECT * FROM photo_queue WHERE photo_id = :photoId LIMIT 1")
    suspend fun byId(photoId: String): PhotoQueueEntity?

    @Query("SELECT file_path FROM photo_queue")
    suspend fun allFilePaths(): List<String>

    @Query("SELECT * FROM photo_queue WHERE status != 'pending' AND updated_at < :cutoffMs")
    suspend fun olderThanNonPending(cutoffMs: Long): List<PhotoQueueEntity>

    @Query("DELETE FROM photo_queue WHERE status != 'pending' AND updated_at < :cutoffMs")
    suspend fun deleteOlderThanNonPending(cutoffMs: Long)

    @Query("SELECT * FROM photo_queue WHERE created_at < :cutoffMs")
    suspend fun olderThan(cutoffMs: Long): List<PhotoQueueEntity>

    @Query("DELETE FROM photo_queue WHERE created_at < :cutoffMs")
    suspend fun deleteOlderThan(cutoffMs: Long)

    @Query("SELECT * FROM photo_queue WHERE status = 'pending' ORDER BY created_at DESC LIMIT :limit")
    fun pendingFlow(limit: Int = 50): Flow<List<PhotoQueueEntity>>

    @Query("DELETE FROM photo_queue WHERE photo_id = :photoId")
    suspend fun deleteById(photoId: String)

    @Query("DELETE FROM photo_queue WHERE local_date = :date")
    suspend fun deleteByDate(date: String)
}
