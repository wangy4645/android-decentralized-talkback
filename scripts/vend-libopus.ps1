# Populate third_party/opus for Native downlink decode (P0). Requires network once per machine/clean tree.
# Gradle assemble stays offline; this script is the only network step.
param(
    [string]$Tag = "v1.5.2",
    [string]$Repo = "https://github.com/xiph/opus.git",
    [switch]$Force
)

$ErrorActionPreference = "Stop"
$repoRoot = Split-Path $PSScriptRoot -Parent
$dest = Join-Path $repoRoot "third_party\opus"

function Test-VendoredOpus {
    param([string]$Root)
    return (
        (Test-Path (Join-Path $Root "CMakeLists.txt")) -and
        (Test-Path (Join-Path $Root "src\opus_decoder.c")) -and
        (Test-Path (Join-Path $Root "COPYING"))
    )
}

if ((Test-VendoredOpus $dest) -and -not $Force) {
    Write-Host "libopus already present: $dest"
    exit 0
}

if (Test-Path $dest) {
    if ($Force) {
        Remove-Item -Recurse -Force $dest
    } else {
        throw "Incomplete or wrong tree at $dest. Re-run with -Force or remove the directory."
    }
}

New-Item -ItemType Directory -Force -Path (Split-Path $dest -Parent) | Out-Null
Write-Host "Cloning $Repo tag $Tag -> $dest"
git clone --depth 1 --branch $Tag $Repo $dest
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

if (-not (Test-VendoredOpus $dest)) {
    throw "Vend failed: expected CMakeLists.txt, src/opus_decoder.c, COPYING under $dest"
}

$head = git -C $dest rev-parse HEAD
Write-Host "libopus ready commit=$head tag=$Tag"