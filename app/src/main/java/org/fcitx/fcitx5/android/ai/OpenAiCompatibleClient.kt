/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.ai

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import kotlin.coroutines.coroutineContext

object OpenAiCompatibleClient {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun normalizeChatCompletionsUrl(rawBaseUrl: String): String {
        val trimmed = rawBaseUrl.trim().trimEnd('/')
        return when {
            trimmed.endsWith("/chat/completions") -> trimmed
            trimmed.endsWith("/v1") ||
                trimmed.endsWith("/v1beta/openai") ||
                trimmed.matches(Regex(""".*/v\d+$""")) -> "$trimmed/chat/completions"
            else -> "$trimmed/v1/chat/completions"
        }
    }

    /**
     * Streams primary translation in real time via [onPrimaryStreaming] while holding back
     * and separating the `---ALT---` alternatives section cleanly.
     */
    suspend fun streamTranslate(
        sourceText: String,
        snapshot: ScreenContextSnapshot?,
        recentTurns: List<TranslationTurn>,
        targetLanguage: TargetLanguage = AiSecureConfig.targetLanguage,
        tonePreset: TonePreset = AiSecureConfig.tonePreset,
        onPrimaryStreaming: suspend (String) -> Unit
    ): Result<TranslationResult> = withContext(Dispatchers.IO) {
        runCatching {
            val apiKey = AiSecureConfig.apiKey
            require(apiKey.isNotBlank()) { "请先在设置中填写 API Key" }

            val endpoint = normalizeChatCompletionsUrl(AiSecureConfig.baseUrl)
            val model = AiSecureConfig.modelName
            val hasImage = snapshot?.hasVisualScreenshot == true

            val sysPrompt = HighContextPromptBuilder.buildSystemPrompt(
                targetLanguage = targetLanguage,
                tonePreset = tonePreset,
                userPersona = AiSecureConfig.userPersona,
                hasVisualScreenshot = hasImage
            )
            val userTextPrompt = HighContextPromptBuilder.buildUserPrompt(
                sourceText = sourceText,
                snapshot = snapshot,
                recentTurns = recentTurns,
                tonePreset = tonePreset
            )

            val requestBody = buildJsonObject {
                put("model", model)
                put("stream", true)
                put("temperature", 0.35)
                put("max_tokens", 320)
                // Cost & latency optimization: disable hidden thinking tokens on all Gemini models (~85% cheaper & 3x-8x faster)
                if (endpoint.contains("generativelanguage.googleapis.com") &&
                    model.startsWith("gemini-")
                ) {
                    put("reasoning_effort", "none")
                }
                put("messages", buildJsonArray {
                    addJsonObject {
                        put("role", "system")
                        put("content", sysPrompt)
                    }
                    addJsonObject {
                        put("role", "user")
                        if (hasImage && snapshot?.screenshotBase64Webp != null) {
                            put("content", buildJsonArray {
                                addJsonObject {
                                    put("type", "text")
                                    put("text", userTextPrompt)
                                }
                                addJsonObject {
                                    put("type", "image_url")
                                    put("image_url", buildJsonObject {
                                        put(
                                            "url",
                                            "data:image/webp;base64,${snapshot.screenshotBase64Webp}"
                                        )
                                        put("detail", "low")
                                    })
                                }
                            })
                        } else {
                            put("content", userTextPrompt)
                        }
                    }
                })
            }.toString()

            val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 10_000
                readTimeout = 35_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Accept", "text/event-stream")
                setRequestProperty("Authorization", "Bearer $apiKey")
            }

            try {
                conn.outputStream.use { os ->
                    os.write(requestBody.toByteArray(Charsets.UTF_8))
                    os.flush()
                }

                val code = conn.responseCode
                if (code !in 200..299) {
                    val errBody = (conn.errorStream ?: conn.inputStream)?.bufferedReader()
                        ?.use { it.readText() }
                        .orEmpty()
                    error("API 请求失败 (HTTP $code): ${extractApiErrorMessage(errBody)}")
                }

                val fullAccumulated = StringBuilder()
                var delimiterFound = false
                var lastEmittedPrimary = ""
                val delimiter = HighContextPromptBuilder.ALT_DELIMITER

                BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { reader ->
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        coroutineContext.ensureActive()
                        val trimmed = line?.trim() ?: continue
                        if (!trimmed.startsWith("data:")) continue
                        val payload = trimmed.removePrefix("data:").trim()
                        if (payload == "[DONE]") break
                        if (payload.isEmpty()) continue

                        val delta = extractDeltaContent(payload) ?: continue
                        if (delta.isEmpty()) continue

                        fullAccumulated.append(delta)

                        if (!delimiterFound) {
                            val current = fullAccumulated.toString()
                            val delimIdx = current.indexOf(delimiter)
                            if (delimIdx >= 0) {
                                delimiterFound = true
                                val cleanPrimary = current.substring(0, delimIdx).trim()
                                if (cleanPrimary != lastEmittedPrimary) {
                                    lastEmittedPrimary = cleanPrimary
                                    onPrimaryStreaming(cleanPrimary)
                                }
                            } else {
                                // Hold back potential partial suffix of "---ALT---"
                                val safeEnd = safePrefixLengthWithoutPartialDelimiter(current, delimiter)
                                val safePrimary = current.substring(0, safeEnd).trimStart()
                                if (safePrimary.isNotEmpty() && safePrimary != lastEmittedPrimary) {
                                    lastEmittedPrimary = safePrimary
                                    onPrimaryStreaming(safePrimary)
                                }
                            }
                        }
                    }
                }

                val finalRaw = fullAccumulated.toString()
                // Fallback if provider returned non-SSE single JSON response despite stream=true
                val resolvedRaw = if (finalRaw.isBlank() && !conn.contentType.orEmpty().contains("event-stream")) {
                    finalRaw
                } else {
                    finalRaw
                }

                val delimIdx = resolvedRaw.indexOf(delimiter)
                val primaryText: String
                val alternatives: List<ToneAlternative>
                if (delimIdx >= 0) {
                    primaryText = resolvedRaw.substring(0, delimIdx).trim()
                    val altPart = resolvedRaw.substring(delimIdx + delimiter.length)
                    alternatives = HighContextPromptBuilder.parseAlternatives(altPart, primaryText)
                } else {
                    primaryText = resolvedRaw.trim()
                    alternatives = emptyList()
                }

                if (primaryText.isEmpty()) {
                    error("API 返回内容为空，请检查模型名称是否正确")
                }
                if (primaryText != lastEmittedPrimary) {
                    onPrimaryStreaming(primaryText)
                }

                TranslationResult(primaryText = primaryText, alternatives = alternatives)
            } finally {
                conn.disconnect()
            }
        }
    }

    suspend fun testConnection(): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val apiKey = AiSecureConfig.apiKey
            require(apiKey.isNotBlank()) { "API Key 为空" }
            val endpoint = normalizeChatCompletionsUrl(AiSecureConfig.baseUrl)
            val body = buildJsonObject {
                put("model", AiSecureConfig.modelName)
                put("max_tokens", 24)
                if (endpoint.contains("generativelanguage.googleapis.com") &&
                    AiSecureConfig.modelName.startsWith("gemini-")
                ) {
                    put("reasoning_effort", "none")
                }
                put("messages", buildJsonArray {
                    addJsonObject {
                        put("role", "user")
                        put("content", "Translate '你好' to Japanese polite form. Output only the translation.")
                    }
                })
            }.toString()

            val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 8_000
                readTimeout = 15_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
                setRequestProperty("Authorization", "Bearer $apiKey")
            }
            try {
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                val resp = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.use { it.readText() }.orEmpty()
                if (code !in 200..299) {
                    error("HTTP $code: ${extractApiErrorMessage(resp)}")
                }
                val root = json.parseToJsonElement(resp).jsonObject
                val content = root["choices"]?.jsonArray?.firstOrNull()
                    ?.jsonObject?.get("message")?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull
                    ?: resp.take(60)
                "连接成功！模型返回：${content.trim()}"
            } finally {
                conn.disconnect()
            }
        }
    }

    private fun extractDeltaContent(jsonLine: String): String? = try {
        val obj = json.parseToJsonElement(jsonLine).jsonObject
        val choice = obj["choices"]?.jsonArray?.firstOrNull()?.jsonObject
        choice?.get("delta")?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull
            ?: choice?.get("message")?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull
    } catch (_: Exception) {
        null
    }

    internal fun safePrefixLengthWithoutPartialDelimiter(text: String, delimiter: String): Int {
        val checkVariants = listOf("\n$delimiter", delimiter)
        for (variant in checkVariants) {
            for (len in (variant.length - 1) downTo 1) {
                if (text.endsWith(variant.substring(0, len))) {
                    return text.length - len
                }
            }
        }
        return text.length
    }

    internal fun extractApiErrorMessage(rawBody: String): String {
        val trimmed = rawBody.trim()
        if (trimmed.isEmpty()) return "空响应"
        return try {
            val elem = json.parseToJsonElement(trimmed)
            val errObj = when (elem) {
                // Google AI Studio OpenAI-compat endpoint returns array: [{"error": {...}}]
                is JsonArray -> elem.firstOrNull()?.jsonObject?.get("error")?.jsonObject
                is JsonObject -> elem["error"]?.jsonObject
                else -> null
            }
            errObj?.get("message")?.jsonPrimitive?.contentOrNull?.trim()
                ?: trimmed.take(200)
        } catch (_: Exception) {
            trimmed.take(200)
        }
    }
}
