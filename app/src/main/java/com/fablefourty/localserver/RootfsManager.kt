package com.fablefourty.localserver

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Download rootfs (dengan resume) + extract ke filesDir/rootfs.
 * Rootfs TIDAK dibundel di APK — di-download dari URL Release GitHub.
 */
object RootfsManager {

    fun rootfsUrl(context: Context): String {
        val prefs = context.getSharedPreferences(Config.PREFS_NAME, Context.MODE_PRIVATE)
        val override = prefs.getString(Config.PREF_ROOTFS_URL_OVERRIDE, null)
        return override?.takeIf { it.isNotBlank() } ?: Config.defaultRootfsUrl
    }

    fun setRootfsUrlOverride(context: Context, url: String?) {
        context.getSharedPreferences(Config.PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(Config.PREF_ROOTFS_URL_OVERRIDE, url)
            .apply()
    }

    fun archiveFile(context: Context): File = File(context.filesDir, Config.ROOTFS_ARCHIVE_NAME)
    fun partFile(context: Context): File = File(context.filesDir, Config.ROOTFS_PART_NAME)

    fun isExtracted(context: Context): Boolean {
        val rootfs = ProotRunner.rootfsDir(context)
        return File(rootfs, "opt/omp/omp-server").exists() &&
            File(rootfs, "usr/bin/qemu-i386").exists()
    }

    /**
     * Download dengan resume (header Range). Kalau server tidak dukung Range,
     * download diulang dari awal. Progress: (terdownload, total).
     */
    fun download(context: Context, onProgress: (Long, Long) -> Unit) {
        val url = rootfsUrl(context)
        val part = partFile(context)
        val existing = if (part.exists()) part.length() else 0L

        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 30_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "FableFourty-LocalServer/1.0")
            if (existing > 0) setRequestProperty("Range", "bytes=$existing-")
        }
        conn.connect()
        val code = conn.responseCode
        if (code != HttpURLConnection.HTTP_OK && code != HttpURLConnection.HTTP_PARTIAL) {
            conn.disconnect()
            throw IOException("Download gagal: HTTP $code dari $url")
        }
        val resumed = code == HttpURLConnection.HTTP_PARTIAL
        if (!resumed && existing > 0) part.delete()
        val contentLength = conn.getHeaderField("Content-Length")?.toLongOrNull() ?: -1L
        val total = if (resumed && contentLength >= 0) existing + contentLength else contentLength

        var downloaded = if (resumed) existing else 0L
        conn.inputStream.use { input ->
            FileOutputStream(part, resumed).use { out ->
                val buf = ByteArray(128 * 1024)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    downloaded += n
                    onProgress(downloaded, total)
                }
                out.fd.sync()
            }
        }
        conn.disconnect()
        if (!part.renameTo(archiveFile(context))) {
            throw IOException("Gagal memindahkan file download.")
        }
    }

    /** Extract arsip ke filesDir/rootfs. Hapus rootfs lama dulu supaya bersih. */
    fun extract(context: Context, onProgress: (Long, Long) -> Unit) {
        val archive = archiveFile(context)
        require(archive.exists()) { "Arsip rootfs belum di-download." }
        val rootfs = ProotRunner.rootfsDir(context)
        rootfs.deleteRecursively()
        TarXzExtractor.extract(archive, rootfs, onProgress)
        if (!isExtracted(context)) {
            throw IOException("Extract selesai tapi omp-server / qemu-i386 tidak ditemukan di rootfs.")
        }
    }
}
