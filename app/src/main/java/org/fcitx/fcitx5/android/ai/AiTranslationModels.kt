/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.ai

enum class TargetLanguage(
    val code: String,
    val nativeName: String,
    val chipLabel: String
) {
    JAPANESE("ja", "日本語 (Japanese)", "🇯🇵 日语"),
    ENGLISH("en", "English", "🇺🇸 英语"),
    KOREAN("ko", "한국어 (Korean)", "🇰🇷 韩语"),
    CHINESE_SIMPLIFIED("zh-CN", "简体中文", "🇨🇳 简中"),
    CHINESE_TRADITIONAL("zh-TW", "繁體中文", "🇭🇰 繁中"),
    SPANISH("es", "Español", "🇪🇸 西语"),
    FRENCH("fr", "Français", "🇫🇷 法语"),
    GERMAN("de", "Deutsch", "🇩🇪 德语");

    companion object {
        fun fromCode(code: String): TargetLanguage =
            entries.firstOrNull { it.code == code } ?: JAPANESE
    }
}

enum class TonePreset(
    val id: String,
    val shortLabel: String,
    val promptGuidance: String
) {
    AUTO(
        "auto",
        "自动随境",
        "自动分析屏幕上下文中对方的措辞礼貌度、亲疏关系与语境，动态匹配最贴切的语域（商务敬语 / 丁宁语 / 熟人简体口语）。"
    ),
    KEIGO(
        "keigo",
        "商务敬语",
        "使用得体考究的商务敬语（尊敬语与谦让语，如恐れ入りますが、〜ていただけますでしょうか），适用于上司、客户、前辈或正式联络。"
    ),
    POLITE(
        "polite",
        "礼貌丁宁",
        "使用自然温和的礼貌体（如日语です・ます体），保持友善分寸感，不过分拘谨也不失礼，适用于普通同事、店员或初识交流。"
    ),
    CASUAL(
        "casual",
        "熟人简体",
        "使用亲近自然的熟人日常口语（如日语タメ口，自然搭配终助词よ、ね、かな），省去生疏客套，适用于好友、伴侣或固定队友。"
    ),
    NET_CHAT(
        "net_chat",
        "网聊轻松",
        "使用地道年轻化的网络即时聊天口吻（短句、自然口语缩略，日语可适度使用笑/w或轻松语气词），贴合SNS、Discord或游戏频道氛围。"
    );

    companion object {
        fun fromId(id: String): TonePreset =
            entries.firstOrNull { it.id == id } ?: AUTO
    }
}

enum class ChatRole(val promptTag: String) {
    OTHER("对方"),
    ME("我"),
    PAGE_CONTEXT("屏幕正文")
}

data class ScreenMessage(
    val role: ChatRole,
    val text: String,
    val topY: Int
)

data class ScreenContextSnapshot(
    val packageName: String,
    val windowTitle: String?,
    val messages: List<ScreenMessage>,
    val screenshotBase64Webp: String? = null,
    val capturedAtMs: Long = System.currentTimeMillis()
) {
    val hasStructuredText: Boolean
        get() = messages.isNotEmpty()

    val hasVisualScreenshot: Boolean
        get() = !screenshotBase64Webp.isNullOrEmpty()

    fun summaryBadge(): String = when {
        hasStructuredText -> {
            val titlePart = windowTitle?.take(8)?.let { "$it · " } ?: ""
            "👁️ ${titlePart}${messages.size}条语境"
        }
        hasVisualScreenshot -> "📷 已截半屏语境"
        else -> "👁️ 无屏幕语境"
    }
}

data class ToneAlternative(
    val label: String,
    val text: String
)

data class TranslationTurn(
    val sourceText: String,
    val translatedText: String,
    val timestampMs: Long = System.currentTimeMillis()
)

data class UndoSnapshot(
    val sourceText: String,
    val committedTranslation: String
)

data class TranslationResult(
    val primaryText: String,
    val alternatives: List<ToneAlternative>
)
