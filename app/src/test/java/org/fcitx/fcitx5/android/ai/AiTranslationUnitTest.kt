/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.ai

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AiTranslationUnitTest {

    @Test
    fun testUrlNormalizationSupportsGeminiAndOpenAi() {
        assertEquals(
            "https://generativelanguage.googleapis.com/v1beta/openai/chat/completions",
            OpenAiCompatibleClient.normalizeChatCompletionsUrl(
                "https://generativelanguage.googleapis.com/v1beta/openai/"
            )
        )
        assertEquals(
            "https://api.openai.com/v1/chat/completions",
            OpenAiCompatibleClient.normalizeChatCompletionsUrl("https://api.openai.com")
        )
        assertEquals(
            "https://openrouter.ai/api/v1/chat/completions",
            OpenAiCompatibleClient.normalizeChatCompletionsUrl("https://openrouter.ai/api/v1")
        )
    }

    @Test
    fun testExtractApiErrorMessageHandlesGeminiArrayAndOpenAiObject() {
        val gemini402 = """
            [{
              "error": {
                "code": 402,
                "message": "Your prepayment credits are depleted.",
                "status": "RESOURCE_EXHAUSTED"
              }
            }]
        """.trimIndent()
        assertEquals(
            "Your prepayment credits are depleted.",
            OpenAiCompatibleClient.extractApiErrorMessage(gemini402)
        )

        val openAi401 = """{"error":{"message":"Incorrect API key provided"}}"""
        assertEquals(
            "Incorrect API key provided",
            OpenAiCompatibleClient.extractApiErrorMessage(openAi401)
        )
    }

    @Test
    fun testStreamingHoldbackNeverLeaksPartialDelimiter() {
        val delimiter = HighContextPromptBuilder.ALT_DELIMITER
        val chunks = listOf(
            "恐れ入りますが、",
            "明日の午後は15時に変更可能でしょうか。",
            "\n---",
            "ALT-",
            "--\n[礼貌丁宁] すみません、明日の午後は15時に変更できますか？\n",
            "[熟人简体] ごめん、明日の午後って15時に変えてもいい？"
        )

        val acc = StringBuilder()
        val emitted = mutableListOf<String>()
        var found = false

        for (c in chunks) {
            acc.append(c)
            if (!found) {
                val cur = acc.toString()
                val idx = cur.indexOf(delimiter)
                if (idx >= 0) {
                    found = true
                    emitted.add(cur.substring(0, idx).trim())
                } else {
                    val safeLen = OpenAiCompatibleClient.safePrefixLengthWithoutPartialDelimiter(cur, delimiter)
                    val safeStr = cur.substring(0, safeLen).trimStart()
                    if (safeStr.isNotEmpty()) emitted.add(safeStr)
                }
            }
        }

        assertTrue(found)
        emitted.forEach { partial ->
            assertFalse("Delimiter leaked in partial: $partial", partial.contains("---"))
        }
        assertEquals(
            "恐れ入りますが、明日の午後は15時に変更可能でしょうか。",
            emitted.last()
        )

        val full = acc.toString()
        val alts = HighContextPromptBuilder.parseAlternatives(
            "[重复测试] 恐れ入りますが、明日の午後は15時に変更可能でしょうか。\n" +
                full.substring(full.indexOf(delimiter) + delimiter.length),
            primaryText = emitted.last()
        )
        assertEquals(2, alts.size)
        assertEquals("礼貌丁宁", alts[0].label)
        assertEquals("すみません、明日の午後は15時に変更できますか？", alts[0].text)
        assertEquals("熟人简体", alts[1].label)
    }

    @Test
    fun testJapaneseHighContextPromptAndPiiMasking() {
        val masked = HighContextPromptBuilder.maskSensitivePii(
            "我的电话 13812345678，日本电话 090-1234-5678，卡号 6222021234567890123"
        )
        assertFalse(masked.contains("13812345678"))
        assertFalse(masked.contains("090-1234-5678"))
        assertFalse(masked.contains("6222021234567890123"))

        val snapshot = ScreenContextSnapshot(
            packageName = "jp.naver.line.android",
            windowTitle = "田中部長",
            messages = listOf(
                ScreenMessage(ChatRole.OTHER, "明日の14時から打ち合わせ可能でしょうか？", 200),
                ScreenMessage(ChatRole.ME, "確認いたします。", 320)
            )
        )
        val sys = HighContextPromptBuilder.buildSystemPrompt(
            targetLanguage = TargetLanguage.JAPANESE,
            tonePreset = TonePreset.AUTO,
            userPersona = "男性，商务自称私",
            hasVisualScreenshot = false
        )
        val usr = HighContextPromptBuilder.buildUserPrompt(
            sourceText = "不好意思14点有会，15点可以吗",
            snapshot = snapshot,
            recentTurns = listOf(TranslationTurn("我确认一下", "確認いたします。")),
            tonePreset = TonePreset.AUTO
        )

        assertTrue(sys.contains("あなた"))
        assertTrue(usr.contains("田中部長"))
        assertTrue(usr.contains("[对方]: 明日の14時から打ち合わせ可能でしょうか？"))
        assertTrue(usr.contains("<recent_my_messages>"))
    }
}
