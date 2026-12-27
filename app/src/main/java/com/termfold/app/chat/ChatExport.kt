package com.termfold.app.chat

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object ChatExport {

    fun slug(title: String): String =
        title.trim().lowercase(Locale.US)
            .replace(Regex("[^a-z0-9]+"), "-")
            .trim('-')
            .ifBlank { "chat" }
            .take(48)

    /** Serializes a thread and its messages as a portable Markdown document. */
    fun toMarkdown(thread: ChatThreadEntity, messages: List<ChatMessageEntity>): String {
        val out = StringBuilder()
        out.append("# ").append(thread.title.ifBlank { "Chat" }).append("\n\n")
        out.append("- Model: `").append(thread.modelId ?: "unset").append("`\n")
        out.append("- Provider: `").append(thread.providerId ?: "local").append("`\n")
        if (thread.systemPrompt.isNotBlank()) {
            out.append("- System prompt preset: ").append(thread.promptPreset).append("\n")
        }
        out.append("\n")
        messages.forEach { message ->
            val role = message.role.replaceFirstChar { it.uppercase() }
            out.append("## ").append(role).append("\n\n")
            if (message.reasoning.isNotBlank()) {
                out.append("<details>\n<summary>Thought / Reasoning</summary>\n\n")
                out.append(message.reasoning.trim()).append("\n\n</details>\n\n")
            }
            val images = imageList(message.imagesJson)
            if (images.isNotEmpty()) {
                out.append("_[").append(images.size).append(" image attachment(s)]_\n\n")
            }
            if (message.content.isNotBlank()) {
                out.append(message.content.trim()).append("\n\n")
            }
            message.error?.takeIf { it.isNotBlank() }?.let {
                out.append("> Error: ").append(it).append("\n\n")
            }
            if (message.completionTokens > 0 || message.promptTokens > 0) {
                out.append(
                    "_Tokens: in " + message.promptTokens + " · out " + message.completionTokens +
                        " · prefill " + formatRate(message.prefillTokensPerSec) +
                        " t/s · decode " + formatRate(message.decodeTokensPerSec) + " t/s_\n\n",
                )
            }
        }
        return out.toString().trimEnd() + "\n"
    }

    fun imageList(json: String): List<String> = runCatching {
        val array = org.json.JSONArray(json)
        (0 until array.length()).mapNotNull { i -> array.optString(i).takeIf { it.isNotBlank() } }
    }.getOrDefault(emptyList())

    fun formatRate(value: Double): String =
        if (value > 0.0 && value.isFinite()) String.format(Locale.US, "%.1f", value) else "0.0"

    /** Writes the Markdown export to app-specific external documents and returns the file. */
    fun exportFile(context: Context, thread: ChatThreadEntity, messages: List<ChatMessageEntity>): File {
        val dir = File(context.getExternalFilesDir("ShellForgeChats") ?: File(context.filesDir, "chat_exports"), "")
        dir.mkdirs()
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val file = File(dir, "${slug(thread.title)}-$stamp.md")
        file.writeText(toMarkdown(thread, messages))
        return file
    }

    fun shareMarkdown(context: Context, file: File, title: String) {
        val text = runCatching { file.readText() }.getOrDefault("")
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/markdown"
            putExtra(Intent.EXTRA_SUBJECT, title)
            putExtra(Intent.EXTRA_TEXT, text)
        }
        val chooser = Intent.createChooser(intent, "Export chat Markdown").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(chooser) }
    }
}

object ChatImages {
    private const val MAX_EDGE = 1280
    private const val JPEG_QUALITY = 82
    private const val MAX_INPUT_BYTES = 12 * 1024 * 1024

    /** Decodes, downscales and JPEG-encodes a picked image into an OpenAI data URI. */
    fun toDataUri(context: Context, uri: Uri): String? = runCatching {
        val bytes = context.contentResolver.openInputStream(uri)?.use { input ->
            val out = ByteArrayOutputStream()
            val buffer = ByteArray(16 * 1024)
            var total = 0
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                total += read
                if (total > MAX_INPUT_BYTES) break
                out.write(buffer, 0, read)
            }
            out.toByteArray()
        } ?: return null
        if (bytes.isEmpty() || bytes.size > MAX_INPUT_BYTES) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / sample > MAX_EDGE * 2 || bounds.outHeight / sample > MAX_EDGE * 2) {
            sample *= 2
        }
        val decoded = BitmapFactory.decodeByteArray(
            bytes, 0, bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample },
        ) ?: return null
        val longest = maxOf(decoded.width, decoded.height)
        val scaled = if (longest > MAX_EDGE) {
            val ratio = MAX_EDGE.toFloat() / longest.toFloat()
            Bitmap.createScaledBitmap(
                decoded,
                (decoded.width * ratio).toInt().coerceAtLeast(1),
                (decoded.height * ratio).toInt().coerceAtLeast(1),
                true,
            ).also { if (it !== decoded) decoded.recycle() }
        } else {
            decoded
        }
        val jpeg = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, jpeg)
        scaled.recycle()
        val encoded = Base64.encodeToString(jpeg.toByteArray(), Base64.NO_WRAP)
        "data:image/jpeg;base64,$encoded"
    }.getOrNull()

    fun decodeDataUri(dataUri: String): Bitmap? = runCatching {
        val comma = dataUri.indexOf(',')
        if (comma < 0) return null
        val bytes = Base64.decode(dataUri.substring(comma + 1), Base64.DEFAULT)
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    }.getOrNull()
}
