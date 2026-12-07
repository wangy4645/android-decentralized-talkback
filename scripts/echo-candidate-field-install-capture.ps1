# Install team echo/AEC candidate APK on 5 devices (replace, keep data), start logcat, launch app.
# Does NOT set debug props; clears M04 explicit overrides so candidate defaults apply.
param(
    [string]$ApkPath = "",
    [string]$RunName = "",
    [switch]$SkipInstall,
    [switch]$SkipClearProps
)

$ErrorActionPreference = "Stop"
$repoRoot = Split-Path $PSScriptRoot -Parent
$adb = (Get-Command adb).Source
$pkg = "com.talkback.appprod"
if (-not $ApkPath) {
    $ApkPath = Join-Path $repoRoot "talkback-app\build\outputs\apk\f8prodm1\debug\talkback-app-f8prodm1-debug.apk"
}
if (-not (Test-Path $ApkPath)) { throw "APK missing: $ApkPath" }

$ts = Get-Date -Format "yyyyMMdd-HHmmss"
if (-not $RunName) { $RunName = "echo-candidate-$ts" }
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

$apkSha = (Get-FileHash -Algorithm SHA256 $ApkPath).Hash
$manifest = @(
    "run=$RunName"
    "started=$(Get-Date -Format o)"
    "apk=$ApkPath"
    "apk_sha256=$apkSha"
    "package=$pkg"
    "filter=$filterArgs"
)

foreach ($kv in $devices.GetEnumerator()) {
    $name = $kv.Key
    $serial = $kv.Value
    Write-Host "== $name $serial"
    & $adb connect $serial | Out-Null
    $abiList = ((& $adb -s $serial shell "getprop ro.product.cpu.abilist" 2>&1) -join "").Trim()
    # Dual-ABI candidate: arm64-v8a + armeabi-v7a (M1 AAR from docs/M1-ARMEABI-V7A-BUILD.md).
    if ($abiList -notmatch "arm64-v8a|armeabi-v7a") {
        $manifest += "$name SKIPPED abi=[$abiList] no_candidate_abi"
        Write-Host "SKIP ${name}: no supported ABI (abi=$abiList)"
        continue
    }
    & $adb -s $serial shell 'for p in $(pidof logcat); do kill $p; done' 2>$null | Out-Null
    & $adb -s $serial shell "am force-stop $pkg" 2>$null | Out-Null

    if (-not $SkipInstall) {
        $out = & $adb -s $serial install -r $ApkPath 2>&1 | Out-String
        $ok = $out -match "Success"
        $manifest += "$name install_ok=$ok"
        if (-not $ok) { throw "$name install failed: $out" }
    }

    $ver = ((& $adb -s $serial shell "dumpsys package $pkg | grep versionName" 2>&1) -join " ").Trim()
    $manifest += "$name $ver"

    if (-not $SkipClearProps -and $name -eq "M04") {
        foreach ($p in @("debug.talkback.aec.use_hw_aec", "debug.talkback.d2.post_apm_mux", "debug.talkback.d2.capture_observe")) {
            & $adb -s $serial shell "setprop $p ''" | Out-Null
            $v = ((& $adb -s $serial shell "getprop $p") -join "").Trim()
            $manifest += "$name prop_cleared $p=[$v]"
        }
    }

    & $adb -s $serial shell "mkdir -p $devDir" | Out-Null
    & $adb -s $serial logcat -c | Out-Null
    & $adb -s $serial logcat -G 16M | Out-Null
    $sh = "nohup logcat -f $devDir/$name-logcat.txt -r 32768 -n 16 -v threadtime -s $filterArgs > $devDir/$name-logcat.err 2>&1 &"
    & $adb -s $serial shell $sh | Out-Null
    Start-Sleep -Milliseconds 500
    $lp = ((& $adb -s $serial shell 'pidof logcat') -join "").Trim()
    $manifest += "$name logcatPid=$lp"

    # monkey prints to stderr on success; do not treat as script error.
    $prevEap = $ErrorActionPreference
    $ErrorActionPreference = "Continue"
    & $adb -s $serial shell "monkey -p $pkg -c android.intent.category.LAUNCHER 1" 2>&1 | Out-Null
    $ErrorActionPreference = $prevEap
}

$manifest += "started_all=$(Get-Date -Format o)"
$manifest | Set-Content (Join-Path $localDir "RUN.txt") -Encoding UTF8
$manifest | ForEach-Object { Write-Host $_ }
Write-Host "Local archive: $localDir"
Write-Host "Device dir: $devDir"
