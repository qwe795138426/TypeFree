package com.typefree.ime.network

import com.typefree.ime.data.DefaultPresets
import com.typefree.ime.data.DictionaryEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PromptAndParserTest {

    @Test
    fun `buildSttBiasPrompt includes only enabled dictionary entries`() {
        val dict = listOf(
            DictionaryEntry(term = "Antigravity", enabled = true),
            DictionaryEntry(term = "DisabledTerm", enabled = false),
            DictionaryEntry(term = "DeepSeek", enabled = true)
        )
        val prompt = PromptBuilder.buildSttBiasPrompt(dict)
        assertTrue(prompt.contains("Antigravity"))
        assertTrue(prompt.contains("DeepSeek"))
        assertFalse(prompt.contains("DisabledTerm"))
    }

    @Test
    fun `buildDictationPrompts enforces static prefix-cache system prompt and dynamic XML user prompt`() {
        val styleWork = DefaultPresets.defaultStyles().first { it.id == "work_collab" }
        val styleSocial = DefaultPresets.defaultStyles().first { it.id == "casual_chat" }
        val dict = listOf(
            DictionaryEntry(
                term = "TypeFree",
                wrongVariants = "太普利斯",
                enabled = true
            )
        )
        val (sys, usr) = PromptBuilder.buildDictationPrompts(
            rawSpeech = "嗯那个明天三点不对四点讨论太普利斯方案",
            style = styleWork,
            targetAppName = "飞书",
            dictionary = dict,
            surroundingBeforeCursor = "各位同事，"
        )
        // 100% static system prompt for cloud Prefix Cache alignment across apps/styles/dictionaries
        val (sysOtherApp, _) = PromptBuilder.buildDictationPrompts(
            rawSpeech = "随便聊两句",
            style = styleSocial,
            targetAppName = "微信",
            dictionary = emptyList(),
            surroundingBeforeCursor = ""
        )
        assertEquals(sys, sysOtherApp)
        assertTrue(sys.contains("严禁对话或回答问题"))
        assertFalse(sys.contains("飞书"))
        assertTrue(usr.contains("飞书"))
        assertTrue(usr.contains("太普利斯"))
        assertTrue(usr.contains("TypeFree"))
        assertTrue(usr.contains("<cursor_before_context>"))
        assertTrue(usr.contains("嗯那个明天三点不对四点讨论太普利斯方案"))
    }

    @Test
    fun `buildSpeakToEditPrompts wraps selected text and voice instruction`() {
        val style = DefaultPresets.defaultStyles().first()
        val (sys, usr) = PromptBuilder.buildSpeakToEditPrompts(
            selectedText = "今天没空开会，改天吧",
            voiceInstruction = "把语气改得更礼貌正式一点",
            style = style,
            dictionary = emptyList()
        )
        assertTrue(sys.contains("Speak to Edit"))
        assertTrue(usr.contains("<selected_text>\n今天没空开会，改天吧\n</selected_text>"))
        assertTrue(usr.contains("<voice_instruction>\n把语气改得更礼貌正式一点\n</voice_instruction>"))
    }

    @Test
    fun `Chinese prompts separate literal speech narrow edits and authorized writing`() {
        val dictate = PromptBuilder.DICTATE_SYSTEM_PROMPT
        assertTrue(dictate.contains("保留前后正文"))
        assertTrue(dictate.contains("引述、假设"))
        assertFalse(dictate.contains("王总，请问几点开会"))
        assertTrue(PromptBuilder.SPEAK_TO_EDIT_SYSTEM_PROMPT.contains("只改指定位置"))
        assertTrue(PromptBuilder.HELP_ME_WRITE_SYSTEM_PROMPT.contains("【待补】"))
    }

    @Test
    fun defaultChineseRequestsPreserveSpeakerAndDoNotForceLists() {
        val style = DefaultPresets.defaultStyles().single { it.id == "smart_default" }
        val speech = "帮我问王总，那个文件、2份表和小黎的信，他说‘我带’。"
        val (system, user) = PromptBuilder.buildDictationPrompts(speech, style, "", emptyList(), "")
        assertTrue(user.contains("<raw_speech_transcript>\n$speech\n</raw_speech_transcript>"))
        assertTrue(user.contains(style.promptInstruction))
        val legacy = style.copy(promptInstruction = "保持说话人原本的语气与核心意图。清理所有无意义口头禅，自动修正中途改口的内容，补全自然准确的标点符号；若口述了多个并列事项（如第一、第二），自动整理为清晰易读的序号列表。")
        assertEquals(user, PromptBuilder.buildDictationPrompts(speech, legacy, "", emptyList(), "").second)
        val renamed = legacy.copy(name = "我的随手记", emoji = "笔", summary = "私人标签")
        val upgraded = PromptBuilder.buildDictationPrompts(speech, renamed, "", emptyList(), "").second
        assertTrue(upgraded.contains("我的随手记 — ${style.promptInstruction}"))
        for (other in listOf(legacy.copy(isBuiltIn = false), legacy.copy(id = "custom"))) {
            assertTrue(PromptBuilder.buildDictationPrompts(speech, other, "", emptyList(), "").second.contains(legacy.promptInstruction))
        }
        assertTrue(PromptBuilder.buildSpeakToEditPrompts("小李", "改为小黎", renamed, emptyList()).second.contains("我的随手记 — ${style.promptInstruction}"))
        val custom = style.copy(promptInstruction = "保留我的自定义风格")
        assertTrue(PromptBuilder.buildDictationPrompts(speech, custom, "", emptyList(), "").second.contains(custom.promptInstruction))
        val direct = PromptBuilder.buildMultimodalDirectPrompt(
            intentMode = com.typefree.ime.data.VoiceIntentMode.DICTATE, selectedText = "",
            translateTargetLanguage = "", style = style, targetAppName = "",
            dictionary = emptyList(), surroundingBeforeCursor = ""
        )
        for (request in listOf(system + user, direct)) {
            assertTrue(request.contains("人物、人称、引语"))
            assertTrue(request.contains("那个文件"))
            assertTrue(request.contains("同一句"))
            assertTrue(request.contains("不因并列就分点"))
            assertFalse(request.contains("自动清晰分点"))
            assertFalse(request.contains("自动整理为清晰易读的序号列表"))
        }
    }

    @Test
    fun explicitEditingAndWritingAreNotConstrainedByDictationStyle() {
        val style = DefaultPresets.defaultStyles().single { it.id == "smart_default" }
        val original = "负责人小李，明天下午三点开会。"
        val change = "把小李改成小黎，时间不变"
        val (editSystem, editUser) = PromptBuilder.buildSpeakToEditPrompts(original, change, style, emptyList())
        assertTrue(editSystem.contains("改名、重排或格式调整优先"))
        assertTrue(editUser.contains("<selected_text>\n$original\n</selected_text>"))
        assertTrue(editUser.contains("<voice_instruction>\n$change\n</voice_instruction>"))
        val brief = "写一份通知，标题叫“放假安排”，大意是明天放假，落款小黎"
        val (writeSystem, writeUser) = PromptBuilder.buildHelpMeWritePrompts(brief, style, "", emptyList(), "")
        assertTrue(writeSystem.contains("从大意组织完整稿件"))
        assertTrue(writeUser.contains("<writing_request>\n$brief\n</writing_request>"))
        val direct = PromptBuilder.buildMultimodalDirectPrompt(
            intentMode = com.typefree.ime.data.VoiceIntentMode.HELP_ME_WRITE, selectedText = "",
            translateTargetLanguage = "", style = style, targetAppName = "", dictionary = emptyList(),
            surroundingBeforeCursor = "", editorDraft = "明天放假"
        )
        for (request in listOf(editSystem + editUser, writeSystem + writeUser, direct)) {
            assertTrue(request.contains(style.promptInstruction))
            assertFalse(request.contains("只修正同一句"))
            assertFalse(request.contains("普通听写"))
            assertFalse(request.contains("保留人物、人称、引语"))
        }
    }

    @Test
    fun `parseSttResponse strips SenseVoice emotion and language special tokens`() {
        val senseVoiceJson = """{"text":"<|zh|><|NEUTRAL|><|Speech|><|withitn|>今天下午三点开会。"}"""
        assertEquals(
            "今天下午三点开会。",
            AiPipelineEngine.parseSttResponse(senseVoiceJson)
        )
    }

    @Test
    fun `parseOpenAiChatResponse strips reasoning think blocks cleanly`() {
        val r1Json = """
            {
              "choices": [
                {
                  "message": {
                    "role": "assistant",
                    "content": "<think>\n用户改口把两点改成了三点半，去掉嗯那个。\n</think>\n\n明天下午三点半开会。"
                  }
                }
              ]
            }
        """.trimIndent()
        assertEquals(
            "明天下午三点半开会。",
            AiPipelineEngine.parseOpenAiChatResponse(r1Json)
        )
    }

    @Test
    fun `parseGeminiResponse skips thought parts and extracts final text`() {
        val geminiJson = """
            {
              "candidates": [
                {
                  "content": {
                    "parts": [
                      { "thought": true, "text": "Internal reasoning step..." },
                      { "text": "王总，明天下午四点方便同步一下 API 方案吗？" }
                    ]
                  }
                }
              ]
            }
        """.trimIndent()
        assertEquals(
            "王总，明天下午四点方便同步一下 API 方案吗？",
            AiPipelineEngine.parseGeminiResponse(geminiJson)
        )
    }

    @Test
    fun `silence hallucination detector catches Whisper subtitle artifacts`() {
        assertTrue(AiPipelineEngine.isHallucinatedSilence("字幕由 Amara.org 社区提供"))
        assertTrue(AiPipelineEngine.isHallucinatedSilence("Thank you for watching!"))
        assertTrue(AiPipelineEngine.isHallucinatedSilence("   "))
        assertFalse(AiPipelineEngine.isHallucinatedSilence("帮我发一条消息给产品经理"))
    }

    @Test
    fun `local endpoint detection allows keyless LAN Ollama and whisper servers`() {
        assertTrue(AiPipelineEngine.isLocalEndpoint("http://192.168.1.100:11434/v1"))
        assertTrue(AiPipelineEngine.isLocalEndpoint("http://localhost:8080/v1"))
        assertTrue(AiPipelineEngine.isLocalEndpoint("http://10.0.2.2:11434/v1"))
        assertFalse(AiPipelineEngine.isLocalEndpoint("https://api.deepseek.com/v1"))
    }
}
