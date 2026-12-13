#!/usr/bin/env bash
# From the repository root: scripts/build-offline-speech.sh
set -euo pipefail

src="$PWD/app/src/main/offline-native"
out="$PWD/app/build/offline-speech"
sdk="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Android/Sdk}}"
revision=28.2.13676358
ndk="${ANDROID_NDK_HOME:-$sdk/ndk/$revision}"
if ! grep -Fxq "Pkg.Revision = $revision" "$ndk/source.properties"; then
    echo "Set ANDROID_NDK_HOME to the Android NDK $revision installation." >&2
    exit 1
fi
case "$(uname -s)" in
    Linux) host=linux-x86_64 ;;
    Darwin) host=darwin-x86_64 ;;
    *) echo "Unsupported NDK host: $(uname -s)" >&2; exit 1 ;;
esac
bin="$ndk/toolchains/llvm/prebuilt/$host/bin"

build() {
    local abi="$1" target="$2" clang="$3"
    shift 3
    local dest="$out/jniLibs/$abi"
    # Keep local paths out of Rust panic locations, including Cargo registry sources.
    local flags=(
        "-Clinker=$bin/$clang"
        "-Clink-arg=-Wl,-z,max-page-size=16384"
        "-Clink-arg=-Wl,-soname,libf1speech.so"
        "--remap-path-prefix=$src=/f1speech"
        "--remap-path-prefix=${CARGO_HOME:-$HOME/.cargo}=/cargo"
        "$@"
    )
    local IFS=$'\x1f'
    CARGO_ENCODED_RUSTFLAGS="${flags[*]}" \
        cargo +1.95 build --release --locked --target "$target" \
            --manifest-path "$src/Cargo.toml" --target-dir "$out/target"
    mkdir -p "$dest"
    cp "$out/target/$target/release/libf1speech.so" "$dest/"
}

build arm64-v8a aarch64-linux-android aarch64-linux-android24-clang
build armeabi-v7a armv7-linux-androideabi armv7a-linux-androideabi24-clang "-Ctarget-feature=+neon"
