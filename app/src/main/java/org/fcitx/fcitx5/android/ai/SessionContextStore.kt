/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.ai

import android.util.LruCache

/**
 * Keeps short-term per-conversation memory in RAM only (never persisted to disk),
 * ensuring consistent pronouns (私/僕/俺), honorific levels, and terminology across turns.
 */
object SessionContextStore {

    private const val MAX_SESSIONS = 24
    private const val MAX_TURNS_PER_SESSION = 4
    private const val TURN_TTL_MS = 45 * 60 * 1000L // 45 minutes

    private val sessions = LruCache<String, ArrayDeque<TranslationTurn>>(MAX_SESSIONS)

    @Volatile
    var lastUndoSnapshot: UndoSnapshot? = null
        private set

    private fun sessionKey(packageName: String?, windowTitle: String?): String =
        "${packageName.orEmpty()}::${windowTitle.orEmpty()}"

    @Synchronized
    fun recordTurn(
        packageName: String?,
        windowTitle: String?,
        sourceText: String,
        translatedText: String
    ) {
        val key = sessionKey(packageName, windowTitle)
        val deque = sessions.get(key) ?: ArrayDeque<TranslationTurn>().also {
            sessions.put(key, it)
        }
        pruneExpired(deque)
        while (deque.size >= MAX_TURNS_PER_SESSION) {
            deque.removeFirst()
        }
        deque.addLast(TranslationTurn(sourceText, translatedText))
        lastUndoSnapshot = UndoSnapshot(sourceText, translatedText)
    }

    @Synchronized
    fun updateLastCommittedTranslation(
        packageName: String?,
        windowTitle: String?,
        newTranslatedText: String
    ) {
        val undo = lastUndoSnapshot ?: return
        lastUndoSnapshot = undo.copy(committedTranslation = newTranslatedText)
        val key = sessionKey(packageName, windowTitle)
        val deque = sessions.get(key) ?: return
        if (deque.isNotEmpty()) {
            val last = deque.removeLast()
            deque.addLast(last.copy(translatedText = newTranslatedText))
        }
    }

    @Synchronized
    fun getRecentTurns(packageName: String?, windowTitle: String?): List<TranslationTurn> {
        val key = sessionKey(packageName, windowTitle)
        val deque = sessions.get(key) ?: return emptyList()
        pruneExpired(deque)
        return deque.toList()
    }

    @Synchronized
    fun consumeUndoSnapshot(): UndoSnapshot? {
        val snap = lastUndoSnapshot
        lastUndoSnapshot = null
        return snap
    }

    @Synchronized
    fun clearSession(packageName: String?, windowTitle: String?) {
        sessions.remove(sessionKey(packageName, windowTitle))
    }

    @Synchronized
    fun clearAll() {
        sessions.evictAll()
        lastUndoSnapshot = null
    }

    private fun pruneExpired(deque: ArrayDeque<TranslationTurn>) {
        val now = System.currentTimeMillis()
        while (deque.isNotEmpty() && now - deque.first().timestampMs > TURN_TTL_MS) {
            deque.removeFirst()
        }
    }
}
