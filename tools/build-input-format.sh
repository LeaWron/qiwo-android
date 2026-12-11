#!/usr/bin/env bash
set -eu
root=$(cd "$(dirname "$0")/.." && pwd)
core=${1:-"$root/../qiwo-input-format-core"}
ndk=${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to the Android NDK directory}
toolchains=("$ndk"/toolchains/llvm/prebuilt/*/bin)
for abi in arm64-v8a armeabi-v7a; do
    case "$abi" in
        arm64-v8a) target=aarch64-linux-android; clang=aarch64-linux-android ;;
        armeabi-v7a) target=armv7-linux-androideabi; clang=armv7a-linux-androideabi ;;
    esac
    linker_var=$(echo "CARGO_TARGET_${target}_LINKER" | tr '[:lower:]-' '[:upper:]_')
    env "$linker_var=${toolchains[0]}/${clang}23-clang" RUSTFLAGS="-C link-arg=-Wl,-z,max-page-size=16384" \
        cargo build --release --locked --manifest-path "$core/Cargo.toml" --target "$target" \
        --target-dir "$root/build/input-format" -p qiwo-input-format
    dest="$root/app/src/main/jniLibs/$abi"
    mkdir -p "$dest"
    cp "$root/build/input-format/$target/release/libqiwo_input_format.so" "$dest/"
done
