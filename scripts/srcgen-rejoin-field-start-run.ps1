# SOURCE-GENERATION high-water fix — five-device install + device-side logcat capture
# - installs debug APK with -r (keeps app data)
# - clears logcat and launches the app
# - starts `logcat -f` ON THE DEVICE (real-time file, no host-side adb buffering)
# - stop script pulls /sdcard/Download/srcgen-field/* back into LogDir
param(
    [string]$LogDir = "",
    [string]$LogBuffer = "16M"
)

$ErrorActionPreference = "Stop"
$package = "com.talkback.appprod"
$activity = "$package/.ui.MainActivity"
$devices = [ordered]@{
    "M01" = "192.168.31.46:5555"
    "M02" = "192.168.31.115:5555"
    "M03" = "192.168.31.147:5555"
    "M04" = "192.168.31.151:5555"
    "M05" = "192.168.31.188:5555"
}
$deviceDir = "/sdcard/Download/srcgen-field"
$filterArgs = "Talkback:V MEETING_MEDIA_SHADOW:V *:S"

$repoRoot = Split-Path $PSScriptRoot -Parent
$adb = (Get-Command adb).Source
$apk = Join-Path $repoRoot "talkback-app\build\outputs\apk\debug\talkback-app-debug.apk"
if (-not (Test-Path $apk)) { throw "APK not found: $apk" }

if (-not $LogDir) {
    $stamp = Get-Date -Format "yyyyMMdd-HHmmss"
    $LogDir = Join-Path $repoRoot "field-logs\srcgen-rejoin-$stamp"
}
New-Item -ItemType Directory -Force -Path $LogDir | Out-Null

$gitRev = (git -C $repoRoot rev-parse --short HEAD).Trim()
$gitStatus = (git -C $repoRoot status --short) -join "; "

$installResults = @()
foreach ($name in $devices.Keys) {
    $serial = $devices[$name]
    $out = & $adb -s $serial install -r $apk 2>&1
    $ok = ($LASTEXITCODE -eq 0) -and (($out -join " ") -match "Success")
    $installResults += "install=$name serial=$serial ok=$ok"
    Write-Host "INSTALL $name ok=$ok"
    if (-not $ok) { Write-Host ($out -join "`n") }
}

foreach ($name in $devices.Keys) {
    $serial = $devices[$name]
    # stop any previous device-side logcat writer so files do not interleave
    & $adb -s $serial shell "for p in `$(pidof logcat); do kill `$p; done" 2>$null | Out-Null
    & $adb -s $serial logcat -G $LogBuffer | Out-Null
    & $adb -s $serial logcat -c
    & $adb -s $serial shell "mkdir -p $deviceDir; rm -f $deviceDir/*"
    & $adb -s $serial shell am start -n $activity | Out-Null
    & $adb -s $serial shell "(nohup logcat -f $deviceDir/$name-logcat.txt -r 32768 -n 16 -v threadtime -s $filterArgs > $deviceDir/$name-logcat.err 2>&1 &)"
    Write-Host "CLEARED+LAUNCHED+CAPTURE $name buffer=$LogBuffer"
}

Start-Sleep -Seconds 5
$procLines = @()
foreach ($name in $devices.Keys) {
    $serial = $devices[$name]
    $ps = (& $adb -s $serial shell "ps -A | grep 'logcat -f'") -join " "
    $procLines += "capture=$name serial=$serial running=$([bool]($ps -match 'logcat'))"
}
$procLines | ForEach-Object { Write-Host $_ }

@(
    "case=SRCGEN_REJOIN_HIGHWATER_FIX"
    "package=$package"
    "apk=talkback-app-debug.apk"
    "git=$gitRev"
    "worktree_changes=$gitStatus"
    "filter=$filterArgs"
    "capture=device-side logcat -f $deviceDir/<M>-logcat.txt (rotate 32MB x16)"
    "logBuffer=$LogBuffer"
    "LogDir=$LogDir"
    "started=$(Get-Date -Format o)"
) + $installResults + $procLines | Set-Content (Join-Path $LogDir "RUN.txt") -Encoding UTF8

Write-Host "LogDir=$LogDir"
Write-Host "Stop: .\scripts\srcgen-rejoin-field-stop-run.ps1 -LogDir `"$LogDir`""
