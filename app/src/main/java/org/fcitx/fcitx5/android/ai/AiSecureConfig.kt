/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.ai

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.core.content.edit
import org.fcitx.fcitx5.android.utils.appContext
import timber.log.Timber
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

object AiSecureConfig {

    private const val PREFS_NAME = "fcitx5_ai_translate_prefs"
    private const val KEYSTORE_PROVIDER = "AndroidKeyStore"
    private const val KEY_ALIAS = "fcitx5_ai_api_key_aes_gcm"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val GCM_TAG_BITS = 128

    private val DEFAULT_BLACKLIST = setOf(
        "com.eg.android.AlipayGphone",
        "com.unionpay",
        "com.bitwarden.mobile",
        "com.agilebits.onepassword",
        "keepass2android.keepass2android"
    )

    private val prefs: SharedPreferences by lazy {
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    var baseUrl: String
        get() = prefs.getString("base_url", "https://generativelanguage.googleapis.com/v1beta/openai")?.trim()
            .takeUnless { it.isNullOrEmpty() } ?: "https://generativelanguage.googleapis.com/v1beta/openai"
        set(value) = prefs.edit { putString("base_url", value.trim()) }

    var modelName: String
        get() = prefs.getString("model_name", "gemini-3.5-flash-lite")?.trim()
            .takeUnless { it.isNullOrEmpty() } ?: "gemini-3.5-flash-lite"
        set(value) = prefs.edit { putString("model_name", value.trim()) }

    var apiKey: String
        get() {
            val raw = prefs.getString("api_key_enc", null) ?: return ""
            return decrypt(raw)
        }
        set(value) {
            val trimmed = value.trim()
            if (trimmed.isEmpty()) {
                prefs.edit { remove("api_key_enc") }
            } else {
                prefs.edit { putString("api_key_enc", encrypt(trimmed)) }
            }
        }

    var targetLanguage: TargetLanguage
        get() = TargetLanguage.fromCode(
            prefs.getString("target_lang", TargetLanguage.JAPANESE.code) ?: TargetLanguage.JAPANESE.code
        )
        set(value) = prefs.edit { putString("target_lang", value.code) }

    var tonePreset: TonePreset
        get() = TonePreset.fromId(
            prefs.getString("tone_preset", TonePreset.AUTO.id) ?: TonePreset.AUTO.id
        )
        set(value) = prefs.edit { putString("tone_preset", value.id) }

    var userPersona: String
        get() = prefs.getString(
            "user_persona",
            "日语默认避免生硬使用「あなた」；正式场合自称「私」，熟人场合自然省略主语。"
        ) ?: ""
        set(value) = prefs.edit { putString("user_persona", value.trim()) }

    var enableScreenContext: Boolean
        get() = prefs.getBoolean("enable_screen_context", true)
        set(value) = prefs.edit { putBoolean("enable_screen_context", value) }

    var enableVisualFallback: Boolean
        get() = prefs.getBoolean("enable_visual_fallback", true)
        set(value) = prefs.edit { putBoolean("enable_visual_fallback", value) }

    var customBlacklistCsv: String
        get() = prefs.getString("custom_blacklist_csv", "") ?: ""
        set(value) = prefs.edit { putString("custom_blacklist_csv", value.trim()) }

    fun isPackageBlacklisted(packageName: String?): Boolean {
        if (packageName.isNullOrBlank()) return false
        if (packageName in DEFAULT_BLACKLIST) return true
        val custom = customBlacklistCsv.split(',', ';', '\n')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
        return custom.any { packageName.equals(it, ignoreCase = true) }
    }

    fun isConfigured(): Boolean = apiKey.isNotBlank() && baseUrl.isNotBlank() && modelName.isNotBlank()

    fun maskedApiKeySummary(): String {
        val key = apiKey
        if (key.isBlank()) return "未配置（点击填入 API Key）"
        if (key.length <= 8) return "••••••••"
        return "${key.take(4)}••••${key.takeLast(4)}"
    }

    private fun getOrCreateSecretKey(): SecretKey {
        val keyStore = KeyStore.getInstance(KEYSTORE_PROVIDER).apply { load(null) }
        (keyStore.getEntry(KEY_ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey?.let {
            return it
        }
        val keyGenerator = KeyGenerator.getInstance(
            KeyProperties.KEY_ALGORITHM_AES,
            KEYSTORE_PROVIDER
        )
        val spec = KeyGenParameterSpec.Builder(
            KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    private fun encrypt(plainText: String): String = try {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateSecretKey())
        val iv = Base64.encodeToString(cipher.iv, Base64.NO_WRAP)
        val cipherBytes = cipher.doFinal(plainText.toByteArray(Charsets.UTF_8))
        val payload = Base64.encodeToString(cipherBytes, Base64.NO_WRAP)
        "$iv:$payload"
    } catch (e: Exception) {
        Timber.e(e, "Failed to encrypt API key")
        ""
    }

    private fun decrypt(stored: String): String = try {
        val parts = stored.split(':', limit = 2)
        if (parts.size != 2) return ""
        val iv = Base64.decode(parts[0], Base64.NO_WRAP)
        val cipherBytes = Base64.decode(parts[1], Base64.NO_WRAP)
        val cipher = Cipher.getInstance(TRANSFORMATION)
        cipher.init(Cipher.DECRYPT_MODE, getOrCreateSecretKey(), GCMParameterSpec(GCM_TAG_BITS, iv))
        String(cipher.doFinal(cipherBytes), Charsets.UTF_8)
    } catch (e: Exception) {
        Timber.e(e, "Failed to decrypt API key")
        ""
    }
}
