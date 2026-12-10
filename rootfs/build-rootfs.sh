#!/usr/bin/env bash
# Build rootfs Debian arm64 (bookworm) berisi MariaDB + qemu-user + multiarch i386
# + server open.mp, lalu pack jadi rootfs-arm64.tar.xz.
# Dijalankan di CI (ubuntu-24.04) atau di Debian/Ubuntu x86_64 lokal.
# Butuh: sudo, debootstrap, qemu-user-static, binfmt-support.
set -euo pipefail

OMP_VERSION="${OMP_VERSION:-1.6.7.3218}"
DEBIAN_SUITE="${DEBIAN_SUITE:-bookworm}"
DEBIAN_MIRROR="${DEBIAN_MIRROR:-http://deb.debian.org/debian}"
WORK="${WORK:-.rootfs-build}"
OUT="${OUT:-out}"
ROOTFS="$WORK/rootfs"

# Paket arm64 di dalam rootfs. qemu-user = qemu-i386 (emulasi server 32-bit).
ARM64_PACKAGES="mariadb-server qemu-user procps ca-certificates curl xz-utils libatomic1"
# Paket i386 (multiarch) yang dibutuhkan omp-server 32-bit + plugin .so 32-bit.
# Kalau plugin lu butuh lib lain, tambahkan di sini (misal libssl3:i386).
I386_PACKAGES="libc6:i386 libstdc++6:i386 libgcc-s1:i386 libatomic1:i386"

echo "== open.mp $OMP_VERSION | Debian $DEBIAN_SUITE arm64 =="

sudo apt-get update -qq
sudo apt-get install -y -qq debootstrap qemu-user-static binfmt-support xz-utils curl ca-certificates file

rm -rf "$WORK"
mkdir -p "$WORK" "$OUT"

echo "== debootstrap (tahap 1) =="
sudo debootstrap --arch=arm64 --foreign \
  --include=ca-certificates,gnupg \
  "$DEBIAN_SUITE" "$ROOTFS" "$DEBIAN_MIRROR"

echo "== debootstrap (tahap 2, lewat qemu-aarch64-static) =="
sudo cp /usr/bin/qemu-aarch64-static "$ROOTFS/usr/bin/"
sudo chroot "$ROOTFS" /debootstrap/debootstrap --second-stage
# Cegah postinst paket (misal mariadb-server) mencoba start service di dalam chroot.
printf '#!/bin/sh\nexit 101\n' | sudo tee "$ROOTFS/usr/sbin/policy-rc.d" >/dev/null
sudo chmod +x "$ROOTFS/usr/sbin/policy-rc.d"

echo "== install paket di dalam rootfs =="
sudo chroot "$ROOTFS" /bin/sh -c "
  set -e
  export DEBIAN_FRONTEND=noninteractive
  apt-get update -qq
  apt-get install -y -qq $ARM64_PACKAGES
  dpkg --add-architecture i386
  apt-get update -qq
  apt-get install -y -qq $I386_PACKAGES
"

echo "== download open.mp $OMP_VERSION =="
curl -fsSL "https://github.com/openmultiplayer/open.mp/releases/download/v${OMP_VERSION}/open.mp-linux-x86.tar.gz" \
  -o "$WORK/open.mp-linux-x86.tar.gz"
mkdir -p "$WORK/omp"
tar -xzf "$WORK/open.mp-linux-x86.tar.gz" -C "$WORK/omp"
# Arsip resmi unpack ke folder Server/
sudo mkdir -p "$ROOTFS/opt/omp"
sudo cp -a "$WORK/omp/Server/." "$ROOTFS/opt/omp/"
sudo chmod +x "$ROOTFS/opt/omp/omp-server"
echo "== isi /opt/omp =="
ls "$ROOTFS/opt/omp"
file "$ROOTFS/opt/omp/omp-server" || true
sudo chroot "$ROOTFS" /usr/bin/qemu-i386 --version | head -n 1
sudo chroot "$ROOTFS" /usr/sbin/mariadbd --version | head -n 1

echo "== overlay folder server milik user (server/ -> /opt/omp) =="
if [ -d server ]; then
  # File user menang atas file default open.mp (config.json, gamemode, plugin).
  sudo cp -a server/. "$ROOTFS/opt/omp/"
  if ! ls "$ROOTFS/opt/omp/gamemodes/"*.amx >/dev/null 2>&1; then
    echo "PERINGATAN: tidak ada gamemodes/*.amx di /opt/omp — taruh gamemode lu di server/gamemodes/ sebelum push, atau import lewat aplikasi."
  fi
fi

echo "== copy script helper ke /usr/local/bin =="
sudo cp -a rootfs/scripts/. "$ROOTFS/usr/local/bin/"
sudo chmod +x "$ROOTFS/usr/local/bin/"*.sh

echo "== bersih-bersih (apt cache, docs, man) =="
sudo chroot "$ROOTFS" /bin/sh -c "
  set -e
  apt-get clean
  rm -rf /var/lib/apt/lists/* /usr/share/doc/* /usr/share/man/* /usr/share/locale/*
  rm -rf /var/cache/apt/* /tmp/* /var/tmp/*
  rm -rf /debootstrap
  rm -f /usr/sbin/policy-rc.d
"
sudo rm -f "$ROOTFS/usr/bin/qemu-aarch64-static"
# Jangan bawa data DB bawaan; DB dibuat saat setup pertama di HP.
sudo rm -rf "$ROOTFS/var/lib/mysql/"*

echo "== pack rootfs =="
sudo tar --numeric-owner -cJf "$OUT/rootfs-arm64.tar.xz" -C "$ROOTFS" .
sudo chown "$(id -u):$(id -g)" "$OUT/rootfs-arm64.tar.xz"
sha256sum "$OUT/rootfs-arm64.tar.xz" | tee "$OUT/rootfs-arm64.tar.xz.sha256"
ls -lh "$OUT/"
echo "== selesai =="
