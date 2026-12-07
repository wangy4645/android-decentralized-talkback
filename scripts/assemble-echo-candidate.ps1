# Offline assemble team echo/AEC candidate APK (f8prodm1 = com.talkback.appprod + M1 .so).
$ErrorActionPreference = "Stop"
$repoRoot = Split-Path $PSScriptRoot -Parent
# Offline AGP cache per workspace rule (talkback\talkback\.gradle-home).
$gradleHome = "d:\workspace\project\talkback\talkback\.gradle-home"
$gradleBat = "C:\Users\happy\.gradle\manual-gradle-8.7\gradle-8.7\bin\gradle.bat"
$m1Aar = Join-Path $repoRoot "local-maven\io\getstream\stream-webrtc-android\1.3.10-talkback-f8-reverse-m1\stream-webrtc-android-1.3.10-talkback-f8-reverse-m1.aar"
if (-not (Test-Path $m1Aar)) {
    throw "M1 AAR missing: $m1Aar"
}
$env:GRADLE_USER_HOME = $gradleHome
& $gradleBat --offline -p $repoRoot ":talkback-app:assembleF8prodm1Debug" --no-daemon
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
$apk = Join-Path $repoRoot "talkback-app\build\outputs\apk\f8prodm1\debug\talkback-app-f8prodm1-debug.apk"
if (-not (Test-Path $apk)) { throw "APK not found: $apk" }
$sha = (Get-FileHash -Algorithm SHA256 $apk).Hash
Write-Host "echo_candidate_apk=$apk"
Write-Host "apk_sha256=$sha"
Write-Host "Next: .\scripts\verify-f8prodm1-apm-bridge.ps1 -ApkPath `"$apk`""