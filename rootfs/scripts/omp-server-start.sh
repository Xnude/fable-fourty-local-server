#!/bin/sh
# omp-server-start.sh — start omp-server lewat qemu-i386, DI DALAM rootfs via proot.
# Dipanggil aplikasi: proot ... /usr/local/bin/omp-server-start.sh
# (working dir sudah /opt/omp dari argumen -w proot).
set -e
cd /opt/omp
exec /usr/bin/qemu-i386 ./omp-server
