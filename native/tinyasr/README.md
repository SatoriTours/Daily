# TinyASR native integration

- Upstream: https://github.com/dkaraush/tinyasr (commit `82df8aaa266baacd80f54f80459028dd24e55b31`), library version 10.
- Models: https://huggingface.co/TelegramMessenger/TinyASR (commit `688bb321efd4609a4ff1378647faba0a6ce4e48e`), resolved via pinned URLs and SHA-256 checks in `TinyAsrCatalog.kt`.
- License: Apache License 2.0 (see `LICENSE` here and upstream `LICENSE` for models). Voice activity uses Silero VAD (MIT); see upstream README for dataset attribution.
- Build: `scripts/build-tinyasr-android.sh` fetches the pinned Rust source, builds the C API static library with the system Rust toolchain and Android NDK 28, and links `tinyasr_jni.c` into `libtinyasr_jni.so`.
- Runtime: models download on demand from the pinned Hugging Face URLs, are verified before and after decompression, and never include audio or transcript data in network requests or logs.
