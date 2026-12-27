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

    if [ "$ANDROID_PERSONAL" -eq 1 ]; then
        STAMPED_APK="$ROOT_DIR/TelegramUploader_v${ANDROID_VER}_Build${ANDROID_CODE}_Personal.apk"
        echo "==> Building Android Personal APK (non-debuggable) v${ANDROID_VER} (Build ${ANDROID_CODE})..."
        if ! "$ROOT_DIR/android/gradlew" -p "$ROOT_DIR/android" assemblePersonal --no-daemon --offline -q; then
            echo "    Offline Gradle cache miss; retrying online..."
            "$ROOT_DIR/android/gradlew" -p "$ROOT_DIR/android" assemblePersonal --no-daemon -q
        fi
        BUILT_APK="$ROOT_DIR/android/app/build/outputs/apk/personal/app-personal.apk"
        cp "$BUILT_APK" "$STAMPED_APK"
        ls -lh "$STAMPED_APK"
    else
        STAMPED_APK="$ROOT_DIR/TelegramUploader_v${ANDROID_VER}_Build${ANDROID_CODE}.apk"
        echo "==> Building Android APK v${ANDROID_VER} (Build ${ANDROID_CODE})..."
        if ! "$ROOT_DIR/android/gradlew" -p "$ROOT_DIR/android" assembleDebug --no-daemon --offline -q; then
            echo "    Offline Gradle cache miss; retrying online..."
            "$ROOT_DIR/android/gradlew" -p "$ROOT_DIR/android" assembleDebug --no-daemon -q
        fi
        BUILT_APK="$ROOT_DIR/android/app/build/outputs/apk/debug/app-debug.apk"
        cp "$BUILT_APK" "$STAMPED_APK"
        cp "$BUILT_APK" "$ROOT_DIR/telegram-uploader.apk"
        ls -lh "$STAMPED_APK" "$ROOT_DIR/telegram-uploader.apk"
    fi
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
