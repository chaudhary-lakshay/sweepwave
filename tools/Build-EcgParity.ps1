# Build the experimental ECG parity diagnostic tool (native/ecg-parity) for Android arm64 and
# for the desktop host. Windows PowerShell 5.1 syntax, same conventions as
# tools/Build-EcgNative.ps1: only the project-local toolchain (.rust-toolchain-local) is used,
# for this process only; nothing is installed or downloaded, no PATH, profile or global
# setting is changed; the environment is restored in finally.
#
# The program embeds the research-only codec_v7 model: it is a diagnostic tool for kernel
# parity studies. It is never packaged in an APK and never distributed.
param(
    [string]$Ndk = "$env:LOCALAPPDATA\Android\Sdk\ndk\27.0.12077973",
    [string]$Out = 'native\out'
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$expectedSha = '731688d57333b845c1cc8d59b257c29895eb5ef65916feb6221f262048583db7'
$expectedHead = 'd741a4e81f1463a70fc9adceb18dc8372528b56b'

function Assert-Ok([string]$what) {
    if ($LASTEXITCODE -ne 0) { throw "$what failed with exit code $LASTEXITCODE" }
}

# --- pinned upstream checkout: the only accepted source of the crate -------------------------
$checkouts = Join-Path $root '.rust-toolchain-local\cargo\git\checkouts'
if (-not (Test-Path -LiteralPath $checkouts)) { throw "No cargo git checkouts under $checkouts" }
$checkout = $null
foreach ($dir in (Get-ChildItem -LiteralPath $checkouts -Directory | Where-Object { $_.Name -like 'openecg-*' })) {
    $candidate = Join-Path $dir.FullName 'd741a4e'
    if (Test-Path -LiteralPath $candidate) { $checkout = $candidate; break }
}
if (-not $checkout) { throw "No openecg checkout at revision d741a4e under $checkouts" }
$head = (& git -C $checkout rev-parse HEAD)
Assert-Ok 'git rev-parse HEAD'
if ($head.Trim() -ne $expectedHead) { throw "Checkout $checkout is at $($head.Trim()), expected $expectedHead" }

$outDir = $Out
if (-not [System.IO.Path]::IsPathRooted($outDir)) { $outDir = Join-Path $root $outDir }
$linker = Join-Path $Ndk 'toolchains\llvm\prebuilt\windows-x86_64\bin\aarch64-linux-android26-clang.cmd'
if (-not (Test-Path -LiteralPath $linker)) { throw "NDK linker not found: $linker" }

$manifest = Join-Path $root 'native\ecg-parity\Cargo.toml'
$patch = Join-Path $root 'native\ecg-parity\codec-stages.patch'
if (-not (Test-Path -LiteralPath $patch)) { throw "Patch not found: $patch" }
$cargoHome = Join-Path $root '.rust-toolchain-local\cargo'
$rustupHome = Join-Path $root '.rust-toolchain-local\rustup'
$cargo = Join-Path $cargoHome 'bin\cargo.exe'
$rustc = Join-Path $cargoHome 'bin\rustc.exe'
if (-not (Test-Path -LiteralPath $cargo)) { throw "Project-local cargo not found: $cargo" }

# --- fresh copy of the pinned crate, then the diagnostic patch --------------------------------
$crateDir = Join-Path $root 'native\ecg-parity\crate'
$crateDst = Join-Path $crateDir 'openecg-core'
# Remove only the crate copy this script owns; never anything else.
if (Test-Path -LiteralPath $crateDst) { Remove-Item -Recurse -Force -LiteralPath $crateDst }
New-Item -ItemType Directory -Force -Path $crateDir | Out-Null
Copy-Item -Recurse -LiteralPath (Join-Path $checkout 'rust\crates\openecg-core') -Destination $crateDst

# --- weights gate: the copy must hold exactly the pinned codec_v7_int8.oecq -------------------
$weights = Join-Path $crateDst 'weights\codec_v7_int8.oecq'
if (-not (Test-Path -LiteralPath $weights)) { throw "Weights not found in the crate copy: $weights" }
$weightsSha = (Get-FileHash -LiteralPath $weights -Algorithm SHA256).Hash.ToLowerInvariant()
if ($weightsSha -ne $expectedSha) { throw "Weights $weights have SHA-256 $weightsSha, expected $expectedSha" }

# Apply the stage-trace patch. The patch paths are relative to the crate copy, but the crate
# copy sits inside the parent work tree and is ignored there, so `git -C $crateDst apply`
# would silently do nothing. Instead apply from the repository root with --directory
# (relative path with forward slashes); this is the form the coordinator verified.
& git -C $root -c core.autocrlf=false apply --directory=native/ecg-parity/crate/openecg-core $patch
Assert-Ok 'git apply codec-stages.patch'
$codecText = [IO.File]::ReadAllText((Join-Path $crateDst 'src\codec.rs'))
if (-not $codecText.Contains('KERNELS')) {
    Remove-Item -Recurse -Force -LiteralPath $crateDst
    throw 'codec-stages.patch did not apply: src/codec.rs has no KERNELS; deleted the crate copy'
}

# Remap the repository root and the cargo home out of the binaries; no local user path
# may end up in a shipped file. CARGO_ENCODED_RUSTFLAGS (0x1f separated) keeps spaces safe.
$rootPrefix = $root.TrimEnd('\')
$cargoPrefix = $cargoHome.TrimEnd('\')
$baseFlags = @(
    ('--remap-path-prefix={0}=sweepwave-repo' -f $rootPrefix),
    ('--remap-path-prefix={0}=sweepwave-cargo-home' -f $cargoPrefix)
)
# Every element must be its own flat string: a nested array would become a single
# "-C linker=..." argument and rustc would fail with "unknown codegen option".
$androidFlags = $baseFlags + @(
    '-C',
    ('linker={0}' -f $linker),
    '-C',
    'link-arg=-Wl,-z,max-page-size=16384'
)
$sep = [string][char]0x1F

# The toolchain env is overridden for this process only and restored in finally.
$prevRustup = $env:RUSTUP_HOME
$prevCargoHome = $env:CARGO_HOME
$prevFlags = $env:CARGO_ENCODED_RUSTFLAGS
try {
    $env:RUSTUP_HOME = $rustupHome
    $env:CARGO_HOME = $cargoHome

    $versionText = & $rustc --version
    Assert-Ok 'rustc --version'
    Write-Host $versionText
    if ($versionText -notmatch '1\.86\.0') { throw "Unexpected toolchain, need 1.86.0: $versionText" }

    # Host-target tests first, before anything is copied to the output folder.
    & $cargo test --locked --offline --manifest-path $manifest
    Assert-Ok 'cargo test (host)'

    $env:CARGO_ENCODED_RUSTFLAGS = $androidFlags -join $sep
    & $cargo build --release --locked --offline --manifest-path $manifest --target aarch64-linux-android
    Assert-Ok 'cargo build (aarch64-linux-android)'

    $env:CARGO_ENCODED_RUSTFLAGS = $baseFlags -join $sep
    & $cargo build --release --locked --offline --manifest-path $manifest --target x86_64-pc-windows-gnu
    Assert-Ok 'cargo build (x86_64-pc-windows-gnu)'

    $armOut = Join-Path $outDir 'parity\arm64\ecg-parity'
    $hostOut = Join-Path $outDir 'parity\host\ecg-parity.exe'
    New-Item -ItemType Directory -Force -Path (Split-Path -Parent $armOut) | Out-Null
    New-Item -ItemType Directory -Force -Path (Split-Path -Parent $hostOut) | Out-Null
    Copy-Item -LiteralPath (Join-Path $root 'native\ecg-parity\target\aarch64-linux-android\release\ecg-parity') -Destination $armOut -Force
    Copy-Item -LiteralPath (Join-Path $root 'native\ecg-parity\target\x86_64-pc-windows-gnu\release\ecg-parity.exe') -Destination $hostOut -Force

    foreach ($file in @($armOut, $hostOut)) {
        $item = Get-Item -LiteralPath $file
        $hash = (Get-FileHash -LiteralPath $file -Algorithm SHA256).Hash.ToLowerInvariant()
        Write-Host ("{0}  {1} bytes  sha256 {2}" -f $item.FullName, $item.Length, $hash)
    }
}
finally {
    $env:RUSTUP_HOME = $prevRustup
    $env:CARGO_HOME = $prevCargoHome
    $env:CARGO_ENCODED_RUSTFLAGS = $prevFlags
}