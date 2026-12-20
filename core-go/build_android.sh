#!/usr/bin/env bash
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
GO_DIR="$ROOT/core-go"
JNILIBS="$ROOT/app/src/main/jniLibs/arm64-v8a"
NDK="${ANDROID_NDK_HOME:-$HOME/Android/Sdk/ndk/android-ndk-r26d}"
CC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android29-clang"

if [[ ! -x "$CC" ]]; then
    echo "NDK clang not found: $CC" >&2
    exit 1
fi

mkdir -p "$JNILIBS"

echo "==> Building libavtoshield.so (Go c-shared, android/arm64)..."
cd "$GO_DIR"
CGO_ENABLED=1 \
GOOS=android \
GOARCH=arm64 \
CC="$CC" \
CGO_LDFLAGS="-Wl,-z,max-page-size=16384" \
go build -buildmode=c-shared -trimpath -ldflags="-s -w -checklinkname=0" \
    -o "$JNILIBS/libavtoshield.so" ./cmd/cshared

echo "==> Building libavtoshield_jni.so (JNI bridge, android/arm64)..."
"$CC" -shared -fPIC -O2 -Wl,-z,max-page-size=16384 \
    -I"$JNILIBS" \
    "$ROOT/app/src/main/jni/jni_bridge.c" \
    -L"$JNILIBS" -lavtoshield -llog \
    -Wl,-rpath,'$ORIGIN' \
    -o "$JNILIBS/libavtoshield_jni.so"

# Remove generated Go header from jniLibs so APK packaging stays clean.
rm -f "$JNILIBS/libavtoshield.h"

ls -lh "$JNILIBS"
