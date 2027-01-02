package com.typefree.ime.ime

import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/** One field, not one recording. Only material we ourselves inserted and verified may be
 * supplied as prior speech. A new recording never inherits a recognizer's cumulative prefix. */
internal class UnifiedSpeech {
    private var undo: VoicePatch? = null
    private var undoSelection: VoicePatch? = null

    fun selected(action: VoiceResult.Select) {
        val range = action.range
        val doc = range.before
        val at = doc.start.takeIf { it >= 0 } ?: range.end
        val old = if (doc.selected) doc.text.substring(doc.start, doc.end) else ""
        undoSelection = if (action.restoring) null else
            VoicePatch(doc.copy(start = range.at, end = range.end), at, old, old)
    }
    private var speech: VoicePatch? = null
    // Absolute within the verified window. A sentence request may not cross an ASR
    // final merely because the preceding turn lacked Chinese punctuation.
    private var lastTurnStart: Int? = null
    private var clarification: VoiceResult.Hold? = null
    // Retain no content when focus changes, just enough to reject a late answer.
    private var expiredAnswer = false
    val awaitingAnswer get() = clarification != null || expiredAnswer
    fun cancelChoice() {
        expiredAnswer = awaitingAnswer
        clarification = null
    }

    fun recorded(p: VoicePatch, spoken: Boolean, undoText: String? = null) {
        undoSelection = null
        val previous = speech
        lastTurnStart = if (spoken) p.at else lastTurnStart?.let { start ->
            when {
                p.at >= start -> start
                p.end <= start -> start + p.value.length - p.old.length
                else -> null // a cross-turn rewrite destroyed the boundary
            }
        }
        undo = if (p.before.selectionOnly) null else p.inverse().copy(value = undoText ?: p.old)
        speech = when {
            !spoken && previous != null && previous.after == p.before && p.at >= previous.at &&
                p.end <= previous.at + previous.value.length -> {
                val revised = previous.value.replaceRange(p.at - previous.at, p.end - previous.at, p.value)
                previous.copy(value = revised).takeIf { it.after == p.after }
            }
            !spoken -> null
            previous != null && previous.after == p.before && previous.after.start == p.at && p.old.isEmpty() ->
                previous.copy(value = previous.value + p.value)
            else -> p
        }
    }

    fun undoFor(doc: VoiceDocument?) = undo?.takeIf { it.before == doc }
    fun forgetMaterial() { speech = null; lastTurnStart = null; cancelChoice() }
    fun forget() { undo = null; undoSelection = null; forgetMaterial() }

    /** Only explicit controls with local state and attributed dictation bypass semantics. */
    fun localControl(raw: String): Boolean {
        val line = CorrectionGrammar.clean(raw)
        return VoiceSemantics.literal(raw) || line in undoWords || line == "取消选中" || line == "取消选择" ||
            (awaitingAnswer && (answer.matches(line) || line in confirmations || line in refusals))
    }

    private fun meetingPreview(source: String?): VoiceResult.Hold = if (source.isNullOrBlank())
        VoiceResult.Hold("无法核对素材，请重新选中正文；可复制空白模板", "会议通知\n时间：待确认\n内容：待补充")
    else VoiceResult.Hold("未生成成稿，原文未改，可复制本地草稿", "会议通知\n$source\n请准时参会。")

    // Preserve the existing offline copyable fallback. It is never an authority to write.
    fun unavailable(raw: String, doc: VoiceDocument?, editorUnreadable: Boolean = false): VoiceResult.Hold {
        val line = CorrectionGrammar.clean(raw)
        if (line.endsWith("会议通知") && (transform.matches(line) || standaloneTransform.matches(line))) {
            val material = if (doc?.selected == true) doc.text.substring(doc.start, doc.end)
                else lastTurn(doc, sentenceOnly = true)?.old
            return meetingPreview(material?.takeIf { it.length <= CORRECTION_LIMIT })
        }
        val reason = if (editorUnreadable) "输入框未提供可核对的位置，本次未写入。请重新放置光标；口述已保留"
            else "未取得可核对的结果，未写入；以下是识别原文"
        return VoiceResult.Hold(reason, raw)
    }

    fun rememberChoices(result: VoiceResult) {
        if (result is VoiceResult.Hold && result.choices.isNotEmpty()) clarification = result
    }

    fun semanticTurn(raw: String, doc: VoiceDocument, allowContext: Boolean, current: () -> Boolean,
                     confirm: suspend (VoiceReview) -> Int): SemanticTurn {
        clarification = null
        expiredAnswer = false
        // Keep verified history for local punctuation and whole-edit review. It is
        // not itself a capability to send material, even for a complete document.
        val scope = priorSourceScope(raw)
        val readPrior = allowContext && (doc.complete || scope != PriorSpeechScope.NONE)
        val recent = if (readPrior) lastTurn(doc, sentenceOnly = true) else null
        val previous = if (readPrior) lastTurn(doc, sentenceOnly = false) else null
        val sources = if (allowContext) SpeechMaterial(doc, previous, recent, scope) else null
        return SemanticTurn(raw, doc, sources, current, confirm) {
            // Only an IME-local fallback, never a grant for the model.
            unavailable(raw, doc.takeIf { allowContext && !it.selectionOnly })
        }
    }

    suspend fun route(
        raw: String, normal: String, doc: VoiceDocument?,
        classify: suspend (VoiceIntentQuery) -> String? = { null },
        rewrite: suspend (String, String) -> String? = { _, _ -> null },
        canPreviewSource: () -> Boolean = { false },
        generate: suspend (String) -> String = { "" }
    ): VoiceResult {
        val line = CorrectionGrammar.clean(raw)
        val prior = speech?.takeIf { it.after == doc && it.value.length <= CORRECTION_LIMIT }
        val pending = clarification
        val waiting = awaitingAnswer
        clarification = null
        expiredAnswer = false
        fun hold(reason: String) = VoiceResult.Hold(reason, raw)
        if (line == "取消选中" || line == "取消选择" || (line in undoWords && undoSelection != null)) {
            val previous = undoSelection
            undoSelection = null
            if (previous == null || previous.before != doc) return VoiceResult.Hold("选区已变化，无法还原位置", "")
            return VoiceResult.Select(previous, restoring = true)
        }
        if (line in undoWords) return undoFor(doc)?.let { VoiceResult.Edit(it, true) }
            ?: hold("没有可核对的上一步，原文未动")
        if (VoiceSemantics.literal(raw)) return VoiceResult.Insert(raw.removePrefix("听写，").removePrefix("听写,"))
        val number = answer.matchEntire(line)
        if (waiting && (number != null || line in confirmations || line in refusals)) {
            expiredAnswer = true
            if (line in refusals) return hold("已取消修改")
            if (pending == null || doc == null || pending.choices.first().before != doc) return hold("原修改已失效，请重新说明")
            fun retry(reason: String): VoiceResult.Hold = pending.copy(reason = reason).also { clarification = it }
            val choices = pending.choices
            val chosen = if (number == null) choices.singleOrNull() else {
                val spoken = number.groupValues[1]
                val n = spoken.toIntOrNull() ?: ("一二三四五六七八九十".indexOf(spoken) + 1)
                if (number.groupValues[2] == "段") {
                    if (!doc.complete || doc.selected) return retry("请说可见范围内的第几处")
                    val row = Regex("[^\r\n]+").findAll(doc.text).filterNot { it.value.isBlank() }.elementAtOrNull(n - 1)
                    choices.singleOrNull { row != null && it.at in row.range && it.end <= row.range.last + 1 }
                } else choices.getOrNull(n - 1)
            } ?: return retry("请说第几处，共 " + choices.size + " 处")
            if (pending.selecting) return VoiceResult.Select(chosen)
            if (chosen.old == chosen.value) return hold("原文已是这个内容")
            return VoiceResult.Edit(chosen, spokenUndo = pending.draft.takeIf { pending.mixedSpeech })
        }
        // A transformation such as “把刚才那段改成通知” names the material,
        // not a paragraph whose literal topic is “刚才”.
        val request = transform.find(line)
        val target = request?.takeIf { it.value == line }?.groupValues?.get(1)
        val local = if (target != null) null else DocumentLocator.resolve(raw, doc) ?:
            BoundarySpeech.resolve(raw, doc) { if (speech?.after == doc) lastTurn(doc, sentenceOnly = true) else null }
        if (local != null) {
            val result = (local as? VoiceResult.Prefaced)?.action ?: local
            if (result is VoiceResult.Hold) {
                if (result.choices.isNotEmpty()) clarification = result
                else if (local is VoiceResult.Prefaced) expiredAnswer = true
            }
            return local
        }
        // Resolve a deictic writing request before literal “把 X 改成 Y” or the text-only
        // classifier. The classifier never sees a selection and cannot identify this source.
        // A transformation embedded in prose is not permission to generate or replace.
        if (request != null && target == null) return VoiceResult.Insert(raw)
        val writing = WritingIntent.request(raw)
        val selectionBrief = target != null || standaloneTransform.matches(line)
        val compose = selectionBrief || writing?.replace == true
        val meeting = selectionBrief && line.endsWith("会议通知")
        // Never auto-apply a local fallback or expose a source that lost its binding.
        fun preview(source: String?) = meetingPreview(source?.takeIf { canPreviewSource() })
        if (meeting && doc == null) return preview(null)
        if (doc?.selected == true && (selectionBrief || selectionRequest.containsMatchIn(line))) {
            val selected = doc.text.substring(doc.start, doc.end)
            if (selected.isBlank() || selected.length > CORRECTION_LIMIT) return VoiceResult.Hold("请重新选中较短的正文", "")
            val instruction = if (compose) "$raw\n只根据选中正文成稿，保留时间和事实，不编造信息，只输出成稿。" else raw
            val result = safely { withTimeoutOrNull(30_000) { rewrite(selected, instruction) } }?.trim().orEmpty()
            if (meeting && result.isBlank()) return preview(selected)
            if (!usable(result, raw, instruction, selected) || (selectionBrief && echoesRequest(result, line)))
                return VoiceResult.Hold("未生成改稿，请核对选区和 AI 设置后重试", "")
            if (result.length > CORRECTION_LIMIT) return VoiceResult.Hold("成稿较长，核对后可复制替换原文", result)
            if (compose && numbers(selected) != numbers(result)) return VoiceResult.Hold("草稿数字有变化，请核对", result)
            return VoiceResult.Edit(VoicePatch(doc, doc.start, selected, result), generated = true)
        }
        if (target?.startsWith("选") == true) return if (meeting) preview(null)
            else VoiceResult.Hold("请重新选中正文后再说", "")
        if (!compose && writing == null) {
            DocumentSpeech.resolve(raw, doc)?.let {
                if (it is VoiceResult.Hold && it.choices.isNotEmpty()) clarification = it
                return it
            }
            // A pause before a self-correction need not contain a filler like “啊”.
            val corrected = raw.replace(Regex("([，,。])(?=把[^，。]{1,32}(?:改为|改成|换成))"), "$1更正，")
            val mixed = SpokenDraft.next(Revision(""), corrected)
            if (mixed != null && mixed.append && VoiceOperation.EDIT in mixed.operations) {
                if (mixed.preview != null) return VoiceResult.Hold(mixed.preview, mixed.text)
                fun cleanTail(text: String) = if (mixed.operations.last() == VoiceOperation.EDIT) text.trimEnd('，', ',') else text
                return VoiceResult.Insert(cleanTail(mixed.text), mixed.undo?.let(::cleanTail))
            }
            if (prior != null && Regex("^(?:上一句|在.+后|纠错|更正|刚才)").containsMatchIn(line)) {
                val change = SpokenDraft.next(Revision(prior.value), raw)
                if (change != null && !change.append && change.preview == null) return VoiceResult.Edit(prior.inverse().copy(value = change.text))
            }
        }
        val query = VoiceIntentQuery(raw, prior != null, undoFor(doc) != null)
        val intent = if (!compose && writing == null && hints.containsMatchIn(line)) {
            val plan = safely { withTimeoutOrNull(15_000) { classify(query) } }
            plan?.let { VoiceSemantics.decide(query, it, Revision(prior?.value.orEmpty(), undoFor(doc)?.value)) }
        } else null
        if (compose || writing != null || intent is VoiceDecision.Write) {
            val usePrior = compose || (intent as? VoiceDecision.Write)?.session == true
            val scope = when {
                !usePrior -> WritingIntent.NEW
                target?.contains('句') == true -> WritingIntent.SENTENCE
                target?.contains('段') == true -> WritingIntent.LAST_TURN
                else -> writing ?: WritingIntent.SESSION
            }
            val source = when (scope) {
                WritingIntent.NEW -> null
                WritingIntent.SENTENCE -> lastTurn(doc, sentenceOnly = true)
                WritingIntent.LAST_TURN -> lastTurn(doc, sentenceOnly = false)
                WritingIntent.SESSION -> prior?.inverse()
            }
            if (usePrior && source == null) return if (meeting) preview(null)
                else VoiceResult.Hold("请选中正文，或连同素材一起说", "")
            val prompt = if (source != null) "此前口述：" + source.old + "\n要求：" + raw else raw
            val draft = safely { withTimeoutOrNull(30_000) { generate(prompt) } }?.trim().orEmpty()
            if (meeting && draft.isBlank()) return preview(source?.old)
            if (!usable(draft, raw, prompt, source?.old.orEmpty()) || (selectionBrief && echoesRequest(draft, line)))
                return VoiceResult.Hold("未生成草稿，请核对素材和 AI 设置后重试", if (usePrior) "" else raw)
            if (numbers(prompt) != numbers(draft)) return VoiceResult.Hold("草稿数字有变化，请核对", draft)
            if (source != null && draft.length > CORRECTION_LIMIT) return VoiceResult.Hold("成稿较长，核对后可复制替换原文", draft)
            return if (source != null) VoiceResult.Edit(source.copy(value = draft), generated = true) else VoiceResult.Insert(draft)
        }
        if (intent is VoiceDecision.Change) {
            val r = intent.revision
            if (r.preview != null) return VoiceResult.Hold(r.preview, r.text)
            if (r.append) return VoiceResult.Insert(r.text, r.undo)
            if (r.operations == listOf(VoiceOperation.UNDO)) return undoFor(doc)?.let { VoiceResult.Edit(it, true) } ?: hold("原文已变化")
            if (prior != null) return VoiceResult.Edit(prior.inverse().copy(value = r.text))
        }
        if (explicitEdit.containsMatchIn(line) && !reported.containsMatchIn(raw)) return hold("请补充原词或段落，也可以继续听写")
        return VoiceResult.Insert(if (repeated.containsMatchIn(raw) || intent == VoiceDecision.Unclear) raw else normal)
    }

    private fun lastTurn(doc: VoiceDocument?, sentenceOnly: Boolean): VoicePatch? {
        val previous = speech ?: return null
        val turn = lastTurnStart ?: return null
        if (doc == null || doc.selected || turn !in previous.at until previous.at + previous.value.length) return null
        // A moved caret is harmless only when the entire same document still matches.
        val expected = previous.after
        if (doc != expected && (!doc.complete || doc != expected.copy(start = doc.start, end = doc.end))) return null
        val patch = VoicePatch(doc, turn, previous.value.drop(turn - previous.at), "")
        if (sentenceOnly) return SpeechMaterial.lastSentence(patch)
        return patch.takeIf { it.old.isNotBlank() && it.old.length <= CORRECTION_LIMIT }
    }

    private suspend fun safely(block: suspend () -> String?): String? = try { block() } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        null
    }

    companion object {
        // Parse the source slot separately from the writing action. The legacy transform
        // below classifies a few offline templates; a miss there must never grant a turn.
        private const val FORM = "(?:一[份封篇个则条])?(?:正式的?|简短的?)?(?:会议|开会|活动|放假)?" +
            "(?:通知|邮件|公告|文案|邀请函|稿子|发言稿|文章)"
        private const val EARLIER = "(?:刚才|刚刚|前面|上面|之前|上(?:一)?轮)(?:说的|录入的|的)?"
        private const val RECENT = "(?:最后一|末一|这(?:一)?|那(?:一)?|一)?"
        private val sentenceRef = Regex("(?:[上前]一?句|最后一句|$EARLIER${RECENT}句)(?:话|内容)?")
        private val paragraphRef = Regex("(?:[上前]一?段|最后一段|$EARLIER${RECENT}段)(?:话|文字|内容|口述)?")
        private val turnRef = Regex("(?:$EARLIER(?:整段|整轮|全部|整个)(?:文字|内容|口述|发言|语音)?|上(?:一)?轮(?:的)?(?:口述|内容|语音)?)")
        private val singleRef = Regex("$EARLIER(?:口述|语音)")
        private val politeStart = Regex("^(?:[嗯呃][，, ]*)?(?:(?:请|麻烦|帮我|替我|给我|只|仅)[，, ]*){0,4}")
        private const val DIRECT_EDIT = "(?:润色|改写|重写|整理|调整|编辑|精简|缩短|改)(?:一下)?"
        private const val TO_FORM = "(?:(?:转|转换|改|改写|整理|润色|排版|写)(?:成|为)|生成)"
        private val destination = Regex("(?:$FORM|群?消息)")
        // Consume the entire action. An open-ended destination would absorb a later
        // cancellation or narrower operand, even without an ASR comma.
        private val sourceBeforeEdit = Regex("(?:把|将)?([^，, ]{1,40}?)[，, ]*(?:帮我)?(?:一起|整体|都)?(?:$DIRECT_EDIT|$TO_FORM(.+))")
        private const val TIME_CHANGE = "(?:开始|结束|会议|开会)?时间(?:延到|推迟到|提前到|调到|改到)[0-9]{1,2}点"
        private val sourceAfterEdit = Regex("$DIRECT_EDIT(?:把|将)?([^，,]+)(?:[，,]$TIME_CHANGE[，,](?:其他|其余)照旧)?")
        private val sourceAfterBrief = Regex("(?:写|起草|拟|撰写)$FORM[，, ]*(?:内容|素材|正文)?(?:用|使用|根据|采用|参考)(.+)")

        private fun priorSourceScope(raw: String): PriorSpeechScope {
            val line = CorrectionGrammar.clean(raw).replaceFirst(politeStart, "")
            val before = sourceBeforeEdit.matchEntire(line)
            val operand = (before ?: sourceAfterEdit.matchEntire(line) ?:
                sourceAfterBrief.matchEntire(line))?.groupValues?.get(1) ?: return PriorSpeechScope.NONE
            val source = when {
                sentenceRef.matches(operand) -> PriorSpeechScope.SENTENCE
                paragraphRef.matches(operand) -> PriorSpeechScope.PARAGRAPH
                turnRef.matches(operand) -> PriorSpeechScope.TURN
                singleRef.matches(operand) -> PriorSpeechScope.SINGLE
                else -> return PriorSpeechScope.NONE
            }
            val form = before?.groups?.get(2)?.value
            return if (form == null || destination.matches(form)) source else PriorSpeechScope.UNRESOLVED
        }

        private val answer = Regex("^第([一二三四五六七八九十]|[1-9][0-9]?)([段个处次])$")
        private val confirmations = setOf("确认", "确定", "确认修改")
        private val refusals = setOf("取消", "取消修改", "不要", "算了", "不改了", "不用了")
        private val undoWords = setOf("撤销", "撤消", "撤销修改", "撤销纠错", "撤回上一步", "撤回刚刚的修改")
        private const val CONVERT = "(?:转成|转为|转换成|整理成|改写成|改成|润色成|排版成)"
        private val standaloneTransform = Regex("(?:请|麻烦)?(?:帮我|替我|给我)$CONVERT$FORM")
        private val transform = Regex("(?:请|麻烦)?(?:帮我|替我|给我)?(?:把|将)?" +
            "((?:刚才|刚刚|前面|上面|之前)(?:说的|的)?(?:这|那)?(?:一?句(?:话)?|一?段(?:话|文字|内容)?|口述|这些)?|" +
            "[上前]一(?:句(?:话)?|段(?:话|文字|内容)?)|这(?:句(?:话)?|段(?:话|文字|内容)?)|选中(?:的)?(?:文字|正文|内容|这段话)?|选区)" +
            "[，, ]*(?:帮我)?(?:$CONVERT|写成|生成)$FORM(?=$|[。！？!?]?[”’」』\"])")
        private fun echoesRequest(draft: String, line: String): Boolean {
            fun compact(s: String) = s.filterNot { it.isWhitespace() || it in "，,。.!！" }
            return compact(draft).contains(compact(line))
        }
        private fun numbers(value: String) = Regex("[0-9]+").findAll(value).map { it.value }.toList()
        private fun usable(text: String, vararg echoes: String) = text.isNotBlank() &&
            echoes.none { CorrectionGrammar.clean(text) == CorrectionGrammar.clean(it) } &&
            !text.startsWith('{') && !text.startsWith('[') && !text.startsWith("~~~") &&
            !text.startsWith("```") && CorrectionGrammar.validUtf16(text)
        private val selectionRequest = Regex("^(?:请|帮我|麻烦|把选中(?:的文字)?|把这段)*(?:润色|精简|缩短|扩写|改写|翻译|改得|纠正|调整语气)")
        private val hints = Regex("通知|稿子|公告|邮件|起草|整理成|开头写|润色|换成|改成|替换|删除|插入|更正|不对|撤回|改一下")
        private val explicitEdit = Regex("^(?:请|帮我|麻烦)?(?:把.+(?:改成|改为|换成|替换)|我要改|删除|删掉|纠错|更正|修改第|在.+后(?:面)?(?:加|插入))")
        private val reported = Regex("如果|例如|比如|假如|他说|她说|[？?]")
        private val repeated = Regex("(.{1,12})[，,。！! ]*\\1")
        fun preserveRaw(raw: String) = CorrectionGrammar.clean(raw) in undoWords || VoiceSemantics.literal(raw) ||
            CorrectionGrammar.clean(raw) == "取消选择" ||
            DocumentLocator.preserve(raw) || BoundarySpeech.preserve(raw) || transform.containsMatchIn(CorrectionGrammar.clean(raw)) ||
            standaloneTransform.matches(CorrectionGrammar.clean(raw)) || selectionRequest.containsMatchIn(raw) || raw.contains("点改") ||
            hints.containsMatchIn(raw) || explicitEdit.containsMatchIn(raw) || repeated.containsMatchIn(raw) || WritingIntent.request(raw) != null
    }
}
