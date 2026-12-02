#!/usr/bin/env bash
# Runs an actual model through the foreground service in the separate Preview application.
set -euo pipefail
live_src="$(cd "$(dirname "$0")" && pwd)"
live_repo="$(cd "$live_src/../.." && pwd)"
live_sdk="${ANDROID_HOME:?Set ANDROID_HOME for SDK 35}"
live_tools="$live_sdk/build-tools/35.0.0"
live_platform="$live_sdk/platforms/android-35/android.jar"
live_classes="${KENT_APP_CLASSES:-$live_repo/app/build/intermediates/javac/preview/compilePreviewJavaWithJavac/classes}"
live_out="${KENT_LIVE_REPORT_DIR:-$(mktemp -d)}"
mkdir -p "$live_out/classes" "$live_out/dex"
javac --release 17 -encoding UTF-8 -cp "$live_classes:$live_platform" -d "$live_out/classes" "$live_src/LiveReadProbe.java"
jar cf "$live_out/probe.jar" -C "$live_out/classes" .
"$live_tools/d8" --min-api 26 --lib "$live_platform" --classpath "$live_classes" --output "$live_out/dex" "$live_out/probe.jar"
"$live_tools/aapt2" link -I "$live_platform" --manifest "$live_src/AndroidManifest.xml" -o "$live_out/base.apk"
(cd "$live_out/dex" && zip -q "$live_out/base.apk" classes.dex)
"$live_tools/zipalign" -f -p 4 "$live_out/base.apk" "$live_out/aligned.apk"
"$live_tools/apksigner" sign --ks "${KENT_UI_KEYSTORE:-$HOME/.android/debug.keystore}" --ks-key-alias androiddebugkey \
    --ks-pass pass:android --key-pass pass:android --out "$live_out/live-probe.apk" "$live_out/aligned.apk"
if [[ "${1:-}" == "--build-only" ]]; then exit 0; fi
live_adb=("$live_sdk/platform-tools/adb" -s "${ANDROID_SERIAL:?Select a dedicated emulator}")
live_port="${KENT_LIVE_PORT:?Set the local inference port}"
[[ "$live_port" =~ ^[0-9]{1,5}$ ]] || exit 2
[[ "$("${live_adb[@]}" shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]] || { echo "Use a dedicated emulator"; exit 2; }
live_apk="${1:?Supply the Preview APK built from the same classes}"
[[ "$("$live_tools/aapt2" dump packagename "$live_apk")" == ai.kent.code.preview ]] || exit 2
"${live_adb[@]}" install -r "$live_apk"
"${live_adb[@]}" install -r -t "$live_out/live-probe.apk"
"${live_adb[@]}" reverse --no-rebind tcp:"$live_port" tcp:"$live_port"
trap '"${live_adb[@]}" reverse --remove tcp:"$live_port" >/dev/null' EXIT
"${live_adb[@]}" shell am instrument -w -e port "$live_port" -e model "${KENT_LIVE_MODEL:?Set exact model ID}" \
    dev.kent.livemodelqa/ai.kent.code.LiveReadProbe | tee "$live_out/device.txt"
rg -q 'result=PASS' "$live_out/device.txt"
