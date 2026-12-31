/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.ui.main.settings.ai

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.lifecycleScope
import androidx.preference.Preference
import androidx.preference.SwitchPreferenceCompat
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.R
import org.fcitx.fcitx5.android.ai.AiSecureConfig
import org.fcitx.fcitx5.android.ai.ContextAccessibilityService
import org.fcitx.fcitx5.android.ai.OpenAiCompatibleClient
import org.fcitx.fcitx5.android.ai.SessionContextStore
import org.fcitx.fcitx5.android.ai.TargetLanguage
import org.fcitx.fcitx5.android.ai.TonePreset
import org.fcitx.fcitx5.android.ui.common.PaddingPreferenceFragment
import org.fcitx.fcitx5.android.utils.addCategory
import org.fcitx.fcitx5.android.utils.addPreference
import splitties.dimensions.dp

class AiTranslateSettingsFragment : PaddingPreferenceFragment() {

    private var a11yStatusPref: Preference? = null
    private var baseUrlPref: Preference? = null
    private var apiKeyPref: Preference? = null
    private var modelPref: Preference? = null
    private var targetLangPref: Preference? = null
    private var tonePref: Preference? = null
    private var personaPref: Preference? = null
    private var blacklistPref: Preference? = null

    private data class ApiProviderPreset(
        val title: String,
        val baseUrl: String,
        val recommendedModel: String
    )

    private val presets = listOf(
        ApiProviderPreset(
            "Google Gemini 3.5 Flash-Lite (强烈推荐 · 1.7秒极速 · 1刀逾万句 · 支持视觉)",
            "https://generativelanguage.googleapis.com/v1beta/openai",
            "gemini-3.5-flash-lite"
        ),
        ApiProviderPreset(
            "Google Gemini Flash-Lite Latest (自动跟随最新轻量版 · 支持视觉)",
            "https://generativelanguage.googleapis.com/v1beta/openai",
            "gemini-flash-lite-latest"
        ),
        ApiProviderPreset(
            "OpenAI 官方 (支持视觉读屏)",
            "https://api.openai.com/v1",
            "gpt-4o-mini"
        ),
        ApiProviderPreset(
            "DeepSeek 官方 (高性价比纯文本)",
            "https://api.deepseek.com/v1",
            "deepseek-chat"
        ),
        ApiProviderPreset(
            "OpenRouter (聚合多模型 · 支持视觉)",
            "https://openrouter.ai/api/v1",
            "google/gemini-2.5-flash"
        ),
        ApiProviderPreset(
            "SiliconFlow 硅基流动",
            "https://api.siliconflow.cn/v1",
            "Qwen/Qwen2.5-72B-Instruct"
        )
    )

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        val ctx = requireContext()
        preferenceScreen = preferenceManager.createPreferenceScreen(ctx).apply {

            addCategory("API 接口配置 (兼容 OpenAI 格式)") {
                addPreference(
                    title = "快速套用服务商模板",
                    summary = "一键填入 Gemini / OpenAI / DeepSeek / OpenRouter 接口地址与推荐模型",
                    icon = R.drawable.ic_baseline_auto_awesome_24
                ) {
                    val items = presets.map { it.title }.toTypedArray()
                    AlertDialog.Builder(ctx)
                        .setTitle("选择 API 服务商预设")
                        .setItems(items) { _, which ->
                            val p = presets[which]
                            AiSecureConfig.baseUrl = p.baseUrl
                            AiSecureConfig.modelName = p.recommendedModel
                            refreshSummaries()
                            Toast.makeText(ctx, "已填入 ${p.recommendedModel}，请继续配置 API Key", Toast.LENGTH_SHORT).show()
                        }
                        .show()
                }

                baseUrlPref = Preference(ctx).apply {
                    isIconSpaceReserved = false
                    title = "API Base URL"
                    setOnPreferenceClickListener {
                        showEditDialog(
                            title = "API Base URL",
                            initial = AiSecureConfig.baseUrl,
                            hint = "https://api.openai.com/v1"
                        ) {
                            AiSecureConfig.baseUrl = it
                            refreshSummaries()
                        }
                        true
                    }
                }.also { addPreference(it) }

                apiKeyPref = Preference(ctx).apply {
                    isIconSpaceReserved = false
                    title = "API Key（硬件级 Keystore 加密存储）"
                    setOnPreferenceClickListener {
                        showEditDialog(
                            title = "填入 API Key",
                            initial = AiSecureConfig.apiKey,
                            hint = "sk-...",
                            isPassword = true
                        ) {
                            AiSecureConfig.apiKey = it
                            refreshSummaries()
                        }
                        true
                    }
                }.also { addPreference(it) }

                modelPref = Preference(ctx).apply {
                    isIconSpaceReserved = false
                    title = "模型名称 (Model)"
                    setOnPreferenceClickListener {
                        showEditDialog(
                            title = "模型名称 (如需截屏识境请填支持视觉的多模态模型)",
                            initial = AiSecureConfig.modelName,
                            hint = "gemini-2.5-flash / gpt-4o-mini / deepseek-chat"
                        ) {
                            AiSecureConfig.modelName = it
                            refreshSummaries()
                        }
                        true
                    }
                }.also { addPreference(it) }

                addPreference(
                    title = "测试 API 连通性",
                    summary = "发送一条日语礼貌体极短测试请求，验证密钥与模型是否可用"
                ) {
                    Toast.makeText(ctx, "正在测试连接...", Toast.LENGTH_SHORT).show()
                    viewLifecycleOwner.lifecycleScope.launch {
                        val res = OpenAiCompatibleClient.testConnection()
                        val msg = res.fold(
                            onSuccess = { "✅ $it" },
                            onFailure = { "❌ 连接失败：${it.message}" }
                        )
                        AlertDialog.Builder(ctx)
                            .setTitle("API 连通性测试结果")
                            .setMessage(msg)
                            .setPositiveButton(android.R.string.ok, null)
                            .show()
                    }
                }
            }

            addCategory("高语境与日语专精") {
                targetLangPref = Preference(ctx).apply {
                    isIconSpaceReserved = false
                    title = "默认目标语言"
                    setOnPreferenceClickListener {
                        val entries = TargetLanguage.entries
                        val labels = entries.map { "${it.chipLabel} (${it.nativeName})" }.toTypedArray()
                        val idx = entries.indexOf(AiSecureConfig.targetLanguage).coerceAtLeast(0)
                        AlertDialog.Builder(ctx)
                            .setTitle("默认目标语言")
                            .setSingleChoiceItems(labels, idx) { dlg, which ->
                                AiSecureConfig.targetLanguage = entries[which]
                                refreshSummaries()
                                dlg.dismiss()
                            }
                            .show()
                        true
                    }
                }.also { addPreference(it) }

                tonePref = Preference(ctx).apply {
                    isIconSpaceReserved = false
                    title = "默认语境与敬语层级"
                    setOnPreferenceClickListener {
                        val entries = TonePreset.entries
                        val labels = entries.map { "${it.shortLabel} — ${it.promptGuidance}" }.toTypedArray()
                        val idx = entries.indexOf(AiSecureConfig.tonePreset).coerceAtLeast(0)
                        AlertDialog.Builder(ctx)
                            .setTitle("默认语境与敬语风格")
                            .setSingleChoiceItems(labels, idx) { dlg, which ->
                                AiSecureConfig.tonePreset = entries[which]
                                refreshSummaries()
                                dlg.dismiss()
                            }
                            .show()
                        true
                    }
                }.also { addPreference(it) }

                personaPref = Preference(ctx).apply {
                    isIconSpaceReserved = false
                    title = "发言者人设与自称偏好"
                    setOnPreferenceClickListener {
                        showEditDialog(
                            title = "发言者人设（用于固定日语私/僕/俺、性别语气与称谓习惯）",
                            initial = AiSecureConfig.userPersona,
                            hint = "例如：男性，工作场合自称「私」，朋友聊天自称「僕」，不使用「あなた」"
                        ) {
                            AiSecureConfig.userPersona = it
                            refreshSummaries()
                        }
                        true
                    }
                }.also { addPreference(it) }
            }

            addCategory("屏幕语境识别与隐私护栏") {
                a11yStatusPref = Preference(ctx).apply {
                    isIconSpaceReserved = false
                    title = "无障碍按需读屏服务状态"
                    setOnPreferenceClickListener {
                        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                        true
                    }
                }.also { addPreference(it) }

                addPreference(SwitchPreferenceCompat(ctx).apply {
                    isIconSpaceReserved = false
                    title = "启用屏幕对话语境感知"
                    summary = "仅在打开翻译条时按需读取屏幕上方的聊天气泡坐标区分敌我语气，后台 0 轮询"
                    isChecked = AiSecureConfig.enableScreenContext
                    setOnPreferenceChangeListener { _, newValue ->
                        AiSecureConfig.enableScreenContext = newValue as Boolean
                        true
                    }
                })

                addPreference(SwitchPreferenceCompat(ctx).apply {
                    isIconSpaceReserved = false
                    title = "无文本界面启用半屏视觉 API 兜底 (Android 11+)"
                    summary = "游戏、自绘界面或图片聊天无法提取节点文字时，截取键盘上方半屏发给多模态 API 辨析语境"
                    isChecked = AiSecureConfig.enableVisualFallback
                    setOnPreferenceChangeListener { _, newValue ->
                        AiSecureConfig.enableVisualFallback = newValue as Boolean
                        true
                    }
                })

                blacklistPref = Preference(ctx).apply {
                    isIconSpaceReserved = false
                    title = "自定义读屏黑名单应用（包名）"
                    setOnPreferenceClickListener {
                        showEditDialog(
                            title = "输入禁止读屏的 App 包名（多个用逗号分隔；密码框与主流支付/密码库已内置熔断）",
                            initial = AiSecureConfig.customBlacklistCsv,
                            hint = "com.example.bank, com.example.wallet"
                        ) {
                            AiSecureConfig.customBlacklistCsv = it
                            refreshSummaries()
                        }
                        true
                    }
                }.also { addPreference(it) }

                addPreference(
                    title = "清空所有会话短期记忆",
                    summary = "立即擦除内存中缓存的近期对话译文与撤回快照"
                ) {
                    SessionContextStore.clearAll()
                    Toast.makeText(ctx, "已清空内存中的所有会话语境缓存", Toast.LENGTH_SHORT).show()
                }
            }
        }
        refreshSummaries()
    }

    override fun onResume() {
        super.onResume()
        refreshSummaries()
    }

    private fun refreshSummaries() {
        baseUrlPref?.summary = AiSecureConfig.baseUrl
        apiKeyPref?.summary = AiSecureConfig.maskedApiKeySummary()
        modelPref?.summary = AiSecureConfig.modelName
        targetLangPref?.summary = "${AiSecureConfig.targetLanguage.chipLabel} (${AiSecureConfig.targetLanguage.nativeName})"
        tonePref?.summary = "${AiSecureConfig.tonePreset.shortLabel}：${AiSecureConfig.tonePreset.promptGuidance}"
        personaPref?.summary = AiSecureConfig.userPersona.ifBlank { "未设置（点击可自定义自称与说话风格）" }
        blacklistPref?.summary = AiSecureConfig.customBlacklistCsv.ifBlank { "已内置支付宝/银联/Bitwarden/1Password/KeePass 与全局密码框熔断" }
        a11yStatusPref?.summary = if (ContextAccessibilityService.isServiceEnabled) {
            "✅ 已启用（按需快照模式运行中，点击可前往系统设置管理）"
        } else {
            "⚠️ 未启用（点击前往系统「无障碍」开启后即可自动感知聊天屏幕上下文）"
        }
    }

    private fun showEditDialog(
        title: String,
        initial: String,
        hint: String,
        isPassword: Boolean = false,
        onSave: (String) -> Unit
    ) {
        val ctx = requireContext()
        val editText = EditText(ctx).apply {
            setText(initial)
            this.hint = hint
            inputType = if (isPassword) {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            } else {
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            }
            setSelection(text.length)
        }
        val container = FrameLayout(ctx).apply {
            val padH = ctx.dp(20)
            val padV = ctx.dp(10)
            setPadding(padH, padV, padH, 0)
            addView(editText)
        }
        AlertDialog.Builder(ctx)
            .setTitle(title)
            .setView(container)
            .setPositiveButton(R.string.save) { _, _ ->
                onSave(editText.text.toString())
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }
}
