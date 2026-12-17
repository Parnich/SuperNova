$ErrorActionPreference = 'Stop'
$ProjectRoot = Resolve-Path (Join-Path $PSScriptRoot '../..')
Push-Location $ProjectRoot
try {
    $Targets = @(
        'aarch64-linux-android',
        'armv7-linux-androideabi',
        'x86_64-linux-android'
    )

    foreach ($Target in $Targets) {
        rustup target add $Target
    }

    if (-not (Get-Command cargo-ndk -ErrorAction SilentlyContinue)) {
        Write-Host 'Installing cargo-ndk…'
        cargo install cargo-ndk
    }

    New-Item -ItemType Directory -Force -Path 'android/app/src/main/jniLibs' | Out-Null
    cargo ndk -t arm64-v8a -t armeabi-v7a -t x86_64 `
        -o android/app/src/main/jniLibs build --release -p supernova-core

    Write-Host ''
    Write-Host 'Rust Android libraries built:'
    Get-ChildItem 'android/app/src/main/jniLibs' -Recurse -Filter 'libsupernova_core.so'
}
finally {
    Pop-Location
}
