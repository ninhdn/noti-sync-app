package com.personal.notisync.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "sync_logs")
data class SyncLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val syncId: String,
    val direction: String,      // OUTBOUND | INBOUND
    val status: String,         // SENT | DELIVERED | QUEUED_OFFLINE | DEDUP_SKIPPED | FAILED
    val viaChannel: String,     // WS | FCM | POLL | LOCAL
    val peerDeviceName: String,
    val packageName: String,
    val appName: String,
    val title: String,
    val body: String,
    val timestamp: Long,
    val latencyMs: Long = 0L,
)

@Entity(tableName = "dedup_entries")
data class DedupEntryEntity(
    @PrimaryKey val syncId: String,
    val contentHash: String,
    val origin: String,         // LOCAL | REMOTE
    val postedNotificationId: Int? = null,
    val timestamp: Long,
)

@Entity(tableName = "outbox")
data class OutboxEntity(
    @PrimaryKey val syncId: String,
    val payloadJson: String,
    val createdAt: Long,
    val retryCount: Int = 0,
)

@Dao
interface SyncDao {
    // --- Sync Logs (keep 50 most recent) ---
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertLog(log: SyncLogEntity)

    @Query("SELECT * FROM sync_logs ORDER BY timestamp DESC, id DESC LIMIT :limit")
    fun observeRecentLogs(limit: Int = 50): Flow<List<SyncLogEntity>>

    @Query("SELECT * FROM sync_logs ORDER BY timestamp DESC, id DESC LIMIT :limit")
    suspend fun getRecentLogs(limit: Int = 50): List<SyncLogEntity>

    @Query(
        "DELETE FROM sync_logs WHERE id NOT IN " +
            "(SELECT id FROM sync_logs ORDER BY timestamp DESC, id DESC LIMIT :keepCount)"
    )
    suspend fun trimLogsKeepingLatest(keepCount: Int = 50)

    @Query("DELETE FROM sync_logs")
    suspend fun clearLogs()

    // --- Deduplication Cache (3-minute window) ---
    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertDedup(entry: DedupEntryEntity)

    @Query("SELECT * FROM dedup_entries WHERE syncId = :syncId LIMIT 1")
    suspend fun findDedupBySyncId(syncId: String): DedupEntryEntity?

    @Query(
        "SELECT * FROM dedup_entries WHERE contentHash = :contentHash " +
            "AND timestamp >= :sinceTs ORDER BY timestamp DESC LIMIT 1"
    )
    suspend fun findRecentDedupByContentHash(
        contentHash: String,
        sinceTs: Long,
    ): DedupEntryEntity?

    @Query(
        "SELECT * FROM dedup_entries WHERE contentHash = :contentHash " +
            "AND origin = :origin AND timestamp >= :sinceTs ORDER BY timestamp DESC"
    )
    suspend fun findRecentDedupByHashAndOrigin(
        contentHash: String,
        origin: String,
        sinceTs: Long,
    ): List<DedupEntryEntity>

    @Query("UPDATE dedup_entries SET postedNotificationId = NULL WHERE syncId = :syncId")
    suspend fun clearPostedNotificationId(syncId: String)

    @Query("DELETE FROM dedup_entries WHERE timestamp < :cutoffTs")
    suspend fun deleteExpiredDedup(cutoffTs: Long)

    // --- Offline Outbox Queue ---
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertOutbox(item: OutboxEntity)

    @Query("SELECT * FROM outbox ORDER BY createdAt ASC")
    suspend fun getAllOutbox(): List<OutboxEntity>

    @Query("SELECT COUNT(*) FROM outbox")
    fun observeOutboxCount(): Flow<Int>

    @Query("SELECT COUNT(*) FROM outbox")
    suspend fun getOutboxCount(): Int

    @Query("DELETE FROM outbox WHERE syncId = :syncId")
    suspend fun deleteOutboxBySyncId(syncId: String)

    @Query("UPDATE outbox SET retryCount = retryCount + 1 WHERE syncId = :syncId")
    suspend fun incrementOutboxRetry(syncId: String)
}
