# Five-device cold recover after stuck DIRECTORY_SYNC / IA-001 lease state:
# kill logcat, force-stop app, fresh logcat, launch (no reinstall).
param(
    [string]$RunName = ""
)

$ErrorActionPreference = "Stop"
$repoRoot = Split-Path $PSScriptRoot -Parent
$adb = (Get-Command adb).Source
$pkg = "com.talkback.appprod"

$ts = Get-Date -Format "yyyyMMdd-HHmmss"
if (-not $RunName) { $RunName = "echo-candidate-recover-$ts" }
$localDir = Join-Path $repoRoot "field-logs\$RunName"
New-Item -ItemType Directory -Force -Path $localDir | Out-Null
$devDir = "/sdcard/Download/$RunName"

$devices = [ordered]@{
    "M01" = "192.168.31.46:5555"
    "M02" = "192.168.31.115:5555"
    "M03" = "192.168.31.147:5555"
    "M04" = "192.168.31.151:5555"
    "M05" = "192.168.31.188:5555"
}
$filterArgs = "Talkback:V MEETING_MEDIA_SHADOW:V A12_APM_AB:V REPLACEMENT_CUTOVER_RC1:V WebRtcAudioRecordExternal:I WebRtcAudioRecord:I WebRtcAudioTrackExternal:I *:S"

$manifest = @(
    "run=$RunName"
    "phase=RECOVER_FORCE_STOP"
    "started=$(Get-Date -Format o)"
    "package=$pkg"
    "filter=$filterArgs"
    "note=User rejoin CH-01 same meeting after recover; then Gate2a echo listen"
)

foreach ($kv in $devices.GetEnumerator()) {
    $name = $kv.Key
    $serial = $kv.Value
    Write-Host "== $name $serial"
    & $adb connect $serial | Out-Null
    & $adb -s $serial shell 'for p in $(pidof logcat); do kill $p; done' 2>$null | Out-Null
    & $adb -s $serial shell "am force-stop $pkg" 2>$null | Out-Null
    Start-Sleep -Milliseconds 400

    $ver = ((& $adb -s $serial shell "dumpsys package $pkg | grep versionName" 2>&1) -join " ").Trim()
    $manifest += "$name $ver"

    & $adb -s $serial shell "mkdir -p $devDir" | Out-Null
    & $adb -s $serial logcat -c | Out-Null
    & $adb -s $serial logcat -G 16M | Out-Null
    $sh = "nohup logcat -f $devDir/$name-logcat.txt -r 32768 -n 16 -v threadtime -s $filterArgs > $devDir/$name-logcat.err 2>&1 &"
    & $adb -s $serial shell $sh | Out-Null
    Start-Sleep -Milliseconds 500
    $lp = ((& $adb -s $serial shell 'pidof logcat') -join "").Trim()
    $manifest += "$name logcatPid=$lp"

    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    & $adb -s $serial shell "monkey -p $pkg -c android.intent.category.LAUNCHER 1" 2>&1 | Out-Null
    $ErrorActionPreference = $prevEap
}

$manifest += "completed=$(Get-Date -Format o)"
$manifest | Set-Content (Join-Path $localDir "RUN.txt") -Encoding UTF8
$manifest | ForEach-Object { Write-Host $_ }
Write-Host "Local: $localDir"
Write-Host "Device logs: $devDir"