# Offline gate before Gate 2a re-run: APK DEX + optional .so SHA for f8prodm1 bridge build.
param(
    [string]$ApkPath = "",
    [string]$ExpectedArm64SoSha = "6be4751d56bd67608769ab0d000d0ec97ad42385192a4144706d3922f133413c",
    [string]$ExpectedArmv7SoSha = ""
)

$ErrorActionPreference = "Stop"
$repoRoot = Split-Path $PSScriptRoot -Parent
if (-not $ApkPath) {
    $ApkPath = Join-Path $repoRoot "talkback-app\build\outputs\apk\f8prodm1\debug\talkback-app-f8prodm1-debug.apk"
}
if (-not (Test-Path $ApkPath)) { throw "APK missing: $ApkPath (assembleF8prodm1Debug first)" }

$apkSha = (Get-FileHash -Algorithm SHA256 $ApkPath).Hash
$tmp = Join-Path $env:TEMP ("talkback-apk-verify-" + [guid]::NewGuid().ToString("n"))
New-Item -ItemType Directory -Force -Path $tmp | Out-Null
try {
    & tar -xf $ApkPath -C $tmp 2>$null
    $dexFiles = Get-ChildItem $tmp -Filter "classes*.dex"
    if ($dexFiles.Count -eq 0) { throw "No classes*.dex extracted from APK" }
    $allText = [System.Text.StringBuilder]::new()
    foreach ($dex in $dexFiles) {
        $bytes = [System.IO.File]::ReadAllBytes($dex.FullName)
        $ascii = -join ($bytes | ForEach-Object { if ($_ -ge 32 -and $_ -le 126) { [char]$_ } else { " " } })
        [void]$allText.Append($ascii)
    }
    $blob = $allText.ToString()
    $hasClass = $blob -match 'TalkbackApmPcmProduction'
    $hasDispatcher = $blob -match 'PostApmPcmDispatcher'
    $hasForward = $blob -match 'onNativePcm16Frame'
    $soPath64 = Join-Path $tmp "lib\arm64-v8a\libjingle_peerconnection_so.so"
    $soPath7 = Join-Path $tmp "lib\armeabi-v7a\libjingle_peerconnection_so.so"
    $soSha64 = ""
    $soSha7 = ""
    $soOk64 = $false
    $soOk7 = $true
    if (Test-Path $soPath64) {
        $soSha64 = (Get-FileHash -Algorithm SHA256 $soPath64).Hash.ToLowerInvariant()
        $soOk64 = $soSha64 -eq $ExpectedArm64SoSha.ToLowerInvariant()
    }
    if (Test-Path $soPath7) {
        $soSha7 = (Get-FileHash -Algorithm SHA256 $soPath7).Hash.ToLowerInvariant()
        if ($ExpectedArmv7SoSha) {
            $soOk7 = $soSha7 -eq $ExpectedArmv7SoSha.ToLowerInvariant()
        }
    } elseif ($ExpectedArmv7SoSha) {
        $soOk7 = $false
    }
    # DEX strings split method refs; check the compiled bridge class constant pool (same build) for the forward target.
    $bridgeClass = Get-ChildItem (Join-Path $repoRoot "android-board-talkback\build\intermediates") -Recurse -Filter "TalkbackApmPcmProduction.class" -ErrorAction SilentlyContinue |
        Where-Object { $_.FullName -match "f8prodm1" } | Select-Object -First 1
    $hasOnPcm16FrameBody = $false
    if ($bridgeClass) {
        $cpText = [Text.Encoding]::ASCII.GetString([IO.File]::ReadAllBytes($bridgeClass.FullName))
        $hasOnPcm16FrameBody = $cpText.Contains("PostApmPcmDispatcher") -and $cpText.Contains("onNativePcm16Frame")
    }
    $lines = @(
        "apk=$ApkPath"
        "apk_sha256=$apkSha"
        "dex_files=$($dexFiles.Count)"
        "dex_has_TalkbackApmPcmProduction=$([bool]$hasClass)"
        "dex_has_PostApmPcmDispatcher=$([bool]$hasDispatcher)"
        "dex_has_onNativePcm16Frame=$([bool]$hasForward)"
        "dex_forwards_to_dispatcher=$([bool]$hasOnPcm16FrameBody)"
        "dex_bridge_ok=$([bool]($hasClass -and $hasDispatcher -and $hasForward -and $hasOnPcm16FrameBody))"
        "arm64_libjingle_present=$([bool](Test-Path $soPath64))"
        "arm64_libjingle_sha256=$soSha64"
        "expected_arm64_sha256=$ExpectedArm64SoSha"
        "arm64_sha_ok=$soOk64"
        "armv7_libjingle_present=$([bool](Test-Path $soPath7))"
        "armv7_libjingle_sha256=$soSha7"
        "expected_armv7_sha256=$ExpectedArmv7SoSha"
        "armv7_sha_ok=$soOk7"
    )
    $lines | ForEach-Object { Write-Host $_ }
    if (-not ($hasClass -and $hasDispatcher -and $hasForward -and $hasOnPcm16FrameBody)) { exit 1 }
    if (-not $soOk64) { exit 2 }
    if (-not $soOk7) { exit 3 }
} finally {
    Remove-Item -Recurse -Force $tmp -ErrorAction SilentlyContinue
}