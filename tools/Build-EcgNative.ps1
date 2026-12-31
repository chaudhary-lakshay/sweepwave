# Build the experimental ECG JNI library (native/ecg-codec) for Android arm64 and for the
# desktop host used by the ecg-native tests. Windows PowerShell 5.1 syntax.
#
# Only the project-local toolchain (.rust-toolchain-local) is used, for this process only:
# nothing is installed or downloaded, no PATH, profile or global setting is changed.
param(
    [Parameter(Mandatory = $true)]
    [string]$Model,
    [string]$Ndk = "$env:LOCALAPPDATA\Android\Sdk\ndk\27.0.12077973",
    [string]$Out = 'native\out',
    [switch]$Test
)

$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$expectedSize = 1966373
$expectedSha = '731688d57333b845c1cc8d59b257c29895eb5ef65916feb6221f262048583db7'

function Assert-Ok([string]$what) {
    if ($LASTEXITCODE -ne 0) { throw "$what failed with exit code $LASTEXITCODE" }
}

function Count-Occurrences([string]$hay, [string]$needle) {
    $count = 0
    $idx = $hay.IndexOf($needle, [StringComparison]::Ordinal)
    while ($idx -ge 0) {
        $count = $count + 1
        $idx = $hay.IndexOf($needle, $idx + 1, [StringComparison]::Ordinal)
    }
    return $count
}

# --- model gate: refuse anything that is not exactly the pinned codec_v7_int8.oecq ------------
$modelPath = (Resolve-Path -LiteralPath $Model).Path
$modelItem = Get-Item -LiteralPath $modelPath
if ($modelItem.Length -ne $expectedSize) {
    throw "Model $modelPath is $($modelItem.Length) bytes, expected $expectedSize"
}
$modelSha = (Get-FileHash -LiteralPath $modelPath -Algorithm SHA256).Hash.ToLowerInvariant()
if ($modelSha -ne $expectedSha) {
    throw "Model $modelPath has SHA-256 $modelSha, expected $expectedSha"
}

$outDir = $Out
if (-not [System.IO.Path]::IsPathRooted($outDir)) { $outDir = Join-Path $root $outDir }
$linker = Join-Path $Ndk 'toolchains\llvm\prebuilt\windows-x86_64\bin\aarch64-linux-android26-clang.cmd'
if (-not (Test-Path -LiteralPath $linker)) { throw "NDK linker not found: $linker" }

$manifest = Join-Path $root 'native\ecg-codec\Cargo.toml'
$cargoHome = Join-Path $root '.rust-toolchain-local\cargo'
$rustupHome = Join-Path $root '.rust-toolchain-local\rustup'
$cargo = Join-Path $cargoHome 'bin\cargo.exe'
$rustc = Join-Path $cargoHome 'bin\rustc.exe'
if (-not (Test-Path -LiteralPath $cargo)) { throw "Project-local cargo not found: $cargo" }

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

# The toolchain and model env are overridden for this process only and restored in finally.
$prevRustup = $env:RUSTUP_HOME
$prevCargoHome = $env:CARGO_HOME
$prevFlags = $env:CARGO_ENCODED_RUSTFLAGS
$prevModel = $env:SWEEPWAVE_ECG_MODEL
try {
    $env:RUSTUP_HOME = $rustupHome
    $env:CARGO_HOME = $cargoHome
    $env:SWEEPWAVE_ECG_MODEL = $modelPath

    $versionText = & $rustc --version
    Assert-Ok 'rustc --version'
    Write-Host $versionText
    if ($versionText -notmatch '1\.86\.0') { throw "Unexpected toolchain, need 1.86.0: $versionText" }

    if ($Test) {
        # Host-target tests first, before anything is copied to the output folder.
        & $cargo test --release --locked --manifest-path $manifest
        Assert-Ok 'cargo test (host)'
    }

    $env:CARGO_ENCODED_RUSTFLAGS = $androidFlags -join $sep
    & $cargo build --release --locked --manifest-path $manifest --target aarch64-linux-android
    Assert-Ok 'cargo build (aarch64-linux-android)'

    $env:CARGO_ENCODED_RUSTFLAGS = $baseFlags -join $sep
    & $cargo build --release --locked --manifest-path $manifest --target x86_64-pc-windows-gnu
    Assert-Ok 'cargo build (x86_64-pc-windows-gnu)'

    $armOut = Join-Path $outDir 'jniLibs\arm64-v8a\libsweepwave_ecg.so'
    $hostOut = Join-Path $outDir 'host\sweepwave_ecg.dll'
    New-Item -ItemType Directory -Force -Path (Split-Path -Parent $armOut) | Out-Null
    New-Item -ItemType Directory -Force -Path (Split-Path -Parent $hostOut) | Out-Null
    Copy-Item -LiteralPath (Join-Path $root 'native\ecg-codec\target\aarch64-linux-android\release\libsweepwave_ecg.so') -Destination $armOut -Force
    Copy-Item -LiteralPath (Join-Path $root 'native\ecg-codec\target\x86_64-pc-windows-gnu\release\sweepwave_ecg.dll') -Destination $hostOut -Force

    # --- content checks: the whole model exactly once, and no local user path ------------------
    # Latin1 maps each byte to one character, so the byte comparison below is exact for the
    # complete model sequence, not only a prefix.
    $latin1 = [Text.Encoding]::GetEncoding('ISO-8859-1')
    $modelText = $latin1.GetString([IO.File]::ReadAllBytes($modelPath))
    $profileForms = @($env:USERPROFILE, ($env:USERPROFILE -replace '\\', '/')) | Where-Object { $_ }
    $bad = $false
    foreach ($file in @($armOut, $hostOut)) {
        $text = $latin1.GetString([IO.File]::ReadAllBytes($file))
        $modelCount = Count-Occurrences $text $modelText
        # The Android .so must contain the model exactly once. The windows-gnu host DLL contains
        # it twice (the unused upstream copy is not removed there); it is for desktop tests only
        # and never packaged, so it needs at least one occurrence.
        if ($file -eq $armOut) {
            if ($modelCount -ne 1) {
                Write-Host "FAIL: $file contains the model $modelCount times, expected exactly 1"
                $bad = $true
            }
        } else {
            Write-Host "INFO: $file contains the model $modelCount time(s) (host dll, at least 1 required)"
            if ($modelCount -lt 1) {
                Write-Host "FAIL: $file contains the model $modelCount times, expected at least 1"
                $bad = $true
            }
        }
        foreach ($form in $profileForms) {
            if ($text.IndexOf($form, [StringComparison]::Ordinal) -ge 0) {
                Write-Host "FAIL: $file contains the user profile path '$form'"
                $bad = $true
            }
        }
    }
    if ($bad) {
        # Delete only the two files this script wrote; never the caller's output folder.
        Remove-Item -Force -LiteralPath $armOut, $hostOut
        throw "Output check failed; deleted $armOut and $hostOut"
    }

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
    $env:SWEEPWAVE_ECG_MODEL = $prevModel
}