# F1Whisper speech JNI

Run `scripts/build-offline-speech.sh` from the repository root. It uses rustup's
`1.95` toolchain with the `aarch64-linux-android` and `armv7-linux-androideabi`
targets, and Android NDK `28.2.13676358` (`ANDROID_NDK_HOME` or the side-by-side
NDK under `ANDROID_SDK_ROOT` / `ANDROID_HOME`). Cargo checks registry packages
against `Cargo.lock`; the first build needs registry access or a populated cache.
The API 24 libraries in `app/build/offline-speech/jniLibs` use `std` and require
NEON on ARMv7. Gradle bundles the shared TinyLID and Silero detectors and the
TinyPar paragraph model for voice notes and dictation. The language-specific
recognition models are downloaded on demand.

The vendored Rust crates (manifests, source and licenses) are GPL-3.0-or-later:

- [TinyASR](https://github.com/dkaraush/tinyasr/tree/d3834d1ef2eaee087522bed93b2a01e93cf98518)
  ([license](vendor/tinyasr/LICENSE)). F1Whisper changes, 2026-12-12: moved the
  JSON writers from `ffi.rs` to `json.rs` for reuse without the C ABI,
  made optional TinyPar test fixture paths relative, and
  required `Options.clock` to be `Send` so a session can move between workers.
- [TinyLID](https://github.com/dkaraush/tinylid/tree/64739ceb84a49d2b57bf2b017ac5a70cb6659a4f)
  ([license](vendor/tinylid/LICENSE)), unchanged.

These components retain their GPL terms when combined with the AGPL application
under section 13 of GPLv3 and AGPLv3.
