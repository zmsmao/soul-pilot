package com.soulbot.app.policy

import com.soulbot.app.conversation.ChatReplyGenerationResult
import com.soulbot.app.conversation.ReplyBubble
import com.soulbot.app.conversation.ReplyMessageAction
import com.soulbot.app.conversation.ReplyNaturalness

enum class ReplyGenerationDepth { SINGLE, REVIEW, ANALYZE_AND_REVIEW }
enum class ReplyReviewDecision { PASS, REWRITE, SKIP }

data class ReplyIntentAnalysis(
    val intent: String,
    val emotion: String,
    val contextAnchor: String,
    val replyGoal: String,
    val replyAction: String,
    val relationshipSignal: String,
    val signalConfidence: Double,
    val factsToUse: List<String>,
) {
    fun toPromptContext(): String = buildString {
        append("意图：").append(intent)
        append("；情绪：").append(emotion)
        if (contextAnchor.isNotBlank()) append("；承接点：").append(contextAnchor)
        if (replyGoal.isNotBlank()) append("；回复目标：").append(replyGoal)
        if (replyAction.isNotBlank()) append("；建议动作：").append(replyAction)
        if (relationshipSignal.isNotBlank()) {
            append("；关系信号：").append(relationshipSignal)
            append("（置信度 ").append("%.2f".format(java.util.Locale.ROOT, signalConfidence)).append("）")
        }
        if (factsToUse.isNotEmpty()) append("；可使用事实：").append(factsToUse.joinToString("、"))
        append("。信号判断仅作辅助，不能超越原始对话证据。")
    }
}

data class ReplyReview(
    val decision: ReplyReviewDecision,
    val issues: List<String> = emptyList(),
    val finalBubbles: List<ReplyBubble> = emptyList(),
) {
    val finalMessages: List<String> get() = finalBubbles.map(ReplyBubble::text)
    val finalReply: String? get() = finalMessages.takeIf { it.isNotEmpty() }?.joinToString("\n")
}

/** Chooses a low-cost generation pipeline based on observable conversation signals. */
object ReplyPipelinePolicy {
    const val ANALYZER_BUDGET_MS = 15_000L
    const val WRITER_BUDGET_MS = 35_000L
    const val REVIEWER_BUDGET_MS = 25_000L
    const val MAX_REPLY_MESSAGES = 5
    const val MAX_MESSAGE_CODE_POINTS = 12

    fun stageDeadline(
        nowElapsedMs: Long,
        overallDeadlineElapsedMs: Long,
        stageBudgetMs: Long,
    ): Long = minOf(overallDeadlineElapsedMs, nowElapsedMs + stageBudgetMs.coerceAtLeast(1L))

    private val deepAnalysisSignals = listOf(
        "不开心", "难过", "难受", "委屈", "生气", "失望", "不舒服", "焦虑", "压力大",
        "崩溃", "哭了", "道歉", "误会", "冷战", "拒绝", "不想继续", "别联系",
        "别再联系", "以后别联系", "不要联系", "不要再联系", "不再联系",
        "别给我发消息", "不要给我发消息", "不要再给我发消息", "不要再找我",
        "以后别找我", "不想再聊", "不想继续聊", "不想和你聊", "请别打扰",
        "不要再打扰", "别打扰我", "到此为止", "结束聊天", "停止联系",
        "喜欢你", "想你", "想见你", "暧昧", "约会", "在一起", "表白", "吃醋",
        "嫉妒", "男朋友", "女朋友", "分手", "我们的关系", "有好感",
    )

    fun classify(
        thread: List<Pair<String, String>>,
        focusIncoming: List<String>,
        needsSupportingContext: Boolean,
    ): ReplyGenerationDepth {
        val latest = focusIncoming.joinToString("\n").trim().lowercase()
        if (deepAnalysisSignals.any(latest::contains)) return ReplyGenerationDepth.ANALYZE_AND_REVIEW
        if (focusIncoming.size > 1 || needsSupportingContext ||
            (latest.length <= 5 && thread.size >= 4)
        ) return ReplyGenerationDepth.REVIEW
        return ReplyGenerationDepth.SINGLE
    }

    const val MAX_IN_PLACE_BATCH_SEND_ATTEMPTS = 2
    const val MESSAGE_INPUT_TIMEOUT_MS = 15_000L
    const val MAX_NEW_MESSAGE_REPROCESSES = 1
    const val MAX_CONVERSATION_PROCESSING_CYCLES = MAX_NEW_MESSAGE_REPROCESSES + 1

    fun mayReprocessAfterIncomingChange(completedReprocesses: Int): Boolean =
        completedReprocesses in 0 until MAX_NEW_MESSAGE_REPROCESSES

    fun requiresSemanticReview(depth: ReplyGenerationDepth, bubbleCount: Int): Boolean =
        depth != ReplyGenerationDepth.SINGLE || bubbleCount > 1

    fun messageCountValidationError(messageCount: Int, maxMessages: Int): String? = when {
        maxMessages !in 1..MAX_REPLY_MESSAGES -> "本次消息数量限制无效"
        messageCount !in 1..maxMessages -> if (maxMessages == 1) {
            "初次打招呼只能发送一条消息"
        } else {
            "消息气泡数量必须为 1 到 $maxMessages 条"
        }
        else -> null
    }

    fun maxMessagesForContact(hasConversationHistory: Boolean): Int =
        if (hasConversationHistory) MAX_REPLY_MESSAGES else 1

    fun shouldRetryIncompleteBatchInPlace(
        chatOpen: Boolean,
        contactStillExpected: Boolean,
        incomingAnchorUnchanged: Boolean,
        completedAttempts: Int,
    ): Boolean =
        chatOpen && contactStillExpected && incomingAnchorUnchanged &&
            completedAttempts in 1 until MAX_IN_PLACE_BATCH_SEND_ATTEMPTS

    fun transcript(thread: List<Pair<String, String>>): String = thread
        .takeLast(20)
        .joinToString("\n") { (role, text) ->
            "${if (role == "in") "对方" else "我"}：${text.trim().take(1_200)}"
        }
        .takeLast(10_000)

    fun analysisInstructions(): String = """
        你是对话意图标注器，不是聊天回复生成器。阅读原始对话，只输出一个 JSON 对象，不要 Markdown、不要解释、不要输出隐藏思维过程。
        字段：intent（沟通意图短语）；emotion（明确表达的情绪，证据不足为 unknown）；context_anchor（最新消息承接的前文，不确定留空）；
        reply_goal（本轮回复目标）；reply_action（answer/share/tease/clarify/close 等互动动作）；relationship_signal（明确关系或兴趣信号，无证据写 none）；
        signal_confidence（0 到 1，必须与原文证据强度相称）；facts_to_use（可直接使用的事实数组）。
        不要把礼貌、回复速度、字数或单次普通提问解释成好感。关系信号必须能指出原文证据；不要猜测性格、意图或未表达的感受，不要编造事实。
        JSON 示例：{"intent":"询问工作","emotion":"neutral","context_anchor":"","reply_goal":"自然回答","reply_action":"answer","relationship_signal":"none","signal_confidence":0.1,"facts_to_use":[]}
    """.trimIndent()

    fun replyOutputInstructions(maxMessages: Int = MAX_REPLY_MESSAGES): String {
        require(maxMessages in 1..MAX_REPLY_MESSAGES)
        val instructions = """
            本任务使用程序解析的结构化输出。只输出一个 JSON 对象，不要 Markdown、解释或隐藏思维过程：
            {"messages":[{"action":"react","text":"消息一"},{"action":"answer","text":"消息二"}]}
            你是在 Soul 上用手机和真人聊天，不是在写作文。先理解对方这轮真正说了什么、最值得回应的点，再判断你这轮有几个彼此独立、值得说出口的小意思，最后才决定发几个气泡。不要先写一段完整回复再拆句，也不要先定三条再凑内容。
            每个 messages 元素必须同时包含 action 和 text。action 仅用于程序理解消息的表达作用，不会发给联系人；只允许以下值：
            - react：即时反应、接梗、对对方某个细节作自然回应。
            - answer：直接回答对方的问题或回应明确请求。
            - share：补充自己的看法或已确认的个人信息；不能编造经历。
            - banter：轻松调侃或顺着双方已有语境开玩笑。
            - ask：真正有必要的一个问题，通常放在最后；不是每轮都需要。
            - close：自然收尾，必须是最后一条。
            messages 必须有 1 到 $MAX_REPLY_MESSAGES 条。每条最多 $MAX_MESSAGE_CODE_POINTS 个 Unicode 字符（标点和表情也计入），通常 2 到 8 个字；但不要为了短而把自然完整的口语拆成残缺词组。
            一个简单反应、直接答案或收尾通常只发 1 条。若确实有两个独立表达动作，例如先反应再回答、先回应再补充，通常发 2 到 3 条，按真人打字的顺序排列；4 到 5 条很少使用。不能把同一意思换词重复发两次，也不能为了凑数量增加无意义内容。
            每个气泡只表达一个动作。比如对方分享“今天逛街还吃了火锅”，可以先对火锅作反应，再决定是否自然问逛了哪里；不要把“先表示惊讶、复述两件事、总结、反问”塞进一个气泡。也不要为了多气泡，把“真的假的”拆成“真的”与“的吗”。
            口语优先于语法完整：允许自然省略主语、句尾、标点和承接词，允许短反应；不要强行补成解释完整的书面句。避免“首先、其次、因此、总的来说、综上”等书面连接词，不要机械复述对方，不要固定采用“回应+解释+反问”模板。
            不要求每轮都提问、附和、安慰或总结。能直接回答就直接回答；对方只是开玩笑就自然接梗；对方在分享就回应最值得接的一点；只有确实好奇且上下文支持时才问一个问题。
            表情只在确实贴合语气时使用；不必每条都带，更不能连续堆表情。不要故意错别字、伪装口误或编造现实状态。
            示例只说明动作拆分方式，不是固定模板：
            对方：“哈哈哈哈” -> {"messages":[{"action":"react","text":"笑死😂"}]}
            对方：“我今天逛街了，还吃了火锅” -> {"messages":[{"action":"react","text":"火锅不错诶"},{"action":"ask","text":"去哪逛了"}]}
            对方：“最近有点累” -> {"messages":[{"action":"react","text":"辛苦啦"}]}
            发送数量由内容决定；actions 是内部标签，最终只返回 JSON，不发送标签。
        """.trimIndent()
        if (maxMessages == 1) return instructions
            .replace(
                """{"messages":[{"action":"react","text":"消息一"},{"action":"answer","text":"消息二"}]}""",
                """{"messages":[{"action":"react","text":"短消息"}]}""",
            )
            .replace(
                "messages 必须有 1 到 $MAX_REPLY_MESSAGES 条。",
                "messages 必须恰好 1 条。",
            )
            .replace(
                "你是在 Soul 上用手机和真人聊天，不是在写作文。先理解对方这轮真正说了什么、最值得回应的点，再判断你这轮有几个彼此独立、值得说出口的小意思，最后才决定发几个气泡。不要先写一段完整回复再拆句，也不要先定三条再凑内容。",
                "你是在 Soul 上用手机和真人聊天，不是在写作文。先理解对方这轮真正说了什么，只选最值得回应的一个点，用一个自然的表达动作回复。不要写完整作文，也不要拆成多个气泡。",
            )
            .replace(
                "每个气泡只表达一个动作。比如对方分享“今天逛街还吃了火锅”，可以先对火锅作反应，再决定是否自然问逛了哪里；不要把“先表示惊讶、复述两件事、总结、反问”塞进一个气泡。也不要为了多气泡，把“真的假的”拆成“真的”与“的吗”。",
                "每个气泡只表达一个动作。初次打招呼时只选择其中一个反应、回答或自然提问；不要连续表达多个动作，也不要在一条里堆砌多个话题。",
            )
            .replace(
                "一个简单反应、直接答案或收尾通常只发 1 条。若确实有两个独立表达动作，例如先反应再回答、先回应再补充，通常发 2 到 3 条，按真人打字的顺序排列；4 到 5 条很少使用。不能把同一意思换词重复发两次，也不能为了凑数量增加无意义内容。",
                "本次是初次打招呼，固定只发 1 条；选最值得回应的一个表达动作，不拆成多条，不展开第二个话题，也不为凑数量补充内容。",
            )
            .replace(
                """{"messages":[{"action":"react","text":"火锅不错诶"},{"action":"ask","text":"去哪逛了"}]}""",
                """{"messages":[{"action":"react","text":"火锅不错诶"}]}""",
            )
            .replace(
                "发送数量由内容决定；actions 是内部标签，最终只返回 JSON，不发送标签。",
                "本次固定只输出一条短消息；action 是内部标签，最终只返回 JSON，不发送标签。",
            )
        return instructions
    }

    fun replyOutputCorrection(maxMessages: Int = MAX_REPLY_MESSAGES): String {
        require(maxMessages in 1..MAX_REPLY_MESSAGES)
        return if (maxMessages == 1) {
            "输出格式不合规；messages 必须恰好包含 1 条消息，每项包含 action 和 text，每条最多 $MAX_MESSAGE_CODE_POINTS 个 Unicode 字符；不要拆成多个气泡"
        } else {
            "输出格式不合规；必须输出 messages 数组，每项包含 action（react/answer/share/banter/ask/close）和 text；数量为 1 到 $maxMessages 条，每条最多 $MAX_MESSAGE_CODE_POINTS 个 Unicode 字符"
        }
    }

    fun reviewInstructions(maxMessages: Int = MAX_REPLY_MESSAGES): String {
        require(maxMessages in 1..MAX_REPLY_MESSAGES)
        val instructions = """
            你是独立的聊天消息组织审核器，不是重新写一段完整文案。输入包含近期对话和已标注 action 的气泡候选；action 是内部标签，不会发给联系人。
            只输出 JSON：
            {"decision":"pass|rewrite|skip","issues":["问题代码"],"final_bubbles":[{"action":"react","text":"短消息"}]}
            先检查是否理解对方本轮内容、有没有漏掉最值得回应的点；再检查每个气泡是否各自承担清楚且不同的表达动作，顺序是否像真人自然打字。
            重点识别：把多个意思挤成一个书面长句；把一句完整口语机械拆碎；两条气泡只是同义重复；为了凑数量硬加问题；每条都附和或提问；解释过度、总结腔、客服腔；没有上下文依据的个人经历。
            一个简单反应、直接答案或收尾可以只有一条；多个独立动作才通常保留 2 到 3 条。自然优先于数量，不为凑数补话，也不要为了多条而把同一句切碎。action 必须与 text 的实际作用一致；ask 最多一条并放在最后，close 必须放在最后。final_bubbles 必须为 1 到 $MAX_REPLY_MESSAGES 条，每条最多 $MAX_MESSAGE_CODE_POINTS 个 Unicode 字符。
            如果结构和内容都自然，decision=pass；需要修正时 decision=rewrite 并提供完整 final_bubbles；明确拒绝或要求停止联系才 skip。不要因短答、沉默、普通收尾或关系信号不明显而跳过。
            保留与原有聊天策略一致的轻度调侃和双方都接受的暧昧；假性时间框架与 Push-Pull 是允许选择的策略，不应被审核器一律删除或改写成保守客服语气。轻度假性时间框架（如短暂打招呼、朋友还在等、在互动高点先结束）不等同于虚构重大现实经历；判断是否适合，重点看语境、表达强度和互动反馈。不要把一次轻量框架扩写成复杂虚构行程、身份或承诺，也不要用时间压力逼迫对方回复、表态或透露隐私。策略按场景选择，不是每轮必用。上面列明的轻量时间框架是例外，不要把它等同于杜撰具体行程。不要虚构共同经历、工作、具体行程或承诺。
            不要求每条有标点、表情或问号；不强行追加“你呢”。issues 使用短代码，例如 MISSED_POINT、ACTION_MISMATCH、MERGE_BUBBLES、SPLIT_TOO_MUCH、DUPLICATE_MEANING、TOO_FORMAL、UNNEEDED_QUESTION、UNSUPPORTED_FACT。
        """.trimIndent()
        if (maxMessages == 1) return instructions.replace(
            "一个简单反应、直接答案或收尾可以只有一条；多个独立动作才通常保留 2 到 3 条。自然优先于数量，不为凑数补话，也不要为了多条而把同一句切碎。action 必须与 text 的实际作用一致；ask 最多一条并放在最后，close 必须放在最后。final_bubbles 必须为 1 到 $MAX_REPLY_MESSAGES 条，每条最多 $MAX_MESSAGE_CODE_POINTS 个 Unicode 字符。",
            "初次打招呼固定只保留一个表达动作，不拆成多条、不展开第二个话题，也不为凑数量补话。自然优先于数量。action 必须与 text 的实际作用一致；ask 最多一条并放在最后，close 必须放在最后。final_bubbles 必须恰好 1 条，每条最多 $MAX_MESSAGE_CODE_POINTS 个 Unicode 字符。",
        )
        return instructions
    }

    fun parseAnalysis(raw: String?): ReplyIntentAnalysis? {
        val json = extractJson(raw) ?: return null
        val intent = (json["intent"] as? String).orEmpty().trim().take(80)
        if (intent.isBlank()) return null
        val facts = (json["facts_to_use"] as? List<*>)
            .orEmpty()
            .take(5)
            .mapNotNull { (it as? String)?.trim()?.take(160)?.takeIf(String::isNotBlank) }
        val confidence = (json["signal_confidence"] as? Number)?.toDouble() ?: 0.0
        return ReplyIntentAnalysis(
            intent = intent,
            emotion = (json["emotion"] as? String).orEmpty().ifBlank { "unknown" }.trim().take(40),
            contextAnchor = (json["context_anchor"] as? String).orEmpty().trim().take(160),
            replyGoal = (json["reply_goal"] as? String).orEmpty().trim().take(120),
            replyAction = (json["reply_action"] as? String).orEmpty().trim().take(40),
            relationshipSignal = (json["relationship_signal"] as? String).orEmpty().ifBlank { "none" }.trim().take(100),
            signalConfidence = if (confidence.isFinite()) confidence.coerceIn(0.0, 1.0) else 0.0,
            factsToUse = facts.distinct(),
        )
    }

    /** Parse action-labelled chat bubbles and validate their semantic roles and send-safe text. */
    fun parseReplyBubbles(raw: String?): List<ReplyBubble>? {
        val json = extractJson(raw) ?: return null
        val values = json["messages"] as? List<*> ?: return null
        if (values.any { it !is Map<*, *> }) return null
        val bubbles = values.map { value ->
            val item = value as Map<*, *>
            val action = ReplyMessageAction.fromWireValue(item["action"] as? String) ?: return null
            val text = item["text"] as? String ?: return null
            ReplyBubble(action, ReplyNaturalness.sanitize(text).trim())
        }
        return bubbles.takeIf { replyBubblesValidationError(it) == null }
    }

    /** Compatibility view for callers that only need sendable text; action metadata is discarded. */
    fun parseReplyMessages(raw: String?): List<String>? = parseReplyBubbles(raw)?.map(ReplyBubble::text)

    fun replyBubblesValidationError(bubbles: List<ReplyBubble>): String? = when {
        bubbles.size !in 1..MAX_REPLY_MESSAGES -> "消息气泡数量必须为 1 到 $MAX_REPLY_MESSAGES 条"
        bubbles.any { it.text.isBlank() } -> "消息气泡不能为空"
        bubbles.any { it.text.contains('\n') || it.text.contains('\r') } -> "每条消息只能占一个气泡"
        bubbles.any { it.text.codePointCount(0, it.text.length) > MAX_MESSAGE_CODE_POINTS } ->
            "单条消息超过 $MAX_MESSAGE_CODE_POINTS 个字符"
        bubbles.map { it.text.lowercase().filter(Char::isLetterOrDigit) }.distinct().size != bubbles.size ->
            "同一批次不能包含重复消息"
        bubbles.count { it.action == ReplyMessageAction.ASK } > 1 ->
            "一轮最多只能有一个自然追问"
        bubbles.any { it.action == ReplyMessageAction.ASK } &&
            bubbles.last().action != ReplyMessageAction.ASK ->
            "追问应放在整组消息的最后"
        bubbles.any { it.action == ReplyMessageAction.CLOSE } &&
            bubbles.last().action != ReplyMessageAction.CLOSE ->
            "收尾消息必须是整组最后一条"
        else -> null
    }

    /** Legacy text-only validation is retained for send-side call sites. */
    fun replyMessagesValidationError(messages: List<String>): String? =
        replyBubblesValidationError(messages.map { ReplyBubble(ReplyMessageAction.ANSWER, it) })

    internal fun noReplyRequiredResult(review: ReplyReview?): ChatReplyGenerationResult.NoReplyRequired? {
        if (review?.decision != ReplyReviewDecision.SKIP) return null
        return ChatReplyGenerationResult.NoReplyRequired(
            review.issues.firstOrNull() ?: "explicit_boundary",
        )
    }

    fun parseReview(raw: String?): ReplyReview? {
        val json = extractJson(raw) ?: return null
        val decision = when ((json["decision"] as? String).orEmpty().trim().lowercase()) {
            "pass" -> ReplyReviewDecision.PASS
            "rewrite" -> ReplyReviewDecision.REWRITE
            "skip" -> ReplyReviewDecision.SKIP
            else -> return null
        }
        val issues = (json["issues"] as? List<*>)
            .orEmpty()
            .take(8)
            .mapNotNull { (it as? String)?.trim()?.take(60)?.takeIf(String::isNotBlank) }
        val rawBubbles = json["final_bubbles"] as? List<*>
        if (rawBubbles != null && rawBubbles.any { it !is Map<*, *> }) return null
        val finalBubbles = rawBubbles.orEmpty().map { value ->
            val item = value as Map<*, *>
            val action = ReplyMessageAction.fromWireValue(item["action"] as? String) ?: return null
            val text = item["text"] as? String ?: return null
            ReplyBubble(action, ReplyNaturalness.sanitize(text).trim())
        }
        if (decision == ReplyReviewDecision.REWRITE &&
            replyBubblesValidationError(finalBubbles) != null
        ) return null
        return ReplyReview(decision, issues, finalBubbles)
    }

    private fun extractJson(raw: String?): Map<String, Any?>? {
        val text = raw?.trim()?.take(20_000).orEmpty()
        if (text.isBlank()) return null
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        return runCatching {
            JsonObjectReader(text.substring(start, end + 1)).parseRoot()
        }.getOrNull()
    }

    /**
     * Small bounded JSON reader for the analyzer/reviewer contract.
     * It avoids android.jar's mocked org.json methods in local JVM tests and
     * rejects malformed or excessively nested model output.
     */
    private class JsonObjectReader(private val source: String) {
        private var index = 0

        fun parseRoot(): Map<String, Any?> {
            skipWhitespace()
            val result = parseObject(0)
            skipWhitespace()
            require(index == source.length) { "Trailing JSON data" }
            return result
        }

        private fun parseObject(depth: Int): Map<String, Any?> {
            require(depth <= 8) { "JSON nesting too deep" }
            expect('{')
            skipWhitespace()
            val result = linkedMapOf<String, Any?>()
            if (consume('}')) return result
            while (true) {
                skipWhitespace()
                val key = parseString()
                skipWhitespace()
                expect(':')
                skipWhitespace()
                result[key] = parseValue(depth + 1)
                skipWhitespace()
                if (consume('}')) break
                expect(',')
            }
            return result
        }

        private fun parseArray(depth: Int): List<Any?> {
            require(depth <= 8) { "JSON nesting too deep" }
            expect('[')
            skipWhitespace()
            val result = mutableListOf<Any?>()
            if (consume(']')) return result
            while (true) {
                skipWhitespace()
                result += parseValue(depth + 1)
                skipWhitespace()
                if (consume(']')) break
                expect(',')
            }
            return result
        }

        private fun parseValue(depth: Int): Any? {
            skipWhitespace()
            require(index < source.length) { "Missing JSON value" }
            return when (source[index]) {
                '"' -> parseString()
                '{' -> parseObject(depth)
                '[' -> parseArray(depth)
                't' -> { expectLiteral("true"); true }
                'f' -> { expectLiteral("false"); false }
                'n' -> { expectLiteral("null"); null }
                '-', in '0'..'9' -> parseNumber()
                else -> error("Invalid JSON value")
            }
        }

        private fun parseString(): String {
            expect('"')
            val result = StringBuilder()
            while (index < source.length) {
                val current = source[index++]
                when (current) {
                    '"' -> return result.toString()
                    '\\' -> {
                        require(index < source.length) { "Incomplete JSON escape" }
                        when (val escaped = source[index++]) {
                            '"' -> result.append('"')
                            '\\' -> result.append('\\')
                            '/' -> result.append('/')
                            'b' -> result.append('\b')
                            'f' -> result.append('\u000C')
                            'n' -> result.append('\n')
                            'r' -> result.append('\r')
                            't' -> result.append('\t')
                            'u' -> {
                                require(index + 4 <= source.length) { "Incomplete unicode escape" }
                                val code = source.substring(index, index + 4).toInt(16)
                                result.append(code.toChar())
                                index += 4
                            }
                            else -> error("Invalid JSON escape: $escaped")
                        }
                    }
                    else -> {
                        require(current.code >= 0x20) { "Control character in JSON string" }
                        result.append(current)
                    }
                }
            }
            error("Unterminated JSON string")
        }

        private fun parseNumber(): Number {
            val start = index
            consume('-')
            if (!consume('0')) {
                require(index < source.length && source[index] in '1'..'9') { "Invalid JSON number" }
                while (index < source.length && source[index].isDigit()) index++
            }
            if (consume('.')) {
                require(index < source.length && source[index].isDigit()) { "Invalid JSON fraction" }
                while (index < source.length && source[index].isDigit()) index++
            }
            if (index < source.length && (source[index] == 'e' || source[index] == 'E')) {
                index++
                if (index < source.length && (source[index] == '+' || source[index] == '-')) index++
                require(index < source.length && source[index].isDigit()) { "Invalid JSON exponent" }
                while (index < source.length && source[index].isDigit()) index++
            }
            val token = source.substring(start, index)
            return token.toLongOrNull() ?: token.toDoubleOrNull()?.takeIf(Double::isFinite)
            ?: error("Invalid JSON number")
        }

        private fun expectLiteral(literal: String) {
            require(source.regionMatches(index, literal, 0, literal.length)) { "Invalid JSON literal" }
            index += literal.length
        }

        private fun expect(char: Char) {
            require(index < source.length && source[index] == char) { "Expected $char" }
            index++
        }

        private fun consume(char: Char): Boolean {
            if (index < source.length && source[index] == char) {
                index++
                return true
            }
            return false
        }

        private fun skipWhitespace() {
            while (index < source.length && source[index] in charArrayOf(' ', '\n', '\r', '\t')) {
                index++
            }
        }
    }
}
