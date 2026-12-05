#!/usr/bin/env bash
# Builds the app's native libraries into native/out/jniLibs/<abi>/, where Gradle picks them up:
#   libchiaki-jni.so       PS Remote Play (chiaki-ng, from third-party/chiaki-ng)
#   libvit-jpeg.so         a capture card's MJPEG decoded by Android into the GPU's surface (UvcGpu)
#   libvit-uvc.so          the app's own USB video driver for capture cards Android doesn't offer as
#                          a camera (libuvc and libusb, from third-party/)
#   libvi_translator_ffi.so   the shared Rust core (vi-translator-ffi, from
#                             vi-translator-client-core), when VIT_CORE_DIR points at that repository (cargo-ndk);
#                             its Kotlin bindings are copied into the app with it, so they match
# Linux only (chiaki-ng needs protoc and builds OpenSSL from source): run it in the Docker image
# (docker/build.sh) or on an Ubuntu CI runner. Needs ANDROID_NDK_HOME (or ANDROID_HOME with the NDK).
set -euo pipefail
cd "$(dirname "$0")"
NATIVE="$PWD"
ABIS="${ABIS:-arm64-v8a armeabi-v7a x86_64}"
API=26
NDK="${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}"
if [ -z "$NDK" ] && [ -n "${ANDROID_HOME:-}" ]; then
  NDK="$ANDROID_HOME/ndk/$(ls "$ANDROID_HOME/ndk" | sort -V | tail -n1)"
fi
[ -d "$NDK" ] || { echo "no NDK: set ANDROID_NDK_HOME" >&2; exit 1; }
STRIP="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip"

# chiaki-ng's own submodules (only those the library needs)
git -C ../third-party/chiaki-ng submodule update --init --depth 1 \
  third-party/nanopb third-party/jerasure third-party/gf-complete third-party/curl
[ -f ../third-party/libuvc/src/stream.c ] && [ -f ../third-party/libusb/libusb/core.c ] || git -C .. submodule update --init third-party/libusb third-party/libuvc

for ABI in $ABIS; do
  echo "== chiaki-ng and the USB video driver for $ABI"
  cmake -S "$NATIVE" -B "build/$ABI" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI="$ABI" -DANDROID_PLATFORM="android-$API" \
    -DANDROID_SUPPORT_FLEXIBLE_PAGE_SIZES=ON \
    -DCMAKE_BUILD_TYPE=Release
  cmake --build "build/$ABI" --target chiaki-jni vit-uvc vit-jpeg
  mkdir -p "out/jniLibs/$ABI"
  "$STRIP" -o "out/jniLibs/$ABI/libchiaki-jni.so" "build/$ABI/libchiaki-jni.so"
  "$STRIP" -o "out/jniLibs/$ABI/libvit-uvc.so" "build/$ABI/libvit-uvc.so"
  "$STRIP" -o "out/jniLibs/$ABI/libvit-jpeg.so" "build/$ABI/libvit-jpeg.so"
done

if [ -n "${VIT_CORE_DIR:-}" ]; then
  echo "== vi-translator-core from $VIT_CORE_DIR ($(git -C "$VIT_CORE_DIR" rev-parse --short HEAD 2>/dev/null || echo '?'))"
  # Keep the upstream checkout pinned and carry Android's shared-core changes with the app.
  PATCH="$NATIVE/patches/notice-timing.patch"
  if git -C "$VIT_CORE_DIR" apply --check "$PATCH" 2>/dev/null; then
    git -C "$VIT_CORE_DIR" apply "$PATCH"
  elif ! git -C "$VIT_CORE_DIR" apply --reverse --check "$PATCH"; then
    echo "The shared core does not match $PATCH" >&2
    exit 1
  fi
  ARGS=()
  for ABI in $ABIS; do ARGS+=(-t "$ABI"); done
  # (its own target folder: the core's checkout may also be built for the desktop)
  export CARGO_TARGET_DIR="${CARGO_TARGET_DIR:-$NATIVE/build/core-target}"
  # (64-bit: the core reads the game's pages with PaddleOCR on ONNX Runtime, whose C++ library is
  # linked in: the app ships no libc++_shared.so)
  export ORT_CXX_STDLIB=c++_static
  (cd "$VIT_CORE_DIR" && cargo ndk "${ARGS[@]}" -o "$NATIVE/out/jniLibs" build -p vi-translator-ffi --release)
  cp "$VIT_CORE_DIR/bindings/kotlin/app/vitranslator/core/vi_translator_ffi.kt"      "$NATIVE/../app/src/main/kotlin/app/vitranslator/core/vi_translator_ffi.kt"
fi

ls -l out/jniLibs/*
