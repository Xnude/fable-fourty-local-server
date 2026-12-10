#!/usr/bin/env bash
# Build proot + loader untuk Android aarch64 dari source, pakai Android NDK.
# TIDAK pakai binary Termux (proot Termux tergantung library + path Termux).
#
# Hasil: proot/out/libproot.so dan proot/out/libproot-loader.so
# (nantinya dicopy ke app/src/main/jniLibs/arm64-v8a/).
#
# LANGKAH PALING RAWAN di repo ini. Yang perlu dicek kalau CI gagal:
#   1. Build talloc (dependensi proot) — waf cross-compile kadang butuh jawaban
#      cross-answers yang beda tiap versi talloc. Kenop: TALLOC_VERSION.
#   2. Link static (-static di LDFLAGS). Kalau link static gagal di NDK r29,
#      hapus "-static" dari LDFLAGS di bawah (hasil jadi dynamic bionic —
#      tetap jalan dari nativeLibraryDir, cuma bukan static).
#   3. Nama target di GNUmakefile proot (proot, loader.elf) — cek kalau
#      proot naik versi mayor.
set -euo pipefail

PROOT_VERSION="${PROOT_VERSION:-5.5.0}"
TALLOC_VERSION="${TALLOC_VERSION:-2.4.2}"
NDK_VERSION="${NDK_VERSION:-29.0.14206865}"
ANDROID_API="${ANDROID_API:-24}"
WORK="${WORK:-proot/build}"
OUT="${OUT:-proot/out}"

echo "== proot $PROOT_VERSION | talloc $TALLOC_VERSION | NDK r29 ($NDK_VERSION) =="

sudo apt-get update -qq
sudo apt-get install -y -qq build-essential curl ca-certificates file python3 pkg-config

rm -rf "$WORK" "$OUT"
mkdir -p "$WORK" "$OUT"
cd "$WORK"

# --- NDK: pakai r29 yang dipin. Urutan: $ANDROID_HOME/ndk/<versi> dulu,
# baru ANDROID_NDK_HOME (hanya kalau versinya sama dengan yang dipin),
# terakhir download zip r29 dari Google.
# (Versi zip NDK = r<mayor>, misal 29.0.14206865 -> android-ndk-r29-linux.zip.)
NDK_MAJOR="${NDK_VERSION%%.*}"
if [ -n "${ANDROID_HOME:-}" ] && [ -d "$ANDROID_HOME/ndk/$NDK_VERSION" ]; then
  NDK="$ANDROID_HOME/ndk/$NDK_VERSION"
elif [ -n "${ANDROID_NDK_HOME:-}" ] && [ -d "$ANDROID_NDK_HOME" ] && grep -qs "Pkg.Revision = $NDK_VERSION" "$ANDROID_NDK_HOME/source.properties" 2>/dev/null; then
  NDK="$ANDROID_NDK_HOME"
else
  echo "== download NDK r$NDK_MAJOR (~780 MB) =="
  curl -fsSL "https://dl.google.com/android/repository/android-ndk-r${NDK_MAJOR}-linux.zip" -o ndk.zip
  unzip -q ndk.zip
  NDK="$PWD/android-ndk-r${NDK_MAJOR}"
fi
TOOLCHAIN="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
echo "NDK: $NDK"
"$TOOLCHAIN/aarch64-linux-android${ANDROID_API}-clang" --version | head -n 1

export CC="$TOOLCHAIN/aarch64-linux-android${ANDROID_API}-clang"
export CXX="$TOOLCHAIN/aarch64-linux-android${ANDROID_API}-clang++"
export AR="$TOOLCHAIN/llvm-ar"
export RANLIB="$TOOLCHAIN/llvm-ranlib"
export STRIP="$TOOLCHAIN/llvm-strip"
export LD="$TOOLCHAIN/ld.lld"

# --- talloc: build static lib untuk Android ---
echo "== build talloc $TALLOC_VERSION (static, Android) =="
curl -fsSL "https://www.samba.org/ftp/talloc/talloc-${TALLOC_VERSION}.tar.gz" -o talloc.tar.gz
tar -xzf talloc.tar.gz
TALLOC_SRC="$PWD/talloc-$TALLOC_VERSION"
# waf cross-compile: jawab pertanyaan "apakah fungsi X ada" tanpa menjalankan
# binary target di host. Daftar ini diambil dari nix-on-droid
# (pkgs/cross-compiling/talloc-static.nix — proot + talloc untuk Android,
# sudah terbukti jalan) + OpenWrt libtalloc, disesuaikan ke aarch64/bionic:
# getconf LFS_CFLAGS dijawab NO (bionic tidak pakai getconf), LFS aktif
# lewat -D_FILE_OFFSET_BITS=64 (off_t bionic memang 64-bit).
cat > cross-answers.txt <<'EOF'
Checking for program gcc : not found
Checking for program cc : not found
Checking for compiler : ok
Checking for header sys/types.h : yes
Checking for header stdint.h : yes
Checking simple C program : OK
building library support : OK
Checking for large file support : OK
Checking for -D_FILE_OFFSET_BITS=64 : OK
Checking for WORDS_BIGENDIAN : OK
Checking for C99 vsnprintf : OK
Checking for HAVE_SECURE_MKSTEMP : OK
rpath library support : OK
-Wl,--version-script support : FAIL
Checking correct behavior of strtoll : OK
Checking correct behavior of strptime : OK
Checking for HAVE_IFACE_GETIFADDRS : OK
Checking for HAVE_IFACE_IFCONF : OK
Checking for HAVE_IFACE_IFREQ : OK
Checking getconf LFS_CFLAGS : NO
Checking for large file support without additional flags : OK
Checking for -D_LARGE_FILES : OK
Checking for working strptime : OK
Checking for HAVE_SHARED_MMAP : OK
Checking for HAVE_MREMAP : OK
Checking for HAVE_INCOHERENT_MMAP : OK
Checking getconf large file support flags work : OK
EOF
cd "$TALLOC_SRC"
# PENTING: jangan panggil buildtools/bin/waf langsung — waf menolak
# ("PYTHONHASHSEED=1 missing! Don't use waf directly"). Pakai ./configure,
# wrapper resmi talloc yang menyiapkan env lalu memanggil waf.
# Coba configure cross-compile; kalau waf gagal, stop dengan pesan jelas
# (jangan diam-diam lanjut tanpa talloc — proot tidak akan link).
./configure \
  --prefix="$PWD/../talloc-install" \
  --cross-compile \
  --cross-answers="$PWD/../cross-answers.txt" \
  --disable-python || {
    echo "ERROR: build talloc gagal. Lihat log waf di atas."
    echo "Kenop: TALLOC_VERSION, atau build talloc manual lalu set TALLOC_CFLAGS/TALLOC_LIBS."
    exit 1
  }
make
make install
cd ..
TALLOC_INSTALL="$PWD/talloc-install"
ls "$TALLOC_INSTALL/lib/"*.a

# --- proot: build dari source ---
echo "== build proot $PROOT_VERSION =="
curl -fsSL "https://github.com/proot-me/proot/archive/refs/tags/v${PROOT_VERSION}.tar.gz" -o proot.tar.gz
tar -xzf proot.tar.gz
cd "proot-$PROOT_VERSION/src"

# -static: hasil binary tidak tergantung libc host. Kalau gagal, hapus -static.
# -ltalloc ditaruh di LDFLAGS juga (bukan cuma LIBS) karena tidak semua
# versi GNUmakefile proot memakai variabel LIBS.
export CPPFLAGS="-I$TALLOC_INSTALL/include"
export CFLAGS="-O2 -I$TALLOC_INSTALL/include"
export LDFLAGS="-static -L$TALLOC_INSTALL/lib -ltalloc"
export LIBS="-ltalloc"
make -f GNUmakefile \
  CC="$CC" AR="$AR" RANLIB="$RANLIB" STRIP="$STRIP" \
  CPPFLAGS="$CPPFLAGS" CFLAGS="$CFLAGS" LDFLAGS="$LDFLAGS" LIBS="$LIBS" \
  proot loader.elf

echo "== verifikasi =="
file proot loader.elf
"$TOOLCHAIN/llvm-readelf" -h proot | grep -i -E 'class|machine|entry' || true
# Static = tidak ada INTERP/NEEDED. Kalau ternyata dynamic, NEEDED harus
# cuma libc.so/libm.so/libdl.so (bionic) — bukan libc.so.6 (glibc).
"$TOOLCHAIN/llvm-readelf" -d proot 2>/dev/null | grep -i needed || echo "(tidak ada NEEDED — static)"

cp proot "$OLDPWD/../../$OUT/libproot.so"
cp loader.elf "$OLDPWD/../../$OUT/libproot-loader.so"
cd "$OLDPWD/../.."
ls -lh "$OUT/"
echo "== selesai: $OUT/libproot.so + $OUT/libproot-loader.so =="
