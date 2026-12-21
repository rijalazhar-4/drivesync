# DriveSync

[Bahasa Indonesia](README.id.md)

DriveSync mounts Android internal shared storage as a Windows 11 drive over Wi-Fi or a hotspot. File operations and optional clipboard synchronization run directly between paired devices. DriveSync has no accounts, cloud service, or telemetry.

## Install and connect

1. Install DriveSync on Windows 11 x64 using the setup EXE. Install [WinFsp](https://winfsp.dev/rel/) if prompted. Bring its MSI with you when setting up offline. Windows also needs the WebView2 runtime.
2. Install the Android APK on Android 12 or later. Grant All Files Access and allow notifications for the server controls. Android 14 is the primary validation target.
3. Put both devices on the same Wi-Fi network or connect Windows to the phone hotspot. Start the Android server and choose **Pair New PC**. Select the phone on Windows or enter its displayed address, then enter the PIN and check that the verification codes match before confirming on Android.
4. Select **Mount Drive** in Windows and open the drive in File Explorer. To remove an old pairing, open **Settings** on either device and choose **Remove device**.

## Clipboard sync

With the phone drive mounted, open **Settings → Clipboard Sync** on both devices. Enable the same direction on both ends and copy something new. Text up to 1 MB and PNG/JPEG images up to 10 MB can sync. To send manually from Android, use **Send Clipboard** on the DriveSync home screen, in the server notification, or in Quick Settings. Selected text can also be sent through **Share → DriveSync**. Use **Copy received clipboard** if you can't paste an item from Windows on your phone.

Windows offers a 15-minute pause. Both directions start off by default. DriveSync skips clipboard items carrying the supported OS sensitive-content flags. Turn off syncing before copying sensitive content if the source app does not label it.

Items received from the phone can appear in **Win+V** when Windows clipboard history is enabled. Windows applies its own format and size limits. DriveSync marks received items to prevent Windows clipboard cloud upload.

See the [release and validation guide](docs/RELEASE.md), and [wire protocol](protocol/PROTOCOL_V1.md). DriveSync is available under the [MIT License](LICENSE). See the [third-party notices](THIRD_PARTY_NOTICES.md) for dependency terms.

WinFsp - Windows File System Proxy, Copyright (C) Bill Zissimopoulos. [WinFsp source repository](https://github.com/winfsp/winfsp)
