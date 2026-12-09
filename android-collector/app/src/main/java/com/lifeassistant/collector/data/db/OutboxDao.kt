package com.lifeassistant.collector.data.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import kotlinx.coroutines.flow.Flow

@Dao
interface OutboxDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: OutboxEntity)

    /** 在同一事务内原子替换同类型未上传快照，消除删旧插新之间的并发读空窗。 */
    @Transaction
    suspend fun replaceByType(type: String, entity: OutboxEntity) {
        deleteByType(type)
        insert(entity)
    }

    @Query("SELECT * FROM outbox ORDER BY ts_epoch_ms ASC LIMIT :limit")
    suspend fun peek(limit: Int): List<OutboxEntity>

    /** 实时观测待上传队列（最新产生的排在前面，供「数据 → 待上传」页面展示）。 */
    @Query("SELECT * FROM outbox ORDER BY ts_epoch_ms DESC LIMIT :limit")
    fun allFlow(limit: Int = 200): Flow<List<OutboxEntity>>

    @Query("SELECT * FROM outbox WHERE event_id IN (:ids)")
    suspend fun byIds(ids: List<String>): List<OutboxEntity>

    @Query("SELECT COUNT(*) FROM outbox")
    suspend fun count(): Int

    @Query("SELECT COUNT(*) FROM outbox")
    fun countFlow(): Flow<Int>

    /** 单条删除：用户在待上传列表选择不上传某条消息。 */
    @Query("DELETE FROM outbox WHERE event_id = :eventId")
    suspend fun deleteById(eventId: String)

    /** 按类型清理尚未上传的旧快照（如闹钟/日历连续变更时仅保留最新最终状态）。 */
    @Query("DELETE FROM outbox WHERE type = :type")
    suspend fun deleteByType(type: String)

    @Query("DELETE FROM outbox WHERE event_id IN (:ids)")
    suspend fun deleteByIds(ids: List<String>)

    @Query("DELETE FROM outbox WHERE ts_epoch_ms < :cutoffMs")
    suspend fun deleteOlderThan(cutoffMs: Long)

    @Query("DELETE FROM outbox WHERE local_date = :date")
    suspend fun deleteByDate(date: String)

    @Query("UPDATE outbox SET attempts = attempts + 1 WHERE event_id IN (:ids)")
    suspend fun bumpAttempts(ids: List<String>)

    @Query("DELETE FROM outbox WHERE event_id IN (SELECT event_id FROM outbox ORDER BY ts_epoch_ms ASC LIMIT :count)")
    suspend fun deleteOldest(count: Int)
}
