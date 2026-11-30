package com.soulbot.app.policy

import com.soulbot.app.conversation.ChatReplyGenerationResult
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
    val finalMessages: List<String> = emptyList(),
) {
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

    fun replyOutputInstructions(): String = """
        本任务使用程序解析的结构化输出；覆盖通用的“直接输出聊天正文”格式要求，但不改变既有回复判断、人设、关系判断或聊天策略。只输出一个 JSON 对象：{"messages":["消息一","消息二"]}，不要附加解释。
        你是在 Soul 上用手机和真人聊天，不是在写作文、回答问卷或生成一段完整文案。先决定这一轮最自然的说话动作，再决定要发几个气泡；不要先写一段话再按标点机械切碎，也不要把一段书面语压缩成几个短句。
        messages 必须有 1 到 $MAX_REPLY_MESSAGES 条，每条对应一次自然的聊天发送；每条最多 $MAX_MESSAGE_CODE_POINTS 个 Unicode 字符（标点和表情也计入）。通常 2 到 8 个字，能短就短，绝不为了说完整、解释清楚而把一个气泡写成长句。
        像真人一样组织消息：可以先给即时反应，再回答一个细节；也可以回答后补一句自己的感受，或顺着对方的话自然问一句。若存在两个以上彼此独立、确实值得表达的小意思，通常拆成 2 到 3 个气泡，按人自然打字的顺序发送；只有一个简单反应、直接答案或收尾时，才只发 1 条。4 到 5 条很少使用，不能为了凑数量增加无意义内容。
        每个气泡只做一件事：接梗、反应、回答、补充或提问，不要在同一个气泡里塞进“解释原因+总结+转折+追问”。但不能把一个自然短句拆成几个残缺词组；每条单独看也应像真人会发出的消息。
        口语优先于语法完整：允许自然省略主语、句尾、标点和承接词，允许“真的假的”“笑死”“我也是”“刚下班哈哈”这类即时表达；不要强行补成“我今天刚刚下班了，所以现在才有时间休息”这种完整说明句。
        不要使用“首先、其次、因此、总的来说、另外、综上”等书面连接词；不要复述对方整句话，不要每条都附和，不要每轮都追加问题，不要固定采用“回应+解释+反问”的模板。简单问题直接答，不要扩写成自我介绍。
        参考形式（只参考消息组织方式，不照抄内容）：
        对方：“你今天干嘛了？” -> {"messages":["刚下班哈哈"]}
        对方：“我今天逛街了，还吃了火锅” -> {"messages":["买啥了","火锅不错诶"]}
        对方：“最近有点累” -> {"messages":["那早点歇歇"]}
        表情只在确实贴合语气时使用，如 😂 😅 🙂 🤣 🥹 🤔 🙃；不必每条带表情，更不能连续堆表情。不要为了显得像真人而故意错别字、伪装口误或编造生活细节。
        不要输出编号、角色标签、引号、Markdown 或 JSON 以外的说明。最终只返回 messages 数组；自然比数量重要，短而贴合比完整解释重要。
    """.trimIndent()

    fun replyOutputCorrection(): String =
        "输出格式不合规；必须使用 1 到 $MAX_REPLY_MESSAGES 条 messages 数组，且每条最多 $MAX_MESSAGE_CODE_POINTS 个 Unicode 字符"

    fun reviewInstructions(): String = """
        你是独立的聊天回复审核与修订器。你会看到完整近期对话、候选短消息数组和可选结构化摘要。
        只输出 JSON，不要 Markdown、不要解释、不要输出隐藏思维过程：
        {"decision":"pass|rewrite|skip","issues":["问题代码"],"final_messages":["短句一","短句二"]}
        审核是否接住最新消息和前文、准确回答问题、把推测当事实、情绪误判、语气是否自然、是否过度正式/机械追问/突然换题、关系推进是否匹配互动；同时检查每条是否短小、是否有不必要的拆句。final_messages 必须为 1 到 $MAX_REPLY_MESSAGES 条，每条最多 $MAX_MESSAGE_CODE_POINTS 个 Unicode 字符。
        真人聊天的标准不是“短句拼成一段文案”：优先保留即时反应、口语省略和自然停顿，不要把随口说的话润色成语法完整的书面句。若候选把多个独立表达动作挤在一个气泡里，可拆成自然的 2 到 3 条；若本来只有一个意思，则保持 1 条，不为数量补话。不要把一个自然短句拆成残缺词组。
        不要求每条都提问、带标点或带表情；不要强行追加“你呢”、总结句或解释句。不要套用示例句式，只判断是否像当下这个人会顺手发出的消息。
        自然且匹配则 pass；需要修正则 rewrite 并给完整的 final_messages 数组。只有明确要求停止联系、明确拒绝继续互动或回复会越过清晰边界时才 skip；不要因短答、沉默、普通收尾或关系信号不明显而跳过。
        可保留自然的轻度调侃、接梗和双方都接受的暧昧；假性时间框架与 Push-Pull 是允许选择的策略，不应被审核器一律删除或改写成保守客服语气。轻度假性时间框架（如短暂打招呼、朋友还在等、在互动高点先结束）不等同于虚构重大现实经历；判断是否适合，重点看语境、表达强度和互动反馈。不要把一次轻量框架扩写成复杂虚构行程、身份或承诺，也不要用时间压力逼迫对方回复、表态或透露隐私。策略按场景选择，不是每轮必用。
        不虚构共同经历、工作、具体行程、其他追求者或已经发生的线下安排；上面列明的轻量时间框架是例外，不要把它等同于杜撰具体行程。修订时不要默认改成慢热、保守或客服语气。
        issues 使用短代码，例如 MISSED_QUESTION、CONTEXT_MISMATCH、UNSUPPORTED_FACT、TONE_MISMATCH、TOO_FORMAL、TOO_MANY_QUESTIONS、OVERPUSH、UNNATURAL_TECHNIQUE。
    """.trimIndent()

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

    /** Parse and hard-validate the model's 1-5 short-message output contract. */
    fun parseReplyMessages(raw: String?): List<String>? {
        val json = extractJson(raw) ?: return null
        val values = json["messages"] as? List<*> ?: return null
        if (values.any { it !is String }) return null
        val messages = values.map { ReplyNaturalness.sanitize(it as String).trim() }
        return messages.takeIf { replyMessagesValidationError(it) == null }
    }

    fun replyMessagesValidationError(messages: List<String>): String? = when {
        messages.size !in 1..MAX_REPLY_MESSAGES -> "短消息数量必须为 1 到 $MAX_REPLY_MESSAGES 条"
        messages.any(String::isBlank) -> "短消息不能为空"
        messages.any { it.contains('\n') || it.contains('\r') } -> "每条消息只能占一个气泡"
        messages.any { it.codePointCount(0, it.length) > MAX_MESSAGE_CODE_POINTS } ->
            "单条短消息超过 $MAX_MESSAGE_CODE_POINTS 个字符"
        messages.map { it.lowercase().filter(Char::isLetterOrDigit) }.distinct().size != messages.size ->
            "同一批次不能包含重复短句"
        else -> null
    }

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
        val rawMessages = json["final_messages"] as? List<*>
        if (rawMessages != null && rawMessages.any { it !is String }) return null
        val finalMessages = rawMessages.orEmpty().map { ReplyNaturalness.sanitize(it as String).trim() }
        if (decision == ReplyReviewDecision.REWRITE &&
            replyMessagesValidationError(finalMessages) != null
        ) return null
        return ReplyReview(decision, issues, finalMessages)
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
