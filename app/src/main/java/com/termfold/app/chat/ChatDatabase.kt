package com.termfold.app.chat

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [ChatThreadEntity::class, ChatMessageEntity::class],
    version = 2,
    exportSchema = false,
)
abstract class ChatDatabase : RoomDatabase() {
    abstract fun threadDao(): ChatThreadDao
    abstract fun messageDao(): ChatMessageDao

    companion object {
        /**
         * Adds v2.9.23 rolling-compaction + auto-continue columns without dropping any existing
         * threads or messages. Existing chats keep their full transcript in Room.
         */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE chat_threads ADD COLUMN autoContinue INTEGER NOT NULL DEFAULT 1")
                db.execSQL("ALTER TABLE chat_threads ADD COLUMN compactedSummary TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE chat_threads ADD COLUMN compactedUpToMessageId TEXT")
                db.execSQL("ALTER TABLE chat_threads ADD COLUMN compactedUpToCreatedAt INTEGER NOT NULL DEFAULT 0")
                // maxTokens is now 0 = Auto for new threads; existing explicit values stay as saved.
            }
        }

        @Volatile
        private var instance: ChatDatabase? = null

        fun get(context: Context): ChatDatabase = instance ?: synchronized(this) {
            instance ?: Room.databaseBuilder(
                context.applicationContext,
                ChatDatabase::class.java,
                "shellforge_chat.db",
            ).addMigrations(MIGRATION_1_2).fallbackToDestructiveMigration().build().also { instance = it }
        }
    }
}
