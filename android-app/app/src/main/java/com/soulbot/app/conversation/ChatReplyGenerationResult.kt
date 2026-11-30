package com.soulbot.app.conversation

/**
 * The action is internal composition metadata. Only [ReplyBubble.text] is ever
 * sent to Soul; the action label helps validate whether a batch has distinct,
 * coherent conversational moves.
 */
internal enum class ReplyMessageAction(val wireValue: String) {
    REACT("react"),
    ANSWER("answer"),
    SHARE("share"),
    BANTER("banter"),
    ASK("ask"),
    CLOSE("close");

    companion object {
        fun fromWireValue(value: String?): ReplyMessageAction? =
            values().firstOrNull { it.wireValue == value?.trim()?.lowercase() }
    }
}

internal data class ReplyBubble(
    val action: ReplyMessageAction,
    val text: String,
)

/**
 * A generation result distinguishes a validated, action-labelled message batch
 * from a deliberate no-send decision. A null result remains reserved for
 * transient generation failure or cancellation.
 */
internal sealed interface ChatReplyGenerationResult {
    data class ReadyToSend(val bubbles: List<ReplyBubble>) : ChatReplyGenerationResult {
        /** Plain messages are passed to the existing sender; action labels are never sent. */
        val messages: List<String> get() = bubbles.map(ReplyBubble::text)

        /** Compatibility view for history/export surfaces that still store a single text field. */
        val text: String get() = messages.joinToString("\n")
    }

    data class NoReplyRequired(val reason: String) : ChatReplyGenerationResult
}
