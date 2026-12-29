#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PROJECT_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
DIST_DIR="$SCRIPT_DIR/dist"
APP_NAME="Telegram Uploader"
ICONSET_DIR="$SCRIPT_DIR/AppIcon.iconset"
ICNS_PATH="$DIST_DIR/AppIcon.icns"

HOST_ARCH="$(uname -m)"
REQUESTED_ARCH="arm64"
FORMATS="zip,dmg,pkg"

while [ $# -gt 0 ]; do
    case "$1" in
        all|arm64|silicon|x86_64|intel)
            REQUESTED_ARCH="$1"
            shift
            ;;
        --formats)
            FORMATS="${2:-zip,dmg,pkg}"
            shift 2
            ;;
        --formats=*)
            FORMATS="${1#*=}"
            shift
            ;;
        -h|--help)
            echo "Usage: $0 [all|arm64|x86_64] [--formats zip,dmg,pkg]"
            exit 0
            ;;
        *)
            echo "Unknown option: $1" >&2
            echo "Usage: $0 [all|arm64|x86_64] [--formats zip,dmg,pkg]" >&2
            exit 1
            ;;
    esac
done

APP_VERSION="$(/usr/libexec/PlistBuddy -c 'Print :CFBundleShortVersionString' "$SCRIPT_DIR/Info.plist")"
APP_BUILD="$(/usr/libexec/PlistBuddy -c 'Print :CFBundleVersion' "$SCRIPT_DIR/Info.plist")"
BUNDLE_ID="$(/usr/libexec/PlistBuddy -c 'Print :CFBundleIdentifier' "$SCRIPT_DIR/Info.plist")"

has_format() {
    case ",${FORMATS}," in
        *",$1,"*) return 0 ;;
        *) return 1 ;;
    esac
}

rm -rf "$DIST_DIR" "$ICONSET_DIR"
mkdir -p "$DIST_DIR"

echo "1. Generating AppIcon.icns (v${APP_VERSION} Build ${APP_BUILD})..."
swift "$SCRIPT_DIR/generate_icon.swift" "$ICONSET_DIR"
iconutil -c icns "$ICONSET_DIR" -o "$ICNS_PATH"
rm -rf "$ICONSET_DIR"

build_variant() {
    local arch="$1"
    local label="$2"
    local base_name="TelegramUploader_v${APP_VERSION}_Build${APP_BUILD}_macOS_${label// /}"
    local stage_dir="$DIST_DIR/stage_${arch}"
    local app_bundle="$stage_dir/$APP_NAME.app"
    local contents_dir="$app_bundle/Contents"
    local macos_dir="$contents_dir/MacOS"
    local resources_dir="$contents_dir/Resources"
    local backend_dest="$resources_dir/backend"

    mkdir -p "$macos_dir" "$resources_dir" "$backend_dest"
    cp "$ICNS_PATH" "$resources_dir/AppIcon.icns"

    echo "2. Compiling native macOS Swift binary for $label ($arch)..."
    swiftc \
        -swift-version 5 \
        -O \
        -target "${arch}-apple-macosx13.0" \
        "$SCRIPT_DIR/Sources/main.swift" \
        -framework AppKit \
        -framework WebKit \
        -framework Foundation \
        -o "$macos_dir/TelegramUploader"

    chmod +x "$macos_dir/TelegramUploader"
    cp "$SCRIPT_DIR/Info.plist" "$contents_dir/Info.plist"

    echo "3. Bundling clean standalone Python backend (excluding data, venv, sessions, .DS_Store)..."
    rsync -a \
        --exclude '__pycache__' \
        --exclude '*.pyc' \
        --exclude '.DS_Store' \
        --exclude '*.session' \
        --exclude '*.db' \
        "$PROJECT_ROOT/app" "$backend_dest/"
    cp "$PROJECT_ROOT/requirements.txt" "$backend_dest/"
    cp "$PROJECT_ROOT/cli.py" "$backend_dest/"
    cp "$PROJECT_ROOT/upgrade_to_streamable.py" "$backend_dest/"
    cp "$PROJECT_ROOT/config.example.json" "$backend_dest/"

    echo "4. Ad-hoc codesigning $label .app bundle..."
    codesign --force --deep --sign - "$app_bundle"
    codesign --verify --deep --strict "$app_bundle"
    file "$macos_dir/TelegramUploader"

    if has_format "zip"; then
        local zip_out="$PROJECT_ROOT/${base_name}.zip"
        echo "5a. Creating ZIP: ${base_name}.zip"
        rm -f "$zip_out"
        ditto -c -k --sequesterRsrc --keepParent "$app_bundle" "$zip_out"
    fi

    if has_format "dmg"; then
        local dmg_stage="$DIST_DIR/dmg_${arch}"
        local dmg_out="$PROJECT_ROOT/${base_name}.dmg"
        echo "5b. Creating DMG: ${base_name}.dmg"
        rm -rf "$dmg_stage" "$dmg_out"
        mkdir -p "$dmg_stage"
        ditto "$app_bundle" "$dmg_stage/$APP_NAME.app"
        ln -s /Applications "$dmg_stage/Applications"
        hdiutil create -quiet -volname "$APP_NAME" -srcfolder "$dmg_stage" -ov -format UDZO "$dmg_out"
        rm -rf "$dmg_stage"
    fi

    if has_format "pkg"; then
        local pkg_out="$PROJECT_ROOT/${base_name}.pkg"
        echo "5c. Creating PKG: ${base_name}.pkg"
        rm -f "$pkg_out"
        pkgbuild \
            --quiet \
            --component "$app_bundle" \
            --install-location /Applications \
            --identifier "$BUNDLE_ID" \
            --version "$APP_VERSION" \
            "$pkg_out"
    fi

    if [ "$arch" = "$HOST_ARCH" ] || [ "$REQUESTED_ARCH" != "all" ]; then
        rm -rf "$DIST_DIR/$APP_NAME.app"
        ditto "$app_bundle" "$DIST_DIR/$APP_NAME.app"
    fi
    rm -rf "$stage_dir"
}

case "$REQUESTED_ARCH" in
    all)
        build_variant "arm64" "AppleSilicon"
        build_variant "x86_64" "Intel"
        ;;
    arm64|silicon)
        build_variant "arm64" "AppleSilicon"
        ;;
    x86_64|intel)
        build_variant "x86_64" "Intel"
        ;;
esac

rm -f "$ICNS_PATH"
echo "========================================================"
echo "Built Native macOS App v${APP_VERSION} (Build ${APP_BUILD}) [formats: ${FORMATS}]"
echo "App bundle: $DIST_DIR/$APP_NAME.app"
ls -lh "$PROJECT_ROOT"/TelegramUploader_v${APP_VERSION}_Build${APP_BUILD}_macOS_* 2>/dev/null || true
echo "========================================================"
