# ScreenTime Monitoring

Aplikasi Android (Kotlin) + Web Dashboard Orang Tua untuk membatasi waktu main HP/tablet anak, mengunci layar otomatis, serta mengunci aplikasi & layar dari perangkat berbeda.

## Fitur Utama
- **PIN Orang Tua 4 Digit**: melindungi pengaturan dan menghentikan timer; otomatis terkunci ulang saat keluar dari aplikasi (hash SHA-256 + salt).
- **Timer Bermain + Nama Anak**: default **20 menit**, preset cepat (`10, 15, 20, 30, 45, 60` menit), atau input manual `1–1440` menit. Berjalan di background menggunakan Foreground Service.
- **Pengumuman Suara (TTS Bahasa Indonesia)**: narasi ramah anak yang menyebut nama anak saat mulai, sisa 5 menit, sisa 1 menit, dan saat waktu habis.
- **Kunci Layar Otomatis (`DevicePolicyManager.lockNow()`)**: langsung mematikan & mengunci layar saat timer habis.
- **Kontrol Orang Tua dari Perangkat Berbeda (Remote Control)**:
  - **Web Dashboard mobile-friendly** di Mini Server (`http://192.168.1.26:8099`, juga terhubung di Portal Gateway `http://192.168.1.26/`).
  - **Kunci Layar Instan (`Lock Now`)** dari HP/browser orang tua.
  - **Kunci Aplikasi (App Lock)** via `UsageStatsManager` (Akses Penggunaan + Tampil di Atas Aplikasi, tanpa `AccessibilityService`): memblokir aplikasi yang dikunci (YouTube, game, dll.) dengan layar blokir & opsi buka sementara 10 menit menggunakan PIN orang tua.
  - **Kontrol Timer Jarak Jauh**: mulai atau hentikan timer dari HP orang tua.
  - **Monitoring Ringkas**: status online/offline, baterai, izin aktif, dan aplikasi yang sedang dibuka.
- **Cek Update via GitHub Releases**: memeriksa versi terbaru dan membuka halaman GitHub Releases di browser (tanpa izin `REQUEST_INSTALL_PACKAGES`).

## Izin di Perangkat Anak
- **Device Administrator (`BIND_DEVICE_ADMIN`)**: mematikan layar dan mengunci perangkat (saat timer habis maupun perintah kunci layar jarak jauh).
- **Akses Penggunaan (`PACKAGE_USAGE_STATS`) & Tampil di Atas Aplikasi (`SYSTEM_ALERT_WINDOW`)**: mendeteksi aplikasi yang sedang dibuka dan menampilkan layar blokir untuk aplikasi yang dikunci orang tua (tanpa memerlukan `AccessibilityService`).
- **Notifikasi (`POST_NOTIFICATIONS`)**: menampilkan sisa waktu timer dan status koneksi kontrol orang tua.

## Cara Menghubungkan Perangkat Anak ke Dashboard Orang Tua
1. Buka **Web Dashboard Orang Tua** di browser HP orang tua: `http://192.168.1.26:8099` (buat PIN dashboard saat pertama kali dibuka).
2. Klik **+ Hubungkan HP Anak** untuk mendapatkan **URL Server** dan **Kode Pairing 6 digit** (berlaku 10 menit).
3. Di HP/tablet anak, buka aplikasi **ScreenTime Monitoring**, aktifkan izin **Device Admin**, **Akses Penggunaan**, dan **Tampil di Atas Aplikasi**, lalu masukkan URL Server + Kode Pairing di kartu **Kontrol Orang Tua Jarak Jauh** dan tekan **Hubungkan Perangkat**.

## Server Kontrol Orang Tua (`server/`)
Backend mandiri berbasis Python 3 stdlib + SQLite (tanpa dependensi eksternal):
- Jalankan manual: `python3 server/server.py` (default port `8099`).
- Di Mini Server berjalan sebagai systemd service `screentime-control.service` dengan database di `/var/lib/screentime-control/screentime.db`.
- Jalankan test backend: `python3 -m unittest discover -s server -p "test_*.py" -v`.

## Build & Release APK
Workflow GitHub Actions (`.github/workflows/build.yml`) otomatis menjalankan test backend, `gradle testDebugUnitTest`, dan menghasilkan `app-debug.apk` di tab **Actions**. Push tag `v*` dengan 4 GitHub Secrets signing (`SIGNING_KEYSTORE_BASE64`, `SIGNING_STORE_PASSWORD`, `SIGNING_KEY_ALIAS`, `SIGNING_KEY_PASSWORD`) akan otomatis membuat **GitHub Release** berisi `app-release.apk` bertanda tangan.
