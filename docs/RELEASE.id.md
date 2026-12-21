# Build, paket, dan validasi DriveSync

[English](RELEASE.md)

## Build di Windows

Siapkan Rust MSVC, Visual Studio C++ Build Tools dengan Clang, Node.js, serta Android Studio atau JDK dan Android SDK. Jalankan build desktop dari Visual Studio Developer PowerShell agar Clang menemukan header MSVC dan Windows SDK. Atur `JAVA_HOME` dan isi `android/local.properties` di komputer masing-masing.

| Folder | Perintah | Hasil |
| --- | --- | --- |
| `desktop` | `npm ci` lalu `npm run bundle:windows` | `src-tauri/target/release/bundle/nsis/*-setup.exe` |
| `android` | `gradlew.bat testDebugUnitTest assembleDebug` | `app/build/outputs/apk/debug/app-debug.apk` untuk pengujian lokal |
| `android` | `gradlew.bat assembleRelease` | APK universal tanpa tanda tangan di `app/build/outputs/apk/release` |

Installer memeriksa registri WinFsp dan file DLL-nya. Jika WinFsp belum tersedia, installer menawarkan untuk membuka halaman unduhan resmi. Siapkan MSI WinFsp jika instalasi dilakukan secara offline. Installer memakai runtime WebView2 Windows 11 yang sudah tersedia di komputer.

## Siapkan rilis GitHub

1. Bangun kedua aplikasi dari snapshot kode yang sama. Cantumkan versi masing-masing platform di catatan rilis. Simpan keystore Android dan kredensial penandatanganan Windows di luar repositori.
2. Setelah `assembleRelease`, jalankan `powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\Sign-AndroidRelease.ps1 -CreateKey` dari folder proyek jika belum punya kunci. Ketik kata sandi langsung di terminal. Skrip menyelaraskan APK, menandatanganinya, dan memverifikasi hasilnya. Untuk rilis berikutnya jalankan perintah yang sama tanpa `-CreateKey`. Simpan cadangan keystore dan pakai kunci yang sama untuk pembaruan.
3. Siapkan EXE installer dan APK yang sudah ditandatangani. Jika ada sertifikat penerbit Windows, tanda tangani installer dan verifikasi dengan `Get-AuthenticodeSignature`. Buat `SHA256SUMS.txt` setelah penandatanganan menggunakan [perintah PowerShell dalam panduan Inggris](RELEASE.md#prepare-a-github-release).
4. Setelah validasi, unggah installer, APK, pemberitahuan lisensi dependensi, dan `SHA256SUMS.txt` ke GitHub Release dengan tag yang sesuai. Tulis perubahan dan batasan yang ditemukan di catatan rilis. APK produksi tidak dapat memperbarui APK debug dengan sertifikat berbeda. Jika perlu beralih, cadangkan data atau catat konfigurasi sebelum mencopot APK debug.

WinFsp - Windows File System Proxy, Copyright (C) Bill Zissimopoulos. [Repositori WinFsp](https://github.com/winfsp/winfsp) · [Pemberitahuan pihak ketiga](../THIRD_PARTY_NOTICES.md)

## Uji build Fase 2

| Area | Yang diuji |
| --- | --- |
| Instalasi | Uji Windows dengan dan tanpa WinFsp. Pastikan tautan resmi ditawarkan saat driver belum terpasang. Pasang APK lalu uji pairing dan mount di LAN atau hotspot tanpa internet. |
| Clipboard | Uji teks Unicode, tangkapan layar, PNG, dan JPEG dalam dua arah. Sertakan gambar yang perlu dikirim beberapa potongan. Uji saat DriveSync Android mendapat fokus, lewat notifikasi, Setelan Cepat, Share, dan tombol salin setelah layar dibuka kembali. Tempel di aplikasi lain untuk memastikan hasilnya. Riwayat clipboard bergantung pada keyboard dan perangkat. |
| Privasi | Uji kedua arah secara terpisah, jeda, lanjutkan, label sensitif OS, dan pencegahan pengiriman balik. Matikan fitur atau putuskan koneksi di tengah transfer dan pastikan potongan yang belum lengkap dibuang. |
| Kompatibilitas | Periksa bahasa Indonesia dan Inggris di kedua platform. Uji penghapusan perangkat tersanding dan pairing ulang. |

Isi clipboard dikirim melalui sesi lokal yang sudah diautentikasi. Android menahan satu item untuk satu klien Windows yang aktif memintanya. Gambar yang diterima disimpan sementara di cache privat dan disediakan lewat URI konten Android. Pembacaan clipboard di Android memerlukan fokus. DriveSync tidak menyimpan riwayat clipboard.
