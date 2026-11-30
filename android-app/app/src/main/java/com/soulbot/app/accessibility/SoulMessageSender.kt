package com.soulbot.app.accessibility

import android.content.Context
import android.view.accessibility.AccessibilityNodeInfo
import com.soulbot.app.conversation.*
import com.soulbot.app.data.ConversationMemoryDatabase
import com.soulbot.app.logging.RuntimeLog
import com.soulbot.app.policy.*
import kotlin.random.Random

internal interface SoulMessageSenderHost {
    val context: Context
    val isRunning: Boolean
    val memoryDatabase: ConversationMemoryDatabase?
    val random: Random
    fun isOnChat(): Boolean
    fun splitReply(text: String): List<String>
    fun hasPendingQiyu(): Boolean
    fun pendingIncomingVoiceBubbles(): List<AccessibilityNodeInfo>
    fun currentScreen(): SoulScreen
    fun memoryThreadId(contactName: String): String
    fun currentIncomingMessageKeys(contactName: String): List<String>
    fun normalizeReply(text: String): String
    fun outgoingMessageCount(): Int
    fun hasConfirmedConversationName(name: String): Boolean
    fun setNextStep(action: String, delayMs: Long = 0L)
    fun findById(id: String): AccessibilityNodeInfo?
    fun tapNode(node: AccessibilityNodeInfo): Boolean
    fun sleep(ms: Long)
    fun setText(node: AccessibilityNodeInfo, text: String): Boolean
    fun outgoingOccurrenceCount(text: String): Int
    fun visibleMessageOccurrenceCount(text: String): Int
    fun findVisibleById(id: String): AccessibilityNodeInfo?
    fun textOf(node: AccessibilityNodeInfo?): String
}

/** Sends text through Soul's accessibility UI and confirms the resulting chat event. */
internal class SoulMessageSender(private val host: SoulMessageSenderHost) {
    fun send(
        text: String,
        expectedContact: String? = null,
        inputTimeoutMs: Long? = null,
        onInputWritten: (String) -> Unit = {},
        onSendClick: () -> Unit = {},
        idempotencyKey: String? = null,
        sceneOverride: ReplyScene? = null,
        expectedEventAnchor: String? = null,
    ): Boolean = sendWithOneAutomaticRetry(
        expectedContact, expectedEventAnchor, allowPendingQiyu = sceneOverride == ReplyScene.QIYU,
    ) {
        sendOnce(text, expectedContact, inputTimeoutMs, onInputWritten, onSendClick, idempotencyKey, sceneOverride, expectedEventAnchor)
    }

    /** Structured batch entry shared by every private-chat source. */
    fun send(
        messages: List<String>,
        expectedContact: String? = null,
        inputTimeoutMs: Long? = null,
        onInputWritten: (String) -> Unit = {},
        onSendClick: () -> Unit = {},
        idempotencyKey: String? = null,
        sceneOverride: ReplyScene? = null,
        expectedEventAnchor: String? = null,
    ): Boolean {
        if (host.pendingIncomingVoiceBubbles().isNotEmpty()) {
            RuntimeLog.record(host.context, "message batch rejected; reason=pending_incoming_voice")
            return false
        }
        val batch = messages.map { it.trim() }.filter(String::isNotBlank)
        if (batch.isEmpty() || batch.any { message -> message.any { it.code == 10 || it.code == 13 } }) {
            RuntimeLog.record(host.context, "message batch rejected; reason=invalid_list_payload")
            return false
        }
        val text = batch.joinToString(10.toChar().toString())
        return sendWithOneAutomaticRetry(
            expectedContact, expectedEventAnchor, allowPendingQiyu = sceneOverride == ReplyScene.QIYU,
        ) {
            sendOnce(
                text = text,
                expectedContact = expectedContact,
                inputTimeoutMs = inputTimeoutMs,
                onInputWritten = onInputWritten,
                onSendClick = onSendClick,
                idempotencyKey = idempotencyKey,
                sceneOverride = sceneOverride,
                expectedEventAnchor = expectedEventAnchor,
                preparedPieces = batch,
            )
        }
    }

    /** One bounded, durable retry shared by all chat entrypoints; never waits for manual confirmation. */
    private fun sendWithOneAutomaticRetry(
        expectedContact: String?,
        expectedEventAnchor: String?,
        allowPendingQiyu: Boolean = false,
        attempt: () -> Boolean,
    ): Boolean {
        if (attempt()) return true
        if (expectedContact.isNullOrBlank() || expectedEventAnchor == null || host.memoryDatabase == null) return false
        fun retryIsSafe(): Boolean = ReplyPipelinePolicy.shouldRetryIncompleteBatchInPlace(
            chatOpen = host.isRunning && host.isOnChat() && host.pendingIncomingVoiceBubbles().isEmpty() &&
                (allowPendingQiyu || !host.hasPendingQiyu()),
            contactStillExpected = host.hasConfirmedConversationName(expectedContact),
            incomingAnchorUnchanged = host.currentIncomingMessageKeys(expectedContact).joinToString(",") == expectedEventAnchor,
            completedAttempts = 1,
        )

        if (!retryIsSafe()) return false
        host.setNextStep("本批消息未全部确认，自动核对后补发一次", 1500)
        host.sleep(1500)
        if (!retryIsSafe()) {
            RuntimeLog.record(host.context, "message batch retry cancelled; reason=context_changed")
            return false
        }
        val retried = attempt()
        RuntimeLog.record(host.context, "message batch bounded retry finished; sent=$retried; attempts=2")
        return retried
    }

    private fun sendOnce(
        text: String,
        expectedContact: String? = null,
        inputTimeoutMs: Long? = null,
        onInputWritten: (String) -> Unit = {},
        onSendClick: () -> Unit = {},
        idempotencyKey: String? = null,
        sceneOverride: ReplyScene? = null,
        expectedEventAnchor: String? = null,
        preparedPieces: List<String>? = null,
    ): Boolean {
        if (!host.isOnChat()) {
            RuntimeLog.record(host.context, "message send rejected; reason=not_on_chat")
            return false
        }
        var pieces = preparedPieces?.toList() ?: host.splitReply(text)
        if (pieces.isEmpty()) return false
        val sendScene = sceneOverride ?: when {
            host.hasPendingQiyu() -> ReplyScene.QIYU
            host.currentScreen() == SoulScreen.SOUL_MATCH_CHAT -> ReplyScene.SOUL_MATCH
            else -> ReplyScene.CHAT
        }
        val sendThreadId = expectedContact?.let(host::memoryThreadId).orEmpty()
        val incomingEventKeys = expectedContact?.let(host::currentIncomingMessageKeys).orEmpty()
        val incomingEventAnchor = incomingEventKeys.joinToString(",")
        if (expectedEventAnchor != null && incomingEventAnchor != expectedEventAnchor) {
            RuntimeLog.record(host.context, "message send rejected; reason=stale_event_before_input")
            return false
        }
        val eventAnchor = incomingEventKeys.joinToString(",")
        val generatedSendKey = expectedContact?.let {
            ConversationIdentity.replySendKey(sendThreadId, sendScene.name, incomingEventKeys, text)
        }
        val durableSendKey = (idempotencyKey ?: generatedSendKey)?.takeIf { host.memoryDatabase != null }
        val batchKey = if (pieces.size > 1 && host.memoryDatabase != null && sendThreadId.isNotBlank()) {
            idempotencyKey ?: ConversationIdentity.replyBatchKey(sendThreadId, sendScene.name, incomingEventKeys, text)
        } else null

        fun expectedEventIsCurrent(): Boolean {
            if (expectedContact == null || expectedEventAnchor == null) return true
            return host.currentIncomingMessageKeys(expectedContact).joinToString(",") == expectedEventAnchor
        }
        if (!expectedEventIsCurrent()) {
            RuntimeLog.record(host.context, "message send rejected; reason=stale_event_before_reservation")
            return false
        }

        if (batchKey != null) {
            val storedBatch = host.memoryDatabase?.reserveReplyBatch(
                batchKey = batchKey,
                threadId = sendThreadId,
                scene = sendScene,
                eventAnchor = eventAnchor,
                messages = pieces,
            ) ?: return false
            when (storedBatch.state) {
                "COMPLETED" -> return expectedEventIsCurrent()
                "CANCELLED" -> return false
                else -> pieces = storedBatch.messages
            }
            if (pieces.isEmpty()) return false
        }

        val durableSendKeys: List<String?> = when {
            batchKey != null -> pieces.indices.map { ConversationIdentity.replySendPartKey(batchKey, it) }
            durableSendKey != null -> listOf(durableSendKey)
            else -> List(pieces.size) { null }
        }
        val reservations = pieces.mapIndexed { index, piece ->
            val key = durableSendKeys.getOrNull(index) ?: return@mapIndexed null
            host.memoryDatabase?.reserveSendAttempt(
                sendKey = key,
                threadId = sendThreadId,
                scene = sendScene,
                bodyHash = ConversationIdentity.digest(host.normalizeReply(piece)),
                eventAnchor = eventAnchor,
                outgoingBaseline = host.outgoingMessageCount(),
                bodyOccurrenceBaseline = host.outgoingOccurrenceCount(piece),
                batchKey = batchKey.orEmpty(),
                partIndex = index,
                partCount = pieces.size,
            )
        }
        val attemptId = System.nanoTime().toString(36)
        val startedAt = android.os.SystemClock.elapsedRealtime()
        RuntimeLog.record(
            host.context,
            "message send started; attemptId=$attemptId; parts=${pieces.size}; chars=${text.length}",
        )
        for ((i, piece) in pieces.withIndex()) {
            if (!expectedEventIsCurrent()) {
                RuntimeLog.record(host.context, "message batch interrupted; reason=incoming_changed; nextPart=${i + 1}")
                return false
            }
            val durablePartKey = durableSendKeys.getOrNull(i)
            val reservation = reservations.getOrNull(i)
            var retryAuthorized = false
            if (durablePartKey != null && reservation != null) {
                when (reservation.disposition) {
                    SendAttemptDisposition.ALREADY_CONFIRMED -> {
                        RuntimeLog.record(host.context, "message bubble skipped; reason=already_confirmed; part=${i + 1}")
                        continue
                    }
                    SendAttemptDisposition.EXHAUSTED -> {
                        // The single retry click was already consumed. Reconciliation above
                        // has had its final chance to detect a delayed outgoing bubble.
                        host.memoryDatabase?.markSendAttemptExhausted(durablePartKey)
                        RuntimeLog.record(
                            host.context,
                            "message send stopped; reason=retry_exhausted; part=${i + 1}",
                        )
                        return false
                    }
                    SendAttemptDisposition.UNCERTAIN -> {
                        if (reservation.bodyOccurrenceBaseline >= 0 &&
                            host.outgoingOccurrenceCount(piece) > reservation.bodyOccurrenceBaseline
                        ) {
                            host.memoryDatabase?.markSendAttemptConfirmed(durablePartKey)
                            continue
                        }
                        if (!expectedEventIsCurrent()) return false
                        if (reservation.bodyOccurrenceBaseline < 0 ||
                            host.memoryDatabase?.prepareSendAttemptRetry(durablePartKey) != true
                        ) {
                            host.memoryDatabase?.markSendAttemptExhausted(durablePartKey)
                            RuntimeLog.record(
                                host.context,
                                "message send stopped; reason=retry_unavailable_or_legacy_baseline; part=${i + 1}",
                            )
                            return false
                        }
                        retryAuthorized = true
                        RuntimeLog.record(
                            host.context,
                            "message send retry token consumed; part=${i + 1}",
                        )
                    }
                    SendAttemptDisposition.RETRY_READY -> {
                        if (reservation.bodyOccurrenceBaseline < 0) {
                            host.memoryDatabase?.markSendAttemptExhausted(durablePartKey)
                            return false
                        }
                        if (host.outgoingOccurrenceCount(piece) > reservation.bodyOccurrenceBaseline) {
                            host.memoryDatabase?.markSendAttemptConfirmed(durablePartKey)
                            continue
                        }
                        retryAuthorized = true
                    }
                    SendAttemptDisposition.READY -> {
                        host.memoryDatabase?.updateSendAttemptBaseline(
                            durablePartKey,
                            host.outgoingMessageCount(),
                            host.outgoingOccurrenceCount(piece),
                        )
                    }
                }
            }
            var inputReady = false
            val inputDeadline = System.currentTimeMillis() +
                (inputTimeoutMs ?: ReplyPipelinePolicy.MESSAGE_INPUT_TIMEOUT_MS)
            while (host.isRunning && host.isOnChat() && !inputReady) {
                if (expectedContact != null && !host.hasConfirmedConversationName(expectedContact)) return false
                if (!expectedEventIsCurrent()) {
                    RuntimeLog.record(host.context, "message input stopped; reason=incoming_changed; part=${i + 1}")
                    return false
                }
                if (System.currentTimeMillis() >= inputDeadline) {
                    RuntimeLog.record(host.context, "message input timed out; attemptId=$attemptId; part=${i + 1}")
                    return false
                }
                host.setNextStep("输入第 ${i + 1} 段回复")
                val input = host.findById(SoulAccessibilityIds.ID_INPUT_BOX)
                if (input == null) {
                    RuntimeLog.record(
                        host.context,
                        "message input missing; attemptId=$attemptId; part=${i + 1}",
                    )
                    host.setNextStep("等待输入框后重试", SoulAccessibilityTiming.SQUARE_RETRY_DELAY_MS)
                    host.sleep(SoulAccessibilityTiming.SQUARE_RETRY_DELAY_MS)
                    continue
                }
                host.tapNode(input)
                host.sleep(300)
                if (expectedContact != null && !host.hasConfirmedConversationName(expectedContact)) return false
                if (!host.setText(input, piece)) {
                    RuntimeLog.record(
                        host.context,
                        "message input injection failed; attemptId=$attemptId; part=${i + 1}",
                    )
                    host.setNextStep("输入失败，重新输入第 ${i + 1} 段", SoulAccessibilityTiming.SQUARE_RETRY_DELAY_MS)
                    host.sleep(SoulAccessibilityTiming.SQUARE_RETRY_DELAY_MS)
                    continue
                }
                onInputWritten(piece)
                inputReady = true
            }
            if (!inputReady) return false
            if (!expectedEventIsCurrent()) {
                // Clear only the exact draft injected by this batch; never erase unrelated user text.
                host.findById(SoulAccessibilityIds.ID_INPUT_BOX)?.let { input ->
                    if (host.textOf(input).trim() == piece.trim()) host.setText(input, "")
                }
                RuntimeLog.record(host.context, "message send rejected; reason=stale_event_after_input")
                return false
            }

            host.sleep(500)
            if (retryAuthorized && reservation != null &&
                host.outgoingOccurrenceCount(piece) > reservation.bodyOccurrenceBaseline
            ) {
                host.findById(SoulAccessibilityIds.ID_INPUT_BOX)?.let { host.setText(it, "") }
                if (durablePartKey != null) host.memoryDatabase?.markSendAttemptConfirmed(durablePartKey)
                RuntimeLog.record(
                    host.context,
                    "message bubble confirmed during retry recheck; part=${i + 1}",
                )
                continue
            }
            val beforeOutgoingCount = host.outgoingOccurrenceCount(piece)
            val beforeVisibleCount = host.visibleMessageOccurrenceCount(piece)
            val sendButton = host.findVisibleById(SoulAccessibilityIds.ID_SEND_BUTTON) ?: run {
                RuntimeLog.record(
                    host.context,
                    "message send button missing; attemptId=$attemptId; part=${i + 1}",
                )
                host.setNextStep("未找到发送按钮，重新检查", 5000)
                host.sleep(5000)
                return false
            }

            var sent = false
            var durableClickPerformed = false
            for (sendAttempt in 0 until (if (durablePartKey == null) 2 else 1)) {
                if (expectedContact != null && !host.hasConfirmedConversationName(expectedContact)) return false
                host.setNextStep(
                    if (sendAttempt == 0) "发送第 ${i + 1} 段回复"
                    else "上次点击未生效，再发送一次",
                )
                val currentButton = host.findVisibleById(SoulAccessibilityIds.ID_SEND_BUTTON) ?: break
                if (!expectedEventIsCurrent()) {
                    RuntimeLog.record(host.context, "message send rejected; reason=stale_event_before_click")
                    return false
                }
                if (durablePartKey != null) host.memoryDatabase?.markSendAttemptClicked(durablePartKey)
                val clickAccepted = host.tapNode(if (sendAttempt == 0) sendButton else currentButton)
                if (!clickAccepted) {
                    if (durablePartKey != null) host.memoryDatabase?.markSendAttemptClickRejected(durablePartKey)
                    break
                }
                onSendClick()
                if (durablePartKey != null) durableClickPerformed = true

                val confirmDeadline = System.currentTimeMillis() + 10_000L
                while (host.isRunning && host.isOnChat() && System.currentTimeMillis() < confirmDeadline) {
                    if (expectedContact != null && !host.hasConfirmedConversationName(expectedContact)) return false
                    if (host.outgoingOccurrenceCount(piece) > beforeOutgoingCount ||
                        (expectedContact == null && host.visibleMessageOccurrenceCount(piece) > beforeVisibleCount)
                    ) {
                        sent = true
                        break
                    }
                    val remaining = confirmDeadline - System.currentTimeMillis()
                    host.setNextStep("确认第 ${i + 1} 段已出现在聊天中", remaining)
                    host.sleep(500)
                }

                if (sent) {
                    if (durablePartKey != null) host.memoryDatabase?.markSendAttemptConfirmed(durablePartKey)
                    RuntimeLog.record(
                        host.context,
                        "message bubble confirmed; attemptId=$attemptId; part=${i + 1}; parts=${pieces.size}",
                    )
                    break
                }
                // Non-persisted legacy sends may retry only while the same text remains in the input.
                // Durable sends use the single persisted retry token on the next batch invocation.
                if (host.normalizeReply(host.textOf(host.findVisibleById(SoulAccessibilityIds.ID_INPUT_BOX))) != host.normalizeReply(piece)) break
            }
            if (!sent) {
                if (durablePartKey != null && durableClickPerformed) {
                    host.memoryDatabase?.markSendAttemptUncertain(durablePartKey)
                }
                RuntimeLog.record(
                    host.context,
                    "message send unconfirmed; attemptId=$attemptId; part=${i + 1}; durationMs=${android.os.SystemClock.elapsedRealtime() - startedAt}",
                )
                host.setNextStep("消息未确认，已用尽本条发送尝试", 1500)
                host.sleep(1500)
                return false
            }
            if (i < pieces.size - 1) {
                val nextPartDelay = host.random.nextLong(2000, 5000)
                host.setNextStep("发送第 " + (i + 2) + " 段回复", nextPartDelay)
                host.sleep(nextPartDelay)
            }
        }
        if (batchKey != null) host.memoryDatabase?.markReplyBatchCompleted(batchKey)
        RuntimeLog.record(
            host.context,
            "message send confirmed; attemptId=$attemptId; parts=${pieces.size}; durationMs=${android.os.SystemClock.elapsedRealtime() - startedAt}",
        )
        return true
    }

    // ===== 读聊天消息（仅聊天界面） =====
}
