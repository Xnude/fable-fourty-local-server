package com.fablefourty.localserver

import android.system.Os
import org.tukaani.xz.XZInputStream
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream

/**
 * Extract .tar.xz tanpa binary tar native: XZInputStream (org.tukaani:xz)
 * + parser tar (USTAR) sendiri. Symlink, hardlink, dan permission dipertahankan
 * karena rootfs butuh itu (misal /lib -> usr/lib, file executable, dsb).
 */
object TarXzExtractor {

    private class CountingInputStream(input: InputStream) : InputStream() {
        private val wrapped = input
        var count = 0L
            private set

        override fun read(): Int {
            val b = wrapped.read()
            if (b >= 0) count++
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val n = wrapped.read(b, off, len)
            if (n > 0) count += n
            return n
        }

        override fun close() = wrapped.close()
    }

    fun extract(xzFile: File, destDir: File, onProgress: (downloaded: Long, total: Long) -> Unit) {
        destDir.mkdirs()
        val counting = CountingInputStream(BufferedInputStream(FileInputStream(xzFile), 64 * 1024))
        val total = xzFile.length()
        XZInputStream(counting).use { xz ->
            val header = ByteArray(512)
            var pendingLongName: String? = null
            while (true) {
                if (!readFully(xz, header)) break
                if (header.all { it == 0.toByte() }) break // dua blok nol = akhir arsip
                val name = parseName(header, pendingLongName)
                pendingLongName = null
                val mode = parseOctal(header, 100, 8)
                val size = parseOctal(header, 124, 12)
                val type = header[156].toInt().toChar()
                val linkName = parseString(header, 157, 100)
                val prefix = parseString(header, 345, 155)
                val fullName = if (prefix.isNotEmpty()) "$prefix/$name" else name

                when (type) {
                    'L' -> {
                        // GNU longname: isi blok berikutnya adalah nama asli.
                        pendingLongName = readDataAsString(xz, size)
                    }
                    'x', 'g' -> skipData(xz, size) // header extended pax, tidak dipakai
                    '5' -> {
                        val dir = resolve(destDir, fullName)
                        dir.mkdirs()
                        safeChmod(dir, mode)
                    }
                    '2' -> {
                        val link = resolve(destDir, fullName)
                        link.parentFile?.mkdirs()
                        if (link.exists() || isSymlink(link)) link.delete()
                        Os.symlink(linkName, link.absolutePath)
                    }
                    '1' -> {
                        val target = resolve(destDir, linkName)
                        val link = resolve(destDir, fullName)
                        link.parentFile?.mkdirs()
                        if (link.exists()) link.delete()
                        Os.link(target.absolutePath, link.absolutePath)
                    }
                    '0', '\u0000' -> {
                        val out = resolve(destDir, fullName)
                        out.parentFile?.mkdirs()
                        FileOutputStream(out).use { fos ->
                            copyData(xz, fos, size)
                        }
                        safeChmod(out, mode)
                    }
                    else -> skipData(xz, size)
                }
                onProgress(counting.count, total)
            }
        }
    }

    private fun resolve(destDir: File, name: String): File {
        val clean = name.trimStart('/').replace('\\', '/')
        val file = File(destDir, clean)
        // Tolak path traversal (../ keluar dari destDir).
        require(file.canonicalPath.startsWith(destDir.canonicalPath + File.separator)) {
            "Entri tar tidak aman: $name"
        }
        return file
    }

    private fun isSymlink(file: File): Boolean {
        return try {
            Os.readlink(file.absolutePath) != null
        } catch (_: Exception) {
            false
        }
    }

    private fun safeChmod(file: File, mode: Long) {
        if (mode <= 0) return
        try {
            Os.chmod(file.absolutePath, (mode and 0x1FF).toInt())
        } catch (_: Exception) {
            // Fallback kalau Os.chmod tidak bisa: set executable saja.
            if (mode and 0x49 != 0L) file.setExecutable(true, false)
        }
    }

    private fun readFully(input: InputStream, buf: ByteArray): Boolean {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) return off > 0
            off += n
        }
        return true
    }

    private fun copyData(input: InputStream, out: FileOutputStream, size: Long) {
        var remaining = size
        val buf = ByteArray(64 * 1024)
        while (remaining > 0) {
            val want = minOf(buf.size.toLong(), remaining).toInt()
            val n = input.read(buf, 0, want)
            if (n < 0) break
            out.write(buf, 0, n)
            remaining -= n
        }
        skipPadding(input, size)
    }

    private fun readDataAsString(input: InputStream, size: Long): String {
        val bytes = ByteArray(size.toInt())
        var off = 0
        while (off < bytes.size) {
            val n = input.read(bytes, off, bytes.size - off)
            if (n < 0) break
            off += n
        }
        skipPadding(input, size)
        return String(bytes, 0, off).trim('\u0000').trim()
    }

    private fun skipData(input: InputStream, size: Long) {
        var remaining = size
        val buf = ByteArray(64 * 1024)
        while (remaining > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
            if (n < 0) break
            remaining -= n
        }
        skipPadding(input, size)
    }

    private fun skipPadding(input: InputStream, size: Long) {
        val pad = (512 - (size % 512)) % 512
        var remaining = pad
        val buf = ByteArray(512)
        while (remaining > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
            if (n < 0) break
            remaining -= n
        }
    }

    private fun parseString(header: ByteArray, off: Int, len: Int): String {
        var end = off
        while (end < off + len && header[end] != 0.toByte()) end++
        return String(header, off, end - off, Charsets.UTF_8)
    }

    private fun parseName(header: ByteArray, longName: String?): String {
        if (longName != null) return longName
        return parseString(header, 0, 100)
    }

    private fun parseOctal(header: ByteArray, off: Int, len: Int): Long {
        val s = parseString(header, off, len).trim().trim('\u0000')
        if (s.isEmpty()) return 0
        return s.toLongOrNull(8) ?: 0
    }
}
