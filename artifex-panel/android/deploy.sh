#!/usr/bin/env bash
# Stage a signed controller update. Only the operator at the panel can start it.
set -euo pipefail
[[ ${1:-} == --controller && $# -le 2 ]] || {
    echo "Usage: $0 --controller [signed-release-directory]" >&2
    exit 2
}
root=$(cd "$(dirname "$0")/../.." && pwd)
key=$root/packaging/keys/release-ed25519.pub
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
pkg=dev.snapmaker.artisanpanel.machine
ANDROID_SERIAL=$(adb get-serialno)
export ANDROID_SERIAL
adb shell pm path "$pkg" | grep -q '^package:' || { echo "Connect an Artisan with the machine panel installed." >&2; exit 1; }

if [[ $# == 2 ]]; then
    cd "$2"
else
    cd "$root"
    git diff --quiet HEAD -- controller && [[ -z $(git ls-files --others --exclude-standard controller) ]] ||
        { echo "Commit controller changes before signing a build." >&2; exit 1; }
    GITHUB_SHA=$(git rev-parse HEAD)
    SOURCE_DATE_EPOCH=$(git log -1 --format=%ct "$GITHUB_SHA")
    export GITHUB_SHA SOURCE_DATE_EPOCH
    git archive "$GITHUB_SHA" controller | tar -xf - -C "$work"
    docker compose -f "$work/controller/docker-compose.yml" run --rm --build marlin
    cd "$work/controller/release"
    "$root/packaging/release-manifest.sh" --controller-only

    # The signing key stays on the development Mac. Never copy it to the printer.
    security find-generic-password -s snapmaker-reloaded.release.ed25519 -w |
        openssl base64 -A -d |
        openssl pkeyutl -sign -inkey /dev/stdin -rawin -in manifest.json -out manifest.json.sig
fi

openssl pkeyutl -verify -rawin -pubin -inkey "$key" -in manifest.json -sigfile manifest.json.sig
bundle=$(jq -er 'select(.schema == 1 and .target == "A400" and .repository == "timwedde/artifex")
    | .controller.bundle.name | select(test("^SM3_V[0-9]+\\.[0-9]+\\.[0-9]+_[0-9]{8}\\.bin$"))' manifest.json)
digest=$(sha256sum "$bundle")
[[ ${digest%% *} == "$(jq -er .controller.bundle.sha256 manifest.json)" ]] ||
    { echo "Bundle differs from signed manifest." >&2; exit 1; }
remote=/sdcard/Android/data/$pkg/files/Update
adb shell "mkdir -p $remote"
# Publish the manifest last. The panel verifies all three files again on confirmation.
for file in "$bundle" manifest.json.sig manifest.json; do
    adb push "$file" "$remote/$file.part"
    adb shell "mv -f $remote/$file.part $remote/$file"
done
jq -r '"Staged \(.controller.version) (\(.commit[:10])). Open Settings → System → Software updates → Review ADB bundle on the printer."' manifest.json
