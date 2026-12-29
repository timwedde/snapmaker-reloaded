#!/usr/bin/env bash
# Run from a trusted checkout, with a release directory and the expected tag.
set -euo pipefail

key="$(cd "$(dirname "$0")/.." && pwd)/touchscreen/app/src/machine/assets/release-ed25519.pub"
cd "${1:?expected release directory}"
openssl pkeyutl -verify -rawin -pubin -inkey "$key" -in manifest.json -sigfile manifest.json.sig
jq -e --arg tag "${2:?expected release tag}" '
    .schema == 1 and .target == "A400" and .repository == "timwedde/snapmaker-reloaded" and
    .tag == $tag and .touchscreen.version == $tag[1:] and
    .touchscreen.applicationId == "dev.snapmaker.reloaded"
' manifest.json > /dev/null
jq -r '.touchscreen.apk, .controller.image, .controller.bundle | "\(.sha256)  \(.name)"' manifest.json |
    cmp - SHA256SUMS
sha256sum -c SHA256SUMS
