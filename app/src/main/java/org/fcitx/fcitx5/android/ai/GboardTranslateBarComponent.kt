/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.ai

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.TextUtils
import android.text.style.ForegroundColorSpan
import android.text.style.UnderlineSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.fcitx.fcitx5.android.core.CapabilityFlag
import org.fcitx.fcitx5.android.core.CapabilityFlags
import org.fcitx.fcitx5.android.core.FcitxEvent
import org.fcitx.fcitx5.android.core.FormattedText
import org.fcitx.fcitx5.android.data.theme.Theme
import org.fcitx.fcitx5.android.input.broadcast.InputBroadcastReceiver
import org.fcitx.fcitx5.android.input.dependency.UniqueViewComponent
import org.fcitx.fcitx5.android.input.dependency.context
import org.fcitx.fcitx5.android.input.dependency.fcitx
import org.fcitx.fcitx5.android.input.dependency.inputMethodService
import org.fcitx.fcitx5.android.input.dependency.inputView
import org.fcitx.fcitx5.android.input.dependency.theme
import org.fcitx.fcitx5.android.utils.AppUtil
import org.fcitx.fcitx5.android.utils.alpha
import org.fcitx.fcitx5.android.utils.rippleDrawable
import org.fcitx.fcitx5.android.utils.withBatchEdit
import splitties.dimensions.dp
import splitties.views.dsl.core.lParams
import splitties.views.dsl.core.matchParent
import splitties.views.dsl.core.wrapContent

/**
 * Gboard-inspired inline AI contextual translation strip.
 * Sits directly beneath [org.fcitx.fcitx5.android.input.bar.KawaiiBarComponent] so that native
 * Fcitx5 horizontal candidates and N-gram lexicon predictions remain 100% functional while
 * drafting in the inline source box.
 */
class GboardTranslateBarComponent :
    UniqueViewComponent<GboardTranslateBarComponent, LinearLayout>(),
    InputBroadcastReceiver,
    InlineTranslateInterceptor {

    private val context by manager.context()
    private val theme by manager.theme()
    private val service by manager.inputMethodService()
    private val fcitx by manager.fcitx()
    private val inputView by manager.inputView()

    override var isActive: Boolean = false
        private set

    private var isPasswordEditor: Boolean = false
    private var currentPackageName: String? = null

    private val draftBuffer = StringBuilder()
    private var currentPreedit: String = ""
    private var latestSnapshot: ScreenContextSnapshot? = null
    private var activeTranslateJob: Job? = null
    private var activeSnapshotJob: Job? = null
    private var isTranslating: Boolean = false

    private lateinit var contextChip: TextView
    private lateinit var visualCaptureChip: TextView
    private lateinit var langChip: TextView
    private lateinit var toneChip: TextView
    private lateinit var closeChip: TextView

    private lateinit var draftTextView: TextView
    private lateinit var clearDraftButton: TextView
    private lateinit var translateActionButton: TextView

    private lateinit var alternativesScroll: HorizontalScrollView
    private lateinit var alternativesRow: LinearLayout

    override val view: LinearLayout by lazy {
        buildGboardStripUi()
    }

    fun toggle() {
        if (isActive) {
            deactivate()
        } else {
            activate()
        }
    }

    fun activate() {
        if (isPasswordEditor) {
            Toast.makeText(context, "密码或安全输入框已自动禁用 AI 翻译", Toast.LENGTH_SHORT).show()
            return
        }
        isActive = true
        service.inlineTranslateInterceptor = this
        view.visibility = View.VISIBLE

        // Prefill selected text from target editor if user highlighted text before opening
        val selected = service.currentInputConnection?.getSelectedText(0)?.toString()?.trim()
        if (!selected.isNullOrEmpty() && draftBuffer.isEmpty()) {
            draftBuffer.append(selected)
        }
        service.finishComposing()
        updateChipsUi()
        renderDraftBox()
        refreshScreenContext(forceVisual = false)
    }

    fun deactivate() {
        if (!isActive) return
        activeTranslateJob?.cancel()
        activeSnapshotJob?.cancel()
        isTranslating = false
        isActive = false
        if (service.inlineTranslateInterceptor === this) {
            service.inlineTranslateInterceptor = null
        }
        currentPreedit = ""
        service.postFcitxJob { reset() }
        alternativesScroll.visibility = View.GONE
        view.visibility = View.GONE
    }

    override fun onStartInput(info: EditorInfo, capFlags: CapabilityFlags) {
        isPasswordEditor = capFlags.has(CapabilityFlag.Password)
        val newPkg = info.packageName
        val pkgChanged = newPkg != currentPackageName
        currentPackageName = newPkg

        if (isPasswordEditor && isActive) {
            deactivate()
            return
        }
        if (isActive && pkgChanged) {
            refreshScreenContext(forceVisual = false)
        }
    }

    override fun onClientPreeditUpdate(data: FormattedText) {
        if (!isActive) return
        currentPreedit = data.toString()
        renderDraftBox()
    }

    override fun onInputPanelUpdate(data: FcitxEvent.InputPanelEvent.Data) {
        if (!isActive) return
        val panelPreedit = data.preedit.toString()
        if (panelPreedit.isNotEmpty() || currentPreedit.isNotEmpty()) {
            currentPreedit = panelPreedit
            renderDraftBox()
        }
    }

    override fun onComposingText(preedit: String): Boolean {
        if (!isActive) return false
        currentPreedit = preedit
        renderDraftBox()
        return true
    }

    override fun onCommitText(text: String): Boolean {
        if (!isActive) return false
        currentPreedit = ""
        draftBuffer.append(text)
        renderDraftBox()
        return true
    }

    override fun onBackspaceKey(): Boolean {
        if (!isActive) return false
        if (draftBuffer.isEmpty()) return false
        val str = draftBuffer.toString()
        val lastCpIndex = str.offsetByCodePoints(str.length, -1)
        draftBuffer.setLength(lastCpIndex)
        renderDraftBox()
        return true
    }

    override fun onDeleteSurrounding(before: Int, after: Int): Boolean {
        if (!isActive) return false
        if (draftBuffer.isEmpty()) return false
        repeat(before.coerceAtLeast(0)) {
            if (draftBuffer.isNotEmpty()) {
                val s = draftBuffer.toString()
                draftBuffer.setLength(s.offsetByCodePoints(s.length, -1))
            }
        }
        renderDraftBox()
        return true
    }

    override fun onReturnKey(): Boolean {
        if (!isActive) return false
        if (isTranslating) return true
        val fullDraft = (draftBuffer.toString() + currentPreedit).trim()
        if (fullDraft.isEmpty()) {
            // Draft box is empty: allow Return key to pass through to target app (e.g., Send message!)
            return false
        }
        triggerCommitTranslation()
        return true
    }

    private fun refreshScreenContext(forceVisual: Boolean) {
        activeSnapshotJob?.cancel()
        if (!AiSecureConfig.enableScreenContext) {
            latestSnapshot = null
            updateChipsUi()
            return
        }
        val a11y = ContextAccessibilityService.instance
        if (a11y == null) {
            latestSnapshot = null
            updateChipsUi()
            return
        }
        contextChip.text = if (forceVisual) "📷 正在截取半屏..." else "👁️ 感知语境中..."
        activeSnapshotJob = service.lifecycleScope.launch {
            val loc = IntArray(2)
            inputView.keyboardView.getLocationOnScreen(loc)
            val kbTopY = loc[1]
            latestSnapshot = a11y.captureSnapshot(
                expectedPackage = currentPackageName,
                keyboardTopYOnScreen = kbTopY,
                forceVisualScreenshot = forceVisual
            )
            updateChipsUi()
        }
    }

    private fun triggerCommitTranslation() {
        if (isTranslating) return
        if (!AiSecureConfig.isConfigured()) {
            Toast.makeText(context, "请先配置 AI 翻译 API Key", Toast.LENGTH_SHORT).show()
            openAiSettings()
            return
        }

        // Flush any remaining composing preedit
        val sourceToTranslate = (draftBuffer.toString() + currentPreedit).trim()
        if (sourceToTranslate.isEmpty()) return
        currentPreedit = ""
        service.postFcitxJob { reset() }

        isTranslating = true
        alternativesScroll.visibility = View.GONE
        renderDraftBox()

        activeTranslateJob?.cancel()
        activeTranslateJob = service.lifecycleScope.launch {
            // Ensure screen context is fresh (within last 6 seconds) before sending
            val a11y = ContextAccessibilityService.instance
            val now = System.currentTimeMillis()
            if (AiSecureConfig.enableScreenContext && a11y != null &&
                (latestSnapshot == null || now - (latestSnapshot?.capturedAtMs ?: 0L) > 6_000L)
            ) {
                val loc = IntArray(2)
                inputView.keyboardView.getLocationOnScreen(loc)
                latestSnapshot = a11y.captureSnapshot(
                    expectedPackage = currentPackageName,
                    keyboardTopYOnScreen = loc[1],
                    forceVisualScreenshot = false
                )
                updateChipsUi()
            }

            val snap = latestSnapshot
            val recentTurns = SessionContextStore.getRecentTurns(
                packageName = currentPackageName,
                windowTitle = snap?.windowTitle
            )

            service.finishComposing()

            val result = OpenAiCompatibleClient.streamTranslate(
                sourceText = sourceToTranslate,
                snapshot = snap,
                recentTurns = recentTurns,
                targetLanguage = AiSecureConfig.targetLanguage,
                tonePreset = AiSecureConfig.tonePreset,
                onPrimaryStreaming = { partialTranslation ->
                    launch(kotlinx.coroutines.Dispatchers.Main.immediate) {
                        service.currentInputConnection?.setComposingText(partialTranslation, 1)
                    }
                }
            )

            isTranslating = false
            result.onSuccess { translation ->
                service.currentInputConnection?.withBatchEdit {
                    setComposingText(translation.primaryText, 1)
                    finishComposingText()
                }
                SessionContextStore.recordTurn(
                    packageName = currentPackageName,
                    windowTitle = snap?.windowTitle,
                    sourceText = sourceToTranslate,
                    translatedText = translation.primaryText
                )
                draftBuffer.clear()
                renderDraftBox()
                renderAlternativesAndUndo(translation.alternatives)
            }.onFailure { err ->
                service.currentInputConnection?.finishComposingText()
                renderDraftBox()
                Toast.makeText(
                    context,
                    err.message ?: "翻译请求失败",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    private fun replaceLastCommittedTranslation(newText: String, restoreDraftSource: String? = null) {
        val prevUndo = SessionContextStore.lastUndoSnapshot ?: return
        val prevCommitted = prevUndo.committedTranslation
        val ic = service.currentInputConnection ?: return

        val before = ic.getTextBeforeCursor(prevCommitted.length + 4, 0)?.toString().orEmpty()
        ic.withBatchEdit {
            if (before.endsWith(prevCommitted)) {
                deleteSurroundingText(prevCommitted.length, 0)
            }
            if (newText.isNotEmpty()) {
                commitText(newText, 1)
            }
        }

        if (restoreDraftSource != null) {
            // Undo back to Chinese draft inside inline box
            SessionContextStore.consumeUndoSnapshot()
            draftBuffer.clear()
            draftBuffer.append(restoreDraftSource)
            alternativesScroll.visibility = View.GONE
            renderDraftBox()
        } else {
            // Switched to one of the tone alternatives
            SessionContextStore.updateLastCommittedTranslation(
                packageName = currentPackageName,
                windowTitle = latestSnapshot?.windowTitle,
                newTranslatedText = newText
            )
        }
    }

    private fun buildGboardStripUi(): LinearLayout {
        val containerBg = GradientDrawable().apply {
            setColor(theme.barColor)
        }

        // Row 1: Scrollable Gboard-style Context & Tone Micro-Chips
        contextChip = createPillChip(isAccent = false).apply {
            setOnClickListener { handleContextChipClick() }
        }
        visualCaptureChip = createPillChip(isAccent = false).apply {
            text = "📷 截屏识境"
            visibility = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) View.VISIBLE else View.GONE
            setOnClickListener {
                if (!ContextAccessibilityService.isServiceEnabled) {
                    promptEnableAccessibility()
                } else {
                    refreshScreenContext(forceVisual = true)
                }
            }
        }
        langChip = createPillChip(isAccent = false).apply {
            setOnClickListener { showLanguagePickerDialog() }
        }
        toneChip = createPillChip(isAccent = false).apply {
            setOnClickListener { showTonePickerDialog() }
        }
        closeChip = createPillChip(isAccent = false).apply {
            text = "✕ 收起"
            setOnClickListener { deactivate() }
        }

        val chipsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(8), context.dp(4), context.dp(8), context.dp(2))
            val gap = context.dp(6)
            listOf(contextChip, langChip, toneChip, visualCaptureChip, closeChip).forEachIndexed { idx, v ->
                addView(v, LinearLayout.LayoutParams(wrapContent, context.dp(26)).apply {
                    if (idx > 0) marginStart = gap
                })
            }
        }
        val chipsScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            addView(chipsRow, lParams(wrapContent, wrapContent))
        }

        // Row 2: Gboard Inline Source Box + Action Pill
        draftTextView = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
            setTextColor(theme.keyTextColor)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.START
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(12), context.dp(6), context.dp(6), context.dp(6))
        }

        clearDraftButton = TextView(context).apply {
            text = "⌫"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setTextColor(theme.altKeyTextColor)
            gravity = Gravity.CENTER
            visibility = View.GONE
            setPadding(context.dp(8), 0, context.dp(8), 0)
            background = rippleDrawable(theme.keyPressHighlightColor, pillDrawable(Color.TRANSPARENT, 14))
            setOnClickListener {
                draftBuffer.clear()
                currentPreedit = ""
                service.postFcitxJob { reset() }
                renderDraftBox()
            }
        }

        translateActionButton = TextView(context).apply {
            text = "译 ↵"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(theme.accentKeyTextColor)
            gravity = Gravity.CENTER
            setPadding(context.dp(14), 0, context.dp(14), 0)
            background = rippleDrawable(
                theme.keyPressHighlightColor,
                pillDrawable(theme.accentKeyBackgroundColor, 18)
            )
            setOnClickListener { triggerCommitTranslation() }
        }

        val inputCard = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillDrawable(theme.keyBackgroundColor, 20, strokeColor = theme.dividerColor)
            setPadding(0, context.dp(2), context.dp(4), context.dp(2))
            addView(draftTextView, LinearLayout.LayoutParams(0, wrapContent, 1f).apply {
                minimumHeight = context.dp(36)
            })
            addView(clearDraftButton, LinearLayout.LayoutParams(wrapContent, context.dp(32)))
            addView(translateActionButton, LinearLayout.LayoutParams(wrapContent, context.dp(32)).apply {
                marginStart = context.dp(4)
            })
        }

        val inputRowWrapper = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(context.dp(8), context.dp(2), context.dp(8), context.dp(6))
            addView(inputCard, LinearLayout.LayoutParams(matchParent, wrapContent))
        }

        // Row 3: Tone Alternatives & One-Tap Undo Strip (shown right after committing a translation)
        alternativesRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(context.dp(8), 0, context.dp(8), context.dp(6))
        }
        alternativesScroll = HorizontalScrollView(context).apply {
            isHorizontalScrollBarEnabled = false
            visibility = View.GONE
            addView(alternativesRow, lParams(wrapContent, wrapContent))
        }

        return LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = containerBg
            visibility = View.GONE
            addView(chipsScroll, LinearLayout.LayoutParams(matchParent, wrapContent))
            addView(inputRowWrapper, LinearLayout.LayoutParams(matchParent, wrapContent))
            addView(alternativesScroll, LinearLayout.LayoutParams(matchParent, wrapContent))
        }
    }

    private fun renderDraftBox() {
        if (!::draftTextView.isInitialized) return
        if (isTranslating) {
            draftTextView.setTextColor(theme.altKeyTextColor)
            draftTextView.text = "✨ 正在结合屏幕语境流式生成译文..."
            translateActionButton.text = "取消"
            translateActionButton.setOnClickListener {
                activeTranslateJob?.cancel()
                isTranslating = false
                service.currentInputConnection?.finishComposingText()
                renderDraftBox()
            }
            clearDraftButton.visibility = View.GONE
            return
        }

        translateActionButton.text = "译 ↵"
        translateActionButton.setOnClickListener { triggerCommitTranslation() }

        val committed = draftBuffer.toString()
        val pre = currentPreedit
        if (committed.isEmpty() && pre.isEmpty()) {
            draftTextView.setTextColor(theme.altKeyTextColor.alpha(0.75f))
            val langName = AiSecureConfig.targetLanguage.chipLabel
            draftTextView.text = "在此输入母语，按回车或「译 ↵」输出地道 $langName..."
            clearDraftButton.visibility = View.GONE
        } else {
            draftTextView.setTextColor(theme.keyTextColor)
            val ssb = SpannableStringBuilder(committed)
            if (pre.isNotEmpty()) {
                val start = ssb.length
                ssb.append(pre)
                ssb.setSpan(UnderlineSpan(), start, ssb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                ssb.setSpan(
                    ForegroundColorSpan(theme.accentKeyBackgroundColor),
                    start,
                    ssb.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            draftTextView.text = ssb
            clearDraftButton.visibility = View.VISIBLE
        }
    }

    private fun renderAlternativesAndUndo(alternatives: List<ToneAlternative>) {
        alternativesRow.removeAllViews()
        val gap = context.dp(6)

        val undoSnap = SessionContextStore.lastUndoSnapshot
        if (undoSnap != null) {
            val undoChip = createPillChip(isAccent = false).apply {
                text = "↶ 撤回改写"
                setOnClickListener {
                    replaceLastCommittedTranslation(
                        newText = "",
                        restoreDraftSource = undoSnap.sourceText
                    )
                }
            }
            alternativesRow.addView(
                undoChip,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, context.dp(28))
            )
        }

        alternatives.forEach { alt ->
            val pill = createPillChip(isAccent = false).apply {
                val preview = if (alt.text.length > 26) alt.text.take(26) + "…" else alt.text
                text = "✨ ${alt.label}：$preview"
                setOnClickListener {
                    replaceLastCommittedTranslation(newText = alt.text, restoreDraftSource = null)
                    Toast.makeText(context, "已切换为「${alt.label}」语气", Toast.LENGTH_SHORT).show()
                }
            }
            alternativesRow.addView(
                pill,
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, context.dp(28)).apply {
                    marginStart = gap
                }
            )
        }

        alternativesScroll.visibility =
            if (alternativesRow.childCount > 0) View.VISIBLE else View.GONE
    }

    private fun updateChipsUi() {
        if (!::contextChip.isInitialized) return
        langChip.text = "${AiSecureConfig.targetLanguage.chipLabel} ▾"
        toneChip.text = "🎭 ${AiSecureConfig.tonePreset.shortLabel} ▾"

        contextChip.text = when {
            !AiSecureConfig.enableScreenContext -> "👁️ 读屏已关"
            !ContextAccessibilityService.isServiceEnabled -> "👁️ 点此开启读屏语境"
            latestSnapshot != null -> latestSnapshot!!.summaryBadge()
            else -> "👁️ 点击感知屏幕"
        }
    }

    private fun handleContextChipClick() {
        if (!AiSecureConfig.enableScreenContext) {
            AiSecureConfig.enableScreenContext = true
            refreshScreenContext(forceVisual = false)
            return
        }
        if (!ContextAccessibilityService.isServiceEnabled) {
            promptEnableAccessibility()
            return
        }
        val snap = latestSnapshot
        val previewMsg = buildString {
            appendLine("当前应用：${snap?.packageName ?: currentPackageName ?: "未知"}")
            appendLine("识别对象/标题：${snap?.windowTitle ?: "（未检测到标题）"}")
            appendLine()
            if (snap?.messages.isNullOrEmpty()) {
                if (snap?.hasVisualScreenshot == true) {
                    appendLine("已捕获上半屏视觉截图（将随下次翻译发送给多模态 API 分析语境）。")
                } else {
                    appendLine("暂未提取到聊天气泡文本。若为游戏或图片界面，可点击「📷 截屏识境」。")
                }
            } else {
                appendLine("提取到的最近对话气泡：")
                snap!!.messages.forEach { m ->
                    appendLine("• [${m.role.promptTag}] ${HighContextPromptBuilder.maskSensitivePii(m.text)}")
                }
            }
            val turns = SessionContextStore.getRecentTurns(currentPackageName, snap?.windowTitle)
            if (turns.isNotEmpty()) {
                appendLine()
                appendLine("本会话短期记忆：已记住最近 ${turns.size} 轮人称与敬语风格")
            }
        }

        val dialog = AlertDialog.Builder(context)
            .setTitle("当前屏幕语境快照")
            .setMessage(previewMsg.trim())
            .setPositiveButton("重新读取") { _, _ ->
                refreshScreenContext(forceVisual = false)
            }
            .setNeutralButton("清空会话记忆") { _, _ ->
                SessionContextStore.clearSession(currentPackageName, snap?.windowTitle)
                latestSnapshot = null
                updateChipsUi()
                Toast.makeText(context, "已清空当前聊天记忆", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("关闭", null)
            .create()
        service.showDialog(dialog)
    }

    private fun promptEnableAccessibility() {
        val dialog = AlertDialog.Builder(context)
            .setTitle("开启按需屏幕语境识别")
            .setMessage(
                "开启无障碍服务后，输入法仅在您打开 AI 翻译栏时按需读取当前聊天窗口的上下文气泡，" +
                    "从而精准分辨日语敬语/简体、省略主语及双方关系。\n\n平时打字 0 后台监听、密码框自动熔断。"
            )
            .setPositiveButton("前往系统设置开启") { _, _ ->
                val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                context.startActivity(intent)
            }
            .setNegativeButton("暂不开启", null)
            .create()
        service.showDialog(dialog)
    }

    private fun showLanguagePickerDialog() {
        val entries = TargetLanguage.entries
        val labels = entries.map { "${it.chipLabel}  (${it.nativeName})" }.toTypedArray()
        val currentIdx = entries.indexOf(AiSecureConfig.targetLanguage).coerceAtLeast(0)
        val dialog = AlertDialog.Builder(context)
            .setTitle("选择翻译目标语言")
            .setSingleChoiceItems(labels, currentIdx) { dlg, which ->
                AiSecureConfig.targetLanguage = entries[which]
                updateChipsUi()
                renderDraftBox()
                dlg.dismiss()
            }
            .create()
        service.showDialog(dialog)
    }

    private fun showTonePickerDialog() {
        val entries = TonePreset.entries
        val labels = entries.map { "${it.shortLabel} — ${it.promptGuidance.take(26)}…" }.toTypedArray()
        val currentIdx = entries.indexOf(AiSecureConfig.tonePreset).coerceAtLeast(0)
        val dialog = AlertDialog.Builder(context)
            .setTitle("选择语境与礼貌度风格")
            .setSingleChoiceItems(labels, currentIdx) { dlg, which ->
                AiSecureConfig.tonePreset = entries[which]
                updateChipsUi()
                dlg.dismiss()
            }
            .create()
        service.showDialog(dialog)
    }

    private fun openAiSettings() {
        AppUtil.launchMainToAiTranslate(context)
    }

    private fun createPillChip(isAccent: Boolean): TextView = TextView(context).apply {
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
        paintFlags = paintFlags or Paint.SUBPIXEL_TEXT_FLAG
        maxLines = 1
        gravity = Gravity.CENTER
        setPadding(context.dp(10), 0, context.dp(10), 0)
        val bgColor = if (isAccent) theme.accentKeyBackgroundColor else theme.keyBackgroundColor
        val fgColor = if (isAccent) theme.accentKeyTextColor else theme.keyTextColor
        setTextColor(fgColor)
        background = rippleDrawable(
            theme.keyPressHighlightColor,
            pillDrawable(bgColor, 14)
        )
    }

    private fun pillDrawable(
        fillColor: Int,
        radiusDp: Int,
        strokeColor: Int? = null
    ): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = context.dp(radiusDp).toFloat()
        setColor(fillColor)
        if (strokeColor != null) {
            setStroke(context.dp(1), strokeColor.alpha(0.45f))
        }
    }

    companion object {
        const val EXTRA_OPEN_AI_SETTINGS = "org.fcitx.fcitx5.android.EXTRA_OPEN_AI_SETTINGS"
    }
}
