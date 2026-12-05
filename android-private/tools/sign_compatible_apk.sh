#!/usr/bin/env bash
# Re-sign a verified CI build with the key of the already installed APK.
set -euo pipefail

usage() {
    echo "Usage: $0 [--device serial] [--check] [installed-reference.apk] candidate.apk [old-keystore key-alias output.apk]" >&2
    exit 2
}

serial=
check_only=false
while [[ ${1:-} == --* ]]; do
    case "$1" in
        --device)
            [[ $# -ge 2 && -n "$2" ]] || usage
            serial=$2
            shift 2
            ;;
        --check) check_only=true; shift ;;
        *) usage ;;
    esac
done
tools_dir=${ANDROID_BUILD_TOOLS:-${ANDROID_HOME:?Set ANDROID_HOME}/build-tools/35.0.0}
signer=$tools_dir/apksigner
aapt=$tools_dir/aapt
scratch=$(mktemp -d)
trap 'rm -rf -- "$scratch"' EXIT

if [[ -z "$serial" ]]; then
    [[ $# -ge 2 ]] || usage
    reference=$1
    shift
fi
if $check_only; then
    [[ $# -eq 1 ]] || usage
else
    [[ $# -eq 4 ]] || usage
fi
candidate=$1

identity() {
    "$aapt" dump badging "$1" | sed -n "s/^package: name='\([^']*\)' versionCode='\([0-9]*\)'.*/\1 \2/p"
}
certificate() {
    "$signer" verify --print-certs "$1" | awk '/^Signer #[0-9]+ certificate SHA-256 digest:/ {print $NF}'
}

new_identity=$(identity "$candidate")
read -r new_package new_code <<< "$new_identity"
[[ "$new_package" =~ ^[a-zA-Z][a-zA-Z0-9_]*(\.[a-zA-Z][a-zA-Z0-9_]*)+$ && "$new_code" =~ ^[0-9]+$ ]] || {
    echo "Could not identify candidate APK" >&2
    exit 1
}
if [[ -n "$serial" ]]; then
    adb_path=${ADB:-${ANDROID_HOME:+$ANDROID_HOME/platform-tools/}adb}
    installed_paths=$("$adb_path" -s "$serial" shell pm path --user current "$new_package" | tr -d '\r')
    if [[ ! "$installed_paths" =~ ^package:(/[^[:space:]]+\.apk)$ ]]; then
        echo "Expected a single installed APK for the candidate package on this device" >&2
        exit 1
    fi
    reference=$scratch/installed.apk
    "$adb_path" -s "$serial" pull "${BASH_REMATCH[1]}" "$reference" >/dev/null
fi
old_identity=$(identity "$reference")
read -r old_package old_code <<< "$old_identity"
if [[ "$old_package" != "$new_package" || ! "$old_code" =~ ^[0-9]+$ || "$new_code" -lt "$old_code" ]]; then
    echo "Package or version is incompatible with an update" >&2
    exit 1
fi
old_cert=$(certificate "$reference")
new_cert=$(certificate "$candidate")
if [[ ! "$old_cert" =~ ^[[:xdigit:]]{64}$ || ! "$new_cert" =~ ^[[:xdigit:]]{64}$ ]]; then
    echo "Expected verified APKs with one signer each" >&2
    exit 1
fi
if $check_only; then
    printf 'Package %s, installed/reference version %s, candidate version %s\n' "$new_package" "$old_code" "$new_code"
    printf 'Installed/reference signer %s\nCandidate signer %s\n' "$old_cert" "$new_cert"
    if [[ "$new_cert" != "$old_cert" ]]; then
        echo "Signer differs; in-place update was not authorized by this check" >&2
        exit 1
    fi
    echo "Package, version and signer are compatible with an in-place update"
    exit 0
fi
keystore=$2
alias=$3
output=$4
if [[ -e "$output" || -L "$output" ]]; then
    echo "Output already exists" >&2
    exit 1
fi
"$signer" sign --ks "$keystore" --ks-key-alias "$alias" --out "$scratch/update.apk" "$candidate"
if [[ "$(certificate "$scratch/update.apk")" != "$old_cert" ]]; then
    echo "Signing key does not match the installed reference APK" >&2
    exit 1
fi
# Create exclusively so even a concurrently created output is preserved.
(set -o noclobber; cat "$scratch/update.apk" > "$output")
printf 'Verified matching package, version ordering and signer for %s\n' "$output"
