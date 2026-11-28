#!/bin/sh
set -eu

repo_root="$(CDPATH='' cd -- "$(dirname -- "$0")/.." && pwd)"
cd "$repo_root"

run_tests=0
build_native=0
do_install=0
devices=""

while [ "$#" -gt 0 ]; do
    case "$1" in
        -t|--test) run_tests=1 ;;
        -n|--native) build_native=1 ;;
        -i|--install) do_install=1 ;;
        -h|--help)
            cat <<EOF
Usage: $(basename "$0") [options] [adb-serial...]

Builds the arm64-v8a release APK and signs it with build/debug.keystore.
Pass -i/--install (or one or more adb serials) to install via adb.

Options:
  -i, --install    Install onto all connected adb devices (or specified serials)
  -t, --test       Run unit tests (testDefaultDebugUnitTest) before assembling
  -n, --native     Rebuild native libplayer.so via ndk-build first
EOF
            exit 0
            ;;
        *)
            do_install=1
            devices="${devices:+$devices }$1"
            ;;
    esac
    shift
done

sdk_root="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-}}"
if [ -z "$sdk_root" ]; then
    echo "ANDROID_HOME / ANDROID_SDK_ROOT is not set." >&2
    exit 1
fi
build_tools_dir="$(find -L "$sdk_root/build-tools" -mindepth 1 -maxdepth 1 -type d | sort -V | tail -n 1)"
if [ -z "$build_tools_dir" ]; then
    echo "No Android build-tools found under $sdk_root/build-tools." >&2
    exit 1
fi

if [ "$build_native" -eq 1 ]; then
    ndk_root="${ANDROID_NDK_ROOT:-}"
    if [ -z "$ndk_root" ]; then
        echo "ANDROID_NDK_ROOT is not set." >&2
        exit 1
    fi
    PREFIX64="$(realpath "$repo_root/buildscripts/prefix/arm64")" \
        "$ndk_root/ndk-build" -C "$repo_root/app/src/main" -j"$(nproc)"
fi

keystore="$repo_root/build/debug.keystore"
mkdir -p "$repo_root/build"
if [ ! -f "$keystore" ]; then
    keytool -genkeypair -v \
        -keystore "$keystore" \
        -storepass android \
        -alias androiddebugkey \
        -keypass android \
        -keyalg RSA \
        -keysize 2048 \
        -validity 10000 \
        -dname "CN=Android Debug,O=Android,C=US"
fi

if [ "$run_tests" -eq 1 ]; then
    ./gradlew testDefaultDebugUnitTest assembleDefaultRelease
else
    ./gradlew assembleDefaultRelease
fi

out_dir="$repo_root/app/build/outputs/apk/default/release"
unsigned_apk="$out_dir/app-default-arm64-v8a-release-unsigned.apk"
aligned_apk="$out_dir/app-default-arm64-v8a-release-aligned.apk"
signed_apk="$out_dir/app-default-arm64-v8a-release-debugsigned.apk"

rm -f "$aligned_apk" "$signed_apk" "$signed_apk.idsig"
"$build_tools_dir/zipalign" -p 4 "$unsigned_apk" "$aligned_apk"
"$build_tools_dir/apksigner" sign \
    --ks "$keystore" \
    --ks-key-alias androiddebugkey \
    --ks-pass pass:android \
    --key-pass pass:android \
    --out "$signed_apk" \
    "$aligned_apk"

echo "Signed release APK: $signed_apk"

if [ "$do_install" -eq 0 ]; then
    exit 0
fi

if [ -z "$devices" ]; then
    devices="$(adb devices | awk 'NR>1 && $2=="device" {print $1}')"
fi

if [ -z "$devices" ]; then
    echo "No connected adb devices found." >&2
    exit 1
fi

seen_serials=""
unique_devices=""
for dev in $devices; do
    hw_serial="$(adb -s "$dev" shell getprop ro.serialno 2>/dev/null | tr -d '\r\n[:space:]' || true)"
    serial_key="${hw_serial:-$dev}"
    case " $seen_serials " in
        *" $serial_key "*)
            echo "--- Skipping duplicate adb endpoint $dev (serial $serial_key) ---"
            continue
            ;;
    esac
    seen_serials="$seen_serials $serial_key"
    unique_devices="${unique_devices:+$unique_devices }$dev"
done

for dev in $unique_devices; do
    echo "--- Installing on $dev ---"
    adb -s "$dev" install -r "$signed_apk" || {
        adb -s "$dev" uninstall is.xyz.mpv
        adb -s "$dev" install "$signed_apk"
    }
done
