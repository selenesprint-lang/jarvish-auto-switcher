package com.mlautoswitch.app

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject

data class ClickStep(
    val label: String,
    val x: Float,
    val y: Float,
    val delayAfterMs: Long = 450L,
    val useGlobalRecentsFirst: Boolean = false
)

data class ApkQueueItem(
    val label: String,
    val packageName: String,
    val source: String = "manual"
)

data class ApkProgress(
    val openedCount: Int = 0,
    val remainingCount: Int = 0,
    val totalCount: Int = 0,
    val lastOpenedLabel: String = ""
)

enum class ClickMode {
    ACTION_CLICK_WITH_GESTURE_FALLBACK,
    DISPATCH_GESTURE_ONLY
}

enum class SwitchMethod {
    GESTURE_SEQUENCE,
    LAUNCH_QUEUED_PACKAGE
}

object ServiceState {
    private const val PREFS_NAME = "ml_autoswitch_prefs"
    private const val KEY_IS_RUNNING = "is_running"
    private const val KEY_SWITCH_DELAY_MS = "switch_delay_ms"
    private const val KEY_APK_QUEUE = "apk_queue_json"
    private const val KEY_QUEUE_INDEX = "apk_queue_index"

    const val TARGET_PACKAGE = "com.mobile.legends"
    const val DEFAULT_DELAY_MS = 1500L

    private val _isRunning = MutableStateFlow(false)
    val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

    private val _isAccessibilityConnected = MutableStateFlow(false)
    val isAccessibilityConnected: StateFlow<Boolean> = _isAccessibilityConnected.asStateFlow()

    private val _lastStatusText = MutableStateFlow("Menunggu layanan dimulai")
    val lastStatusText: StateFlow<String> = _lastStatusText.asStateFlow()

    private val _apkQueue = MutableStateFlow(
        listOf(
            ApkQueueItem(
                label = "Mobile Legends (Slot 2)",
                packageName = "com.mobile.legends.clone",
                source = "preset"
            )
        )
    )
    val apkQueue: StateFlow<List<ApkQueueItem>> = _apkQueue.asStateFlow()

    private val openedPackages = linkedSetOf<String>()

    private val _apkProgress = MutableStateFlow(
        ApkProgress(openedCount = 0, remainingCount = 1, totalCount = 1, lastOpenedLabel = "")
    )
    val apkProgress: StateFlow<ApkProgress> = _apkProgress.asStateFlow()

    private var currentQueueIndex = 0

    var clickMode: ClickMode = ClickMode.ACTION_CLICK_WITH_GESTURE_FALLBACK
    var switchMethod: SwitchMethod = SwitchMethod.LAUNCH_QUEUED_PACKAGE
    var delayBeforeSwitchMs: Long = DEFAULT_DELAY_MS

    var enablePixelDetector: Boolean = true
    var checkmarkXPct: Float = 0.295f
    var checkmarkYPct: Float = 0.942f

    val confirmKeywords = listOf(
        "saya telah membaca dan menyetujui",
        "persyaratan dan kebijakan privasi",
        "moonton",
        "konfirmasi",
        "confirm",
        "centang",
        "check",
        "ok",
        "✓",
        "✔"
    )
    val confirmResourceIds = listOf(
        "com.mobile.legends:id/iv_confirm",
        "com.mobile.legends:id/btn_confirm",
        "com.mobile.legends:id/check_icon"
    )

    val switchApkSequence = mutableListOf(
        ClickStep(
            label = "Buka Recent Apps / App Switcher",
            x = 0f,
            y = 0f,
            delayAfterMs = 500L,
            useGlobalRecentsFirst = true
        ),
        ClickStep(
            label = "Klik Kartu APK Selanjutnya",
            x = 540f,
            y = 1120f,
            delayAfterMs = 400L
        ),
        ClickStep(
            label = "Konfirmasi Fokus APK Baru",
            x = 540f,
            y = 960f,
            delayAfterMs = 0L
        )
    )

    fun init(context: Context) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        _isRunning.value = prefs.getBoolean(KEY_IS_RUNNING, false)
        delayBeforeSwitchMs = prefs.getLong(KEY_SWITCH_DELAY_MS, DEFAULT_DELAY_MS)
        currentQueueIndex = prefs.getInt(KEY_QUEUE_INDEX, 0)

        val savedQueueJson = prefs.getString(KEY_APK_QUEUE, null)
        if (!savedQueueJson.isNullOrBlank()) {
            runCatching {
                val arr = JSONArray(savedQueueJson)
                val parsed = buildList {
                    for (i in 0 until arr.length()) {
                        val obj = arr.getJSONObject(i)
                        add(
                            ApkQueueItem(
                                label = obj.getString("label"),
                                packageName = obj.getString("packageName"),
                                source = obj.optString("source", "file")
                            )
                        )
                    }
                }
                if (parsed.isNotEmpty()) {
                    _apkQueue.value = parsed
                }
            }
        }
        refreshProgress("")
    }

    fun addApkToQueue(context: Context, item: ApkQueueItem) {
        val existing = _apkQueue.value.filterNot { it.packageName == item.packageName }
        val updated = existing + item
        _apkQueue.value = updated
        persistQueue(context, updated)
        refreshProgress(_apkProgress.value.lastOpenedLabel)
    }

    fun removeApkAt(context: Context, index: Int) {
        val current = _apkQueue.value
        if (index !in current.indices) return
        val updated = current.toMutableList().apply { removeAt(index) }
        _apkQueue.value = updated
        currentQueueIndex = 0
        persistQueue(context, updated)
        refreshProgress(_apkProgress.value.lastOpenedLabel)
    }

    fun nextQueuedApk(context: Context): ApkQueueItem? {
        val list = _apkQueue.value
        if (list.isEmpty()) return null
        val item = list[currentQueueIndex % list.size]
        currentQueueIndex = (currentQueueIndex + 1) % list.size
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putInt(KEY_QUEUE_INDEX, currentQueueIndex)
            .apply()
        return item
    }

    fun markApkOpened(packageName: String, label: String) {
        openedPackages.add(packageName)
        refreshProgress(label)
    }

    fun resetOpenedProgress() {
        openedPackages.clear()
        refreshProgress("")
    }

    private fun refreshProgress(lastOpenedLabel: String) {
        val total = _apkQueue.value.size
        val opened = openedPackages.size.coerceAtMost(total)
        val remaining = (total - opened).coerceAtLeast(0)
        _apkProgress.value = ApkProgress(
            openedCount = opened,
            remainingCount = remaining,
            totalCount = total,
            lastOpenedLabel = lastOpenedLabel
        )
    }

    private fun persistQueue(context: Context, items: List<ApkQueueItem>) {
        val arr = JSONArray()
        items.forEach { item ->
            arr.put(
                JSONObject().apply {
                    put("label", item.label)
                    put("packageName", item.packageName)
                    put("source", item.source)
                }
            )
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_APK_QUEUE, arr.toString())
            .apply()
    }

    fun setRunning(context: Context, running: Boolean) {
        _isRunning.value = running
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_IS_RUNNING, running)
            .apply()
        _lastStatusText.value = if (running) {
            "Aktif memantau $TARGET_PACKAGE"
        } else {
            "Pemantauan dihentikan"
        }
    }

    fun setAccessibilityConnected(connected: Boolean) {
        _isAccessibilityConnected.value = connected
    }

    fun updateStatus(message: String) {
        _lastStatusText.value = message
    }
}
