#!/usr/bin/env bash
# Run on a disposable emulator with a debug APK installed using the same debug signer.
set -euo pipefail

serial=${1:?Usage: run.sh emulator-5554 [allowed|denied]}
permission=${2:-allowed}
[[ "$permission" == allowed || "$permission" == denied ]]
if [[ "$(adb -s "$serial" shell getprop ro.kernel.qemu | tr -d '\r')" != 1 ]]; then
    echo "The runtime probe writes test data. Select a disposable Android emulator." >&2
    exit 1
fi

android_sdk=${ANDROID_HOME:?Set ANDROID_HOME}
tools="$android_sdk/build-tools/35.0.0"
platform="$android_sdk/platforms/android-35/android.jar"
repo=$(git -C "$(dirname "$0")" rev-parse --show-toplevel)
source="$repo/tests/device/runtime"
classes="$repo/app/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes"
fixture=$(mktemp -d)
trap 'rm -rf "$fixture"' EXIT

(cd "$repo" && ./gradlew :app:assembleDebug)
adb -s "$serial" install -r "$repo/app/build/outputs/apk/debug/app-debug.apk"
mkdir -p "$fixture/classes" "$fixture/dex"
javac --release 11 -cp "$platform:$classes" -d "$fixture/classes" "$source/RuntimeProbe.java"
jar cf "$fixture/probe.jar" -C "$fixture/classes" .
"$tools/d8" --lib "$platform" --classpath "$classes" --min-api 26 --output "$fixture/dex" "$fixture/probe.jar"
"$tools/aapt2" link -I "$platform" --manifest "$source/AndroidManifest.xml" -o "$fixture/raw.apk"
(cd "$fixture/dex" && zip -q "$fixture/raw.apk" classes.dex)
"$tools/zipalign" -f 4 "$fixture/raw.apk" "$fixture/aligned.apk"
"$tools/apksigner" sign --ks "${ANDROID_USER_HOME:-$HOME/.android}/debug.keystore" \
    --ks-pass pass:android --key-pass pass:android --out "$fixture/probe.apk" "$fixture/aligned.apk"
adb -s "$serial" install -r "$fixture/probe.apk"
api=$(adb -s "$serial" shell getprop ro.build.version.sdk | tr -d '\r')
if ((api >= 33)); then
    adb -s "$serial" shell pm clear-permission-flags ai.kent.code.red android.permission.POST_NOTIFICATIONS user-fixed
    if [[ "$permission" == denied ]]; then
        adb -s "$serial" shell pm revoke ai.kent.code.red android.permission.POST_NOTIFICATIONS
        adb -s "$serial" shell pm set-permission-flags ai.kent.code.red android.permission.POST_NOTIFICATIONS user-fixed
    else
        adb -s "$serial" shell pm grant ai.kent.code.red android.permission.POST_NOTIFICATIONS
    fi
elif [[ "$permission" == denied ]]; then
    echo "Notification runtime permission requires API 33 or later." >&2
    exit 1
fi
adb -s "$serial" shell am instrument -w -e notifications "$permission" dev.kent.runtimeqa/dev.kent.runtimeqa.RuntimeProbe | tee "$fixture/result"
rg '^INSTRUMENTATION_RESULT: result=PASS ' "$fixture/result" >/dev/null
