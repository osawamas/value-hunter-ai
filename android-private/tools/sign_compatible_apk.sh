#!/usr/bin/env bash
# Re-sign a verified CI build with the key of the already installed APK.
set -euo pipefail

if [[ $# -ne 5 ]]; then
    echo "Usage: $0 installed-reference.apk candidate.apk old-keystore key-alias output.apk" >&2
    exit 2
fi
reference=$1
candidate=$2
keystore=$3
alias=$4
output=$5
tools_dir=${ANDROID_BUILD_TOOLS:-${ANDROID_HOME:?Set ANDROID_HOME}/build-tools/35.0.0}
signer=$tools_dir/apksigner
aapt=$tools_dir/aapt

if [[ -e "$output" || -L "$output" ]]; then
    echo "Output already exists" >&2
    exit 1
fi

identity() {
    "$aapt" dump badging "$1" | sed -n "s/^package: name='\([^']*\)' versionCode='\([0-9]*\)'.*/\1 \2/p"
}
certificate() {
    "$signer" verify --print-certs "$1" | awk '/^Signer #[0-9]+ certificate SHA-256 digest:/ {print $NF}'
}

read -r old_package old_code <<< "$(identity "$reference")"
read -r new_package new_code <<< "$(identity "$candidate")"
if [[ "$old_package" != "$new_package" || -z "$old_package" || "$new_code" -lt "$old_code" ]]; then
    echo "Package or version is incompatible with an update" >&2
    exit 1
fi
old_cert=$(certificate "$reference")
if [[ ! "$old_cert" =~ ^[[:xdigit:]]{64}$ ]]; then
    echo "Expected a verified installed-reference APK with a single signer" >&2
    exit 1
fi
certificate "$candidate" >/dev/null
scratch=$(mktemp -d)
trap 'rm -rf -- "$scratch"' EXIT
"$signer" sign --ks "$keystore" --ks-key-alias "$alias" --out "$scratch/update.apk" "$candidate"
if [[ "$(certificate "$scratch/update.apk")" != "$old_cert" ]]; then
    echo "Signing key does not match the installed reference APK" >&2
    exit 1
fi
# Create exclusively so even a concurrently created output is preserved.
(set -o noclobber; cat "$scratch/update.apk" > "$output")
printf 'Verified matching package, version ordering and signer for %s\n' "$output"
