# Copy merged dual-ABI M1 AAR into talkback-m03-rejoin-audio local-maven (overwrite coordinate).
param(
    [string]$MergedAar = ""
)

$ErrorActionPreference = "Stop"
$repoRoot = Split-Path $PSScriptRoot -Parent
if (-not $MergedAar) {
    $MergedAar = "d:\workspace\project\talkback\talkback\field-logs\webrtc-baseline-b831eb81-20261126\out\libwebrtc-dual-abi-f8-reverse-m1.aar"
}
if (-not (Test-Path $MergedAar)) { throw "Merged AAR missing: $MergedAar (run WSL 06 + 07 first)" }

$ver = "1.3.10-talkback-f8-reverse-m1"
$destDir = Join-Path $repoRoot "local-maven\io\getstream\stream-webrtc-android\$ver"
$destAar = Join-Path $destDir "stream-webrtc-android-$ver.aar"
New-Item -ItemType Directory -Force -Path $destDir | Out-Null
Copy-Item -LiteralPath $MergedAar -Destination $destAar -Force

$tmp = Join-Path $env:TEMP "m1-dual-abi-check"
New-Item -ItemType Directory -Force -Path $tmp | Out-Null
tar -xf $destAar -C $tmp 2>$null
$arm64 = Join-Path $tmp "jni\arm64-v8a\libjingle_peerconnection_so.so"
$armv7 = Join-Path $tmp "jni\armeabi-v7a\libjingle_peerconnection_so.so"
if (-not (Test-Path $arm64)) { throw "missing arm64 in published AAR" }
if (-not (Test-Path $armv7)) { throw "missing armeabi-v7a in published AAR" }
$rec = Join-Path $repoRoot "field-logs\M1-DUAL-ABI-PUBLISH.txt"
@"
published=$(Get-Date -Format o)
coordinate=io.getstream:stream-webrtc-android:$ver
aar=$destAar
arm64_sha256=$((Get-FileHash $arm64 -Algorithm SHA256).Hash.ToLowerInvariant())
armv7_sha256=$((Get-FileHash $armv7 -Algorithm SHA256).Hash.ToLowerInvariant())
arm64_expected=6be4751d56bd67608769ab0d000d0ec97ad42385192a4144706d3922f133413c
"@ | Set-Content $rec -Encoding UTF8
Get-Content $rec | Write-Host
Write-Host "Re-run: assemble-echo-candidate.ps1 && echo-candidate-field-install-capture.ps1"