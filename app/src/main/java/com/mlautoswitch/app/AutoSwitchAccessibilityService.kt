package com.mlautoswitch.app

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.util.Log
import android.view.Display
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

class AutoSwitchAccessibilityService : AccessibilityService() {

    companion object {
        private const val TAG = "MLAutoSwitchService"
    }

    private val serviceScope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val isProcessing = AtomicBoolean(false)
    private var screenScannerJob: Job? = null

    override fun onServiceConnected() {
        super.onServiceConnected()
        ServiceState.init(applicationContext)
        ServiceState.setAccessibilityConnected(true)
        startUnityScreenScanner()
        Log.i(TAG, "AccessibilityService terhubung. Target: ${ServiceState.TARGET_PACKAGE}")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        if (!ServiceState.isRunning.value) return

        val eventPkg = event.packageName?.toString()
        val rootNode = rootInActiveWindow ?: return

        try {
            val activePkg = rootNode.packageName?.toString() ?: eventPkg
            if (activePkg != ServiceState.TARGET_PACKAGE) {
                return
            }

            if (isProcessing.get()) {
                return
            }

            val targetNode = findConfirmationCheckNode(rootNode)
            if (targetNode != null && isProcessing.compareAndSet(false, true)) {
                val bounds = Rect()
                targetNode.getBoundsInScreen(bounds)
                Log.i(TAG, "Node centang konfirmasi terdeteksi di $bounds")
                triggerConfirmationAndSwitch(targetNode, bounds.centerX().toFloat(), bounds.centerY().toFloat())
            }
        } finally {
            rootNode.recycle()
        }
    }

    private fun startUnityScreenScanner() {
        screenScannerJob?.cancel()
        screenScannerJob = serviceScope.launch {
            while (isActive) {
                delay(650L)
                if (!ServiceState.isRunning.value || !ServiceState.enablePixelDetector) continue
                if (isProcessing.get()) continue
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) continue

                val activePkg = rootInActiveWindow?.packageName?.toString()
                if (activePkg != ServiceState.TARGET_PACKAGE) continue

                val detectedPoint = detectMoontonCheckmarkOnScreen()
                if (detectedPoint != null && isProcessing.compareAndSet(false, true)) {
                    Log.i(TAG, "Centang biru Moonton terdeteksi di layar (${detectedPoint.first}, ${detectedPoint.second})")
                    triggerConfirmationAndSwitch(null, detectedPoint.first, detectedPoint.second)
                }
            }
        }
    }

    private fun triggerConfirmationAndSwitch(
        node: AccessibilityNodeInfo?,
        clickX: Float,
        clickY: Float
    ) {
        ServiceState.updateStatus("Centang terdeteksi (${clickX.toInt()}, ${clickY.toInt()})")

        serviceScope.launch {
            try {
                executeConfirmationClick(node, clickX, clickY)

                ServiceState.updateStatus("Menunggu ${ServiceState.delayBeforeSwitchMs} ms...")
                delay(ServiceState.delayBeforeSwitchMs)

                runSwitchApkSequence()
                ServiceState.updateStatus("Switch APK selesai · Siaga di latar belakang")
            } catch (e: Exception) {
                Log.e(TAG, "Gagal menjalankan urutan otomatisasi", e)
                ServiceState.updateStatus("Kesalahan: ${e.message}")
            } finally {
                delay(1200L)
                isProcessing.set(false)
            }
        }
    }

    private suspend fun detectMoontonCheckmarkOnScreen(): Pair<Float, Float>? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null

        return suspendCancellableCoroutine { continuation ->
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                mainExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val hwBuffer = screenshot.hardwareBuffer
                        val bitmap = Bitmap.wrapHardwareBuffer(hwBuffer, screenshot.colorSpace)
                            ?.copy(Bitmap.Config.ARGB_8888, false)
                        hwBuffer.close()

                        if (bitmap == null) {
                            if (continuation.isActive) continuation.resume(null)
                            return
                        }

                        try {
                            val centerX = (bitmap.width * ServiceState.checkmarkXPct).toInt()
                            val centerY = (bitmap.height * ServiceState.checkmarkYPct).toInt()
                            val radiusX = (bitmap.width * 0.045f).toInt().coerceAtLeast(16)
                            val radiusY = (bitmap.height * 0.045f).toInt().coerceAtLeast(16)

                            var cyanMatches = 0
                            var sumX = 0L
                            var sumY = 0L

                            val startX = (centerX - radiusX).coerceAtLeast(0)
                            val endX = (centerX + radiusX).coerceAtMost(bitmap.width - 1)
                            val startY = (centerY - radiusY).coerceAtLeast(0)
                            val endY = (centerY + radiusY).coerceAtMost(bitmap.height - 1)

                            for (y in startY..endY step 2) {
                                for (x in startX..endX step 2) {
                                    val pixel = bitmap.getPixel(x, y)
                                    val r = Color.red(pixel)
                                    val g = Color.green(pixel)
                                    val b = Color.blue(pixel)
                                    if (b >= 175 && g >= 135 && r <= 135 && (b - r) >= 60) {
                                        cyanMatches++
                                        sumX += x
                                        sumY += y
                                    }
                                }
                            }

                            if (cyanMatches >= 12) {
                                val avgX = (sumX / cyanMatches).toFloat()
                                val avgY = (sumY / cyanMatches).toFloat()
                                if (continuation.isActive) continuation.resume(avgX to avgY)
                            } else {
                                if (continuation.isActive) continuation.resume(null)
                            }
                        } finally {
                            bitmap.recycle()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        if (continuation.isActive) continuation.resume(null)
                    }
                }
            )
        }
    }

    private fun findConfirmationCheckNode(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null || !node.isVisibleToUser) return null

        val text = node.text?.toString()?.lowercase().orEmpty()
        val contentDesc = node.contentDescription?.toString()?.lowercase().orEmpty()
        val viewId = node.viewIdResourceName?.lowercase().orEmpty()
        val className = node.className?.toString().orEmpty()

        val matchesKeyword = ServiceState.confirmKeywords.any { keyword ->
            text.contains(keyword) || contentDesc.contains(keyword)
        }
        val matchesResourceId = ServiceState.confirmResourceIds.any { id ->
            viewId == id.lowercase()
        }
        val isCheckImageNode = className.contains("ImageView") &&
            (contentDesc.contains("check") || contentDesc.contains("centang") || viewId.contains("confirm"))

        if (matchesKeyword || matchesResourceId || isCheckImageNode) {
            return node
        }

        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val matched = findConfirmationCheckNode(child)
            if (matched != null) {
                return matched
            }
        }
        return null
    }

    private suspend fun executeConfirmationClick(
        node: AccessibilityNodeInfo?,
        centerX: Float,
        centerY: Float
    ) {
        if (node != null && ServiceState.clickMode == ClickMode.ACTION_CLICK_WITH_GESTURE_FALLBACK) {
            val clickableNode = findClickableAncestor(node)
            if (clickableNode != null && clickableNode.performAction(AccessibilityNodeInfo.ACTION_CLICK)) {
                Log.i(TAG, "Simulasi ACTION_CLICK berhasil")
                ServiceState.updateStatus("ACTION_CLICK berhasil dijalankan")
                return
            }
        }

        val tapped = performTapGesture(centerX, centerY)
        Log.i(TAG, "Simulasi dispatchGesture($centerX, $centerY) = $tapped")
        ServiceState.updateStatus("dispatchGesture (${centerX.toInt()}, ${centerY.toInt()}) = $tapped")
    }

    private fun findClickableAncestor(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        var current = node
        var depth = 0
        while (current != null && depth < 5) {
            if (current.isClickable) return current
            current = current.parent
            depth++
        }
        return null
    }

    private suspend fun runSwitchApkSequence() {
        val nextApk = ServiceState.nextQueuedApk(applicationContext)
        if (ServiceState.switchMethod == SwitchMethod.LAUNCH_QUEUED_PACKAGE && nextApk != null) {
            val launchIntent = packageManager.getLaunchIntentForPackage(nextApk.packageName)
            if (launchIntent != null) {
                launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(launchIntent)
                ServiceState.markApkOpened(nextApk.packageName, nextApk.label)
                val progress = ServiceState.apkProgress.value
                Log.i(TAG, "Auto switch ke APK: ${nextApk.label} (Dibuka: ${progress.openedCount}, Sisa: ${progress.remainingCount})")
                ServiceState.updateStatus(
                    "Membuka ${nextApk.label} · Dibuka: ${progress.openedCount} · Sisa: ${progress.remainingCount}"
                )
                return
            }
        }

        ServiceState.updateStatus("Menjalankan urutan Switch APK...")
        for ((index, step) in ServiceState.switchApkSequence.withIndex()) {
            if (!ServiceState.isRunning.value) break

            if (step.useGlobalRecentsFirst) {
                performGlobalAction(GLOBAL_ACTION_RECENTS)
                Log.i(TAG, "Langkah ${index + 1}: GLOBAL_ACTION_RECENTS")
            } else {
                performTapGesture(step.x, step.y)
                Log.i(TAG, "Langkah ${index + 1}: Tap (${step.x}, ${step.y}) - ${step.label}")
            }

            if (step.delayAfterMs > 0L) {
                delay(step.delayAfterMs)
            }
        }

        if (nextApk != null) {
            ServiceState.markApkOpened(nextApk.packageName, nextApk.label)
        }
    }

    private suspend fun performTapGesture(x: Float, y: Float): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false

        return suspendCancellableCoroutine { continuation ->
            val path = Path().apply { moveTo(x, y) }
            val stroke = GestureDescription.StrokeDescription(path, 0L, 60L)
            val gesture = GestureDescription.Builder().addStroke(stroke).build()

            val dispatched = dispatchGesture(
                gesture,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (continuation.isActive) continuation.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (continuation.isActive) continuation.resume(false)
                    }
                },
                null
            )

            if (!dispatched && continuation.isActive) {
                continuation.resume(false)
            }
        }
    }

    override fun onInterrupt() {
        Log.w(TAG, "AccessibilityService diinterupsi oleh sistem")
        ServiceState.updateStatus("Layanan aksesibilitas terinterupsi")
    }

    override fun onDestroy() {
        super.onDestroy()
        screenScannerJob?.cancel()
        ServiceState.setAccessibilityConnected(false)
        serviceScope.cancel()
    }
}
