#!/usr/bin/env bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$ROOT"

rustup target add aarch64-linux-android armv7-linux-androideabi x86_64-linux-android
if ! command -v cargo-ndk >/dev/null 2>&1; then
  cargo install cargo-ndk
fi

mkdir -p android/app/src/main/jniLibs
cargo ndk -t arm64-v8a -t armeabi-v7a -t x86_64 \
  -o android/app/src/main/jniLibs build --release -p supernova-core

find android/app/src/main/jniLibs -name 'libsupernova_core.so' -print
