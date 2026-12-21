param(
  [switch]$CreateKey,
  [string]$Keystore = (Join-Path $env:LOCALAPPDATA 'DriveSyncSigning\drivesync-release.p12')
)

$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path -Parent $PSScriptRoot
$releaseDir = Join-Path $projectRoot 'android\app\build\outputs\apk\release'
$metadata = Get-Content -LiteralPath (Join-Path $releaseDir 'output-metadata.json') -Raw | ConvertFrom-Json
$apk = @($metadata.elements)
if ($metadata.applicationId -ne 'dev.drivesync.app' -or $apk.Count -ne 1 -or
    $apk[0].outputFile -ne 'app-release-unsigned.apk' -or $apk[0].versionName -notmatch '^\d+\.\d+\.\d+$') {
  throw 'Build the unsigned DriveSync Android release APK before signing.'
}

$unsigned = Join-Path $releaseDir $apk[0].outputFile
if (-not (Test-Path -LiteralPath $unsigned -PathType Leaf)) { throw "APK not found at $unsigned" }

if (-not $env:JAVA_HOME) {
  $studioJdk = 'C:\Program Files\Android\Android Studio\jbr'
  if (Test-Path -LiteralPath (Join-Path $studioJdk 'bin\keytool.exe')) { $env:JAVA_HOME = $studioJdk }
}
if (-not $env:JAVA_HOME) { throw 'Set JAVA_HOME to the JDK used to build the Android app.' }
$keytool = Join-Path $env:JAVA_HOME 'bin\keytool.exe'
if (-not (Test-Path -LiteralPath $keytool)) { throw 'keytool.exe was not found under JAVA_HOME.' }

$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } elseif ($env:ANDROID_SDK_ROOT) { $env:ANDROID_SDK_ROOT } else {
  Join-Path $env:LOCALAPPDATA 'Android\Sdk'
}
$tools = Get-ChildItem -LiteralPath (Join-Path $sdk 'build-tools') -Directory |
  Where-Object { $_.Name -match '^\d+\.\d+\.\d+$' } |
  Sort-Object { [version]$_.Name } -Descending | Select-Object -First 1
if (-not $tools) { throw 'Install Android SDK Build Tools first.' }
$zipalign = Join-Path $tools.FullName 'zipalign.exe'
$apksigner = Join-Path $tools.FullName 'apksigner.bat'
if (-not ((Test-Path -LiteralPath $zipalign) -and (Test-Path -LiteralPath $apksigner))) {
  throw 'Android SDK Build Tools must include zipalign and apksigner.'
}

$outputDir = Join-Path $projectRoot 'release-artifacts\public-preview'
$output = Join-Path $outputDir ("DriveSync_{0}_android.apk" -f $apk[0].versionName)
if (Test-Path -LiteralPath $output) { throw 'A signed APK with this version already exists in public-preview.' }

if ($CreateKey) {
  if (Test-Path -LiteralPath $Keystore) { throw 'The keystore already exists. Keep it and sign without -CreateKey.' }
  New-Item -ItemType Directory -Path (Split-Path -Parent $Keystore) -Force | Out-Null
  Write-Host 'Choose a keystore password at the keytool prompt. Save it in your password manager.'
  & $keytool -genkeypair -keystore $Keystore -storetype PKCS12 -alias drivesync -keyalg RSA -keysize 3072 -validity 10000 -dname 'CN=DriveSync'
  if ($LASTEXITCODE -ne 0 -or -not (Test-Path -LiteralPath $Keystore)) { throw 'Keystore creation failed.' }
  Write-Host "Back up your release keystore securely. Keep this same key for updates. $Keystore"
}
if (-not (Test-Path -LiteralPath $Keystore -PathType Leaf)) { throw 'Release keystore not found. Run with -CreateKey for a first release.' }

New-Item -ItemType Directory -Path $outputDir -Force | Out-Null
$aligned = Join-Path $releaseDir 'app-release-aligned.apk'
& $zipalign -P 16 -f -v 4 $unsigned $aligned
if ($LASTEXITCODE -ne 0) { throw 'APK alignment failed.' }
Write-Host 'Enter the same keystore password at the apksigner prompt.'
& $apksigner sign --ks $Keystore --ks-key-alias drivesync --out $output $aligned
if ($LASTEXITCODE -ne 0) { throw 'APK signing failed.' }
& $apksigner verify --verbose --print-certs $output
if ($LASTEXITCODE -ne 0) { throw 'APK signature verification failed.' }
Write-Host "Signed APK for GitHub Releases. $output"
