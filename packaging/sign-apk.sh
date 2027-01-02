#!/usr/bin/env bash
# The Artisan Android 10 platform uses the public AOSP test key.
set -euo pipefail

input=${1:?expected unsigned machine APK}
output=${2:?expected destination APK}
tools="${ANDROID_HOME:?}/build-tools/37.0.0"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
base=https://android.googlesource.com/platform/build/+/475fb5e5aa709812a799c2c411568b3cd12bf50e/target/product/security
for file in platform.x509.pem platform.pk8; do
    curl -fsSL --retry 3 "$base/$file?format=TEXT" | openssl base64 -d -A > "$work/$file"
done
(cd "$work" && sha256sum -c - <<'HASHES'
9837de028f460c35cc8d3fa45f14eecce30f6fbfe4b93d399aef1acb80c20d14  platform.x509.pem
1ad8ef556870edb70f69a9d3c112544c07de5162ba440d84d33f8bb0c5962875  platform.pk8
HASHES
)

"$tools/zipalign" 4 "$input" "$work/aligned.apk"
"$tools/apksigner" sign --key "$work/platform.pk8" --cert "$work/platform.x509.pem" \
    --v4-signing-enabled false --out "$work/signed.apk" "$work/aligned.apk"
"$tools/zipalign" -c 4 "$work/signed.apk"
"$tools/apksigner" verify --verbose --print-certs "$work/signed.apk" > "$work/verification"
grep -Fx 'Number of signers: 1' "$work/verification"
grep -F 'certificate SHA-256 digest: c8a2e9bccf597c2fb6dc66bee293fc13f2fc47ec77bc6b2b0d52c11f51192ab8' "$work/verification"
"$tools/aapt" dump badging "$work/signed.apk" > "$work/badging"
if [[ ${3:-} == artifex-panel ]]; then
    grep -F "package: name='dev.snapmaker.artisanpanel.machine' " "$work/badging"
    python3 - "$work/signed.apk" "$(dirname "$0")/keys/release-ed25519.pub" <<'PYTHON'
from pathlib import Path
import sys
import zipfile

with zipfile.ZipFile(sys.argv[1]) as apk:
    library = apk.read("lib/armeabi-v7a/libartifex_panel.so")
    key = Path(sys.argv[2]).read_bytes()
    if not key or key not in library:
        sys.exit("Panel library does not contain the release public key")
PYTHON
else
    grep -F "package: name='dev.snapmaker.reloaded' " "$work/badging"
    unzip -p "$work/signed.apk" assets/release-ed25519.pub |
        cmp - "$(dirname "$0")/keys/release-ed25519.pub"
fi
cp "$work/signed.apk" "$output"
