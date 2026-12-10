package com.fablefourty.localserver

import android.content.Context
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * Menjalankan perintah di dalam rootfs lewat proot.
 *
 * proot + loader TIDAK dijalankan dari filesDir (dilarang Android 10+),
 * tapi dari nativeLibraryDir sebagai libproot.so / libproot-loader.so
 * (lihat AndroidManifest + app/build.gradle.kts: useLegacyPackaging).
 */
object ProotRunner {

    fun prootBinary(context: Context): File =
        File(context.applicationInfo.nativeLibraryDir, "libproot.so")

    fun loaderBinary(context: Context): File =
        File(context.applicationInfo.nativeLibraryDir, "libproot-loader.so")

    fun rootfsDir(context: Context): File =
        File(context.filesDir, Config.ROOTFS_DIR_NAME)

    fun isProotAvailable(context: Context): Boolean =
        prootBinary(context).exists() && loaderBinary(context).exists()

    fun command(context: Context, workDir: String, guestCmd: List<String>): List<String> {
        return listOf(
            prootBinary(context).absolutePath,
            "--kill-on-exit",
            "-0",
            "-r", rootfsDir(context).absolutePath,
            "-b", "/dev",
            "-b", "/proc",
            "-b", "/sys",
            "-b", "/dev/pts",
            "-w", workDir
        ) + guestCmd
    }

    fun env(context: Context): Map<String, String> {
        val tmp = File(context.cacheDir, "proot-tmp").apply { mkdirs() }
        return mapOf(
            "PROOT_LOADER" to loaderBinary(context).absolutePath,
            "PROOT_TMP_DIR" to tmp.absolutePath,
            // Seccomp milik proot sendiri dimatikan: Android sudah menerapkan
            // seccomp filter ke proses aplikasi. Kalau omp-server mati dengan
            // SIGSYS (sinyal 31), coba hapus baris ini / set jadi "0".
            "PROOT_NO_SECCOMP" to "1",
            "HOME" to "/root",
            "TERM" to "xterm"
        )
    }

    /** Start proses panjang (mariadbd / omp-server). Stdout+stderr -> [logFile]. */
    fun start(context: Context, workDir: String, guestCmd: List<String>, logFile: File): Process {
        val pb = ProcessBuilder(command(context, workDir, guestCmd))
        pb.environment().putAll(env(context))
        pb.redirectErrorStream(true)
        pb.redirectOutput(ProcessBuilder.Redirect.appendTo(logFile))
        return pb.start()
    }

    /** Jalankan perintah sekali lalu tunggu selesai. Return exit code, -1 kalau timeout. */
    fun runAndWait(
        context: Context,
        workDir: String,
        guestCmd: List<String>,
        timeoutMs: Long = 120_000
    ): Int {
        val log = File(context.cacheDir, "proot-run.log")
        val process = start(context, workDir, guestCmd, log)
        val done = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!done) {
            process.destroyForcibly()
            return -1
        }
        return process.exitValue()
    }

    /** Jalankan perintah sekali, stdout-nya ditulis ke [outFile] (untuk mysqldump). */
    fun runToFile(
        context: Context,
        workDir: String,
        guestCmd: List<String>,
        outFile: File,
        timeoutMs: Long = 300_000
    ): Int {
        val pb = ProcessBuilder(command(context, workDir, guestCmd))
        pb.environment().putAll(env(context))
        pb.redirectErrorStream(false)
        pb.redirectOutput(ProcessBuilder.Redirect.to(outFile))
        val process = pb.start()
        val done = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
        if (!done) {
            process.destroyForcibly()
            return -1
        }
        return process.exitValue()
    }
}
