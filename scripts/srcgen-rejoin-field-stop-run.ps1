# SOURCE-GENERATION high-water fix — stop device-side capture, pull files, dump buffer as backup
param(
    [Parameter(Mandatory = $true)]
    [string]$LogDir
)

$ErrorActionPreference = "Stop"
$devices = [ordered]@{
    "M01" = "192.168.31.46:5555"
    "M02" = "192.168.31.115:5555"
    "M03" = "192.168.31.147:5555"
    "M04" = "192.168.31.151:5555"
    "M05" = "192.168.31.188:5555"
}
$deviceDir = "/sdcard/Download/srcgen-field"
$filterArgs = "Talkback:V MEETING_MEDIA_SHADOW:V *:S"
$adb = (Get-Command adb).Source
if (-not (Test-Path $LogDir)) { throw "LogDir not found: $LogDir" }

foreach ($name in $devices.Keys) {
    $serial = $devices[$name]
    & $adb -s $serial shell "for p in `$(pidof logcat); do kill `$p; done" 2>$null | Out-Null
    Start-Sleep -Milliseconds 500
    # pull every rotated file for this module
    & $adb -s $serial shell "ls $deviceDir" 2>$null | ForEach-Object {
        $f = $_.Trim()
        if ($f -like "$name-logcat*") {
            & $adb -s $serial pull "$deviceDir/$f" (Join-Path $LogDir $f) | Out-Null
        }
    }
    & $adb -s $serial logcat -d -v threadtime -s $filterArgs.Split(" ") |
        Out-File (Join-Path $LogDir "$name-logcat-dump.txt") -Encoding utf8
    Write-Host "PULLED $name"
}
"stopped=$(Get-Date -Format o)" | Add-Content (Join-Path $LogDir "RUN.txt") -Encoding UTF8
Write-Host "Done $LogDir"
