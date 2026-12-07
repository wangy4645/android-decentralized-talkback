# M04 only: set hw/sw AEC arm + optional cold stop (does not install APK).
param(
    [Parameter(Mandatory = $true)]
    [ValidateSet("hw", "sw")]
    [string]$Arm,
    [switch]$ColdStopOnly
)

$m04 = "192.168.31.151:5555"
$pkg = "com.talkback.appprod"
$val = if ($Arm -eq "hw") { "1" } else { "0" }
adb connect $m04 | Out-Null
adb -s $m04 shell "setprop debug.talkback.aec.use_hw_aec $val"
adb -s $m04 shell "am force-stop $pkg"
$prop = (adb -s $m04 shell getprop debug.talkback.aec.use_hw_aec).Trim()
Write-Host "Arm=$Arm use_hw_aec=$prop (cold start app manually or monkey)"
Write-Host "Expect log: phase=AEC_ADM_CONFIG requestedUseHwAec=$(if ($Arm -eq 'hw') { 'true' } else { 'false' })"
if ($ColdStopOnly) { return }
Start-Sleep -Seconds 1
adb -s $m04 shell "monkey -p $pkg -c android.intent.category.LAUNCHER 1" | Out-Null
Write-Host "Launched $pkg; rejoin meeting before M02 probe."