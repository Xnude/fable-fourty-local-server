package com.fablefourty.localserver

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import java.io.File
import java.net.DatagramSocket
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Satu-satunya Service. Memegang proses mariadbd + omp-server (lewat proot),
 * Foreground Service + WakeLock supaya server tetap hidup saat user pindah
 * ke aplikasi SA-MP.
 *
 * Stop bersih: SIGTERM (Process.destroy) -> tunggu 10 detik -> SIGKILL.
 * MariaDB di-shutdown pakai mysqladmin shutdown sebelum proses di-kill.
 */
class ServerService : Service() {

    inner class LocalBinder : Binder() {
        fun getService(): ServerService = this@ServerService
    }

    private val binder = LocalBinder()
    private val executor = Executors.newSingleThreadExecutor()
    private val dbRunning = AtomicBoolean(false)
    private val serverRunning = AtomicBoolean(false)

    @Volatile var lastError: String? = null
        private set

    private var dbProcess: Process? = null
    private var serverProcess: Process? = null
    private var wakeLock: PowerManager.WakeLock? = null

    private val logFile: File get() = File(filesDir, Config.LOG_FILE_NAME)

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForeground(Config.NOTIFICATION_ID, buildNotification("FABLE FOURTY Local Server siap"))
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FableFourty:server").apply {
            acquire(12 * 60 * 60 * 1000L) // maks 12 jam, dilepas di onDestroy
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    override fun onDestroy() {
        stopServerSync()
        stopDbSync()
        try { wakeLock?.release() } catch (_: Exception) { }
        executor.shutdownNow()
        super.onDestroy()
    }

    // ---------- status ----------

    fun isDbRunning(): Boolean = dbRunning.get() && dbProcess?.isAlive == true
    fun isServerRunning(): Boolean = serverRunning.get() && serverProcess?.isAlive == true

    fun dbPassword(): String {
        val prefs = getSharedPreferences(Config.PREFS_NAME, Context.MODE_PRIVATE)
        var pass = prefs.getString(Config.PREF_DB_PASSWORD, null)
        if (pass.isNullOrBlank()) {
            pass = randomPassword()
            prefs.edit().putString(Config.PREF_DB_PASSWORD, pass).apply()
        }
        return pass
    }

    fun logFile(): File = logFile

    // ---------- database ----------

    fun startDatabase(onDone: (Boolean, String) -> Unit) {
        executor.execute {
            try {
                val ok = startDatabaseSync()
                runOnMain { onDone(ok, if (ok) "Database jalan." else lastError ?: "Database gagal start.") }
            } catch (e: Exception) {
                lastError = "Database gagal start: ${e.message}"
                Log.e("FableServer", "startDatabase", e)
                runOnMain { onDone(false, lastError!!) }
            }
        }
    }

    private fun startDatabaseSync(): Boolean {
        if (isDbRunning()) return true
        if (!RootfsManager.isExtracted(this)) {
            lastError = "Rootfs belum di-setup. Download + extract dulu."
            return false
        }
        if (!ProotRunner.isProotAvailable(this)) {
            lastError = "libproot.so tidak ditemukan. Install ulang APK."
            return false
        }
        val prefs = getSharedPreferences(Config.PREFS_NAME, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(Config.PREF_DB_INITIALIZED, false)) {
            appendLog("== setup database pertama kali (bisa 1-3 menit) ==\n")
            writeSetupDbSql()
            val code = ProotRunner.runAndWait(
                this, "/", listOf("/usr/local/bin/omp-db-init.sh"), 300_000
            )
            if (code != 0) {
                lastError = "omp-db-init.sh gagal (exit $code). Lihat log."
                return false
            }
            prefs.edit().putBoolean(Config.PREF_DB_INITIALIZED, true).apply()
        }
        appendLog("== start mariadbd ==\n")
        dbProcess = ProotRunner.start(
            this, "/", listOf("/usr/local/bin/omp-db-start.sh"), logFile
        )
        // Tunggu socket MariaDB muncul (maks 30 detik).
        val socket = File(ProotRunner.rootfsDir(this), Config.DB_SOCKET.trimStart('/'))
        var socketReady = false
        for (i in 0 until 30) {
            if (socket.exists()) {
                socketReady = true
                break
            }
            Thread.sleep(1000)
            if (dbProcess?.isAlive != true) {
                lastError = "mariadbd langsung mati. Lihat log."
                return false
            }
        }
        if (!socketReady) {
            lastError = "Socket MariaDB tidak muncul setelah 30 detik."
            return false
        }
        dbRunning.set(true)
        updateNotification("Database jalan — 127.0.0.1:3306")
        return true
    }

    fun stopDatabase(onDone: (Boolean) -> Unit) {
        executor.execute {
            stopDbSync()
            runOnMain { onDone(!isDbRunning()) }
        }
    }

    private fun stopDbSync() {
        if (!isDbRunning() && dbProcess == null) return
        appendLog("== stop database (mysqladmin shutdown) ==\n")
        try {
            ProotRunner.runAndWait(
                this, "/",
                listOf("/bin/sh", "-c", "mysqladmin --socket=${Config.DB_SOCKET} -u root shutdown"),
                15_000
            )
        } catch (_: Exception) { }
        stopProcessGracefully(dbProcess)
        dbProcess = null
        dbRunning.set(false)
        updateNotification("Database berhenti")
    }

    // ---------- server ----------

    fun startServer(onDone: (Boolean, String) -> Unit) {
        executor.execute {
            try {
                if (!startDatabaseSync()) {
                    runOnMain { onDone(false, lastError ?: "Database gagal start.") }
                    return@execute
                }
                if (isServerRunning()) {
                    runOnMain { onDone(true, "Server sudah jalan.") }
                    return@execute
                }
                if (!isUdpPortFree(Config.SERVER_PORT)) {
                    lastError = "Port ${Config.SERVER_PORT} sudah dipakai proses lain."
                    runOnMain { onDone(false, lastError!!) }
                    return@execute
                }
                appendLog("== start omp-server (qemu-i386) ==\n")
                serverProcess = ProotRunner.start(
                    this, Config.OMP_DIR, listOf("/usr/local/bin/omp-server-start.sh"), logFile
                )
                Thread.sleep(3000)
                if (serverProcess?.isAlive != true) {
                    lastError = "omp-server langsung mati. Cek log — kemungkinan plugin .so hilang / qemu gagal."
                    runOnMain { onDone(false, lastError!!) }
                    return@execute
                }
                serverRunning.set(true)
                updateNotification("Server jalan — 127.0.0.1:${Config.SERVER_PORT}")
                // Pantau di thread sendiri (bukan executor — executor single-thread
                // dipakai tugas lain seperti Stop, jangan diblokir waitFor).
                Thread {
                    try { serverProcess?.waitFor() } catch (_: Exception) { }
                    serverRunning.set(false)
                    updateNotification("Server berhenti")
                }.start()
                runOnMain { onDone(true, "Server jalan di 127.0.0.1:${Config.SERVER_PORT}") }
            } catch (e: Exception) {
                lastError = "Server gagal start: ${e.message}"
                Log.e("FableServer", "startServer", e)
                runOnMain { onDone(false, lastError!!) }
            }
        }
    }

    fun stopServer(onDone: (Boolean) -> Unit) {
        executor.execute {
            stopServerSync()
            runOnMain { onDone(!isServerRunning()) }
        }
    }

    private fun stopServerSync() {
        if (serverProcess == null) return
        appendLog("== stop omp-server ==\n")
        stopProcessGracefully(serverProcess)
        serverProcess = null
        serverRunning.set(false)
        updateNotification("Server berhenti")
    }

    fun sendCommand(cmd: String): Boolean {
        val process = serverProcess ?: return false
        if (process.isAlive != true) return false
        return try {
            process.outputStream.write((cmd + "\n").toByteArray())
            process.outputStream.flush()
            true
        } catch (_: Exception) {
            false
        }
    }

    // ---------- import / export ----------

    /** Import file .sql yang sudah dicopy ke rootfs:/root/import.sql */
    fun importSql(onDone: (Boolean, String) -> Unit) {
        executor.execute {
            if (!isDbRunning()) {
                runOnMain { onDone(false, "Database belum jalan.") }
                return@execute
            }
            val code = ProotRunner.runAndWait(
                this, "/",
                listOf("/bin/sh", "-c", "mysql --socket=${Config.DB_SOCKET} -u root ${Config.DB_NAME} < /root/import.sql"),
                300_000
            )
            runOnMain {
                onDone(code == 0, if (code == 0) "Import .sql selesai." else "Import gagal (exit $code). Lihat log.")
            }
        }
    }

    /** mysqldump ke filesDir/fable-export.sql. Return file-nya atau null. */
    fun exportDatabase(): File? {
        if (!isDbRunning()) return null
        val out = File(filesDir, "fable-export.sql")
        val code = ProotRunner.runToFile(
            this, "/",
            listOf("/usr/bin/mysqldump", "--socket=${Config.DB_SOCKET}", "-u", "root", Config.DB_NAME),
            out
        )
        return if (code == 0 && out.exists() && out.length() > 0) out else null
    }

    // ---------- helper ----------

    private fun writeSetupDbSql() {
        val pass = dbPassword()
        val sql = """
            CREATE DATABASE IF NOT EXISTS `${Config.DB_NAME}` CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;
            CREATE USER IF NOT EXISTS '${Config.DB_USER}'@'127.0.0.1' IDENTIFIED BY '$pass';
            CREATE USER IF NOT EXISTS '${Config.DB_USER}'@'localhost' IDENTIFIED BY '$pass';
            GRANT ALL PRIVILEGES ON `${Config.DB_NAME}`.* TO '${Config.DB_USER}'@'127.0.0.1';
            GRANT ALL PRIVILEGES ON `${Config.DB_NAME}`.* TO '${Config.DB_USER}'@'localhost';
            FLUSH PRIVILEGES;
        """.trimIndent()
        val rootDir = File(ProotRunner.rootfsDir(this), "root").apply { mkdirs() }
        File(rootDir, "setup-db.sql").writeText(sql)
    }

    private fun stopProcessGracefully(process: Process?) {
        if (process == null) return
        try {
            process.destroy() // SIGTERM
            val exited = process.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)
            if (!exited) process.destroyForcibly() // SIGKILL
        } catch (_: Exception) {
            try { process.destroyForcibly() } catch (_: Exception) { }
        }
    }

    private fun isUdpPortFree(port: Int): Boolean {
        return try {
            DatagramSocket(port).close()
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun randomPassword(): String {
        val chars = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"
        val random = SecureRandom()
        return (1..Config.DB_PASSWORD_LENGTH)
            .map { chars[random.nextInt(chars.length)] }
            .joinToString("")
    }

    private fun appendLog(text: String) {
        try {
            logFile.appendText(text)
        } catch (_: Exception) { }
    }

    private fun runOnMain(action: () -> Unit) {
        android.os.Handler(android.os.Looper.getMainLooper()).post(action)
    }

    private fun createNotificationChannel() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            Config.NOTIFICATION_CHANNEL_ID,
            "FABLE FOURTY Server",
            NotificationManager.IMPORTANCE_LOW
        )
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val intent = Intent(this, MainActivity::class.java)
        val pending = PendingIntent.getActivity(
            this, 0, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return Notification.Builder(this, Config.NOTIFICATION_CHANNEL_ID)
            .setContentTitle("FABLE FOURTY Local Server")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentIntent(pending)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(Config.NOTIFICATION_ID, buildNotification(text))
    }
}
