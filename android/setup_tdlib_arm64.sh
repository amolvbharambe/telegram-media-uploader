#!/usr/bin/env bash
set -euo pipefail

# One-time TDLib self-build helper for Telegram Uploader FULL flavor (arm64-v8a only, 16 KB page-aligned).
# Builds official https://github.com/tdlib/td + OpenSSL 3.3.0 (arm64-v8a only) OUTSIDE the app repo
# so no native binaries or generated sources leak into Git.
# Uses your existing Android SDK & NDK r28+ directly (skips TDLib's fetch-sdk.sh / NDK 23 / 4-ABI loop).

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
TD_SRC_DIR="${TD_SRC_DIR:-$HOME/src/td}"
OPENSSL_VERSION="${OPENSSL_VERSION:-openssl-3.3.0}"
ANDROID_API_LEVEL="${ANDROID_API_LEVEL:-26}"
DEST_JNI_DIR="$SCRIPT_DIR/app/src/full/jniLibs/arm64-v8a"
DEST_JAVA_DIR="$SCRIPT_DIR/app/src/full/java/org/drinkless/tdlib"
JOBS="$(sysctl -n hw.ncpu 2>/dev/null || nproc 2>/dev/null || echo 4)"

if [ -z "${JAVA_HOME:-}" ]; then
    if [ -d "/opt/homebrew/opt/openjdk@21" ]; then
        export JAVA_HOME="/opt/homebrew/opt/openjdk@21"
        export PATH="$JAVA_HOME/bin:$PATH"
    elif [ -d "/Applications/Android Studio.app/Contents/jbr/Contents/Home" ]; then
        export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
        export PATH="$JAVA_HOME/bin:$PATH"
    fi
fi

echo "==> Checking required host build tools..."
MISSING_BREW=()
for pair in "cmake:cmake" "ninja:ninja" "gperf:gperf" "php:php" "perl:perl"; do
    cmd="${pair%%:*}"
    pkg="${pair##*:}"
    if ! command -v "$cmd" >/dev/null 2>&1; then
        MISSING_BREW+=("$pkg")
    fi
done
for cmd in git make sed tar unzip curl; do
    if ! command -v "$cmd" >/dev/null 2>&1; then
        echo "ERROR: Required system tool '$cmd' not found on PATH." >&2
        exit 1
    fi
done
if [ "${#MISSING_BREW[@]}" -gt 0 ]; then
    echo "ERROR: Missing build tool(s): ${MISSING_BREW[*]}" >&2
    echo "  Install them in one command, then re-run this script:" >&2
    echo "    brew install ${MISSING_BREW[*]}" >&2
    exit 1
fi
if [[ "$(command -v make)" = *" "* ]]; then
    echo "ERROR: Path to 'make' contains spaces; OpenSSL requires a path without spaces." >&2
    exit 1
fi
echo "    All required host tools found (parallel jobs: $JOBS)."

echo "==> Checking Android SDK & NDK..."
SDK_ROOT="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
if [ ! -d "$SDK_ROOT" ]; then
    echo "ERROR: Android SDK not found at $SDK_ROOT. Set ANDROID_HOME first." >&2
    exit 1
fi
export ANDROID_HOME="$SDK_ROOT"
export ANDROID_SDK_ROOT="$SDK_ROOT"

if [ -z "${ANDROID_NDK_HOME:-}" ] && [ -d "$SDK_ROOT/ndk" ]; then
    LATEST_NDK="$(ls -1 "$SDK_ROOT/ndk" | sort -V | tail -n 1)"
    if [ -n "$LATEST_NDK" ]; then
        export ANDROID_NDK_HOME="$SDK_ROOT/ndk/$LATEST_NDK"
        export ANDROID_NDK_ROOT="$ANDROID_NDK_HOME"
    fi
fi

if [ -z "${ANDROID_NDK_HOME:-}" ] || [ ! -d "$ANDROID_NDK_HOME" ]; then
    echo "ERROR: Android NDK not found. Install NDK r28+ in Android Studio SDK Manager (for 16 KB page alignment)." >&2
    exit 1
fi

NDK_MAJOR="$(basename "$ANDROID_NDK_HOME" | cut -d. -f1)"
echo "    Using SDK: $SDK_ROOT"
echo "    Using NDK: $ANDROID_NDK_HOME (major: $NDK_MAJOR)"
if [ "$NDK_MAJOR" -lt 28 ] 2>/dev/null; then
    echo "WARNING: NDK $NDK_MAJOR is older than r28. OnePlus 15 / Android 15-17 recommends NDK r28+ for 16 KB ELF page alignment!" >&2
fi

if [ -d "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/darwin-arm64/bin" ]; then
    HOST_PREBUILT="darwin-arm64"
elif [ -d "$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/darwin-x86_64/bin" ]; then
    HOST_PREBUILT="darwin-x86_64"
else
    HOST_PREBUILT="linux-x86_64"
fi
NDK_BIN="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/$HOST_PREBUILT/bin"
if [ ! -x "$NDK_BIN/clang" ]; then
    echo "ERROR: Could not find executable clang under $NDK_BIN" >&2
    exit 1
fi

mkdir -p "$(dirname "$TD_SRC_DIR")"
if [ ! -d "$TD_SRC_DIR/.git" ]; then
    echo "==> Cloning official tdlib/td into $TD_SRC_DIR..."
    git clone --depth 1 https://github.com/tdlib/td.git "$TD_SRC_DIR"
else
    echo "==> Reusing existing tdlib/td repo at $TD_SRC_DIR"
fi

EX_DIR="$TD_SRC_DIR/example/android"
OPENSSL_DIR="$EX_DIR/third-party/openssl"
OPENSSL_ARM64_DIR="$OPENSSL_DIR/arm64-v8a"

if [ ! -f "$OPENSSL_ARM64_DIR/lib/libcrypto.a" ] || [ ! -f "$OPENSSL_ARM64_DIR/lib/libssl.a" ]; then
    echo "==> Building $OPENSSL_VERSION for arm64-v8a only (API $ANDROID_API_LEVEL, 16 KB aligned)..."
    TMP_OSSL="$(mktemp -d)"
    cleanup_ossl() {
        # Safe cleanup of our own newly created temp build directory only.
        if [ -n "${TMP_OSSL:-}" ] && [ -d "$TMP_OSSL" ]; then
            mv "$TMP_OSSL" "$HOME/.Trash/tdlib_openssl_tmp_$(date +%Y%m%d_%H%M%S)" 2>/dev/null || true
        fi
    }
    trap cleanup_ossl EXIT

    curl -sfL "https://github.com/openssl/openssl/archive/refs/tags/${OPENSSL_VERSION}.tar.gz" -o "$TMP_OSSL/${OPENSSL_VERSION}.tar.gz"
    tar xzf "$TMP_OSSL/${OPENSSL_VERSION}.tar.gz" -C "$TMP_OSSL"
    (
        cd "$TMP_OSSL/openssl-${OPENSSL_VERSION}"
        export ANDROID_NDK_ROOT="$ANDROID_NDK_HOME"
        export ANDROID_NDK_HOME="$ANDROID_NDK_HOME"
        export PATH="$NDK_BIN:$PATH"
        LDFLAGS="-Wl,-z,max-page-size=16384" ./Configure android-arm64 no-shared no-tests \
            -U__ANDROID_API__ -D__ANDROID_API__="$ANDROID_API_LEVEL"
        sed -i.bak 's/-O3/-O3 -ffunction-sections -fdata-sections/g' Makefile
        make -j"$JOBS" -s build_libs
        mkdir -p "$OPENSSL_ARM64_DIR/lib"
        cp libcrypto.a libssl.a "$OPENSSL_ARM64_DIR/lib/"
        cp -r include "$OPENSSL_ARM64_DIR/"
    )
    cleanup_ossl
    trap - EXIT
    echo "    OpenSSL arm64-v8a built cleanly."
else
    echo "==> Reusing existing OpenSSL arm64-v8a at $OPENSSL_ARM64_DIR"
fi

echo "==> Step 1/2: Generating TDLib Java API sources (TdApi.java)..."
NATIVE_BUILD_DIR="$EX_DIR/build-native-Java"
mkdir -p "$NATIVE_BUILD_DIR"
(
    cd "$NATIVE_BUILD_DIR"
    cmake -GNinja -DTD_GENERATE_SOURCE_FILES=ON ..
    cmake --build . -j"$JOBS"
    cmake --build . --target tl_generate_java
)

echo "==> Step 2/2: Cross-compiling TDLib JNI (libtdjni.so) for arm64-v8a (API $ANDROID_API_LEVEL)..."
echo "    Note: First compile takes ~10-25 minutes depending on Mac CPU/RAM."
CROSS_BUILD_DIR="$EX_DIR/build-${ANDROID_API_LEVEL}-arm64-v8a-Java"
mkdir -p "$CROSS_BUILD_DIR"
(
    cd "$CROSS_BUILD_DIR"
    cmake -GNinja \
        -DCMAKE_TOOLCHAIN_FILE="$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake" \
        -DOPENSSL_ROOT_DIR="$OPENSSL_ARM64_DIR" \
        -DCMAKE_BUILD_TYPE=RelWithDebInfo \
        -DCMAKE_SHARED_LINKER_FLAGS="-Wl,-z,max-page-size=16384" \
        -DANDROID_ABI="arm64-v8a" \
        -DANDROID_STL="c++_static" \
        -DANDROID_PLATFORM="android-$ANDROID_API_LEVEL" \
        -DTD_ENABLE_PCH:BOOL=ON \
        ..
    cmake --build . --target tdjni -j"$JOBS"
)

SO_PATH="$CROSS_BUILD_DIR/libtdjni.so"
CLIENT_JAVA="$TD_SRC_DIR/example/java/org/drinkless/tdlib/Client.java"
TDAPI_JAVA="$EX_DIR/org/drinkless/tdlib/TdApi.java"

if [ ! -f "$SO_PATH" ]; then
    echo "ERROR: Built libtdjni.so not found at $SO_PATH" >&2
    exit 1
fi
if [ ! -f "$CLIENT_JAVA" ] || [ ! -f "$TDAPI_JAVA" ]; then
    echo "ERROR: Generated Java files missing (expected $CLIENT_JAVA and $TDAPI_JAVA)" >&2
    exit 1
fi

READELF="$NDK_BIN/llvm-readelf"
if [ -x "$READELF" ]; then
    echo "==> Verifying ELF LOAD alignment (must show 2**14 / 0x4000 or higher for 16 KB pages):"
    "$READELF" -l "$SO_PATH" | grep LOAD || true
fi

echo "==> Installing TDLib arm64-v8a artifacts into Full flavor source set (git-ignored)..."
mkdir -p "$DEST_JNI_DIR" "$DEST_JAVA_DIR"
cp "$SO_PATH" "$DEST_JNI_DIR/libtdjni.so"
cp "$CLIENT_JAVA" "$DEST_JAVA_DIR/Client.java"
cp "$TDAPI_JAVA" "$DEST_JAVA_DIR/TdApi.java"

echo "==> Done! TDLib arm64-v8a installed for Full flavor:"
echo "    SO:   $DEST_JNI_DIR/libtdjni.so"
echo "    Java: $DEST_JAVA_DIR/ (Client.java, TdApi.java)"
echo "    Next: cd \"$SCRIPT_DIR/..\" && ./build_all.sh --android-only --personal --flavor full"
