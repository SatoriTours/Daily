#!/usr/bin/env bash
# Isolated pilot only. Run with bash, an existing private material directory and a NEW output directory.
# Not wired into Gradle. For controlled arm64 builds package only arm64-v8a/*.so and preserve
# com.dailysatori.service.assistant.BgeNative native names. Never put libraries next to private model data.
set -euo pipefail
umask 077
src=$(realpath "$(dirname "$0")")
assets=$(realpath "$1")
mkdir "$2"
cd "$2"
aar="$assets/onnxruntime-android-1.22.0.aar"
echo "04a4617a9c797cf49225595e45b5546081cb34c86ac817581141577d3b7dbfe2  $aar" | sha256sum -c -
unzip -q "$aar" 'headers/*'
mkdir arm64-v8a
unzip -p "$aar" jni/arm64-v8a/libonnxruntime.so > arm64-v8a/libonnxruntime.so
echo '999ecfdb5b5a13e4097487773b6d71ce8a075408a237daab072e8f5e817bd78e  arm64-v8a/libonnxruntime.so' | sha256sum -c -
ndk="${ANDROID_HOME:?}/ndk/28.2.13676358/toolchains/llvm/prebuilt/linux-x86_64/bin"
flags=(-std=c++17 -O2 -Wall -fPIC -shared -fvisibility=hidden -Iheaders "$src/daily_bge.cpp" -Wl,-z,defs)
"$ndk/aarch64-linux-android34-clang++" "${flags[@]}" -static-libstdc++ -Larm64-v8a -lonnxruntime -o arm64-v8a/libdaily_bge.so
if [[ "${3:-}" == host ]]; then
    jar="$assets/jvm/onnxruntime-1.22.0.jar"
    echo "41bb3b51b6a2e489cd39f538d5a1c74e4333845ab1ccad63e752b6f19ebeee45  $jar" | sha256sum -c -
    mkdir host
    unzip -p "$jar" ai/onnxruntime/native/linux-x64/libonnxruntime.so >host/libonnxruntime.so.1
    g++ "${flags[@]}" -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux" -Lhost -l:libonnxruntime.so.1 \
        -Wl,-rpath,'$ORIGIN' -o host/libdaily_bge.so
fi
sha256sum */*.so*
