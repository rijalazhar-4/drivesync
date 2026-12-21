# DriveSync

[English](README.md)

DriveSync memasang penyimpanan internal Android sebagai drive Windows 11 melalui Wi-Fi atau hotspot. Operasi file dan sinkronisasi clipboard opsional berjalan langsung antarperangkat tersanding. DriveSync berfungsi tanpa akun, layanan cloud, atau telemetri.

## Pasang dan hubungkan

1. Pasang DriveSync di Windows 11 x64 dengan EXE installer. Pasang [WinFsp](https://winfsp.dev/rel/) jika diminta. Siapkan MSI WinFsp sebelumnya jika akan memasang secara offline. Windows juga memerlukan runtime WebView2.
2. Pasang APK di Android 12 atau lebih baru. Izinkan Akses Semua File dan notifikasi untuk kontrol server. Android 14 adalah target validasi utama.
3. Sambungkan kedua perangkat ke Wi-Fi yang sama atau sambungkan Windows ke hotspot HP. Jalankan server di Android dan pilih **Hubungkan PC Baru**. Pilih HP di Windows atau masukkan alamat yang ditampilkan, lalu masukkan PIN dan cocokkan kode verifikasi sebelum menyetujui di Android.
4. Pilih **Pasang Drive** di Windows dan buka drive di File Explorer. Untuk menghapus penyandingan lama, buka **Pengaturan** di salah satu perangkat dan pilih **Hapus perangkat**.

## Sinkronisasi clipboard

Setelah drive HP terpasang, buka **Pengaturan → Sinkronisasi Clipboard** di kedua perangkat. Aktifkan arah yang sama di kedua sisi, lalu salin konten baru. Sinkronisasi mendukung teks hingga 1 MB dan gambar PNG/JPEG hingga 10 MB. Untuk pengiriman manual dari Android, gunakan **Kirim Clipboard** di beranda DriveSync, notifikasi server, atau Setelan Cepat. Teks pilihan juga bisa dikirim lewat **Bagikan → DriveSync**. Gunakan **Salin clipboard yang diterima** jika item dari Windows belum bisa ditempel di HP.

Windows menyediakan jeda 15 menit. Kedua arah nonaktif secara default. DriveSync melewati konten clipboard yang memiliki label sensitif OS yang didukung. Nonaktifkan sinkronisasi sebelum menyalin data sensitif jika aplikasi sumber tidak memberi label.

Item yang diterima dari HP bisa muncul di **Win+V** jika riwayat clipboard Windows aktif. Windows menerapkan batas ukuran dan formatnya sendiri. DriveSync menandai item yang diterima agar Windows tidak mengunggahnya ke cloud clipboard.

Lihat [panduan rilis dan validasi](docs/RELEASE.id.md), dan [protokol](protocol/PROTOCOL_V1.md). DriveSync tersedia dengan [Lisensi MIT](LICENSE). Ketentuan dependensi tercantum di [pemberitahuan pihak ketiga](THIRD_PARTY_NOTICES.md).

WinFsp - Windows File System Proxy, Copyright (C) Bill Zissimopoulos. [Repositori WinFsp](https://github.com/winfsp/winfsp)
