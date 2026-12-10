#!/bin/sh
# omp-db-init.sh — dijalankan SEKALI saat setup pertama, DI DALAM rootfs via proot.
# 1. mariadb-install-db kalau datadir masih kosong
# 2. start mariadbd sementara, buat database + user dari /root/setup-db.sql,
#    import /opt/omp/database.sql kalau ada
# 3. shutdown bersih, tandai sudah init
# Dipanggil aplikasi: proot ... /usr/local/bin/omp-db-init.sh
# Variabel dari file /root/setup-db.sql (dibuat aplikasi dari Config + password random).
set -e

DATADIR=/var/lib/mysql
SOCKET=/run/mysqld/mysqld.sock
MARKER=/var/lib/mysql/.fable-initialized

mkdir -p /run/mysqld "$DATADIR"
chown -R mysql:mysql /run/mysqld "$DATADIR" 2>/dev/null || true

if [ -f "$MARKER" ]; then
  echo "Database sudah pernah di-init, lewati."
  exit 0
fi

if [ ! -d "$DATADIR/mysql" ]; then
  echo "mariadb-install-db..."
  mariadb-install-db --user=mysql --datadir="$DATADIR" --auth-root-authentication-method=normal --skip-test-db
fi

echo "Start mariadbd sementara..."
/usr/sbin/mariadbd --user=mysql --datadir="$DATADIR" --socket="$SOCKET" --skip-networking=0 &
DB_PID=$!

# Tunggu socket siap (maks ~60 detik)
i=0
while [ $i -lt 60 ]; do
  if mysqladmin --socket="$SOCKET" --silent ping 2>/dev/null; then break; fi
  sleep 1
  i=$((i + 1))
done
mysqladmin --socket="$SOCKET" ping || { echo "mariadbd tidak mau start"; kill $DB_PID 2>/dev/null; exit 1; }

if [ -f /root/setup-db.sql ]; then
  echo "Buat database + user..."
  mysql --socket="$SOCKET" -u root < /root/setup-db.sql
fi

if [ -f /opt/omp/database.sql ]; then
  echo "Import /opt/omp/database.sql..."
  # Nama database = token backtick pertama di /root/setup-db.sql (misal `fable`).
  DB_NAME=$(grep -oE '`[^`]+`' /root/setup-db.sql | head -n 1 | tr -d '`')
  DB_NAME=${DB_NAME:-fable}
  mysql --socket="$SOCKET" -u root "$DB_NAME" < /opt/omp/database.sql
  echo "Import database.sql selesai."
else
  echo "Tidak ada /opt/omp/database.sql — lewati import."
fi

echo "Shutdown bersih..."
mysqladmin --socket="$SOCKET" -u root shutdown || kill $DB_PID 2>/dev/null || true
wait $DB_PID 2>/dev/null || true
touch "$MARKER"
echo "Database init selesai."
