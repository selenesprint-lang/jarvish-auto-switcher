package com.mlautoswitch.app

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.text.TextUtils
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.launch
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var tvAccessibilityStatus: TextView
    private lateinit var tvOverlayStatus: TextView
    private lateinit var tvServiceState: TextView
    private lateinit var tvApkQueueSummary: TextView
    private lateinit var btnStartStop: Button
    private lateinit var btnEnableAccessibility: Button
    private lateinit var btnEnableOverlay: Button
    private lateinit var btnPickApkFile: Button
    private lateinit var btnPickInstalledApp: Button

    private val pickApkDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            importApkFromUri(uri)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        ServiceState.init(applicationContext)

        tvAccessibilityStatus = findViewById(R.id.tvAccessibilityStatus)
        tvOverlayStatus = findViewById(R.id.tvOverlayStatus)
        tvServiceState = findViewById(R.id.tvServiceState)
        tvApkQueueSummary = findViewById(R.id.tvApkQueueSummary)
        btnStartStop = findViewById(R.id.btnStartStop)
        btnEnableAccessibility = findViewById(R.id.btnEnableAccessibility)
        btnEnableOverlay = findViewById(R.id.btnEnableOverlay)
        btnPickApkFile = findViewById(R.id.btnPickApkFile)
        btnPickInstalledApp = findViewById(R.id.btnPickInstalledApp)

        btnEnableAccessibility.setOnClickListener { openAccessibilitySettings() }
        btnEnableOverlay.setOnClickListener { openOverlayPermissionSettings() }
        btnStartStop.setOnClickListener { handleStartStopClick() }

        btnPickApkFile.setOnClickListener {
            pickApkDocumentLauncher.launch(
                arrayOf("application/vnd.android.package-archive", "*/*")
            )
        }

        btnPickInstalledApp.setOnClickListener {
            showInstalledAppsPickerDialog()
        }

        observeServiceState()
    }

    override fun onResume() {
        super.onResume()
        refreshPermissionIndicators()
    }

    private fun observeServiceState() {
        lifecycleScope.launch {
            ServiceState.isRunning.collect { running ->
                btnStartStop.text = if (running) "Stop Pemantauan" else "Start Pemantauan"
                refreshPermissionIndicators()
            }
        }
        lifecycleScope.launch {
            ServiceState.lastStatusText.collect { status ->
                tvServiceState.text = status
            }
        }
        lifecycleScope.launch {
            ServiceState.apkQueue.collect { queue ->
                tvApkQueueSummary.text = if (queue.isEmpty()) {
                    "Belum ada APK tambahan. Gunakan tombol di bawah untuk menambah dari HP."
                } else {
                    queue.joinToString("\n") { "• ${it.label} (${it.packageName})" }
                }
            }
        }
    }

    private fun importApkFromUri(uri: Uri) {
        runCatching {
            contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        }

        val fileName = resolveFileName(uri) ?: "paket_tambahan.apk"
        if (!fileName.endsWith(".apk", ignoreCase = true)) {
            Toast.makeText(this, "Pilih file berekstensi .apk dari HP Anda", Toast.LENGTH_SHORT).show()
            return
        }

        val tempFile = File(cacheDir, "imported_${System.currentTimeMillis()}.apk")
        try {
            contentResolver.openInputStream(uri)?.use { input ->
                tempFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }

            val pkgInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageArchiveInfo(
                    tempFile.absolutePath,
                    PackageManager.PackageInfoFlags.of(0L)
                )
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageArchiveInfo(tempFile.absolutePath, 0)
            }

            if (pkgInfo == null) {
                Toast.makeText(this, "File APK tidak dapat dibaca", Toast.LENGTH_SHORT).show()
                return
            }

            pkgInfo.applicationInfo?.apply {
                sourceDir = tempFile.absolutePath
                publicSourceDir = tempFile.absolutePath
            }
            val label = pkgInfo.applicationInfo?.loadLabel(packageManager)?.toString()
                ?: fileName.removeSuffix(".apk")

            ServiceState.addApkToQueue(
                applicationContext,
                ApkQueueItem(
                    label = label,
                    packageName = pkgInfo.packageName,
                    source = "file"
                )
            )
            Toast.makeText(
                this,
                "APK ditambahkan: $label (${pkgInfo.packageName})",
                Toast.LENGTH_LONG
            ).show()
        } catch (e: Exception) {
            Toast.makeText(this, "Gagal membaca APK: ${e.message}", Toast.LENGTH_SHORT).show()
        } finally {
            tempFile.delete()
        }
    }

    private fun resolveFileName(uri: Uri): String? {
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (nameIdx >= 0 && cursor.moveToFirst()) {
                return cursor.getString(nameIdx)
            }
        }
        return uri.lastPathSegment
    }

    private fun showInstalledAppsPickerDialog() {
        val apps = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.getInstalledApplications(
                PackageManager.ApplicationInfoFlags.of(PackageManager.GET_META_DATA.toLong())
            )
        } else {
            @Suppress("DEPRECATION")
            packageManager.getInstalledApplications(PackageManager.GET_META_DATA)
        }
            .filter { (it.flags and ApplicationInfo.FLAG_SYSTEM) == 0 }
            .sortedBy { it.loadLabel(packageManager).toString().lowercase() }

        if (apps.isEmpty()) {
            Toast.makeText(this, "Tidak ada aplikasi pengguna ditemukan", Toast.LENGTH_SHORT).show()
            return
        }

        val labels = apps.map {
            "${it.loadLabel(packageManager)} (${it.packageName})"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("Pilih APK Terinstal di HP")
            .setItems(labels) { _, which ->
                val selected = apps[which]
                val appLabel = selected.loadLabel(packageManager).toString()
                ServiceState.addApkToQueue(
                    applicationContext,
                    ApkQueueItem(
                        label = appLabel,
                        packageName = selected.packageName,
                        source = "installed"
                    )
                )
                Toast.makeText(this, "$appLabel ditambahkan ke antrean switch", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun handleStartStopClick() {
        val currentlyRunning = ServiceState.isRunning.value
        if (!currentlyRunning) {
            if (!isAccessibilityServiceEnabled(this, AutoSwitchAccessibilityService::class.java)) {
                Toast.makeText(
                    this,
                    "Aktifkan izin Accessibility Service terlebih dahulu",
                    Toast.LENGTH_SHORT
                ).show()
                openAccessibilitySettings()
                return
            }

            if (!Settings.canDrawOverlays(this)) {
                Toast.makeText(
                    this,
                    "Aktifkan izin Display Over Other Apps terlebih dahulu",
                    Toast.LENGTH_SHORT
                ).show()
                openOverlayPermissionSettings()
                return
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(
                    this,
                    android.Manifest.permission.POST_NOTIFICATIONS
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 101)
            }

            ServiceState.resetOpenedProgress()
            ServiceState.setRunning(applicationContext, true)
            startOverlayService()
        } else {
            ServiceState.setRunning(applicationContext, false)
            stopService(Intent(this, OverlayStatusService::class.java))
        }
    }

    private fun startOverlayService() {
        val intent = Intent(this, OverlayStatusService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            ContextCompat.startForegroundService(this, intent)
        } else {
            startService(intent)
        }
    }

    private fun refreshPermissionIndicators() {
        val accEnabled = isAccessibilityServiceEnabled(this, AutoSwitchAccessibilityService::class.java)
        val overlayEnabled = Settings.canDrawOverlays(this)

        tvAccessibilityStatus.text = if (accEnabled) {
            "Accessibility Service: Aktif"
        } else {
            "Accessibility Service: Belum Aktif"
        }

        tvOverlayStatus.text = if (overlayEnabled) {
            "Display Over Other Apps: Diizinkan"
        } else {
            "Display Over Other Apps: Belum Diizinkan"
        }
    }

    private fun openAccessibilitySettings() {
        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    private fun openOverlayPermissionSettings() {
        val intent = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        startActivity(intent)
    }

    private fun isAccessibilityServiceEnabled(context: Context, serviceClass: Class<*>): Boolean {
        val expectedComponent = ComponentName(context, serviceClass)
        val enabledServices = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false

        val splitter = TextUtils.SimpleStringSplitter(':')
        splitter.setString(enabledServices)
        while (splitter.hasNext()) {
            val componentString = splitter.next()
            val component = ComponentName.unflattenFromString(componentString)
            if (component != null && component == expectedComponent) {
                return true
            }
        }
        return false
    }
}
