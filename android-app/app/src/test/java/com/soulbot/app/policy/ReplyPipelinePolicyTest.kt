package com.soulbot.app.policy
import com.soulbot.app.*
import com.soulbot.app.accessibility.*
import com.soulbot.app.app.*
import com.soulbot.app.automation.*
import com.soulbot.app.conversation.*
import com.soulbot.app.data.*
import com.soulbot.app.diagnostics.*
import com.soulbot.app.model.*
import com.soulbot.app.policy.*
import com.soulbot.app.workflow.greeting.*
import com.soulbot.app.workflow.match.*
import com.soulbot.app.workflow.privatechat.*
import com.soulbot.app.workflow.qiyu.*
import com.soulbot.app.workflow.square.*

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplyPipelinePolicyTest {
    @Test
    fun stageDeadlinesRespectOverallBudgetAndStageCaps() {
        assertEquals(15_000L, ReplyPipelinePolicy.stageDeadline(0, 90_000, ReplyPipelinePolicy.ANALYZER_BUDGET_MS))
        assertEquals(50_000L, ReplyPipelinePolicy.stageDeadline(15_000, 90_000, ReplyPipelinePolicy.WRITER_BUDGET_MS))
        assertEquals(90_000L, ReplyPipelinePolicy.stageDeadline(80_000, 90_000, ReplyPipelinePolicy.REVIEWER_BUDGET_MS))
        assertEquals(83_000L, ReplyPipelinePolicy.stageDeadline(80_000, 83_000, ReplyPipelinePolicy.REVIEWER_BUDGET_MS))
    }

    @Test
    fun everyMultiBubbleReplyRequiresSemanticReviewEvenForSimpleTurns() {
        assertEquals(false, ReplyPipelinePolicy.requiresSemanticReview(ReplyGenerationDepth.SINGLE, 1))
        assertEquals(true, ReplyPipelinePolicy.requiresSemanticReview(ReplyGenerationDepth.SINGLE, 2))
        assertEquals(true, ReplyPipelinePolicy.requiresSemanticReview(ReplyGenerationDepth.REVIEW, 1))
        assertEquals(true, ReplyPipelinePolicy.requiresSemanticReview(ReplyGenerationDepth.ANALYZE_AND_REVIEW, 1))
    }

    @Test
    fun firstGreetingReplyIsSingleMessageWithoutChangingNormalChatLimit() {
        assertNull(ReplyPipelinePolicy.messageCountValidationError(1, 1))
        assertNotNull(ReplyPipelinePolicy.messageCountValidationError(2, 1))
        assertNull(ReplyPipelinePolicy.messageCountValidationError(5, 5))
        assertNotNull(ReplyPipelinePolicy.messageCountValidationError(1, 0))
        assertNotNull(ReplyPipelinePolicy.messageCountValidationError(6, 5))

        assertTrue(ReplyPipelinePolicy.replyOutputInstructions(1).contains("恰好 1 条"))
        assertTrue(ReplyPipelinePolicy.replyOutputCorrection(1).contains("恰好包含 1 条"))
        assertTrue(ReplyPipelinePolicy.reviewInstructions(1).contains("恰好 1 条"))

        val normalPrompt = ReplyPipelinePolicy.replyOutputInstructions()
        assertTrue(normalPrompt.contains("1 到 5 条"))
        assertTrue(normalPrompt.contains("2 到 3 条"))
        assertTrue(ReplyPipelinePolicy.reviewInstructions().contains("1 到 5 条"))
    }

    @Test
    fun firstContactLimitDependsOnConversationHistory() {
        assertEquals(1, ReplyPipelinePolicy.maxMessagesForContact(hasConversationHistory = false))
        assertEquals(
            ReplyPipelinePolicy.MAX_REPLY_MESSAGES,
            ReplyPipelinePolicy.maxMessagesForContact(hasConversationHistory = true),
        )
    }

    @Test
    fun simpleDirectQuestionUsesOneGenerationCall() {
        assertEquals(
            ReplyGenerationDepth.SINGLE,
            ReplyPipelinePolicy.classify(
                listOf("in" to "做什么工作的？"),
                listOf("做什么工作的？"),
                false,
            ),
        )
    }

    @Test
    fun changedIncomingContextMayBeReprocessedOnlyOnce() {
        assertEquals(1, ReplyPipelinePolicy.MAX_NEW_MESSAGE_REPROCESSES)
        assertEquals(2, ReplyPipelinePolicy.MAX_CONVERSATION_PROCESSING_CYCLES)
        assertEquals(15_000L, ReplyPipelinePolicy.MESSAGE_INPUT_TIMEOUT_MS)
        assertTrue(ReplyPipelinePolicy.mayReprocessAfterIncomingChange(0))
        assertFalse(ReplyPipelinePolicy.mayReprocessAfterIncomingChange(1))
        assertFalse(ReplyPipelinePolicy.mayReprocessAfterIncomingChange(2))
    }

    @Test
    fun incompleteBatchAllowsExactlyOneRetryOnlyInTheSameChat() {
        assertEquals(2, ReplyPipelinePolicy.MAX_IN_PLACE_BATCH_SEND_ATTEMPTS)
        assertTrue(
            ReplyPipelinePolicy.shouldRetryIncompleteBatchInPlace(
                chatOpen = true,
                contactStillExpected = true,
                incomingAnchorUnchanged = true,
                completedAttempts = 1,
            ),
        )
        assertFalse(
            ReplyPipelinePolicy.shouldRetryIncompleteBatchInPlace(
                chatOpen = true,
                contactStillExpected = true,
                incomingAnchorUnchanged = true,
                completedAttempts = 2,
            ),
        )
        assertFalse(
            ReplyPipelinePolicy.shouldRetryIncompleteBatchInPlace(
                chatOpen = true,
                contactStillExpected = true,
                incomingAnchorUnchanged = false,
                completedAttempts = 1,
            ),
        )
        assertFalse(
            ReplyPipelinePolicy.shouldRetryIncompleteBatchInPlace(
                chatOpen = false,
                contactStillExpected = true,
                incomingAnchorUnchanged = true,
                completedAttempts = 1,
            ),
        )
        assertFalse(
            ReplyPipelinePolicy.shouldRetryIncompleteBatchInPlace(
                chatOpen = true,
                contactStillExpected = false,
                incomingAnchorUnchanged = true,
                completedAttempts = 1,
            ),
        )
    }

    @Test
    fun contextualShortReplyUsesReviewer() {
        assertEquals(
            ReplyGenerationDepth.REVIEW,
            ReplyPipelinePolicy.classify(
                listOf("in" to "我今天去爬山了", "out" to "去哪座山", "in" to "就上次说的那座"),
                listOf("就上次说的那座"),
                true,
            ),
        )
    }

    @Test
    fun explicitStopContactMessagesUseAnalyzerAndReviewer() {
        for (message in listOf(
            "别再联系我了",
            "以后不要再给我发消息",
            "我不想继续聊了",
            "请不要再打扰我",
            "到此为止吧",
        )) {
            assertEquals(
                ReplyGenerationDepth.ANALYZE_AND_REVIEW,
                ReplyPipelinePolicy.classify(
                    listOf("in" to message),
                    listOf(message),
                    false,
                ),
            )
        }
    }

    @Test
    fun emotionalAndRelationshipTurnsUseAnalyzerAndReviewer() {
        for (message in listOf("我有点委屈，不知道怎么说", "其实我有点想见你")) {
            assertEquals(
                ReplyGenerationDepth.ANALYZE_AND_REVIEW,
                ReplyPipelinePolicy.classify(listOf("in" to message), listOf(message), false),
            )
        }
    }

    @Test
    fun analyzerParserBoundsConfidenceAndFacts() {
        val result = ReplyPipelinePolicy.parseAnalysis(
            """{"intent":"询问工作","emotion":"neutral","reply_goal":"自然回答","reply_action":"answer","relationship_signal":"none","signal_confidence":1.8,"facts_to_use":["互联网行业","软件研发"]}""",
        )
        assertNotNull(result)
        assertEquals("询问工作", result!!.intent)
        assertEquals(1.0, result.signalConfidence, 0.0)
        assertEquals(listOf("互联网行业", "软件研发"), result.factsToUse)
        assertTrue(result.toPromptContext().contains("不能超越原始对话证据"))
    }

    @Test
    fun parserHandlesEscapedCharactersAndNestedJsonValues() {
        val parsed = ReplyPipelinePolicy.parseAnalysis(
            """{"intent":"问\"工作\"","emotion":"neutral","context_anchor":"A\nB","reply_goal":"自然回答","reply_action":"answer","relationship_signal":"none","signal_confidence":0.7,"facts_to_use":["事实一","事实\u4e8c"],"extra":{"unused":[1,true,null]}}""",
        )
        assertNotNull(parsed)
        assertEquals("问\"工作\"", parsed!!.intent)
        assertEquals("A\nB", parsed.contextAnchor)
        assertEquals(listOf("事实一", "事实二"), parsed.factsToUse)
    }

    @Test
    fun analyzerRejectsMissingIntentAndMalformedJson() {
        assertNull(ReplyPipelinePolicy.parseAnalysis("""{"emotion":"unknown"}"""))
        assertNull(ReplyPipelinePolicy.parseAnalysis("not json"))
    }

    @Test
    fun generatedRepliesMustBeOneToFiveActionLabelledShortMessages() {
        assertEquals(
            listOf(
                ReplyBubble(ReplyMessageAction.REACT, "哈哈这个我没想到😂"),
                ReplyBubble(ReplyMessageAction.ASK, "你一直都喜欢这个吗"),
            ),
            ReplyPipelinePolicy.parseReplyBubbles(
                """{"messages":[{"action":"react","text":"哈哈这个我没想到😂"},{"action":"ask","text":"你一直都喜欢这个吗"}]}""",
            ),
        )
        assertEquals(
            listOf(ReplyBubble(ReplyMessageAction.REACT, "嗯嗯")),
            ReplyPipelinePolicy.parseReplyBubbles("""{"messages":[{"action":"react","text":"嗯嗯"}]}"""),
        )
        assertNull(ReplyPipelinePolicy.parseReplyBubbles("""{"text":"这是一整段回复"}"""))
        assertNull(ReplyPipelinePolicy.parseReplyBubbles("""{"messages":[]}"""))
        assertNull(ReplyPipelinePolicy.parseReplyBubbles("""{"messages":["只有文本，没有动作标签"]}"""))
        assertNull(
            ReplyPipelinePolicy.parseReplyBubbles(
                """{"messages":[{"action":"react","text":"一"},{"action":"answer","text":"二"},{"action":"share","text":"三"},{"action":"banter","text":"四"},{"action":"ask","text":"五"},{"action":"close","text":"六"}]}""",
            ),
        )
        assertNull(
            ReplyPipelinePolicy.parseReplyBubbles(
                """{"messages":[{"action":"unknown","text":"无效动作"}]}""",
            ),
        )
        assertNull(
            ReplyPipelinePolicy.parseReplyBubbles(
                """{"messages":[{"action":"answer","text":"超长句子超长句子超长句子超长句子超长句子"}]}""",
            ),
        )
        assertNull(
            ReplyPipelinePolicy.parseReplyBubbles(
                """{"messages":[{"action":"react","text":"重复句子"},{"action":"share","text":"重复句子"}]}""",
            ),
        )
    }

    @Test
    fun exactlyTwelveUnicodeCodePointsAreAllowedIncludingEmoji() {
        assertEquals(
            listOf(ReplyBubble(ReplyMessageAction.ANSWER, "12345678901😂")),
            ReplyPipelinePolicy.parseReplyBubbles(
                """{"messages":[{"action":"answer","text":"12345678901😂"}]}""",
            ),
        )
        assertNull(
            ReplyPipelinePolicy.parseReplyBubbles(
                """{"messages":[{"action":"answer","text":"123456789012😂"}]}""",
            ),
        )
    }

    @Test
    fun semanticActionValidationKeepsQuestionAndCloseAtTheEnd() {
        assertNull(
            ReplyPipelinePolicy.replyBubblesValidationError(
                listOf(
                    ReplyBubble(ReplyMessageAction.REACT, "这也太巧了"),
                    ReplyBubble(ReplyMessageAction.ASK, "你们常去吗"),
                ),
            ),
        )
        assertTrue(
            ReplyPipelinePolicy.replyBubblesValidationError(
                listOf(
                    ReplyBubble(ReplyMessageAction.ASK, "你们常去吗"),
                    ReplyBubble(ReplyMessageAction.SHARE, "我也想去"),
                ),
            )!!.contains("最后"),
        )
        assertTrue(
            ReplyPipelinePolicy.replyBubblesValidationError(
                listOf(
                    ReplyBubble(ReplyMessageAction.CLOSE, "那先这样"),
                    ReplyBubble(ReplyMessageAction.REACT, "哈哈"),
                ),
            )!!.contains("最后"),
        )
        assertTrue(
            ReplyPipelinePolicy.replyBubblesValidationError(
                listOf(
                    ReplyBubble(ReplyMessageAction.ASK, "去哪呀"),
                    ReplyBubble(ReplyMessageAction.ASK, "和谁去的"),
                ),
            )!!.contains("一个"),
        )
    }

    @Test
    fun replyMessageValidatorCountsUnicodeCodePointsAndRejectsMultilineBubbles() {
        assertEquals(null, ReplyPipelinePolicy.replyMessagesValidationError(listOf("刚看到😂")))
        assertTrue(
            ReplyPipelinePolicy.replyMessagesValidationError(
                listOf("1234567890123"),
            )!!.contains("超过"),
        )
        assertTrue(
            ReplyPipelinePolicy.replyMessagesValidationError(
                listOf("第一行\n第二行"),
            )!!.contains("一个气泡"),
        )
    }

    @Test
    fun chatBubbleInstructionsModelConversationMovesBeforeChoosingBubbleCount() {
        val writer = ReplyPipelinePolicy.replyOutputInstructions()
        val reviewer = ReplyPipelinePolicy.reviewInstructions()

        assertTrue(writer.contains("先理解对方这轮真正说了什么"))
        assertTrue(writer.contains("最后才决定发几个气泡"))
        assertTrue(writer.contains("彼此独立"))
        assertTrue(writer.contains("每个 messages 元素必须同时包含 action 和 text"))
        assertTrue(writer.contains("一个简单反应、直接答案或收尾通常只发 1 条"))
        assertTrue(writer.contains("不要求每轮都提问"))
        assertTrue(reviewer.contains("每个气泡是否各自承担清楚且不同的表达动作"))
        assertTrue(reviewer.contains("同义重复"))
        assertTrue(reviewer.contains("不为凑数补话"))
    }

    @Test
    fun writerReviewerAndRepairHintShareTheSameHardCharacterLimit() {
        val expected = "每条最多 " + ReplyPipelinePolicy.MAX_MESSAGE_CODE_POINTS + " 个 Unicode 字符"
        assertTrue(ReplyPipelinePolicy.replyOutputInstructions().contains(expected))
        assertTrue(ReplyPipelinePolicy.reviewInstructions().contains(expected))
        assertTrue(ReplyPipelinePolicy.replyOutputCorrection().contains(expected))
    }

    @Test
    fun reviewerRewritesStructuredActionLabelledBubbles() {
        val rewrite = ReplyPipelinePolicy.parseReview(
            """{"decision":"rewrite","issues":["MERGE_BUBBLES"],"final_bubbles":[{"action":"react","text":"这点确实挺有意思"},{"action":"ask","text":"你平时也会吗😂"}]}""",
        )
        assertEquals(
            listOf(
                ReplyBubble(ReplyMessageAction.REACT, "这点确实挺有意思"),
                ReplyBubble(ReplyMessageAction.ASK, "你平时也会吗😂"),
            ),
            rewrite?.finalBubbles,
        )
        assertNull(
            ReplyPipelinePolicy.parseReview(
                """{"decision":"rewrite","issues":["TOO_LONG"],"final_bubbles":[{"action":"answer","text":"超长句子超长句子超长句子超长句子超长句子"}]}""",
            ),
        )
        assertNull(
            ReplyPipelinePolicy.parseReview(
                """{"decision":"rewrite","final_bubbles":[{"action":"bad","text":"无效动作"}]}""",
            ),
        )
    }

    @Test
    fun reviewerDoesNotAutomaticallyEraseTimeFrameOrPushPullStrategies() {
        val instructions = ReplyPipelinePolicy.reviewInstructions()
        assertTrue(instructions.contains("假性时间框架与 Push-Pull 是允许选择的策略"))
        assertTrue(instructions.contains("策略按场景选择，不是每轮必用"))
        assertTrue(instructions.contains("轻量时间框架是例外"))
    }

    @Test
    fun reviewerSkipMapsToTerminalNoReplyInsteadOfGenerationFailure() {
        val skip = ReplyPipelinePolicy.parseReview(
            """{"decision":"skip","issues":["EXPLICIT_STOP"]}""",
        )
        val terminal = ReplyPipelinePolicy.noReplyRequiredResult(skip)

        assertEquals(
            ChatReplyGenerationResult.NoReplyRequired("EXPLICIT_STOP"),
            terminal,
        )
        assertNull(ReplyPipelinePolicy.noReplyRequiredResult(null))
        assertNull(
            ReplyPipelinePolicy.noReplyRequiredResult(
                ReplyPipelinePolicy.parseReview("""{"decision":"pass","issues":[]}"""),
            ),
        )
    }

    @Test
    fun reviewerParsesPassRewriteAndSkip() {
        val pass = ReplyPipelinePolicy.parseReview("""{"decision":"pass","issues":[]}""")
        val rewrite = ReplyPipelinePolicy.parseReview(
            """{"decision":"rewrite","issues":["TOO_FORMAL"],"final_bubbles":[{"action":"answer","text":"互联网行业"},{"action":"share","text":"平时做研发比较多哈哈"}]}""",
        )
        val skip = ReplyPipelinePolicy.parseReview("""{"decision":"skip","issues":["EXPLICIT_STOP"]}""")
        assertEquals(ReplyReviewDecision.PASS, pass?.decision)
        assertEquals(ReplyReviewDecision.REWRITE, rewrite?.decision)
        assertEquals(listOf("互联网行业", "平时做研发比较多哈哈"), rewrite?.finalMessages)
        assertEquals(
            listOf(ReplyMessageAction.ANSWER, ReplyMessageAction.SHARE),
            rewrite?.finalBubbles?.map { it.action },
        )
        assertEquals(ReplyReviewDecision.SKIP, skip?.decision)
        assertNull(ReplyPipelinePolicy.parseReview("""{"decision":"rewrite","final_bubbles":[]}"""))
        assertTrue(ReplyPipelinePolicy.parseReview("bad response") == null)
    }
}
