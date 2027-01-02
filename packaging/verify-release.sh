#!/usr/bin/env bash
# Run from a trusted checkout, with a release directory and the expected tag.
set -euo pipefail

key="$(cd "$(dirname "$0")" && pwd)/keys/release-ed25519.pub"
cd "${1:?expected release directory}"
openssl pkeyutl -verify -rawin -pubin -inkey "$key" -in manifest.json -sigfile manifest.json.sig
jq -e --arg tag "${2:?expected release tag}" '
    .schema == 1 and .target == "A400" and .repository == "timwedde/artifex" and
    .tag == $tag and .touchscreen.version == $tag[1:] and
    .touchscreen.applicationId == "dev.snapmaker.artisanpanel.machine" and
    .touchscreen.apk.name == ("Artifex-" + $tag + ".apk") and
    (.touchscreen.versionCode | type == "number" and . > 0)
' manifest.json > /dev/null
jq -r '.touchscreen.apk, .controller.image, .controller.bundle | "\(.sha256)  \(.name)"' manifest.json |
    cmp - SHA256SUMS
sha256sum -c SHA256SUMS
