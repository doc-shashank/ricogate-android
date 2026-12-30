param(
    [string[]]$Abis = @('arm64-v8a', 'x86_64')
)

$ErrorActionPreference = "Stop"
# Builds tunnel-go into Android JNI shared libraries using standard Go `-buildmode=c-shared` + Android NDK.
# Zero experimental gomobile dependency; zero runtime binary downloads.
# Output (gitignored):
#   ../../artifacts/native/jniLibs/arm64-v8a/libtsnet_tunnel.so
#   ../../artifacts/native/jniLibs/x86_64/libtsnet_tunnel.so
#
# Usage:
#   .\build-so.ps1                     # builds arm64-v8a + x86_64
#   .\build-so.ps1 -Abis arm64-v8a     # builds arm64-v8a only (slim local dev)
#
# Prerequisites:
#   - Go 1.26+ recommended (16 KB Android page-size fixes; minimum Go 1.23+)
#   - Android NDK r28+ (r30 LTS recommended) via ANDROID_NDK_HOME or %USERPROFILE%\.android\sdk\ndk\<ver>

if (-not (Get-Command go -ErrorAction SilentlyContinue)) {
    throw "Go (1.26+ recommended) is required on PATH."
}

$ndkHome = $env:ANDROID_NDK_HOME
if (-not $ndkHome) {
    $sdkRoot = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { Join-Path $env:USERPROFILE ".android\sdk" }
    $ndkParent = Join-Path $sdkRoot "ndk"
    if (Test-Path $ndkParent) {
        $latest = Get-ChildItem -Path $ndkParent -Directory | Sort-Object Name -Descending | Select-Object -First 1
        if ($latest) { $ndkHome = $latest.FullName }
    }
}
if (-not $ndkHome -or -not (Test-Path $ndkHome)) {
    throw "Android NDK not found. Install NDK r30 LTS (sdkmanager 'ndk;30.0.16248370') or set ANDROID_NDK_HOME."
}

$toolchainBin = Join-Path $ndkHome "toolchains\llvm\prebuilt\windows-x86_64\bin"
if (-not (Test-Path $toolchainBin)) {
    throw "NDK LLVM toolchain not found at $toolchainBin"
}

$apiLevel = 26
$allTargets = @(
    @{ Abi = "arm64-v8a"; GoArch = "arm64"; Clang = "aarch64-linux-android$apiLevel-clang.cmd" },
    @{ Abi = "x86_64";    GoArch = "amd64"; Clang = "x86_64-linux-android$apiLevel-clang.cmd" }
)

$requestedAbis = @(
    $Abis |
        ForEach-Object { $_ -split ',' } |
        ForEach-Object { $_.Trim() } |
        Where-Object { -not [string]::IsNullOrWhiteSpace($_) } |
        Select-Object -Unique
)

if ($requestedAbis.Count -eq 0 -or ($requestedAbis -contains 'all')) {
    $targets = $allTargets
} else {
    $knownAbis = @($allTargets | ForEach-Object { $_.Abi })
    foreach ($abi in $requestedAbis) {
        if ($knownAbis -notcontains $abi) {
            throw "Unsupported ABI '$abi'. Valid values: $($knownAbis -join ', '), all."
        }
    }
    $targets = @($allTargets | Where-Object { $requestedAbis -contains $_.Abi })
}

go mod tidy

foreach ($t in $targets) {
    $cc = Join-Path $toolchainBin $t.Clang
    if (-not (Test-Path $cc)) {
        throw "NDK compiler not found: $cc"
    }
    $outDir = Join-Path "..\..\artifacts\native\jniLibs" $t.Abi
    New-Item -ItemType Directory -Force -Path $outDir | Out-Null
    $outSo = Join-Path $outDir "libtsnet_tunnel.so"

    Write-Host "Building $($t.Abi) -> $outSo"
    $env:CGO_ENABLED = "1"
    $env:GOOS = "android"
    $env:GOARCH = $t.GoArch
    $env:CC = $cc
    $env:CGO_LDFLAGS = "-Wl,-z,max-page-size=16384"

    go build -buildmode=c-shared -trimpath -ldflags="-s -w" -o $outSo .
    if ($LASTEXITCODE -ne 0) {
        throw "go build failed for $($t.Abi) (exit $LASTEXITCODE)"
    }
    $genHeader = Join-Path $outDir "libtsnet_tunnel.h"
    if (Test-Path $genHeader) { Remove-Item $genHeader -Force -ErrorAction SilentlyContinue }
}

$builtAbis = ($targets | ForEach-Object { $_.Abi }) -join ", "
Write-Host "Built libtsnet_tunnel.so for $builtAbis successfully."
