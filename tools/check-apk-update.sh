#!/usr/bin/env bash
# Read-only update check. Set ANDROID_SERIAL when several adb devices are connected.
set -euo pipefail

if [[ $# != 1 || ! -f $1 ]]; then
    echo "Usage: $0 KENT-CODE.apk" >&2
    exit 2
fi
apk=$1
for tool in adb aapt apksigner; do
    command -v "$tool" >/dev/null || { echo "Missing Android SDK tool: $tool" >&2; exit 2; }
done
device_state=$(adb get-state)
[[ $device_state == device ]] || { echo "Device is not ready: $device_state" >&2; exit 2; }

temporary=$(mktemp -d)
trap 'rm -rf -- "$temporary"' EXIT
package_metadata() {
    aapt dump badging "$1" | sed -n "s/^package: name='\([^']*\)' versionCode='\([0-9]*\)'.*/\1 \2/p"
}
signers() {
    apksigner verify --print-certs "$1" > "$temporary/signer-info" || return 1
    sed -nE 's/^Signer #[0-9]+ certificate SHA-256 digest: ([[:xdigit:]]+)$/\1/p' "$temporary/signer-info" | sort -u
}

metadata=$(package_metadata "$apk")
read -r package version <<< "$metadata"
[[ $package =~ ^[a-zA-Z0-9_.]+$ && $version =~ ^[0-9]+$ ]] || { echo "Cannot read APK metadata." >&2; exit 2; }
candidate=$(signers "$apk")
[[ -n $candidate ]] || { echo "Cannot verify APK signer." >&2; exit 2; }
installed_packages=$(adb shell pm list packages | tr -d '\r')
if ! grep -Fxq "package:$package" <<< "$installed_packages"; then
    echo "$package is absent from the device. This is a new installation."
    exit 0
fi
paths=$(adb shell pm path "$package" | tr -d '\r')
base=$(sed -n 's/^package:\(.*\/base\.apk\)$/\1/p' <<< "$paths")
[[ -n $base && $base != *$'\n'* ]] || { echo "Cannot determine installed base APK." >&2; exit 2; }
adb pull "$base" "$temporary/base.apk" >/dev/null
metadata=$(package_metadata "$temporary/base.apk")
read -r installed_package installed_version <<< "$metadata"
[[ $installed_package == "$package" && $installed_version =~ ^[0-9]+$ ]] || exit 2
installed=$(signers "$temporary/base.apk")
if [[ -z $installed || $installed != "$candidate" ]]; then
    echo "Different signing certificates. Keep the installed app and its data."
    echo "Installed SHA-256: $installed"
    echo "Candidate SHA-256: $candidate"
    exit 1
fi
if (( version < installed_version )); then
    echo "Candidate versionCode $version is older than installed versionCode $installed_version."
    exit 1
fi
echo "Package $package, signing certificate and versionCode are compatible ($installed_version -> $version)."
