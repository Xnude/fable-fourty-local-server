package com.fablefourty.localserver

/**
 * Satu tempat untuk semua path, versi, dan default.
 * Jangan sebar angka/path mentah di Activity/Service lain.
 */
object Config {
    const val OMP_VERSION = "1.6.7.3218"
    const val PROOT_VERSION = "5.5.0"

    const val SERVER_HOST = "127.0.0.1"
    const val SERVER_PORT = 7777
    const val DB_PORT = 3306

    const val DB_NAME = "fable"
    const val DB_USER = "samp"
    const val DB_PASSWORD_LENGTH = 16

    const val ROOTFS_DIR_NAME = "rootfs"
    const val ROOTFS_ARCHIVE_NAME = "rootfs-arm64.tar.xz"
    const val ROOTFS_PART_NAME = "rootfs-arm64.tar.xz.part"

    /** Folder server di dalam rootfs. */
    const val OMP_DIR = "/opt/omp"
    const val DB_SOCKET = "/run/mysqld/mysqld.sock"
    const val DB_DATADIR = "/var/lib/mysql"

    const val LOG_FILE_NAME = "server.log"
    const val PREFS_NAME = "fable"
    const val PREF_DB_PASSWORD = "db_password"
    const val PREF_DB_INITIALIZED = "db_initialized"
    const val PREF_ROOTFS_URL_OVERRIDE = "rootfs_url_override"

    /** URL rootfs default = yang di-inject CI ke BuildConfig. */
    val defaultRootfsUrl: String get() = BuildConfig.ROOTFS_URL

    const val NOTIFICATION_CHANNEL_ID = "fable-server"
    const val NOTIFICATION_ID = 1
}
