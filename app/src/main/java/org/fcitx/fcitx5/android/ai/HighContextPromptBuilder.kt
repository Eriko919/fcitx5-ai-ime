/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.ai

object HighContextPromptBuilder {

    const val ALT_DELIMITER = "---ALT---"

    private val CARD_OR_LONG_DIGITS = Regex("""\b\d{12,19}\b""")
    private val PHONE_NUMBER = Regex("""(?<!\d)(1[3-9]\d{9}|0\d{1,4}-\d{1,4}-\d{4})(?!\d)""")

    fun maskSensitivePii(raw: String): String = raw
        .replace(CARD_OR_LONG_DIGITS, "[数字已脱敏]")
        .replace(PHONE_NUMBER, "[电话已脱敏]")

    fun buildSystemPrompt(
        targetLanguage: TargetLanguage,
        tonePreset: TonePreset,
        userPersona: String,
        hasVisualScreenshot: Boolean
    ): String = buildString {
        appendLine("你是内嵌于手机输入法中的高语境跨文化母语级翻译引擎。")
        appendLine("请将用户在 <source_to_translate> 中输入的草稿，精准、地道地翻译为：${targetLanguage.nativeName}。")
        appendLine()
        appendLine("【核心语境与文化准则】")
        appendLine("1. 语气与关系对齐：${tonePreset.promptGuidance}")
        if (targetLanguage == TargetLanguage.JAPANESE) {
            appendLine("2. 日语高语境专精（极其重要）：")
            appendLine("   - 严禁机械直译中文里的“你/我/他”。必须遵循日语母语习惯自然省略主语。")
            appendLine("   - 严禁对长辈、客户或普通对话者生硬使用「あなた」；若确需指代对方且 <screen_context> 标题含对方姓名/称谓，请使用「姓氏+さん/様」。")
            appendLine("   - 仔细分辨ウチ（内）/ソト（外）关系与上下级敬语（尊敬语 vs 谦让语），切勿把尊敬语误用到自己身上。")
            appendLine("   - 若原文是简短回应（如“好的”“没问题”“辛苦了”“拜托了”），必须结合屏幕上对方上一句话的具体语脉翻出最契合的回应（如承知いたしました / 大丈夫ですよ / お疲れ様です / よろしくお願いします）。")
        } else {
            appendLine("2. 母语化表达：摒弃生硬字面直译，匹配即时通讯/邮件中母语者的真实用词节奏与省略习惯。")
        }
        if (userPersona.isNotBlank()) {
            appendLine("3. 发言者个人设定：$userPersona")
        }
        if (hasVisualScreenshot) {
            appendLine("4. 视觉语境辨析：附带的图片是用户当前手机上半屏的聊天/页面界面截图。请先通过截图观察对方使用的语言礼貌度、双方关系及正在讨论的话题，再翻译 <source_to_translate>（切勿翻译截图本身的内容！）。")
        }
        appendLine()
        appendLine("【严格输出协议（用于实时流式上屏，严禁违反）】")
        appendLine("- 第一部分：直接输出最终最推荐的 1 条译文纯文本（严禁包含任何引号、前缀说明、Markdown 代码块或解释）。")
        appendLine("- 第二部分：换行输出分隔符 `$ALT_DELIMITER`，随后换行提供 2 条与第一部分主译文有明显礼貌度或措辞差异的备选译文（严禁重复主译文），每行严格按 `[2~4字标签] 译文` 格式输出。")
        if (targetLanguage == TargetLanguage.JAPANESE) {
            appendLine("输出示例：")
            appendLine("恐れ入りますが、明日の午後は15時に変更していただけますでしょうか。")
            appendLine(ALT_DELIMITER)
            appendLine("[礼貌丁宁] すみません、明日の午後は15時に変更できますか？")
            appendLine("[熟人简体] ごめん、明日の午後って15時に変えてもいい？")
        }
    }

    fun buildUserPrompt(
        sourceText: String,
        snapshot: ScreenContextSnapshot?,
        recentTurns: List<TranslationTurn>,
        tonePreset: TonePreset
    ): String = buildString {
        if (snapshot != null && (snapshot.hasStructuredText || !snapshot.windowTitle.isNullOrBlank())) {
            appendLine("<screen_context>")
            appendLine("应用包名: ${snapshot.packageName}")
            if (!snapshot.windowTitle.isNullOrBlank()) {
                appendLine("当前窗口/聊天对象: ${maskSensitivePii(snapshot.windowTitle)}")
            }
            if (snapshot.messages.isNotEmpty()) {
                appendLine("屏幕可见上下文（由上至下）:")
                snapshot.messages.takeLast(6).forEach { msg ->
                    appendLine("[${msg.role.promptTag}]: ${maskSensitivePii(msg.text.take(140))}")
                }
            }
            appendLine("</screen_context>")
            appendLine()
        }

        if (recentTurns.isNotEmpty()) {
            appendLine("<recent_my_messages>")
            recentTurns.forEach { turn ->
                appendLine("原文: ${maskSensitivePii(turn.sourceText)} -> 已发译文: ${turn.translatedText}")
            }
            appendLine("</recent_my_messages>")
            appendLine()
        }

        appendLine("<tone_preference>${tonePreset.shortLabel}</tone_preference>")
        appendLine("<source_to_translate>")
        append(sourceText.trim())
        appendLine()
        append("</source_to_translate>")
    }

    fun parseAlternatives(rawAltSection: String, primaryText: String = ""): List<ToneAlternative> {
        if (rawAltSection.isBlank()) return emptyList()
        val regex = Regex("""^\[([^\]]{1,10})]\s*(.+)$""")
        val normalizedPrimary = primaryText.trim()
        return rawAltSection.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .mapNotNull { line ->
                val match = regex.find(line)
                if (match != null) {
                    val altText = match.groupValues[2].trim()
                    if (normalizedPrimary.isNotEmpty() && altText == normalizedPrimary) {
                        null
                    } else {
                        ToneAlternative(
                            label = match.groupValues[1].trim(),
                            text = altText
                        )
                    }
                } else {
                    null
                }
            }
            .distinctBy { it.text }
            .take(3)
            .toList()
    }
}
