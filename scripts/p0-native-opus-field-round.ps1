# P0 Native Opus A/B/A field round: M03 prop + compile verify, five-device logcat (optional reinstall).
param(
    [ValidateSet("A", "B", "C")]
    [string]$Round = "B",
    [string]$RunName = "",
    [string]$ApkPath = "",
    [switch]$SkipInstall,
    [switch]$NoLaunch
)

$ErrorActionPreference = "Stop"
$repoRoot = Split-Path $PSScriptRoot -Parent
$adb = (Get-Command adb).Source
$pkg = "com.talkback.appprod"
$prop = "debug.talkback.opus.native_decode"

$decodeVal = switch ($Round) {
    "A" { "0" }
    "B" { "1" }
    "C" { "0" }
}

if (-not $ApkPath) {
    $ApkPath = Join-Path $repoRoot "talkback-app\build\outputs\apk\f8prodm1\debug\talkback-app-f8prodm1-debug.apk"
}
if (-not $SkipInstall -and -not (Test-Path $ApkPath)) { throw "APK missing: $ApkPath" }

$ts = Get-Date -Format "yyyyMMdd-HHmm"
if (-not $RunName) {
    $tag = switch ($Round) {
        "A" { "concentus" }
        "B" { "native" }
        "C" { "concentus-again" }
    }
    $RunName = "p0-ab-$($Round.ToLower())-$tag-verify-$ts"
}

$localDir = Join-Path $repoRoot "field-logs\$RunName"
New-Item -ItemType Directory -Force -Path $localDir | Out-Null
$devDir = "/sdcard/Download/$RunName"

$devices = [ordered]@{
    "M01" = @("HTUBB21B09220661", "192.168.31.46:5555")
    "M02" = @("192.168.31.115:5555")
    "M03" = @("192.168.31.147:5555")
    "M04" = @("192.168.31.151:5555")
    "M05" = @("192.168.31.188:5555")
}
$filterArgs = "Talkback:V MEETING_MEDIA_SHADOW:V A12_APM_AB:V REPLACEMENT_CUTOVER_RC1:V WebRtcAudioRecordExternal:I WebRtcAudioRecord:I WebRtcAudioTrackExternal:I *:S"

function Resolve-Serial([string[]]$candidates) {
    foreach ($s in $candidates) {
        if ($s -match "^[0-9]+\.") { & $adb connect $s 2>&1 | Out-Null }
        $st = (& $adb -s $s get-state 2>&1) -join ""
        if ($st -eq "device") { return $s }
    }
    throw "No device among: $($candidates -join ', ')"
}

$manifest = @(
    "run=$RunName"
    "round=$Round"
    "m03_native_decode=$decodeVal"
    "device_dir=$devDir"
    "local_dir=$localDir"
    "procedure=五机进同一路四路会; M03 确认 OPUS_DECODE_BACKEND actual=CONCENTUS|NATIVE"
)

if (Test-Path $ApkPath) {
    $manifest += "apk_sha256=$((Get-FileHash -Algorithm SHA256 $ApkPath).Hash)"
}

foreach ($name in $devices.Keys) {
    $serial = Resolve-Serial $devices[$name]
    Write-Host "== $name $serial"
    & $adb -s $serial shell 'for p in $(pidof logcat); do kill $p; done' 2>$null | Out-Null
    & $adb -s $serial shell "am force-stop $pkg" 2>$null | Out-Null

    if (-not $SkipInstall) {
        $out = & $adb -s $serial install -r $ApkPath 2>&1 | Out-String
        $ok = $out -match "Success"
        $manifest += "$name install_ok=$ok"
        if (-not $ok) { throw "$name install failed: $out" }
    } else {
        $manifest += "$name install_ok=skipped"
    }

    if ($name -eq "M03") {
        & $adb -s $serial shell "setprop $prop $decodeVal" | Out-Null
        $gv = ((& $adb -s $serial shell "getprop $prop") -join "").Trim()
        $manifest += "M03 getprop=$gv"
        $ver = & $adb -s $serial shell "cmd package compile -m verify -f $pkg" 2>&1 | Out-String
        $verOk = $ver -match "Success"
        $manifest += "M03 verify=$($ver.Trim())"
        if (-not $verOk) { Write-Warning "M03 compile verify did not report Success; check output." }
    }

    & $adb -s $serial shell "mkdir -p $devDir" | Out-Null
    & $adb -s $serial logcat -c | Out-Null
    & $adb -s $serial logcat -G 16M | Out-Null
    $sh = "nohup logcat -f $devDir/$name-logcat.txt -r 32768 -n 16 -v threadtime -s $filterArgs > $devDir/$name-logcat.err 2>&1 &"
    & $adb -s $serial shell $sh | Out-Null
    Start-Sleep -Milliseconds 500
    $lp = ((& $adb -s $serial shell 'pidof logcat') -join "").Trim()
    $manifest += "$name logcatPid=$lp"

    if (-not $NoLaunch) {
        $prevEap = $ErrorActionPreference
        $ErrorActionPreference = "Continue"
        & $adb -s $serial shell "monkey -p $pkg -c android.intent.category.LAUNCHER 1" 2>&1 | Out-Null
        $ErrorActionPreference = $prevEap
    }
}

$manifest += "ready=$(Get-Date -Format o)"
$manifest | Set-Content (Join-Path $localDir "RUN-MANIFEST.txt") -Encoding UTF8
$manifest | ForEach-Object { Write-Host $_ }
Write-Host "Local: $localDir"
Write-Host "Device log dir: $devDir"
Write-Host "场景: 五机 Conference 四路; 结束后 pull $devDir"