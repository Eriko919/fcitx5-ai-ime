/*
 * SPDX-License-Identifier: LGPL-2.1-or-later
 */
package org.fcitx.fcitx5.android.ai

import android.accessibilityservice.AccessibilityService
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.util.Base64
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.RequiresApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import timber.log.Timber
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume
import kotlin.math.min

/**
 * Zero-polling on-demand screen context reader.
 * Does NOT monitor background typing or scrolling; only captures a single snapshot when
 * the user explicitly opens or triggers the Gboard-style AI translation strip.
 */
class ContextAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Timber.i("ContextAccessibilityService connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Intentionally no-op: zero background CPU/battery usage; snapshots are strictly on-demand.
    }

    override fun onInterrupt() {}

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        super.onDestroy()
    }

    suspend fun captureSnapshot(
        expectedPackage: String?,
        keyboardTopYOnScreen: Int,
        forceVisualScreenshot: Boolean = false
    ): ScreenContextSnapshot? = withContext(Dispatchers.Default) {
        if (!AiSecureConfig.enableScreenContext) return@withContext null

        val metrics = resources.displayMetrics
        val screenW = metrics.widthPixels.coerceAtLeast(1)
        val screenH = metrics.heightPixels.coerceAtLeast(1)
        val density = metrics.density
        val effectiveKbTop = if (keyboardTopYOnScreen in (screenH / 4)..screenH) {
            keyboardTopYOnScreen
        } else {
            (screenH * 0.60f).toInt()
        }
        val statusBarBottom = (28 * density).toInt()

        var resolvedPkg = expectedPackage.orEmpty()
        var parsedTitle: String? = null
        var parsedMessages: List<ScreenMessage> = emptyList()

        // 1. Spatial UI Node Tree Extraction
        val targetRoot = findForegroundAppRoot(expectedPackage)
        if (targetRoot != null) {
            resolvedPkg = targetRoot.packageName?.toString() ?: resolvedPkg
            if (AiSecureConfig.isPackageBlacklisted(resolvedPkg)) {
                return@withContext null
            }
            val collected = mutableListOf<RawTextNode>()
            collectVisibleTextNodes(
                node = targetRoot,
                out = collected,
                minY = statusBarBottom,
                maxY = effectiveKbTop,
                depth = 0
            )

            val headerBoundaryY = (screenH * 0.145f).toInt()
            parsedTitle = collected
                .filter { it.rect.centerY() <= headerBoundaryY && it.text.length in 1..28 }
                .filterNot { PURE_TIME_OR_COUNTER.matches(it.text) }
                .minByOrNull { it.rect.top }
                ?.text

            parsedMessages = classifyChatNodes(
                nodes = collected.filter { it.rect.centerY() > headerBoundaryY },
                windowTitle = parsedTitle,
                screenW = screenW,
                marginThresholdPx = (18 * density).toInt()
            )
        } else if (AiSecureConfig.isPackageBlacklisted(resolvedPkg)) {
            return@withContext null
        }

        // 2. API 30 Visual Upper-Screen Fallback (for games, image chats, or custom canvases)
        val shouldCaptureVisual = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            (forceVisualScreenshot || (parsedMessages.isEmpty() && AiSecureConfig.enableVisualFallback))

        val webpBase64 = if (shouldCaptureVisual) {
            captureUpperScreenWebpBase64(
                cropTopY = statusBarBottom,
                cropBottomY = effectiveKbTop
            )
        } else {
            null
        }

        ScreenContextSnapshot(
            packageName = resolvedPkg.ifBlank { "unknown" },
            windowTitle = parsedTitle,
            messages = parsedMessages,
            screenshotBase64Webp = webpBase64
        )
    }

    private fun findForegroundAppRoot(expectedPackage: String?): AccessibilityNodeInfo? {
        val selfPkg = packageName
        val interactiveWindows = try {
            windows
        } catch (_: Exception) {
            null
        }
        if (!interactiveWindows.isNullOrEmpty()) {
            val appWindows = interactiveWindows.filter { win ->
                win.type == AccessibilityWindowInfo.TYPE_APPLICATION &&
                    win.root?.packageName?.toString() != selfPkg
            }
            val matched = if (!expectedPackage.isNullOrBlank()) {
                appWindows.firstOrNull { it.root?.packageName?.toString() == expectedPackage }
            } else {
                null
            }
            (matched ?: appWindows.firstOrNull())?.root?.let { return it }
        }
        val active = try {
            rootInActiveWindow
        } catch (_: Exception) {
            null
        }
        return active?.takeIf { it.packageName?.toString() != selfPkg }
    }

    private data class RawTextNode(
        val text: String,
        val rect: Rect,
        val isEditable: Boolean,
        val isClickable: Boolean
    )

    private fun collectVisibleTextNodes(
        node: AccessibilityNodeInfo?,
        out: MutableList<RawTextNode>,
        minY: Int,
        maxY: Int,
        depth: Int
    ) {
        if (node == null || depth > 28 || out.size >= 140) return
        if (!node.isVisibleToUser || node.isPassword) return

        val rect = Rect()
        node.getBoundsInScreen(rect)

        val rawText = node.text?.toString()?.trim()
        if (!rawText.isNullOrEmpty() &&
            !node.isEditable &&
            rect.height() > 6 &&
            rect.width() > 6 &&
            rect.bottom > minY &&
            rect.top < maxY
        ) {
            out.add(
                RawTextNode(
                    text = rawText,
                    rect = rect,
                    isEditable = node.isEditable,
                    isClickable = node.isClickable
                )
            )
        }

        val count = node.childCount
        for (i in 0 until count) {
            collectVisibleTextNodes(node.getChild(i), out, minY, maxY, depth + 1)
        }
    }

    private fun classifyChatNodes(
        nodes: List<RawTextNode>,
        windowTitle: String?,
        screenW: Int,
        marginThresholdPx: Int
    ): List<ScreenMessage> {
        if (nodes.isEmpty()) return emptyList()
        val deduplicated = mutableListOf<RawTextNode>()

        for (candidate in nodes) {
            val t = candidate.text
            if (t == windowTitle) continue
            if (PURE_TIME_OR_COUNTER.matches(t)) continue
            if (t in UI_NOISE_WORDS && candidate.isClickable) continue
            // Skip duplicate parent/child container text at nearly identical vertical position
            val duplicate = deduplicated.any { existing ->
                kotlin.math.abs(existing.rect.top - candidate.rect.top) < 12 &&
                    (existing.text == t || existing.text.contains(t) || t.contains(existing.text))
            }
            if (!duplicate) {
                deduplicated.add(candidate)
            }
        }

        return deduplicated
            .sortedWith(compareBy<RawTextNode> { it.rect.top }.thenBy { it.rect.left })
            .map { item ->
                val widthRatio = item.rect.width().toFloat() / screenW
                val centerXRatio = item.rect.exactCenterX() / screenW
                val leftMargin = item.rect.left
                val rightMargin = (screenW - item.rect.right).coerceAtLeast(0)

                val role = when {
                    widthRatio >= 0.85f -> ChatRole.PAGE_CONTEXT
                    rightMargin + marginThresholdPx < leftMargin || centerXRatio >= 0.54f -> ChatRole.ME
                    else -> ChatRole.OTHER
                }
                ScreenMessage(
                    role = role,
                    text = item.text.take(280),
                    topY = item.rect.top
                )
            }
            .takeLast(8)
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private suspend fun captureUpperScreenWebpBase64(
        cropTopY: Int,
        cropBottomY: Int
    ): String? = withTimeoutOrNull(2_800L) {
        val rawBitmap = suspendCancellableCoroutine<Bitmap?> { cont ->
            try {
                takeScreenshot(
                    Display.DEFAULT_DISPLAY,
                    mainExecutor,
                    object : TakeScreenshotCallback {
                        override fun onSuccess(screenshot: ScreenshotResult) {
                            val hwBuffer = screenshot.hardwareBuffer
                            val wrapped = try {
                                Bitmap.wrapHardwareBuffer(hwBuffer, screenshot.colorSpace)
                                    ?.copy(Bitmap.Config.ARGB_8888, false)
                            } catch (e: Exception) {
                                Timber.w(e, "Failed to wrap screenshot hardware buffer")
                                null
                            } finally {
                                hwBuffer.close()
                            }
                            if (cont.isActive) cont.resume(wrapped)
                        }

                        override fun onFailure(errorCode: Int) {
                            Timber.w("takeScreenshot failed with errorCode=$errorCode")
                            if (cont.isActive) cont.resume(null)
                        }
                    }
                )
            } catch (e: Exception) {
                Timber.w(e, "takeScreenshot exception")
                if (cont.isActive) cont.resume(null)
            }
        } ?: return@withTimeoutOrNull null

        try {
            val safeTop = cropTopY.coerceIn(0, (rawBitmap.height - 32).coerceAtLeast(0))
            val safeBottom = cropBottomY.coerceIn(safeTop + 32, rawBitmap.height)
            val cropped = Bitmap.createBitmap(
                rawBitmap,
                0,
                safeTop,
                rawBitmap.width,
                safeBottom - safeTop
            )
            val maxTargetDim = 384
            val maxSide = maxOf(cropped.width, cropped.height)
            val scaled = if (maxSide > maxTargetDim) {
                val ratio = maxTargetDim.toFloat() / maxSide
                val targetW = (cropped.width * ratio).toInt().coerceAtLeast(32)
                val targetH = (cropped.height * ratio).toInt().coerceAtLeast(32)
                Bitmap.createScaledBitmap(cropped, targetW, targetH, true)
            } else {
                cropped
            }

            val baos = ByteArrayOutputStream()
            @Suppress("DEPRECATION")
            val format = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                Bitmap.CompressFormat.WEBP_LOSSY
            } else {
                Bitmap.CompressFormat.WEBP
            }
            scaled.compress(format, 60, baos)
            if (scaled !== cropped) scaled.recycle()
            if (cropped !== rawBitmap) cropped.recycle()
            Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        } catch (e: Exception) {
            Timber.w(e, "Failed to crop/encode upper-screen screenshot")
            null
        } finally {
            rawBitmap.recycle()
        }
    }

    companion object {
        @Volatile
        var instance: ContextAccessibilityService? = null
            private set

        val isServiceEnabled: Boolean
            get() = instance != null

        private val PURE_TIME_OR_COUNTER = Regex(
            """^(\d{1,2}:\d{2}(\s*[APap][Mm])?|(上午|下午|昨日|昨天|既読|已读)\s*\d{0,2}:?\d{0,2}|\d{1,3}\+?)$"""
        )

        private val UI_NOISE_WORDS = setOf(
            "发送", "Send", "送信", "返回", "Back", "通話", "+"
        )
    }
}
