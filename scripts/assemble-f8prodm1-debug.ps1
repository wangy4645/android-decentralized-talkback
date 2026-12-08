# Offline f8prodm1Debug APK. Vends libopus when missing (network only if third_party/opus absent).
$ErrorActionPreference = "Stop"
$repoRoot = Split-Path $PSScriptRoot -Parent
$gradleHome = "d:\workspace\project\talkback\talkback\.gradle-home"
$gradleBat = "C:\Users\happy\.gradle\manual-gradle-8.7\gradle-8.7\bin\gradle.bat"

& (Join-Path $PSScriptRoot "vend-libopus.ps1")
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$env:GRADLE_USER_HOME = $gradleHome
& $gradleBat --offline --no-daemon -p $repoRoot ":talkback-app:assembleF8prodm1Debug"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

$apk = Join-Path $repoRoot "talkback-app\build\outputs\apk\f8prodm1\debug\talkback-app-f8prodm1-debug.apk"
if (-not (Test-Path $apk)) { throw "APK not found: $apk" }
$sha = (Get-FileHash -Algorithm SHA256 $apk).Hash
Write-Host "apk=$apk"
Write-Host "apk_sha256=$sha"