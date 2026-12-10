#!/usr/bin/env bash
# Build proot + loader untuk Android aarch64 dari source, pakai Android NDK.
# TIDAK pakai binary Termux (proot Termux tergantung library + path Termux).
#
# Hasil: proot/out/libproot.so dan proot/out/libproot-loader.so
# (nantinya dicopy ke app/src/main/jniLibs/arm64-v8a/).
#
# STRATEGI (ganti total dari build waf, 2026-12-11):
#   talloc TIDAK lagi dibangun pakai waf. waf cross-compile minta
#   cross-answers yang tidak pernah lengkap — 3x gagal beruntun:
#     1. waf dipanggil langsung, ditolak ("PYTHONHASHSEED=1 missing!")
#     2. ./configure, mati di "Samba requires large file support"
#     3. cross-answers lengkap ala nix-on-droid, mati di "Cross answers
#        file ... is incomplete" (setiap run ketemu SATU pertanyaan baru
#        yang belum kejawab — tidak ada habisnya).
#   Sebagai gantinya talloc.c dikompilasi LANGSUNG pakai clang NDK dengan
#   config.h minimal yang ditulis tangan di bawah. Semua nilai di config.h
#   sudah diverifikasi dari source talloc 2.4.2 (talloc.c, talloc.h,
#   lib/replace/replace.h) + header bionic — bukan tebak-tebakan.
#   Cara yang sama dipakai OpenMinis (deps/build_proot.sh) dan
#   nix-on-droid (talloc-static): libtalloc intinya cuma talloc.c.
#   Proot tetap dibangun dari source upstream proot-me/proot v5.5.0.
#
# Yang perlu dicek kalau CI gagal:
#   1. config.h minimal di bawah — kalau talloc naik versi, cek lagi
#      HAVE_* apa yang dipakai talloc.c (grep HAVE_ talloc.c) dan macro
#      redirect apa yang aktif di lib/replace/replace.h.
#   2. GNUmakefile proot 5.5.0 WAJIB menemukan talloc lewat pkg-config
#      (talloc.pc ditulis script ini). Kalau error "talloc development
#      files not found by pkg-config", cek PKG_CONFIG_PATH.
#   3. Ekstensi Python proot harus MATI (WITHOUT_PYTHON=1): runner
#      ubuntu-24.04 punya swig + python3-config, dan kalau ekstensi itu
#      ikut ke-build, link static rusak (lihat komentar di GNUmakefile).
#   4. Link static (-static di LDFLAGS). Kalau link static gagal di NDK r29,
#      hapus "-static" dari LDFLAGS di bawah (hasil jadi dynamic bionic —
#      tetap jalan dari nativeLibraryDir, cuma bukan static).
#   5. Loader 32-bit (loader-m32) OTOMATIS tidak dibangun di aarch64:
#      src/arch.h hanya mendefinisikan HAS_LOADER_32BIT untuk x86_64.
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

REPO_ROOT="$PWD"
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

# --- talloc: kompilasi langsung talloc.c, TANPA waf ---
echo "== build talloc $TALLOC_VERSION (kompilasi langsung, tanpa waf) =="
curl -fsSL "https://www.samba.org/ftp/talloc/talloc-${TALLOC_VERSION}.tar.gz" -o talloc.tar.gz
tar -xzf talloc.tar.gz
TALLOC_SRC="$PWD/talloc-$TALLOC_VERSION"
TALLOC_INSTALL="$PWD/talloc-install"
mkdir -p "$TALLOC_INSTALL/include" "$TALLOC_INSTALL/lib" "$TALLOC_INSTALL/lib/pkgconfig"

# Versi talloc -> MAJOR.MINOR.RELEASE (2.4.2 -> 2 4 2).
TALLOC_MAJOR="${TALLOC_VERSION%%.*}"
_TALLOC_REST="${TALLOC_VERSION#*.}"
TALLOC_MINOR="${_TALLOC_REST%%.*}"
TALLOC_RELEASE="${_TALLOC_REST##*.}"

# config.h minimal — pengganti config.h yang biasanya dibuat waf.
# Setiap define di bawah sudah dicek kebenarannya untuk aarch64 + bionic
# + clang NDK r29, API 24 (baca talloc.c, talloc.h, lib/replace/replace.h):
#  - TALLOC_BUILD_VERSION_*: talloc.c #error kalau tidak ada (waf
#    biasanya mengisinya dari samba_version.py).
#  - HAVE_STDBOOL_H + HAVE_BOOL: replace.h #error kalau tidak ada.
#  - HAVE_INTPTR_T + HAVE_UINTPTR_T + HAVE_PTRDIFF_T: kalau tidak ada,
#    replace.h me-typedef ulang tipenya dengan tipe yang SALAH untuk
#    bionic (long long vs long) -> error redefinisi typedef.
#  - HAVE_STRDUP / HAVE_STRNDUP / HAVE_MEMMOVE / HAVE_VSNPRINTF +
#    HAVE_C99_VSNPRINTF / HAVE_SNPRINTF: kalau tidak ada, replace.h
#    me-redirect panggilan talloc.c ke rep_* (rep_strdup dll) yang
#    tidak pernah dikompilasi -> undefined reference waktu link.
#  - HAVE_SYS_AUXV_H + HAVE_GETAUXVAL: bionic punya <sys/auxv.h> dan
#    getauxval() (API 21+); dipakai talloc_lib_init untuk seed acak.
#  - HAVE_CONSTRUCTOR_ATTRIBUTE: clang mendukung __attribute__((constructor)).
#  - HAVE_VA_COPY: stdarg.h bionic punya va_copy (C99).
#  - HAVE_USLEEP: bionic punya usleep(); kalau tidak ada, replace.h
#    me-typedef useconds_t jadi long (bionic: unsigned int) -> konflik.
#  - STDC_HEADERS + HAVE_*_H: bionic punya semua header ini.
cat > "$TALLOC_SRC/config.h" <<EOF
/* config.h minimal untuk build talloc $TALLOC_VERSION langsung (tanpa waf).
   Nilai-nilai ini benar untuk aarch64 + bionic + clang NDK r29, API 24.
   Kalau talloc naik versi, cek ulang HAVE_* di talloc.c dan
   lib/replace/replace.h sebelum mengubah file ini. */
#ifndef TALLOC_CONFIG_H
#define TALLOC_CONFIG_H

#define TALLOC_BUILD_VERSION_MAJOR $TALLOC_MAJOR
#define TALLOC_BUILD_VERSION_MINOR $TALLOC_MINOR
#define TALLOC_BUILD_VERSION_RELEASE $TALLOC_RELEASE

#define STDC_HEADERS 1
#define HAVE_STDLIB_H 1
#define HAVE_STDIO_H 1
#define HAVE_STDARG_H 1
#define HAVE_STRING_H 1
#define HAVE_STRINGS_H 1
#define HAVE_STDINT_H 1
#define HAVE_INTTYPES_H 1
#define HAVE_UNISTD_H 1
#define HAVE_CTYPE_H 1
#define HAVE_LIMITS_H 1
#define HAVE_STDBOOL_H 1
#define HAVE_BOOL 1
#define HAVE_SYS_TYPES_H 1
#define HAVE_SYS_STAT_H 1
#define HAVE_SYS_SYSMACROS_H 1
#define HAVE_MALLOC_H 1
#define HAVE_LINUX_TYPES_H 1
#define HAVE_ERRNO_DECL 1
#define HAVE_DECL_EWOULDBLOCK 1
#define HAVE_DECL_ENVIRON 1
#define HAVE_STRERROR 1
#define HAVE_STRDUP 1
#define HAVE_STRNDUP 1
#define HAVE_STRNLEN 1
#define HAVE_MEMMOVE 1
#define HAVE_SNPRINTF 1
#define HAVE_VSNPRINTF 1
#define HAVE_C99_VSNPRINTF 1
#define HAVE_ASPRINTF 1
#define HAVE_VASPRINTF 1
#define HAVE_INTPTR_T 1
#define HAVE_UINTPTR_T 1
#define HAVE_PTRDIFF_T 1
#define HAVE_USLEEP 1
#define HAVE_SYS_AUXV_H 1
#define HAVE_GETAUXVAL 1
#define HAVE_CONSTRUCTOR_ATTRIBUTE 1
#define HAVE_VA_COPY 1
#define HAVE_DLFCN_H 1
#define HAVE_DLOPEN 1
#define HAVE_DLSYM 1
#define HAVE_DLCLOSE 1
#define HAVE_DLERROR 1

#endif /* TALLOC_CONFIG_H */
EOF

# -D__STDC_WANT_LIB_EXT1__=1 WAJIB: replace.h #error kalau tidak 1.
# -D_FILE_OFFSET_BITS=64: off_t bionic memang 64-bit (konsisten dengan
# syarat large file support yang dulu diminta waf).
# -D_GNU_SOURCE WAJIB: replace.h pakai dlsym(RTLD_DEFAULT, ...) dan
# RTLD_DEFAULT di <dlfcn.h> bionic cuma ada kalau _GNU_SOURCE. Tanpa
# ini compile gagal "use of undeclared identifier 'RTLD_DEFAULT'"
# (run 48666933920).
# -I: talloc.c include "replace.h" (di lib/replace) dan "config.h"
# (file di atas, di root source talloc).
"$CC" -O2 -fPIC \
  -D__STDC_WANT_LIB_EXT1__=1 \
  -D_FILE_OFFSET_BITS=64 \
  -D_GNU_SOURCE \
  -I"$TALLOC_SRC" -I"$TALLOC_SRC/lib/replace" \
  -c "$TALLOC_SRC/talloc.c" -o "$TALLOC_INSTALL/lib/talloc.o"
"$AR" rcs "$TALLOC_INSTALL/lib/libtalloc.a" "$TALLOC_INSTALL/lib/talloc.o"
"$RANLIB" "$TALLOC_INSTALL/lib/libtalloc.a"
rm -f "$TALLOC_INSTALL/lib/talloc.o"
cp "$TALLOC_SRC/talloc.h" "$TALLOC_INSTALL/include/"

# talloc.pc — GNUmakefile proot 5.5.0 WAJIB menemukan talloc via pkg-config
# (cek "talloc development files not found by pkg-config" di GNUmakefile).
# Isi disalin dari talloc.pc.in di tarball (prefix/libdir/includedir diisi).
cat > "$TALLOC_INSTALL/lib/pkgconfig/talloc.pc" <<EOF
prefix=$TALLOC_INSTALL
exec_prefix=\${prefix}
libdir=\${exec_prefix}/lib
includedir=\${prefix}/include

Name: talloc
Description: A hierarchical pool based memory system with destructors
Version: $TALLOC_VERSION
Libs: -L\${libdir} -ltalloc
Cflags: -I\${includedir}
URL: http://talloc.samba.org/
EOF

echo "== verifikasi talloc =="
# talloc_new adalah MACRO di talloc.h (mengembang ke talloc_named_const),
# bukan simbol — jadi jangan pernah cek talloc_new di sini. Cek tiga
# fungsi _PUBLIC_ yang beneran ada di talloc.c (2.4.2): talloc_named_const,
# _talloc_free, talloc_init. Kalau gagal, print 50 simbol pertama supaya
# kelihatan apakah library-nya kosong atau cuma beda nama.
NM="$TOOLCHAIN/llvm-nm"
for sym in talloc_named_const _talloc_free talloc_init; do
  if ! "$NM" -g --defined-only "$TALLOC_INSTALL/lib/libtalloc.a" | grep -qw "$sym"; then
    echo "ERROR: libtalloc.a tidak berisi simbol $sym"
    "$NM" -g --defined-only "$TALLOC_INSTALL/lib/libtalloc.a" | head -50
    exit 1
  fi
done
echo "talloc OK"
PKG_CONFIG_PATH="$TALLOC_INSTALL/lib/pkgconfig" pkg-config --modversion talloc
PKG_CONFIG_PATH="$TALLOC_INSTALL/lib/pkgconfig" pkg-config --libs talloc

# --- proot: build dari source ---
echo "== build proot $PROOT_VERSION =="
curl -fsSL "https://github.com/proot-me/proot/archive/refs/tags/v${PROOT_VERSION}.tar.gz" -o proot.tar.gz
tar -xzf proot.tar.gz
cd "proot-$PROOT_VERSION/src"

# GNUmakefile proot 5.5.0, hal yang perlu diperhatikan:
#  - Cari talloc lewat pkg-config (PKG_CONFIG_PATH di-export di bawah).
#  - WITHOUT_PYTHON=1: matikan ekstensi Python. Runner ubuntu-24.04
#    punya swig + python3-config, dan kalau ekstensi itu ikut ke-build,
#    link static rusak (libpython statis Ubuntu tidak resolve semua
#    simbolnya di bawah -static). Lihat komentar di GNUmakefile.
#  - -static: hasil binary tidak tergantung libc host.
#  - PENTING: CPPFLAGS/CFLAGS/LDFLAGS WAJIB lewat environment (export),
#    BUKAN argumen make. GNU make mengabaikan `+=` di makefile untuk
#    variabel yang dikasih lewat argumen command line — jadi kalau
#    ditulis `make LDFLAGS="-static"`, makefile KEHILANGAN
#    `-Wl,-z,noexecstack` dan hasil `pkg-config --libs talloc`
#    (-L... -ltalloc) sehingga link gagal "undefined reference to
#    talloc_*". Lewat environment, `+=` di makefile tetap nempel
#    (sudah dites lokal dengan make). CC/AR/RANLIB/STRIP/OBJCOPY/
#    OBJDUMP/WITHOUT_PYTHON sebaliknya HARUS argumen command line,
#    karena GNUmakefile mendefinisikan ulang variabel-variabel itu
#    dengan `=` (yang menimpa environment).
#  - Loader 32-bit (loader-m32) OTOMATIS tidak dibangun di aarch64:
#    src/arch.h hanya mendefinisikan HAS_LOADER_32BIT untuk x86_64,
#    jadi target loader-m32 dan loader-m32-wrapped.o di-skip make.
#  - LOADER_LDFLAGS dioper lengkap lewat argumen command line (menimpa
#    seluruh nilai di GNUmakefile, bukan nambahin — lihat aturan `+=`
#    di atas). GNUmakefile pakai -Ttext=0x2000000000 yang cuma mindahin
#    segmen kode ke alamat tinggi; segmen header/rodata tetap di base
#    default lld 0x200000. Akibatnya llvm-strip nyoba alokasi buffer
#    ~137 GB buat rentang 0x200000..0x2000000000 dan gagal (run
#    48670120222). --image-base=0x2000000000 mindahin SEMUA segmen ke
#    alamat tinggi, jadi strip jalan normal — dan loader tidak bentrok
#    dengan memori program guest (qemu/omp-server) saat runtime.
#  - OBJCOPY/OBJDUMP dioper dari NDK (llvm-objcopy/llvm-objdump).
#    GNUmakefile pakai $(CROSS_COMPILE)objcopy/objdump, dan
#    CROSS_COMPILE kosong di build ini — jadi make pakai
#    objcopy/objdump host Ubuntu yang cuma ngerti x86-64. Langkah
#    OBJIFY (bungkus loader.elf jadi loader-wrapped.o) jalanin
#    `objdump -f cli/cli.o` buat deteksi format/arch; objdump host
#    gagal baca object aarch64 ("architecture UNKNOWN!") dan objcopy
#    mati (run 48671014876). Format output llvm-objdump -f cocok
#    dengan pipeline grep/awk di OBJIFY (file format
#    elf64-littleaarch64, architecture aarch64).
#  - V=1: tampilkan perintah compile lengkap di log CI (membantu
#    diagnosis kalau build gagal).
export PKG_CONFIG_PATH="$TALLOC_INSTALL/lib/pkgconfig"
export CPPFLAGS="-I$TALLOC_INSTALL/include"
export CFLAGS="-O2"
export LDFLAGS="-static"
make -f GNUmakefile V=1 \
  CC="$CC" AR="$AR" RANLIB="$RANLIB" STRIP="$STRIP" \
  OBJCOPY="$TOOLCHAIN/llvm-objcopy" OBJDUMP="$TOOLCHAIN/llvm-objdump" \
  WITHOUT_PYTHON=1 \
  LOADER_LDFLAGS="-static -nostdlib -Wl,--build-id=none,--image-base=0x2000000000,-z,noexecstack" \
  proot loader.elf || {
    echo "ERROR: build proot gagal. Lihat log make di atas."
    echo "Kenop: WITHOUT_PYTHON=1, PKG_CONFIG_PATH, -static di LDFLAGS, --image-base di LOADER_LDFLAGS, OBJCOPY/OBJDUMP dari NDK."
    exit 1
  }

# Verifikasi segmen loader: semua LOAD harus di sekitar 0x2000000000.
# Dicek di loader/loader (bukan loader.elf — file itu .INTERMEDIATE di
# GNUmakefile dan dihapus make setelah build; isinya sama persis, cuma
# copy dari loader/loader). Kalau ada LOAD di 0x200000, loader bisa
# bentrok dengan memori guest saat runtime di HP.
echo "== verifikasi segmen loader =="
LOADER_SEGMENTS="$("$TOOLCHAIN/llvm-readelf" -l loader/loader | grep LOAD)"
echo "$LOADER_SEGMENTS"
if echo "$LOADER_SEGMENTS" | grep -q "0x0000000000200000"; then
  echo "ERROR: loader masih punya segmen LOAD di alamat rendah 0x200000"
  exit 1
fi

echo "== verifikasi =="
test -f proot
test -f loader/loader
# Pastikan loader 32-bit memang tidak ikut kebangun.
if [ -e loader/loader-m32 ] || [ -e loader-m32.elf ]; then
  echo "ERROR: loader-m32 ikut kebangun, padahal hanya loader 64-bit yang dipakai"
  exit 1
fi
file proot loader/loader
"$TOOLCHAIN/llvm-readelf" -h proot | grep -i -E 'class|machine|entry' || true
# Static = tidak ada INTERP/NEEDED. Kalau ternyata dynamic, NEEDED harus
# cuma libc.so/libm.so/libdl.so (bionic) — bukan libc.so.6 (glibc).
"$TOOLCHAIN/llvm-readelf" -d proot 2>/dev/null | grep -i needed || echo "(tidak ada NEEDED — static)"

# loader.elf adalah file .INTERMEDIATE di GNUmakefile (bisa dihapus make
# setelah build), jadi jangan andalkan file itu: copy dari loader/loader
# (binary yang sama, belum di-strip) lalu strip manual.
cp proot "$REPO_ROOT/$OUT/libproot.so"
cp loader/loader "$REPO_ROOT/$OUT/libproot-loader.so"
"$STRIP" "$REPO_ROOT/$OUT/libproot.so" "$REPO_ROOT/$OUT/libproot-loader.so"
cd "$REPO_ROOT"
ls -lh "$OUT/"
echo "== selesai: $OUT/libproot.so + $OUT/libproot-loader.so =="
