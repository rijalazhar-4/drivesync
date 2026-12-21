LangString DriveSyncMissingWinFsp 1033 "WinFsp is required to mount your phone. Open the official download page now? If this PC is offline, install WinFsp from a previously downloaded MSI and then reopen DriveSync."
LangString DriveSyncMissingWinFsp 1057 "WinFsp diperlukan untuk memasang drive HP. Buka halaman unduhan resmi sekarang? Jika PC sedang offline, pasang WinFsp dari MSI yang sudah diunduh, lalu buka ulang DriveSync."

!macro NSIS_HOOK_POSTINSTALL
  IfSilent drivesync_winfsp_done
  Push $0
  SetRegView 64
  ReadRegStr $0 HKLM "SOFTWARE\WOW6432Node\WinFsp" "InstallDir"
  IfFileExists "$0\bin\winfsp-x64.dll" drivesync_winfsp_pop
  ReadRegStr $0 HKLM "SOFTWARE\WinFsp" "InstallDir"
  IfFileExists "$0\bin\winfsp-x64.dll" drivesync_winfsp_pop
  MessageBox MB_YESNO|MB_ICONINFORMATION "$(DriveSyncMissingWinFsp)" IDNO drivesync_winfsp_pop
  ExecShell "open" "https://winfsp.dev/rel/"
drivesync_winfsp_pop:
  SetRegView lastused
  Pop $0
drivesync_winfsp_done:
!macroend
