#!/usr/bin/env bash
# Build the QA-only instrumentation APK and optionally exercise a dedicated emulator.
set -euo pipefail
qa_src="$(cd "$(dirname "$0")" && pwd)"
qa_sdk="${ANDROID_HOME:?Set ANDROID_HOME to an Android SDK with platform 35 and build-tools 35.0.0}"
qa_bt="$qa_sdk/build-tools/35.0.0"
qa_api="$qa_sdk/platforms/android-35/android.jar"
qa_out="${KENT_UI_REPORT_DIR:-$(mktemp -d)}"
qa_signer="${KENT_UI_KEYSTORE:-$HOME/.android/debug.keystore}"
mkdir -p "$qa_out/classes" "$qa_out/dex"
javac --release 8 -encoding UTF-8 -cp "$qa_api" -d "$qa_out/classes" "$qa_src/ComposerProbe.java"
jar cf "$qa_out/probe.jar" -C "$qa_out/classes" .
"$qa_bt/d8" --min-api 26 --lib "$qa_api" --output "$qa_out/dex" "$qa_out/probe.jar"
"$qa_bt/aapt2" link -I "$qa_api" --manifest "$qa_src/AndroidManifest.xml" -o "$qa_out/base.apk"
(cd "$qa_out/dex" && zip -q "$qa_out/base.apk" classes.dex)
"$qa_bt/zipalign" -f -p 4 "$qa_out/base.apk" "$qa_out/aligned.apk"
"$qa_bt/apksigner" sign --ks "$qa_signer" --ks-key-alias androiddebugkey --ks-pass pass:android --key-pass pass:android \
  --out "$qa_out/ui-probe.apk" "$qa_out/aligned.apk"
"$qa_bt/apksigner" verify "$qa_out/ui-probe.apk"
echo "UI probe prepared in $qa_out"
if [[ "${1:-}" == "--build-only" ]]; then exit 0; fi
qa_apk="${1:?Supply the preview APK signed by KENT_UI_KEYSTORE or use --build-only}"
qa_serial="${ANDROID_SERIAL:?Choose a dedicated emulator using ANDROID_SERIAL}"
qa_adb=("$qa_sdk/platform-tools/adb" -s "$qa_serial")
[[ "$("${qa_adb[@]}" shell getprop ro.kernel.qemu | tr -d '\r')" == 1 ]] || { echo "Use a dedicated emulator" >&2; exit 1; }
qa_package="$("$qa_bt/aapt2" dump packagename "$qa_apk")"
[[ "$qa_package" == ai.kent.code.preview ]] || { echo "Expected the separate preview package" >&2; exit 1; }
qa_font="$("${qa_adb[@]}" shell settings get system font_scale | tr -d '\r')"
qa_hardkb="$("${qa_adb[@]}" shell settings get secure show_ime_with_hard_keyboard | tr -d '\r')"
qa_size="$("${qa_adb[@]}" shell wm size | sed -n 's/^Override size: //p' | tr -d '\r')"
qa_density="$("${qa_adb[@]}" shell wm density | sed -n 's/^Override density: //p' | tr -d '\r')"
setting_restore() {
  if [[ "$3" == "null" || -z "$3" ]]; then "${qa_adb[@]}" shell settings delete "$1" "$2";
  else "${qa_adb[@]}" shell settings put "$1" "$2" "$3"; fi
}
qa_restore() {
  setting_restore system font_scale "$qa_font"
  setting_restore secure show_ime_with_hard_keyboard "$qa_hardkb"
  "${qa_adb[@]}" shell wm size "${qa_size:-reset}"
  "${qa_adb[@]}" shell wm density "${qa_density:-reset}"
}
trap qa_restore EXIT
"${qa_adb[@]}" install -r -t "$qa_apk"
"${qa_adb[@]}" install -r -t "$qa_out/ui-probe.apk"
"${qa_adb[@]}" shell wm size 640x1120
"${qa_adb[@]}" shell wm density 320
"${qa_adb[@]}" shell settings put system font_scale 1.5
"${qa_adb[@]}" shell settings put secure show_ime_with_hard_keyboard 1
"${qa_adb[@]}" shell am start -S -W -n ai.kent.code.preview/ai.kent.code.MainActivity | tee "$qa_out/cold-start.txt"
"${qa_adb[@]}" shell am instrument -w dev.kent.uiqa/.ComposerProbe | tee "$qa_out/composer.txt"
rg -q 'PASS preview composer' "$qa_out/composer.txt"
