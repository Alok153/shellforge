package com.termfold.app.chat

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface ChatThreadDao {
    @Query("SELECT * FROM chat_threads ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<ChatThreadEntity>>

    @Query(
        "SELECT * FROM chat_threads WHERE title LIKE '%' || :query || '%' OR id IN " +
            "(SELECT DISTINCT threadId FROM chat_messages WHERE content LIKE '%' || :query || '%') " +
            "ORDER BY updatedAt DESC",
    )
    fun search(query: String): Flow<List<ChatThreadEntity>>

    @Query("SELECT * FROM chat_threads WHERE id = :id LIMIT 1")
    suspend fun find(id: String): ChatThreadEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(thread: ChatThreadEntity)

    @Update
    suspend fun update(thread: ChatThreadEntity)

    @Query("UPDATE chat_threads SET title = :title, updatedAt = :updatedAt WHERE id = :id")
    suspend fun rename(id: String, title: String, updatedAt: Long = System.currentTimeMillis())

    @Query("UPDATE chat_threads SET updatedAt = :updatedAt WHERE id = :id")
    suspend fun touch(id: String, updatedAt: Long = System.currentTimeMillis())

    @Query(
        "UPDATE chat_threads SET compactedSummary = :summary, " +
            "compactedUpToMessageId = :upToMessageId, compactedUpToCreatedAt = :upToCreatedAt WHERE id = :id",
    )
    suspend fun updateCompaction(id: String, summary: String, upToMessageId: String?, upToCreatedAt: Long)

    @Query("DELETE FROM chat_threads WHERE id = :id")
    suspend fun delete(id: String)
}

@Dao
interface ChatMessageDao {
    @Query("SELECT * FROM chat_messages WHERE threadId = :threadId ORDER BY createdAt ASC")
    fun observeForThread(threadId: String): Flow<List<ChatMessageEntity>>

    @Query("SELECT * FROM chat_messages WHERE threadId = :threadId ORDER BY createdAt ASC")
    suspend fun listForThread(threadId: String): List<ChatMessageEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(message: ChatMessageEntity)

    @Update
    suspend fun update(message: ChatMessageEntity)

    @Query("DELETE FROM chat_messages WHERE threadId = :threadId")
    suspend fun deleteForThread(threadId: String)

    @Query("DELETE FROM chat_messages WHERE id = :id")
    suspend fun delete(id: String)
}
