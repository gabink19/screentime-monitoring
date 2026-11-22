# ScreenTime Monitoring

Aplikasi Android (Kotlin) untuk membatasi waktu penggunaan HP/tablet.

## Fitur Utama
- **Input durasi bermain (menit)** dengan **default 20 menit** serta pilihan cepat (10, 15, 20, 30, 45, 60 menit).
- **Berjalan di background** menggunakan Foreground Service sehingga countdown tetap akurat saat anak berpindah ke game atau YouTube.
- **Pengumuman suara (Text-to-Speech Bahasa Indonesia)**:
  - Saat timer dimulai: *"Timer dimulai. Waktu bermain kamu X menit."*
  - Sisa 5 menit: *"Perhatian, waktu bermain akan berakhir 5 menit lagi."*
  - Sisa 1 menit: *"Perhatian, waktu bermain akan berakhir 1 menit lagi."*
  - Saat waktu habis: *"Waktu kamu sudah habis."*
- **Kunci layar otomatis**: setelah suara *"Waktu kamu sudah habis."* selesai, aplikasi memanggil `DevicePolicyManager.lockNow()` untuk mematikan layar dan mengunci perangkat sesuai pengaturan kunci HP/tablet (PIN, pola, sandi, dll.).

## Izin yang Dibutuhkan
- **Device Administrator (`BIND_DEVICE_ADMIN`)**: untuk mematikan layar dan mengunci perangkat saat waktu habis.
- **Notifikasi (`POST_NOTIFICATIONS`)**: untuk menampilkan sisa waktu di panel notifikasi selama timer berjalan.

## Build
Project ini dilengkapi workflow GitHub Actions (`.github/workflows/build.yml`) yang otomatis menjalankan unit test dan menghasilkan `app-debug.apk` di tab **Actions** setiap kali ada push ke `main`.
