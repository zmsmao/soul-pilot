package com.soulbot.app.conversation.runtime

import android.content.Context
import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import com.soulbot.app.accessibility.*
import com.soulbot.app.data.*
import com.soulbot.app.logging.RuntimeLog
import com.soulbot.app.logging.DiagnosticIdentity
import com.soulbot.app.conversation.*
import com.soulbot.app.model.ReplyPreferencePrompt
import com.soulbot.app.conversation.context.ContextFragment
import com.soulbot.app.conversation.context.PersonaContextProvider
import com.soulbot.app.conversation.context.ContactMemoryContextProvider
import com.soulbot.app.conversation.memory.ContactMemoryExtractionScheduler
import com.soulbot.app.queue.MessageDeliveryQueue
import com.soulbot.app.queue.MessageQueuePolicy
import com.soulbot.app.queue.MessageQueueState
import com.soulbot.app.queue.QueueAdmissionPolicy

internal interface SoulConversationContextHost {
    val context: Context
    val learningDatabase: ChatLearningDatabase?
    val memoryDatabase: ConversationMemoryDatabase?
    val replyReplayDatabase: ReplyReplayDatabase?
    fun currentIncomingMessageKeys(contactName: String): List<String>
    fun outgoingMessageCount(): Int
    fun openingFingerprint(reply: String, context: OpeningContext): OpeningFingerprint
    fun isOnChat(): Boolean
    fun isExpectedConversation(contactName: String): Boolean
    fun readThread(): List<Pair<String, String>>
    fun findVisibleById(id: String): AccessibilityNodeInfo?
    fun findByIds(id: String): List<AccessibilityNodeInfo>
    fun isVisibleOnScreen(node: AccessibilityNodeInfo): Boolean
    fun rect(node: AccessibilityNodeInfo): Rect
    fun activeWindowRegion(): UiRegion
    fun screenHeight(): Int
}

internal class SoulConversationContextManager(private val host: SoulConversationContextHost) {
    private val deliveryQueue by lazy(LazyThreadSafetyMode.NONE) { MessageDeliveryQueue(host.context) }
    fun unseenIncomingEvents(
        contactName: String,
        thread: List<Pair<String, String>>,
        tracker: ConversationSeenTracker,
        pendingCount: Int,
        scene: ReplyScene = ReplyScene.CHAT,
    ): List<ConversationIncomingEvent> {
        if (ConversationRowPolicy.isPlatformNotice(contactName)) {
            RuntimeLog.record(
                host.context,
                "inbox event capture skipped; reason=platform_notice; displayName=$contactName",
            )
            return emptyList()
        }
        val incomingTexts = thread.filter { it.first == "in" }.map { it.second }
        val eventKeys = host.currentIncomingMessageKeys(contactName)
        val events = MessageQueuePolicy.alignIncoming(incomingTexts, eventKeys)
        val threadId = memoryThreadId(contactName)

        // Existing queued events that now have a following outgoing message are acknowledged
        // before filtering the still-unanswered tail. This uses the full aligned snapshot,
        // but only for reconciliation; historical messages are never newly enqueued.
        val lastOutgoingIndex = thread.indexOfLast { it.first == "out" }
        if (lastOutgoingIndex >= 0) {
            val answeredIncomingCount = thread.take(lastOutgoingIndex).count { it.first == "in" }
            deliveryQueue.markManuallyHandledIfPending(
                threadId,
                events.take(answeredIncomingCount).map { it.key },
            )
        }

        val admission = QueueAdmissionPolicy.filter(
            displayName = contactName,
            incoming = events,
            pendingCount = pendingCount,
        )
        if (admission.rejected.isNotEmpty()) {
            RuntimeLog.record(
                host.context,
                "queue admission filtered; contactId=${DiagnosticIdentity.contactId(host.context, contactName)}; " +
                    admission.rejected.entries.joinToString(",") { "${it.key.name}=${it.value}" } +
                    "; accepted=${admission.accepted.size}",
            )
        }
        if (admission.accepted.isNotEmpty()) {
            deliveryQueue.enqueueActionableEvents(
                threadId = threadId,
                contactId = DiagnosticIdentity.contactId(host.context, contactName),
                displayName = contactName,
                scene = scene.name,
                events = admission.accepted,
            )
        }
        // Reconcile the crash window where the send ledger was confirmed but queue ACK was not.
        val confirmedKeys = host.memoryDatabase?.confirmedMessageKeys(threadId).orEmpty()
        deliveryQueue.markConfirmedKeys(threadId, confirmedKeys)
        // The durable ledger is authoritative for claimed events. Applying the volatile
        // seen tracker here would suppress an event that the user explicitly unsnoozed
        // or manually requeued from the inbox during the same service session.
        val claimed = deliveryQueue.claimPending(threadId, scene.name)
        val explicitlyRetried = claimed
            .filter { it.lastError == "manual_retry_from_inbox" }
            .map { it.key }
            .toSet()
        if (explicitlyRetried.isNotEmpty()) {
            host.memoryDatabase?.resetUncertainSendAttemptsForEvents(
                threadId = threadId,
                eventKeys = explicitlyRetried,
                outgoingBaseline = host.outgoingMessageCount(),
            )
        }
        return claimed.map { ConversationIncomingEvent(it.key, it.text) }
    }

    fun updateQueueEvents(
        contactName: String,
        eventKeys: List<String>,
        state: MessageQueueState,
        reason: String = "",
    ) {
        if (eventKeys.isEmpty()) return
        deliveryQueue.updateEvents(memoryThreadId(contactName), eventKeys, state, reason)
    }

    fun retryQueueEvents(
        contactName: String,
        eventKeys: List<String>,
        reason: String,
        retryDelayOverrideMs: Long? = null,
    ) {
        if (eventKeys.isEmpty()) return
        deliveryQueue.retryEvents(
            threadId = memoryThreadId(contactName),
            eventKeys = eventKeys,
            error = reason,
            maxAttempts = MessageQueuePolicy.MAX_AUTOMATIC_RETRIES,
            retryDelayOverrideMs = retryDelayOverrideMs,
        )
    }

    fun maxQueueEventAttemptCount(contactName: String, eventKeys: List<String>): Int =
        deliveryQueue.maxAttemptCount(memoryThreadId(contactName), eventKeys)

    fun currentNativeSoulUserId(): String? {
        if (!host.isOnChat()) return null
        var node = host.findVisibleById(SoulAccessibilityIds.ID_PROFILE_NAME)
            ?: host.findByIds(SoulAccessibilityIds.ID_GENERIC_TITLE).filter(host::isVisibleOnScreen)
                .firstOrNull { host.rect(it).bottom <= host.activeWindowRegion().top + host.screenHeight() / 5 }
        repeat(3) {
            if (node != null) {
                SoulAccessibilityIdentity.userId(node)?.let { return it }
                node = runCatching { node?.parent }.getOrNull()
            }
        }
        return null
    }

    fun memoryThreadId(contactName: String): String =
        ConversationIdentity.threadId(
            currentNativeSoulUserId(),
            DiagnosticIdentity.contactId(host.context, contactName),
        )

    private fun scheduleContactMemoryExtraction(threadId: String, scene: ReplyScene) {
        if (!Prefs.getContactMemoryExtractionEnabled(host.context)) return
        val entries = host.memoryDatabase?.contactEntries(threadId, 120).orEmpty()
            .filter { it.scene == scene.name && it.role == "in" }
        if (entries.isNotEmpty()) {
            ContactMemoryExtractionScheduler.enqueue(
                host.context, threadId, scene.name, entries,
            )
        }
    }

    fun contextFragments(
        contactName: String,
        latestMessage: String,
        scene: ReplyScene = ReplyScene.CHAT,
        includeMemory: Boolean = true,
        styleQuery: String = latestMessage,
        excludeContextKey: String = "",
    ): List<ContextFragment> {
        val threadId = memoryThreadId(contactName)
        return PersonaContextProvider.fragments(
            context = host.context,
            profile = Prefs.getSelfProfile(host.context),
            learningDatabase = host.learningDatabase,
            replyReplayDatabase = host.replyReplayDatabase,
            query = styleQuery,
            scene = scene,
            excludeContextKey = excludeContextKey,
        ) + ContactMemoryContextProvider.fragments(
            learningDatabase = host.learningDatabase,
            memoryDatabase = host.memoryDatabase,
            threadId = threadId,
            scene = scene,
            latestMessage = latestMessage,
            includeMemory = includeMemory && Prefs.getContactMemoryEnabled(host.context),
        )
    }

    /** Compatibility renderer for non-chat call sites; chat generation uses ContextBuilder directly. */
    fun personalizationContext(
        contactName: String,
        latestMessage: String,
        scene: ReplyScene = ReplyScene.CHAT,
        includeMemory: Boolean = true,
        styleQuery: String = latestMessage,
        excludeContextKey: String = "",
    ): String = contextFragments(
        contactName, latestMessage, scene, includeMemory, styleQuery, excludeContextKey,
    ).sortedBy { it.order }.joinToString("") { it.content }

    fun learnFromManualReplies(
        contactName: String,
        thread: List<Pair<String, String>>,
        scene: ReplyScene = ReplyScene.CHAT,
    ) {
        val threadId = memoryThreadId(contactName)
        runCatching {
            host.memoryDatabase?.syncVisibleThread(contactName, thread, threadId, scene)
            host.memoryDatabase?.updateConversationState(threadId, scene, thread)
        }.onFailure { error ->
            RuntimeLog.record(
                host.context,
                "conversation memory sync failed; contactId=${DiagnosticIdentity.contactId(host.context, contactName)}",
                error,
            )
        }
        scheduleContactMemoryExtraction(threadId, scene)
        val db = host.learningDatabase ?: return
        // A previous run may have sent only part of a persisted batch. Mark all
        // intended bubbles as automated before extracting any manual style samples.
        host.memoryDatabase?.confirmedBatchMessages(threadId, scene)
            ?.forEach { db.recordAutomatedReply(threadId, it) }
        host.memoryDatabase?.pendingReplyBatch(threadId, scene)?.messages
            ?.forEach { db.recordAutomatedReply(threadId, it) }
        val manualSamples = ManualStyleLearner.extract(thread, scene) { reply ->
            db.isAutomatedReply(threadId, reply)
        }
        if (Prefs.getStyleLearningEnabled(host.context)) {
            manualSamples.forEach { db.recordManualSample(it.theirMessage, it.myMessage, it.scene) }
        }
        if (Prefs.getContactMemoryEnabled(host.context)) {
            manualSamples.forEach { db.recordContactMemory(threadId, it.theirMessage) }
        }
    }

    fun pendingReplyBatch(contactName: String, scene: ReplyScene = ReplyScene.CHAT) =
        host.memoryDatabase?.pendingReplyBatch(memoryThreadId(contactName), scene)

    fun cancelPendingReplyBatch(
        contactName: String,
        eventAnchor: String,
        scene: ReplyScene = ReplyScene.CHAT,
    ) {
        host.memoryDatabase?.cancelPendingReplyBatch(memoryThreadId(contactName), scene, eventAnchor)
    }

    /** Record each sent bubble independently so future context preserves real chat rhythm. */
    fun recordAutomatedInteraction(
        contactName: String,
        incomingMessages: List<String>,
        replies: List<String>,
        scene: ReplyScene = ReplyScene.CHAT,
    ) {
        val cleanReplies = replies.map(String::trim).filter(String::isNotBlank)
        if (cleanReplies.isEmpty()) return
        val threadId = memoryThreadId(contactName)
        runCatching {
            val canReadCurrentThread = host.isOnChat() && host.isExpectedConversation(contactName)
            val visibleThread = if (canReadCurrentThread) host.readThread() else emptyList()
            val visibleOutgoingTail = visibleThread.asReversed()
                .takeWhile { it.first == "out" }
                .asReversed()
                .map { it.second }
            val representedPrefixCount = (minOf(visibleOutgoingTail.size, cleanReplies.size) downTo 1)
                .firstOrNull { count ->
                    visibleOutgoingTail.takeLast(count).map(::comparableText) ==
                        cleanReplies.take(count).map(::comparableText)
                } ?: 0

            if (visibleThread.isNotEmpty()) {
                // Sync the actual UI transcript first. Record only bubbles that the
                // accessibility snapshot has not yet exposed, preserving their order.
                host.memoryDatabase?.syncVisibleThread(contactName, visibleThread, threadId, scene)
            }
            val missingReplies = cleanReplies.drop(representedPrefixCount)
            missingReplies.forEach { reply ->
                host.memoryDatabase?.recordMessage(contactName, "out", reply, threadId, scene)
            }
            val stateThread = if (visibleThread.isNotEmpty()) {
                visibleThread + missingReplies.map { "out" to it }
            } else {
                emptyList()
            }
            if (stateThread.isNotEmpty()) {
                host.memoryDatabase?.updateConversationState(threadId, scene, stateThread)
            }
        }.onFailure { error ->
            RuntimeLog.record(
                host.context,
                "conversation memory write failed; contactId=${DiagnosticIdentity.contactId(host.context, contactName)}",
                error,
            )
        }
        scheduleContactMemoryExtraction(threadId, scene)
        val db = host.learningDatabase ?: return
        cleanReplies.forEach { reply ->
            db.recordAutomatedReply(threadId, reply)
            db.recordQualityEvent(contactName, reply, true, "sent")
        }
        if (Prefs.getContactMemoryEnabled(host.context)) {
            incomingMessages.takeLast(3).forEach { db.recordContactMemory(threadId, it) }
        }
    }

    fun recordAutomatedInteraction(
        contactName: String,
        incomingMessages: List<String>,
        reply: String,
        opening: OpeningContext? = null,
        scene: ReplyScene = opening?.scene ?: ReplyScene.CHAT,
    ) {
        if (opening == null) {
            recordAutomatedInteraction(contactName, incomingMessages, listOf(reply), scene)
            return
        }
        val threadId = memoryThreadId(contactName)
        runCatching {
            host.memoryDatabase?.recordMessage(contactName, "out", reply, threadId, scene)
            if (host.isOnChat() && host.isExpectedConversation(contactName)) {
                val visibleThread = host.readThread()
                host.memoryDatabase?.syncVisibleThread(contactName, visibleThread, threadId, scene)
                host.memoryDatabase?.updateConversationState(threadId, scene, visibleThread)
            }
        }.onFailure { error ->
            RuntimeLog.record(
                host.context,
                "conversation memory write failed; contactId=${DiagnosticIdentity.contactId(host.context, contactName)}",
                error,
            )
        }
        if (opening == null) scheduleContactMemoryExtraction(threadId, scene)
        val db = host.learningDatabase ?: return
        if (opening != null) {
            runCatching {
                db.recordSentOpening(opening.scene, host.openingFingerprint(reply, opening))
            }.onFailure { error ->
                RuntimeLog.record(host.context, "sent opening pattern write failed", error)
            }
        }
        // Always mark automated text, even when learning is disabled, so it can
        // never be mistaken for a human-written sample after learning is enabled.
        db.recordAutomatedReply(threadId, reply)
        db.recordQualityEvent(contactName, reply, true, "sent")
        // A system match reason/profile is not an incoming chat message.
        if (opening == null && Prefs.getContactMemoryEnabled(host.context)) {
            incomingMessages.takeLast(3).forEach { db.recordContactMemory(threadId, it) }
        }
    }

    /** Persist Qiyu opening batches bubble-by-bubble while keeping one batch fingerprint. */
    fun recordAutomatedInteraction(
        contactName: String,
        incomingMessages: List<String>,
        replies: List<String>,
        opening: OpeningContext?,
        scene: ReplyScene,
    ) {
        if (opening == null) {
            recordAutomatedInteraction(contactName, incomingMessages, replies, scene)
            return
        }
        val cleanReplies = replies.map(String::trim).filter(String::isNotBlank)
        if (cleanReplies.isEmpty()) return
        val threadId = memoryThreadId(contactName)
        runCatching {
            val visibleThread = if (host.isOnChat() && host.isExpectedConversation(contactName)) {
                host.readThread()
            } else emptyList()
            val visibleOutgoingTail = visibleThread.asReversed()
                .takeWhile { it.first == "out" }
                .asReversed()
                .map { it.second }
            val representedPrefixCount = (minOf(visibleOutgoingTail.size, cleanReplies.size) downTo 1)
                .firstOrNull { count ->
                    visibleOutgoingTail.takeLast(count).map(::comparableText) ==
                        cleanReplies.take(count).map(::comparableText)
                } ?: 0
            if (visibleThread.isNotEmpty()) {
                host.memoryDatabase?.syncVisibleThread(contactName, visibleThread, threadId, scene)
            }
            val missingReplies = cleanReplies.drop(representedPrefixCount)
            missingReplies.forEach { reply ->
                host.memoryDatabase?.recordMessage(contactName, "out", reply, threadId, scene)
            }
            if (visibleThread.isNotEmpty()) {
                host.memoryDatabase?.updateConversationState(
                    threadId, scene, visibleThread + missingReplies.map { "out" to it },
                )
            }
        }.onFailure { error ->
            RuntimeLog.record(
                host.context,
                "conversation memory write failed; contactId=${DiagnosticIdentity.contactId(host.context, contactName)}",
                error,
            )
        }
        val db = host.learningDatabase ?: return
        val combined = cleanReplies.joinToString("\n")
        runCatching {
            db.recordSentOpening(opening.scene, host.openingFingerprint(combined, opening))
        }.onFailure { error ->
            RuntimeLog.record(host.context, "sent opening pattern write failed", error)
        }
        cleanReplies.forEach { reply ->
            db.recordAutomatedReply(threadId, reply)
            db.recordQualityEvent(contactName, reply, true, "sent")
        }
    }

}
