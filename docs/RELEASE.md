# Build, package, and validate DriveSync

[Bahasa Indonesia](RELEASE.id.md)

## Build on Windows

Use the Rust MSVC toolchain, Visual Studio C++ build tools with Clang, Node.js, and Android Studio or a JDK with the Android SDK. Run the desktop build from the Visual Studio Developer PowerShell so Clang can find the MSVC and Windows SDK headers. Set `JAVA_HOME` and configure `android/local.properties` locally.

| Directory | Command | Output |
| --- | --- | --- |
| `desktop` | `npm ci` then `npm run bundle:windows` | `src-tauri/target/release/bundle/nsis/*-setup.exe` |
| `android` | `gradlew.bat testDebugUnitTest assembleDebug` | `app/build/outputs/apk/debug/app-debug.apk` for local testing |
| `android` | `gradlew.bat assembleRelease` | Unsigned universal APK in `app/build/outputs/apk/release` |

The setup EXE checks the WinFsp registry and runtime DLL. If missing, it offers to open the official downloads. For offline setup, install WinFsp from an MSI obtained beforehand. The setup EXE relies on the Windows 11 WebView2 runtime and does not download it.

## Prepare a GitHub release

1. Build both platforms from the same source snapshot. Record each platform's version in the release notes. Keep the Android release keystore and any Windows signing credentials outside the repository.
2. After `assembleRelease`, run `powershell.exe -NoProfile -ExecutionPolicy Bypass -File .\scripts\Sign-AndroidRelease.ps1 -CreateKey` from the project root for a first release. Enter the password directly in the terminal. The script aligns, signs, and verifies the APK. Run without `-CreateKey` for updates. Keep a secure backup and keep using the same release key.
3. Prepare the installer EXE and signed APK side by side. Sign the Windows installer if a publisher certificate is available and verify it with `Get-AuthenticodeSignature`. Generate checksums only after signing. From the upload directory, run the following in PowerShell.

   ```powershell
   Get-ChildItem -File -Include '*.exe','*.apk' -Path '.\*' |
     ForEach-Object { '{0}  {1}' -f (Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash.ToLowerInvariant(), $_.Name } |
     Set-Content -LiteralPath 'SHA256SUMS.txt' -Encoding ascii
   ```

4. After validation, attach the installer, APK, dependency notices, and `SHA256SUMS.txt` to a GitHub Release for the matching tag. Keep build notes and any known limitations in the release description. An APK signed with the production key cannot update a build signed with a different debug key. Save any necessary app data before uninstalling the debug build.

WinFsp - Windows File System Proxy, Copyright (C) Bill Zissimopoulos. [WinFsp source repository](https://github.com/winfsp/winfsp) · [Third-party notices](../THIRD_PARTY_NOTICES.md)

## Validate the Phase 2 build

| Area | What to check |
| --- | --- |
| Setup | Install with and without WinFsp. Confirm the official download prompt appears only when the driver is missing. Confirm Android can install the APK and pairing and mounting still work on an offline LAN or hotspot. |
| Clipboard | Test Unicode text, screenshots, PNG and JPEG in both directions. Include a multi-chunk image. On Android, try foreground copy, the notification action, the tile, Share, and copying from a locked-screen fallback after unlocking. Paste into another app to confirm the content. Keyboard history depends on the keyboard and device. |
| Privacy | Check both directions independently, pause, resume, sensitive OS flags, and that content does not echo back. Toggle or disconnect mid-transfer and check that incomplete items are discarded. |
| Compatibility | Try English and Indonesian on both platforms. Verify that removing a paired device closes the session and that pairing again works. |

Clipboard content travels on the authenticated local session. Android buffers an item for the single Windows client actively requesting it. An incoming image uses a private cache and an Android content URI for pasting. Clipboard reads on Android require focus. DriveSync does not retain a clipboard history.
