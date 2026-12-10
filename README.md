# FABLE FOURTY Local Server

Aplikasi Android yang menjalankan server **open.mp (SA-MP) + MariaDB secara lokal di HP Android**
(`127.0.0.1:7777` / `127.0.0.1:3306`). Server open.mp itu binary Linux x86 32-bit,
sementara HP ARM64 — jadi server dijalankan lewat emulasi `qemu-i386` di dalam
rootfs Debian arm64, semuanya tanpa root, lewat `proot`.

> **Status: repo siap push, belum pernah dites end-to-end di HP.**
> Jalur ini (proot + qemu-i386 di Android) secara prinsip sama seperti yang dipakai
> Termux + proot-distro, tapi ada dua langkah yang paling rawan gagal dan wajib dicek
> di CI pertama: **build proot pakai NDK** dan **qemu-i386 di dalam proot**.
> Lihat [Daftar cek manual](#daftar-cek-manual).

## Versi yang dipakai (dicek 2026-12-11)

| Komponen | Versi | Sumber |
|---|---|---|
| open.mp server | **v1.6.7.3218** (14 Okt 2026) | `open.mp-linux-x86.tar.gz`, rilis resmi openmultiplayer/open.mp |
| proot | **v5.5.0** (2 Okt 2026) | proot-me/proot, build sendiri dari source pakai NDK |
| talloc (dependensi proot) | **2.4.2** | samba.org |
| Debian rootfs | bookworm (arm64) | debootstrap |
| Android NDK | r29 (`29.0.14206865`) | Google |
| AGP / Gradle / Kotlin | 8.11.1 / 8.14.3 / 2.2.0 | — |
| compileSdk / targetSdk / minSdk | 36 / 36 / 24 | — |
| JDK | 17 (Temurin) | — |
| GitHub Actions | checkout@v7, setup-java@v6, setup-gradle@v6, upload-artifact@v7, download-artifact@v8, action-gh-release@v3 | — |

Semua versi di atas dipin sebagai variabel di **atas** `.github/workflows/build.yml`
(`OMP_VERSION`, `PROOT_VERSION`, `NDK_VERSION`, …) — update di satu tempat saja.
AGP 9 sudah stabil saat repo ini ditulis, tapi repo ini sengaja pakai **AGP 8.11.1**
karena sintaks build-nya sudah terbukti dan tidak kena breaking change DSL AGP 9;
naik ke AGP 9 tinggal ganti satu baris + hapus plugin Kotlin (AGP 9 sudah bundling Kotlin).

## Cara kerja

1. **Job `rootfs`** (CI): debootstrap Debian bookworm arm64, install `mariadb-server`,
   `qemu-user`, multiarch i386 (`libc6:i386`, `libstdc++6:i386`, `libatomic1:i386`),
   download open.mp v1.6.7.3218, copy isi `/server` ke `/opt/omp`, pack jadi
   `rootfs-arm64.tar.xz` (~200–400 MB).
2. **Job `proot`** (CI): build proot + loader dari source proot-me/proot v5.5.0
   pakai Android NDK r29 (bukan binary Termux), hasil `libproot.so` +
   `libproot-loader.so`.
3. **Job `apk`**: APK di-build dengan kedua lib di atas di `jniLibs/arm64-v8a/`.
   Rootfs **tidak** dimasukkan ke APK (terlalu besar) — APK download rootfs dari
   GitHub Release saat setup pertama.
4. **Di HP**: aplikasi download rootfs → extract ke `filesDir/rootfs` (symlink &
   permission dipertahankan) → `mariadb-install-db` → buat database + user →
   import `database.sql` kalau ada → jalanin `mariadbd` native arm64 dan
   `qemu-i386 ./omp-server` lewat proot. Keduanya di rootfs yang sama, jadi
   gamemode konek ke `127.0.0.1:3306`.

Android 10+ melarang exec binary dari `filesDir`, makanya proot + loader ditaruh
di `jniLibs/arm64-v8a/` sebagai `libproot.so` / `libproot-loader.so` dengan
`android:extractNativeLibs="true"` dan `jniLibs.useLegacyPackaging = true`,
lalu dijalankan dari `applicationInfo.nativeLibraryDir` dengan env
`PROOT_LOADER` dan `PROOT_TMP_DIR`.

## Cara set secrets (opsional, untuk rilis signed)

Repo → **Settings → Secrets and variables → Actions → New repository secret**:

| Secret | Isi |
|---|---|
| `KEYSTORE_BASE64` | File keystore `.jks` di-encode base64 (`base64 -w0 keystore.jks`) |
| `KEYSTORE_PASSWORD` | Password keystore |
| `KEY_ALIAS` | Alias key |
| `KEY_PASSWORD` | Password key |

Kalau keempat secret kosong, build **tetap jalan** dengan debug signing (APK tetap
bisa di-install, tapi tidak bisa update menimpa APK release yang signed beda key).
Buat keystore sekali saja, misal: `keytool -genkeypair -v -keystore fable.jks -alias fable -keyalg RSA -keysize 2048 -validity 10000`.

## Cara trigger build

- **Push ke `main`** → build APK + rootfs sebagai artifact (tanpa Release).
- **Tag `v*`** (misal `v1.0.0`) → build + buat **GitHub Release** berisi APK
  dan `rootfs-arm64.tar.xz`:
  ```bash
  git tag v1.0.0
  git push origin v1.0.0
  ```
- **Manual**: tab **Actions → Build FABLE FOURTY Local Server → Run workflow**.
  Ada input opsional `rootfs_url` untuk menimpa URL rootfs yang di-inject ke APK
  (berguna kalau rootfs di-host di tempat lain).

## Cara pakai aplikasi

1. Install APK di HP **arm64** (Android 7.0 / API 24 ke atas).
2. Buka aplikasi, tap **Download Rootfs** (butuh WiFi, file ~200–400 MB,
   download bisa resume kalau putus). Tunggu sampai extract selesai.
3. Di layar setup akan tampil nama database, user, dan **password MySQL random**
   — catat / tap copy. Default: database `fable`, user `samp`.
4. Tap **Matikan optimasi baterai** dan izinkan, supaya server tidak dibunuh
   sistem saat pindah ke aplikasi SA-MP.
5. Tap **Start Server** (otomatis menyalakan database dulu).
   Status berubah jadi Running, alamat `127.0.0.1:7777` tampil + tombol copy.
6. Buka client SA-MP Android, tambah server manual `127.0.0.1:7777`, connect.
   Server **hanya bisa diakses dari HP itu sendiri** (localhost) — pemain lain
   tidak bisa join kecuali lewat tunnel/VPN, itu di luar cakupan aplikasi ini.
7. **Stop Server** dulu sebelum menutup aplikasi. Stop yang bersih:
   server dikirim SIGTERM lalu SIGKILL, database di-shutdown pakai
   `mysqladmin shutdown` supaya data tidak korup.

Fitur lain di aplikasi: console log realtime + kirim command ke console server,
import ZIP folder server (SAF), import `.sql`, export database ke folder Download
(`mysqldump`), dan editor `config.json` sederhana.

## Cara setting koneksi MySQL di gamemode

Di gamemode / `mysql.ini` / tempat koneksi MySQL diatur, isi seperti ini:

```
host     127.0.0.1
port     3306
user     samp        (atau user yang tampil di aplikasi)
password <password random dari layar setup aplikasi>
database fable       (atau nama database yang tampil di aplikasi)
```

Di Pawn (plugin MySQL), umumnya:

```pawn
mysql_connect("127.0.0.1", "samp", "fable", "<password-dari-aplikasi>");
```

Password dibuat random sekali saat setup pertama dan disimpan di aplikasi
(SharedPreferences privat). Kalau ganti password, ganti juga di gamemode dan
di database (`ALTER USER 'samp'@'127.0.0.1' IDENTIFIED BY 'password-baru';`).

## Isi repo

```
.github/workflows/build.yml   CI: rootfs -> proot -> apk -> release
rootfs/build-rootfs.sh         build rootfs Debian arm64 + open.mp
rootfs/scripts/                script yang dicopy ke /usr/local/bin di rootfs
proot/build-proot.sh           build proot + loader pakai NDK
server/                        FOLDER SERVER LU — taruh gamemode di sini
app/                           project Android (Kotlin, 1 Activity + 1 Service)
```

### Folder `/server` — isi sendiri, jangan diapa-apain logikanya

Taruh file server open.mp lu di sini sebelum push (atau import lewat aplikasi nanti):

```
server/
  config.json          <- config open.mp LU (contoh di repo, TIMPA dengan yang asli)
  database.sql         <- dump database (opsional, di-import otomatis saat setup pertama)
  gamemodes/fable.amx  <- gamemode hasil compile
  plugins/*.so         <- plugin LINUX 32-bit (.so), BUKAN .dll Windows
  components/          <- component open.mp (dari rilis resmi, jangan timpa sembarangan)
  scriptfiles/         <- data scriptfiles
```

Yang ada di repo sekarang cuma **placeholder** (config contoh + `.gitkeep`).
Build rootfs akan meng-copy seluruh isi `/server` menimpa `/opt/omp` di rootfs,
jadi file asli lu yang menang. Jangan commit password / kredensial asli ke repo
publik — `config.json` contoh di repo pakai `rcon.password: "change-me"`.

## Daftar cek manual

Hal-hal yang **wajib** dicek sendiri, karena tidak bisa diverifikasi dari mesin ini:

1. **Plugin MySQL harus versi Linux `.so` 32-bit.** Plugin `.dll` Windows tidak
   akan jalan di qemu-i386. Cek di dalam rootfs (atau di Linux):
   `file plugins/mysql.so` harus keluar `ELF 32-bit LSB shared object, Intel 80386`,
   dan `ldd plugins/mysql.so` tidak boleh ada `not found`. Plugin yang umum
   dipakai bareng open.mp: mysql plugin (pBlueG/maddinat0r) build Linux.
2. **Semua plugin `.so` 32-bit + dependensinya ada.** Kalau ada plugin yang butuh
   lib lain (`libssl.so.1.1`, dsb.), tambahkan paket i386-nya di
   `rootfs/build-rootfs.sh` (bagian `I386_PACKAGES`).
3. **Gamemode `.amx` sudah di-compile dari source yang sama dengan plugin di atas.**
   Versi plugin di server harus cocok dengan include yang dipakai waktu compile.
4. **Config `config.json` asli lu dipakai, bukan contoh.** Pastikan
   `pawn.main_scripts` menunjuk ke `gamemodes/<nama-gamemode>.amx` yang ada,
   `network.port: 7777`, `network.bind: "127.0.0.1"`, `network.announce: false`.
5. **Build proot di CI (job `proot`).** Ini langkah paling rawan. Di log CI cek:
   `file libproot.so` harus `ELF 64-bit LSB shared object, ARM aarch64`,
   interpreter `/system/bin/linker64` (atau static, tanpa interpreter),
   dan tidak ada NEEDED `libtalloc` / path Termux. Kalau build talloc gagal,
   lihat `proot/build-proot.sh` — variabel `TALLOC_VERSION` dan flag `-static`
   adalah kenop pertama yang diubah.
6. **qemu-i386 jalan di dalam proot (bukan cuma di chroot CI).** Setelah APK
   terinstall, cek log aplikasi: baris `qemu-i386 version` / `omp-server` harus
   muncul, bukan `qemu: uncaught target signal` atau `SIGSYS`. Kalau omp-server
   mati dengan sinyal 31 (SIGSYS), itu seccomp Android yang memblokir syscall
   qemu — coba matikan `PROOT_NO_SECCOMP` di `ProotRunner.kt` atau sebaliknya
   (kenop ini ada di kode + README troubleshooting).
7. **MariaDB pertama kali butuh waktu.** `mariadb-install-db` + import
   `database.sql` besar bisa makan 1–3 menit di HP. Jangan di-stop di tengah,
   tunggu status "Database siap".
8. **HP harus arm64.** Aplikasi menolak jalan di HP 32-bit (cek `Build.SUPPORTED_ABIS`).
   RAM disarankan minimal 4 GB — rootfs + MariaDB + qemu-i386 makan memori.
9. **Rootfs di Release harus cocok dengan APK.** APK yang di-build dari tag `vX`
   menunjuk ke `rootfs-arm64.tar.xz` di Release tag yang sama. Jangan campur APK
   dari satu tag dengan rootfs dari tag lain kalau versi open.mp berubah.
10. **Port 7777 hanya localhost.** Kalau client SA-MP di HP yang sama tidak bisa
    connect padahal status Running, cek log `server_log.txt` di aplikasi:
    cari `Server started` / error bind. Jangan buka port / forward apa pun —
    server ini memang tidak dimaksudkan untuk publik.

## Troubleshooting singkat

| Gejala | Kemungkinan penyebab |
|---|---|
| Download rootfs gagal di tengah | WiFi putus — tap Download lagi, download resume otomatis |
| `proot: not found` / exec gagal | libproot.so tidak ke-extract — cek `extractNativeLibs=true` di manifest |
| DB gagal start | Cek log: `mariadb-install-db` belum selesai, atau storage penuh |
| omp-server langsung exit, log kosong | qemu-i386 gagal — cek poin 6 di atas, atau plugin `.so` hilang (cek `ldd`) |
| Server jalan tapi gamemode tidak load | `config.json` menunjuk `.amx` yang tidak ada — cek poin 4 |
| Client tidak bisa connect | Pastikan client di HP yang sama, alamat `127.0.0.1:7777` |

## Lisensi

Kode aplikasi + script build di repo ini bebas dipakai untuk server sendiri.
open.mp, proot, MariaDB, dan Debian punya lisensi masing-masing — lihat repo
upstream mereka.
