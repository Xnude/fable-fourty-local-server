# Folder server — TARUH FILE SERVER LU DI SINI

Isi folder ini di-copy mentah ke `/opt/omp` di dalam rootfs waktu CI build
(`rootfs/build-rootfs.sh`). Yang ada di sini sekarang cuma placeholder.

```
server/
  config.json           <- TIMPA dengan config.json open.mp asli lu
  database.sql          <- dump database (opsional, di-import otomatis saat setup pertama)
  gamemodes/fable.amx   <- gamemode hasil compile (.amx)
  plugins/*.so          <- plugin LINUX 32-bit (.so), BUKAN .dll Windows
  components/           <- component open.mp dari rilis resmi
  scriptfiles/          <- data scriptfiles
```

Aturan:
- `config.json` asli lu yang menang atas contoh di repo. Pastikan
  `pawn.main_scripts` menunjuk ke gamemode yang ada, `network.port: 7777`,
  `network.bind: "127.0.0.1"`, `network.announce: false`.
- Plugin WAJIB `.so` Linux 32-bit. Cek dengan `file plugins/nama.so`
  (harus `ELF 32-bit ... Intel 80386`) dan `ldd` tidak boleh ada `not found`.
- Jangan commit password asli / kredensial ke repo publik. `config.json`
  contoh di repo pakai `rcon.password: "change-me"` — ganti di HP lewat
  editor config di aplikasi, atau sebelum push.
- Kalau server lu sudah jalan di HP dan lu update gamemode, lebih gampang
  import ZIP lewat aplikasi (menu Import ZIP) daripada push ulang + download
  rootfs baru.
