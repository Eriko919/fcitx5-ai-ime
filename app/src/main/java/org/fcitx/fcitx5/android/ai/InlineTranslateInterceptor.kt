/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.ai

/**
 * Intercepts committed text, composing preedit, backspace, and return key events from
 * [org.fcitx.fcitx5.android.input.FcitxInputMethodService] when the Gboard-style inline
 * translation strip is active, keeping raw native-language typing inside the keyboard strip
 * while streaming only polished translations into the target application's editor.
 */
interface InlineTranslateInterceptor {
    val isActive: Boolean
    fun onComposingText(preedit: String): Boolean
    fun onCommitText(text: String): Boolean
    fun onBackspaceKey(): Boolean
    fun onDeleteSurrounding(before: Int, after: Int): Boolean
    fun onReturnKey(): Boolean
}
