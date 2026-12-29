#!/usr/bin/env bash
set -euo pipefail

# Zero-Token Local Build & Packaging Runner for Telegram Media Uploader
# Usage:
#   ./build_all.sh                                  # Build macOS (.zip/.dmg/.pkg) + Android (.apk)
#   ./build_all.sh --mac-only --formats dmg         # Build macOS .dmg only
#   ./build_all.sh --android-only                   # Build Android debug APK only
#   ./build_all.sh --android-only --personal        # Build non-debuggable Android personal APK only
#   ./build_all.sh --tests                          # Also run Python unit tests in temp dir
#   ./build_all.sh --pdf docs/guide.md              # Also render Markdown -> PDF locally via md2pdf
#   ./build_all.sh --install-mac                    # Also copy macos/dist app into /Applications (opt-in)
#   ./build_all.sh --install-apk                    # Also install APK on connected phone (opt-in)

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
DO_MAC=1
DO_ANDROID=1
ANDROID_PERSONAL=0
ANDROID_FLAVOR="both"
DO_TESTS=0
INSTALL_MAC=0
INSTALL_APK=0
MAC_ARCH="all"
MAC_FORMATS="zip,dmg,pkg"
PDF_SRC=""
PDF_OUT=""

while [ $# -gt 0 ]; do
    case "$1" in
        --mac-only)
            DO_ANDROID=0
            shift
            ;;
        --android-only)
            DO_MAC=0
            shift
            ;;
        --personal)
            ANDROID_PERSONAL=1
            shift
            ;;
        --flavor)
            ANDROID_FLAVOR="${2:-both}"
            shift 2
            ;;
        --flavor=*)
            ANDROID_FLAVOR="${1#*=}"
            shift
            ;;
        --arch)
            MAC_ARCH="${2:-all}"
            shift 2
            ;;
        --formats)
            MAC_FORMATS="${2:-zip,dmg,pkg}"
            shift 2
            ;;
        --tests)
            DO_TESTS=1
            shift
            ;;
        --pdf)
            PDF_SRC="${2:-}"
            if [ $# -ge 3 ] && [[ "${3:-}" != --* ]]; then
                PDF_OUT="$3"
                shift 3
            else
                shift 2
            fi
            ;;
        --install-mac)
            INSTALL_MAC=1
            shift
            ;;
        --install-apk)
            INSTALL_APK=1
            shift
            ;;
        -h|--help)
            sed -n '3,12p' "$0"
            exit 0
            ;;
        *)
            echo "Unknown flag: $1 (use --help)" >&2
            exit 1
            ;;
    esac
done

chmod +x "$ROOT_DIR/macos/build_macos_app.sh" "$ROOT_DIR/android/gradlew" 2>/dev/null || true

if [ "$DO_TESTS" -eq 1 ]; then
    echo "==> Running Python unit tests (isolated temp data dir)..."
    TMP_DATA="$(mktemp -d)"
    TELEGRAM_UPLOADER_DATA_DIR="$TMP_DATA" "$ROOT_DIR/venv/bin/python" -m unittest discover -s "$ROOT_DIR/tests" -q
    rm -rf "$TMP_DATA"
fi

if [ "$DO_MAC" -eq 1 ]; then
    echo "==> Building macOS app bundles ($MAC_ARCH, formats: $MAC_FORMATS)..."
    "$ROOT_DIR/macos/build_macos_app.sh" "$MAC_ARCH" --formats "$MAC_FORMATS"
fi

STAMPED_APK=""
if [ "$DO_ANDROID" -eq 1 ]; then
    if [ -z "${JAVA_HOME:-}" ]; then
        if [ -d "/opt/homebrew/opt/openjdk@21" ]; then
            export JAVA_HOME="/opt/homebrew/opt/openjdk@21"
        elif [ -d "/Applications/Android Studio.app/Contents/jbr/Contents/Home" ]; then
            export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
        fi
    fi

    GRADLE_FILE="$ROOT_DIR/android/app/build.gradle.kts"
    ANDROID_VER="$(grep -E 'versionName\s*=' "$GRADLE_FILE" | head -n 1 | sed -E 's/.*"([^"]+)".*/\1/')"
    ANDROID_CODE="$(grep -E 'versionCode\s*=' "$GRADLE_FILE" | head -n 1 | sed -E 's/[^0-9]//g')"
    BUILD_KIND="Debug"
    TASK_SUFFIX="Debug"
    APK_SUB="debug"
    if [ "$ANDROID_PERSONAL" -eq 1 ]; then
        BUILD_KIND="Personal"
        TASK_SUFFIX="Personal"
        APK_SUB="personal"
    fi

    build_android_flavor() {
        local flv="$1"
        if [ "$flv" = "full" ]; then
            local so_file="$ROOT_DIR/android/app/src/full/jniLibs/arm64-v8a/libtdjni.so"
            local client_java="$ROOT_DIR/android/app/src/full/java/org/drinkless/tdlib/Client.java"
            if [ ! -f "$so_file" ] || [ ! -f "$client_java" ]; then
                echo "SKIP FULL APK: TDLib arm64-v8a artifacts not found yet." >&2
                echo "  Run once: ./android/setup_tdlib_arm64.sh" >&2
                if [ "$ANDROID_FLAVOR" = "full" ]; then
                    exit 1
                fi
                return 0
            fi
            local cap="Full"
            local arch_tag="_arm64-v8a"
            local task="assemble${cap}${TASK_SUFFIX}"
            local built="$ROOT_DIR/android/app/build/outputs/apk/full/${APK_SUB}/app-full-${APK_SUB}.apk"
            STAMPED_APK="$ROOT_DIR/TelegramUploader_v${ANDROID_VER}_Build${ANDROID_CODE}_Full${arch_tag}_${BUILD_KIND}.apk"
            echo "==> Building Android FULL APK (arm64-v8a + TDLib) v${ANDROID_VER} (Build ${ANDROID_CODE})..."
            if ! "$ROOT_DIR/android/gradlew" -p "$ROOT_DIR/android" "$task" --no-daemon --offline -q; then
                echo "    Offline Gradle cache miss; retrying online..."
                "$ROOT_DIR/android/gradlew" -p "$ROOT_DIR/android" "$task" --no-daemon -q
            fi
            cp "$built" "$STAMPED_APK"
            ls -lh "$STAMPED_APK"
        elif [ "$flv" = "lite" ]; then
            local cap="Lite"
            local task="assemble${cap}${TASK_SUFFIX}"
            local built="$ROOT_DIR/android/app/build/outputs/apk/lite/${APK_SUB}/app-lite-${APK_SUB}.apk"
            local out_apk="$ROOT_DIR/TelegramUploader_v${ANDROID_VER}_Build${ANDROID_CODE}_Lite_${BUILD_KIND}.apk"
            STAMPED_APK="${STAMPED_APK:-$out_apk}"
            echo "==> Building Android LITE APK (no native .so / no MTProto) v${ANDROID_VER} (Build ${ANDROID_CODE})..."
            if ! "$ROOT_DIR/android/gradlew" -p "$ROOT_DIR/android" "$task" --no-daemon --offline -q; then
                echo "    Offline Gradle cache miss; retrying online..."
                "$ROOT_DIR/android/gradlew" -p "$ROOT_DIR/android" "$task" --no-daemon -q
            fi
            cp "$built" "$out_apk"
            if [ "$ANDROID_PERSONAL" -eq 0 ]; then
                cp "$built" "$ROOT_DIR/telegram-uploader.apk"
            fi
            ls -lh "$out_apk"
        else
            echo "Unknown --flavor '$flv' (use full, lite, or both)" >&2
            exit 1
        fi
    }

    case "$ANDROID_FLAVOR" in
        both)
            build_android_flavor "lite"
            build_android_flavor "full"
            ;;
        lite|full)
            build_android_flavor "$ANDROID_FLAVOR"
            ;;
        *)
            echo "Unknown --flavor '$ANDROID_FLAVOR' (use full, lite, or both)" >&2
            exit 1
            ;;
    esac
fi

if [ -n "$PDF_SRC" ]; then
    echo "==> Converting Markdown to PDF (0 AI tokens)..."
    if [ -n "$PDF_OUT" ]; then
        "$HOME/.gemini/bin/md2pdf" "$PDF_SRC" "$PDF_OUT"
    else
        "$HOME/.gemini/bin/md2pdf" "$PDF_SRC"
    fi
fi

if [ "$INSTALL_MAC" -eq 1 ] && [ -d "$ROOT_DIR/macos/dist/Telegram Uploader.app" ]; then
    echo "==> Updating /Applications/Telegram Uploader.app (user data untouched)..."
    ditto "$ROOT_DIR/macos/dist/Telegram Uploader.app" "/Applications/Telegram Uploader.app"
fi

if [ "$INSTALL_APK" -eq 1 ] && [ -n "$STAMPED_APK" ]; then
    echo "==> Installing $STAMPED_APK via apkops..."
    "$HOME/.gemini/bin/apkops" install "$STAMPED_APK" --launch com.telegram.uploader/.MainActivity
fi

echo "==> Done! (0 AI tokens used)"
if [ "$INSTALL_MAC" -eq 0 ] && [ "$DO_MAC" -eq 1 ]; then
    echo "    To update macOS app later (when uploads are idle):"
    echo "      ditto \"$ROOT_DIR/macos/dist/Telegram Uploader.app\" \"/Applications/Telegram Uploader.app\""
fi
if [ "$INSTALL_APK" -eq 0 ] && [ -n "$STAMPED_APK" ]; then
    echo "    To install APK on phone later:"
    echo "      ~/.gemini/bin/apkops install \"$STAMPED_APK\" --launch com.telegram.uploader/.MainActivity"
fi
