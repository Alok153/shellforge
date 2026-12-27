package com.termfold.app.chat

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "chat_threads")
data class ChatThreadEntity(
    @PrimaryKey val id: String,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
    val providerId: String? = null,
    val modelId: String? = null,
    val systemPrompt: String = "",
    val promptPreset: String = ChatPromptPreset.GENERAL.id,
    val temperature: Float = 0.7f,
    val maxTokens: Int = 0,
    val thinkingEnabled: Boolean = true,
    val includeHistory: Boolean = true,
    /** Auto-continue long replies that stop with finish_reason == "length" (max 3 hops). */
    val autoContinue: Boolean = true,
    /** Structured rolling summary of messages up to [compactedUpToMessageId]. */
    val compactedSummary: String = "",
    val compactedUpToMessageId: String? = null,
    val compactedUpToCreatedAt: Long = 0L,
)

@Entity(
    tableName = "chat_messages",
    foreignKeys = [
        ForeignKey(
            entity = ChatThreadEntity::class,
            parentColumns = ["id"],
            childColumns = ["threadId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("threadId")],
)
data class ChatMessageEntity(
    @PrimaryKey val id: String,
    val threadId: String,
    val role: String,
    val content: String,
    val reasoning: String = "",
    val createdAt: Long,
    val modelId: String? = null,
    val providerId: String? = null,
    val promptTokens: Int = 0,
    val completionTokens: Int = 0,
    val prefillTokensPerSec: Double = 0.0,
    val decodeTokensPerSec: Double = 0.0,
    val imagesJson: String = "[]",
    val error: String? = null,
)

/** Built-in system prompt presets with a custom escape hatch. */
enum class ChatPromptPreset(
    val id: String,
    val label: String,
    val systemPrompt: String,
) {
    GENERAL(
        id = "general",
        label = "General",
        systemPrompt = "You are a helpful, precise assistant. Reply clearly and use Markdown when useful.",
    ),
    ANDROID_KOTLIN(
        id = "android-kotlin",
        label = "Android/Kotlin Coder",
        systemPrompt = "You are an expert Android and Kotlin engineer. Prefer idiomatic Kotlin, " +
            "Compose, coroutines and Room. Give complete, compiling code with concise explanations.",
    ),
    CONCISE_TECHNICAL(
        id = "concise-technical",
        label = "Concise Technical",
        systemPrompt = "You are a concise senior engineer. Answer with short, high-signal technical " +
            "explanations, snippets and exact commands. Skip filler.",
    ),
    CUSTOM(
        id = "custom",
        label = "Custom",
        systemPrompt = "",
    );

    companion object {
        fun fromId(id: String?): ChatPromptPreset =
            entries.firstOrNull { it.id == id } ?: GENERAL
    }
}
