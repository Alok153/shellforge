package com.termfold.app.llm

import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.MessageCallback

/**
 * Thin adapter between LiteRT-LM's `Message`/`MessageCallback` types and the pure parser/runner.
 * Visible text comes from `message.contents` (`Content.Text`); thought text comes from
 * `message.channels["thought"]`. LiteRT-LM itself renders the chat template.
 */
internal object LiteRtStreamBridge {

    fun parse(message: Message): LiteRtMessageChunk {
        val texts = ArrayList<String>()
        for (content in message.contents.contents) {
            if (content is Content.Text) texts += content.text
        }
        return LiteRtMessageParser.parse(
            texts = texts,
            channels = message.channels,
            finishReason = message.finishReason,
        )
    }

    suspend fun run(
        accumulator: LiteRtReplyAccumulator,
        emit: (String) -> Unit,
        cancel: (() -> Unit)? = null,
        start: (MessageCallback) -> Unit,
    ): String? = runLiteRtStream(accumulator, emit, cancel) { callback ->
        start(object : MessageCallback {
            override fun onMessage(message: Message) {
                callback.onMessage(parse(message))
            }

            override fun onDone() {
                callback.onDone()
            }

            override fun onError(throwable: Throwable) {
                callback.onError(throwable)
            }
        })
    }
}
