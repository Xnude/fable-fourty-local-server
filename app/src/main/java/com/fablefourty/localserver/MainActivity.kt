package com.fablefourty.localserver

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipInputStream

/**
 * Satu-satunya Activity. Semua aksi server lewat [ServerService] (bind),
 * file rootfs diakses langsung dari filesDir (tanpa proot).
 */
class MainActivity : AppCompatActivity() {

    private var service: ServerService? = null
    private var bound = false

    private val handler = Handler(Looper.getMainLooper())
    private var lastLogText: String? = null
    private var downloadRunning = false

    private lateinit var tvStatus: TextView
    private lateinit var tvAddress: TextView
    private lateinit var tvDbCreds: TextView
    private lateinit var tvSetupStatus: TextView
    private lateinit var progressSetup: ProgressBar
    private lateinit var etRootfsUrl: EditText
    private lateinit var tvLog: TextView
    private lateinit var scrollLog: ScrollView
    private lateinit var etCommand: EditText
    private lateinit var editorLayout: LinearLayout
    private lateinit var etConfig: EditText
    private lateinit var btnStartDb: Button
    private lateinit var btnStopDb: Button
    private lateinit var btnStartServer: Button
    private lateinit var btnStopServer: Button
    private lateinit var btnDownloadRootfs: Button

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            service = (binder as ServerService.LocalBinder).getService()
            bound = true
            refreshCreds()
            refreshButtons()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            service = null
            bound = false
        }
    }

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val importZipLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) importServerZip(uri)
        }

    private val importSqlLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) importSqlFile(uri)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tvStatus)
        tvAddress = findViewById(R.id.tvAddress)
        tvDbCreds = findViewById(R.id.tvDbCreds)
        tvSetupStatus = findViewById(R.id.tvSetupStatus)
        progressSetup = findViewById(R.id.progressSetup)
        etRootfsUrl = findViewById(R.id.etRootfsUrl)
        tvLog = findViewById(R.id.tvLog)
        scrollLog = findViewById(R.id.scrollLog)
        etCommand = findViewById(R.id.etCommand)
        editorLayout = findViewById(R.id.editorLayout)
        etConfig = findViewById(R.id.etConfig)
        btnStartDb = findViewById(R.id.btnStartDb)
        btnStopDb = findViewById(R.id.btnStopDb)
        btnStartServer = findViewById(R.id.btnStartServer)
        btnStopServer = findViewById(R.id.btnStopServer)
        btnDownloadRootfs = findViewById(R.id.btnDownloadRootfs)

        if ("arm64-v8a" !in Build.SUPPORTED_ABIS) {
            tvStatus.text = "HP ini bukan arm64 (${Build.SUPPORTED_ABIS.joinToString()}).\n" +
                "Aplikasi ini hanya jalan di HP 64-bit (arm64-v8a)."
            setControlsEnabled(false)
            return
        }

        etRootfsUrl.setText(RootfsManager.rootfsUrl(this))
        if (RootfsManager.isExtracted(this)) {
            tvSetupStatus.text = "Rootfs sudah terpasang."
            progressSetup.visibility = View.GONE
        }

        findViewById<Button>(R.id.btnCopyAddress).setOnClickListener {
            copyToClipboard("Alamat server", "${Config.SERVER_HOST}:${Config.SERVER_PORT}")
        }
        findViewById<Button>(R.id.btnCopyPass).setOnClickListener {
            service?.let { copyToClipboard("Password MySQL", it.dbPassword()) }
        }
        btnDownloadRootfs.setOnClickListener { startSetup() }
        findViewById<Button>(R.id.btnResetUrl).setOnClickListener {
            RootfsManager.setRootfsUrlOverride(this, null)
            etRootfsUrl.setText(Config.defaultRootfsUrl)
            toast("URL rootfs dikembalikan ke default.")
        }
        btnStartDb.setOnClickListener { ensureNotificationPermission(); service?.startDatabase { ok, msg -> toast(msg); refreshButtons() } }
        btnStopDb.setOnClickListener { service?.stopDatabase { refreshButtons() } }
        btnStartServer.setOnClickListener { ensureNotificationPermission(); service?.startServer { ok, msg -> toast(msg); refreshButtons() } }
        btnStopServer.setOnClickListener { service?.stopServer { refreshButtons() } }
        findViewById<Button>(R.id.btnClearLog).setOnClickListener {
            service?.logFile()?.writeText("")
            tvLog.text = ""
            lastLogText = null
        }
        findViewById<Button>(R.id.btnSendCommand).setOnClickListener {
            val cmd = etCommand.text.toString().trim()
            if (cmd.isEmpty()) return@setOnClickListener
            if (service?.sendCommand(cmd) == true) etCommand.text.clear()
            else toast("Server belum jalan.")
        }
        findViewById<Button>(R.id.btnImportZip).setOnClickListener {
            importZipLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
        }
        findViewById<Button>(R.id.btnImportSql).setOnClickListener {
            importSqlLauncher.launch(arrayOf("text/plain", "application/sql", "*/*"))
        }
        findViewById<Button>(R.id.btnExportDb).setOnClickListener { exportDatabase() }
        findViewById<Button>(R.id.btnEditConfig).setOnClickListener { openConfigEditor() }
        findViewById<Button>(R.id.btnSaveConfig).setOnClickListener { saveConfigEditor() }
        findViewById<Button>(R.id.btnCloseEditor).setOnClickListener { editorLayout.visibility = View.GONE }
        findViewById<Button>(R.id.btnBattery).setOnClickListener { requestIgnoreBatteryOptimizations() }

        startService(Intent(this, ServerService::class.java))
        bindService(Intent(this, ServerService::class.java), connection, Context.BIND_AUTO_CREATE)
        handler.post(pollRunnable)
    }

    override fun onDestroy() {
        handler.removeCallbacks(pollRunnable)
        if (bound) unbindService(connection)
        super.onDestroy()
    }

    // ---------- polling status + log ----------

    private val pollRunnable = object : Runnable {
        override fun run() {
            refreshStatus()
            refreshLog()
            handler.postDelayed(this, 1000)
        }
    }

    private fun refreshStatus() {
        val svc = service ?: return
        val db = if (svc.isDbRunning()) "Jalan" else "Berhenti"
        val srv = if (svc.isServerRunning()) "Jalan" else "Berhenti"
        tvStatus.text = "Database: $db (127.0.0.1:${Config.DB_PORT})\nServer: $srv (${Config.SERVER_HOST}:${Config.SERVER_PORT})"
        tvAddress.text = "${Config.SERVER_HOST}:${Config.SERVER_PORT}"
        refreshButtons()
    }

    private fun refreshButtons() {
        val svc = service ?: return
        val ready = RootfsManager.isExtracted(this)
        btnStartDb.isEnabled = ready && !svc.isDbRunning()
        btnStopDb.isEnabled = svc.isDbRunning()
        btnStartServer.isEnabled = ready && !svc.isServerRunning()
        btnStopServer.isEnabled = svc.isServerRunning()
    }

    private fun refreshLog() {
        val svc = service ?: return
        val file = svc.logFile()
        if (!file.exists()) return
        val text = try {
            // Baca cuma 64 KB terakhir supaya log yang membesar tidak bikin UI lag.
            val raf = java.io.RandomAccessFile(file, "r")
            val len = raf.length()
            val start = maxOf(0L, len - 64 * 1024)
            raf.seek(start)
            val bytes = ByteArray((len - start).toInt())
            raf.readFully(bytes)
            raf.close()
            String(bytes, Charsets.UTF_8).split("\n").takeLast(150).joinToString("\n")
        } catch (_: Exception) {
            return
        }
        if (text != lastLogText) {
            lastLogText = text
            tvLog.text = text
            scrollLog.post { scrollLog.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun refreshCreds() {
        val svc = service ?: return
        tvDbCreds.text = "Database: ${Config.DB_NAME}\nUser: ${Config.DB_USER}\n" +
            "Password: ${svc.dbPassword()}\nHost: 127.0.0.1:${Config.DB_PORT}"
    }

    private fun setControlsEnabled(enabled: Boolean) {
        btnStartDb.isEnabled = enabled
        btnStopDb.isEnabled = enabled
        btnStartServer.isEnabled = enabled
        btnStopServer.isEnabled = enabled
        btnDownloadRootfs.isEnabled = enabled
    }

    // ---------- setup pertama: download + extract rootfs ----------

    private fun startSetup() {
        if (downloadRunning) return
        val url = etRootfsUrl.text.toString().trim()
        if (url.isBlank()) {
            toast("URL rootfs kosong.")
            return
        }
        RootfsManager.setRootfsUrlOverride(this, url)
        downloadRunning = true
        btnDownloadRootfs.isEnabled = false
        progressSetup.visibility = View.VISIBLE
        progressSetup.isIndeterminate = false
        Thread {
            try {
                runOnUiThread { tvSetupStatus.text = "Download rootfs..." }
                RootfsManager.download(this) { done, total ->
                    runOnUiThread {
                        if (total > 0) {
                            progressSetup.max = 100
                            progressSetup.progress = (done * 100 / total).toInt()
                            tvSetupStatus.text = "Download: ${done / 1024 / 1024} / ${total / 1024 / 1024} MB"
                        } else {
                            tvSetupStatus.text = "Download: ${done / 1024 / 1024} MB"
                        }
                    }
                }
                runOnUiThread { tvSetupStatus.text = "Extract rootfs (symlink + permission dipertahankan)..." }
                RootfsManager.extract(this) { done, total ->
                    runOnUiThread {
                        if (total > 0) {
                            progressSetup.progress = (done * 100 / total).toInt()
                            tvSetupStatus.text = "Extract: ${done / 1024 / 1024} / ${total / 1024 / 1024} MB"
                        }
                    }
                }
                runOnUiThread {
                    tvSetupStatus.text = "Rootfs siap. Tap Start Server."
                    progressSetup.visibility = View.GONE
                    toast("Setup selesai.")
                    refreshButtons()
                    refreshCreds()
                }
            } catch (e: Exception) {
                runOnUiThread {
                    tvSetupStatus.text = "Setup gagal: ${e.message}"
                    toast("Setup gagal: ${e.message}")
                }
            } finally {
                downloadRunning = false
                runOnUiThread { btnDownloadRootfs.isEnabled = true }
            }
        }.start()
    }

    // ---------- import / export ----------

    private fun importServerZip(uri: Uri) {
        val ompDir = File(ProotRunner.rootfsDir(this), Config.OMP_DIR.trimStart('/'))
        if (!ompDir.exists()) {
            toast("Rootfs belum di-setup.")
            return
        }
        toast("Import ZIP...")
        Thread {
            var count = 0
            try {
                contentResolver.openInputStream(uri)?.use { input ->
                    ZipInputStream(input).use { zip ->
                        var entry = zip.nextEntry
                        while (entry != null) {
                            val clean = entry.name.trimStart('/').replace('\\', '/')
                            val out = File(ompDir, clean)
                            require(out.canonicalPath.startsWith(ompDir.canonicalPath + File.separator)) {
                                "Entri ZIP tidak aman: ${entry.name}"
                            }
                            if (entry.isDirectory) {
                                out.mkdirs()
                            } else {
                                out.parentFile?.mkdirs()
                                out.outputStream().use { outStream -> zip.copyTo(outStream) }
                                if (clean.endsWith(".so") || clean == "omp-server") {
                                    out.setExecutable(true, false)
                                }
                                count++
                            }
                            zip.closeEntry()
                            entry = zip.nextEntry
                        }
                    }
                }
                runOnUiThread { toast("Import selesai: $count file. Restart server supaya kepakai.") }
            } catch (e: Exception) {
                runOnUiThread { toast("Import ZIP gagal: ${e.message}") }
            }
        }.start()
    }

    private fun importSqlFile(uri: Uri) {
        val dest = File(ProotRunner.rootfsDir(this), "root/import.sql")
        Thread {
            try {
                dest.parentFile?.mkdirs()
                contentResolver.openInputStream(uri)?.use { input ->
                    dest.outputStream().use { out -> input.copyTo(out) }
                }
                runOnUiThread {
                    service?.importSql { ok, msg -> toast(msg) } ?: toast("Service belum siap.")
                }
            } catch (e: Exception) {
                runOnUiThread { toast("Import .sql gagal: ${e.message}") }
            }
        }.start()
    }

    private fun exportDatabase() {
        toast("Export database...")
        Thread {
            val file = service?.exportDatabase()
            if (file == null) {
                runOnUiThread { toast("Export gagal: database belum jalan / dump kosong.") }
                return@Thread
            }
            try {
                val name = "fable-" + SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date()) + ".sql"
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name)
                    put(android.provider.MediaStore.MediaColumns.MIME_TYPE, "application/sql")
                    put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, "Download")
                }
                val destUri = contentResolver.insert(
                    android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, values
                )
                if (destUri == null) {
                    runOnUiThread { toast("Export gagal: tidak bisa buat file di Download.") }
                    return@Thread
                }
                contentResolver.openOutputStream(destUri)?.use { out ->
                    file.inputStream().use { input -> input.copyTo(out) }
                }
                runOnUiThread { toast("Database di-export ke Download/$name") }
            } catch (e: Exception) {
                runOnUiThread { toast("Export gagal: ${e.message}") }
            }
        }.start()
    }

    // ---------- editor config.json ----------

    private fun openConfigEditor() {
        val file = File(ProotRunner.rootfsDir(this), Config.OMP_DIR.trimStart('/') + "/config.json")
        if (!file.exists()) {
            toast("config.json belum ada (rootfs belum di-setup).")
            return
        }
        etConfig.setText(file.readText())
        editorLayout.visibility = View.VISIBLE
    }

    private fun saveConfigEditor() {
        val file = File(ProotRunner.rootfsDir(this), Config.OMP_DIR.trimStart('/') + "/config.json")
        try {
            file.writeText(etConfig.text.toString())
            editorLayout.visibility = View.GONE
            toast("config.json disimpan. Restart server supaya kepakai.")
        } catch (e: Exception) {
            toast("Gagal simpan: ${e.message}")
        }
    }

    // ---------- lain-lain ----------

    private fun requestIgnoreBatteryOptimizations() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            toast("Optimasi baterai sudah dimatikan untuk aplikasi ini.")
            return
        }
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                data = Uri.parse("package:$packageName")
            }
            startActivity(intent)
        } catch (_: Exception) {
            toast("Tidak bisa buka pengaturan baterai di HP ini — matikan manual di Pengaturan > Aplikasi.")
        }
    }

    private fun ensureNotificationPermission() {
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun copyToClipboard(label: String, text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        toast("$label disalin.")
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }
}
