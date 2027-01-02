#!/usr/bin/env bash
# Rebuild app/src/main/jniLibs/arm64-v8a/libtinyasr_jni.so from pinned TinyASR source.
# Requires: gh (logged in), system rustc+cargo with rust-src, NDK 28, crates.io for build-std.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
TINYASR_COMMIT="82df8aaa266baacd80f54f80459028dd24e55b31"
ABI="arm64-v8a"
RUST_TARGET="aarch64-linux-android"
API_LEVEL="26"
WORK_DIR="${TINYASR_BUILD_DIR:-$ROOT/build/tinyasr-native}"
SRC_DIR="${TINYASR_SOURCE_DIR:-$WORK_DIR/source}"

if [ -z "${ANDROID_NDK_HOME:-}" ]; then
  for candidate in "$HOME/Android/Sdk/ndk/28.2.13676358" "$HOME/Android/Sdk/ndk/28.0.13004108" "$HOME/Android/Sdk/ndk/"*; do
    if [ -d "$candidate/toolchains/llvm/prebuilt/linux-x86_64" ]; then
      ANDROID_NDK_HOME="$candidate"
      break
    fi
  done
fi
[ -n "${ANDROID_NDK_HOME:-}" ] || { echo "ANDROID_NDK_HOME not found" >&2; exit 1; }
TOOLCHAIN="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin"
LINKER="$TOOLCHAIN/aarch64-linux-android${API_LEVEL}-clang"
[ -x "$LINKER" ] || { echo "NDK linker not found: $LINKER" >&2; exit 1; }

if [ ! -f "$SRC_DIR/Cargo.toml" ]; then
  echo "Fetching TinyASR source @ $TINYASR_COMMIT into $SRC_DIR"
  mkdir -p "$SRC_DIR"
  TREE_JSON="$WORK_DIR/tree.json"
  gh api "repos/dkaraush/tinyasr/git/trees/$TINYASR_COMMIT?recursive=1" > "$TREE_JSON"
  python3 - "$TREE_JSON" <<'PY' > "$WORK_DIR/files.txt"
import json, sys
for item in json.load(open(sys.argv[1]))["tree"]:
    path = item["path"]
    if item.get("type") == "blob" and (
        path.startswith("src/") or path.startswith("include/")
        or path in {"Cargo.toml", "LICENSE"}
    ):
        print(path)
PY
  while IFS= read -r file; do
    mkdir -p "$SRC_DIR/$(dirname "$file")"
    gh api -H "Accept: application/vnd.github.raw+json"       "repos/dkaraush/tinyasr/contents/$file?ref=$TINYASR_COMMIT" > "$SRC_DIR/$file"
  done < "$WORK_DIR/files.txt"
fi

CARGO_TARGET_DIR="$WORK_DIR/target" \
RUSTC_BOOTSTRAP=1 \
CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$LINKER" \
CC_aarch64_linux_android="$LINKER" \
AR_aarch64_linux_android="$TOOLCHAIN/llvm-ar" \
cargo build --manifest-path "$SRC_DIR/Cargo.toml" --release --features c-api \
  --target "$RUST_TARGET" -Z build-std=std,panic_abort

OUT="$ROOT/app/src/main/jniLibs/$ABI/libtinyasr_jni.so"
mkdir -p "$(dirname "$OUT")"
"$LINKER" -shared -fPIC -O2 -I "$SRC_DIR/include" \
  -o "$OUT" "$ROOT/native/tinyasr/tinyasr_jni.c" \
  -Wl,--whole-archive "$WORK_DIR/target/$RUST_TARGET/release/libtinyasr.a" -Wl,--no-whole-archive \
  -Wl,--gc-sections -llog -lm -ldl
"$TOOLCHAIN/llvm-strip" --strip-unneeded "$OUT"
sha256sum "$OUT"
