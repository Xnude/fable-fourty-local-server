#!/bin/sh
# omp-db-start.sh — start mariadbd foreground, DI DALAM rootfs via proot.
# Proses ini dipegang aplikasi (Service) sampai Stop ditekan.
# Dipanggil aplikasi: proot ... /usr/local/bin/omp-db-start.sh
set -e
mkdir -p /run/mysqld /var/lib/mysql
chown -R mysql:mysql /run/mysqld /var/lib/mysql 2>/dev/null || true
exec /usr/sbin/mariadbd --user=mysql \
  --datadir=/var/lib/mysql \
  --socket=/run/mysqld/mysqld.sock \
  --port=3306 --bind-address=127.0.0.1 --console
