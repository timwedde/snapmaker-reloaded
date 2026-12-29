#!/usr/bin/env bash
# Run in the directory containing the three release assets and AGP metadata.
set -euo pipefail

tag=${GITHUB_REF_NAME:?}
[[ $tag =~ ^v[0-9]+\.[0-9]+\.[0-9]+$ ]]
apk="Snapmaker-Reloaded-$tag.apk"
code=$(jq -er --arg version "${tag#v}" '
    select(.applicationId == "dev.snapmaker.reloaded" and .variantName == "machineRelease"
           and .elements[0].versionName == $version)
    | .elements[0].versionCode | select(type == "number" and . > 0)
' output-metadata.json)

images=(A400_MC_*.bin)
bundles=(SM3_*.bin)
[[ ${#images[@]} == 1 && ${#bundles[@]} == 1 ]]
image=${images[0]}
bundle=${bundles[0]}
[[ $image =~ ^A400_MC_(V[0-9]+\.[0-9]+\.[0-9]+)_[0-9]{8}\.bin$ ]]
controller_version=${BASH_REMATCH[1]}
[[ $bundle == "SM3_${image#A400_MC_}" ]]

artifact() {
    local file=$1
    [[ -s $file ]] || { echo "Missing or empty asset: $file" >&2; return 1; }
    local digest
    digest=$(sha256sum "$file")
    jq -n --arg name "$file" --arg sha256 "${digest%% *}" --argjson size "$(wc -c < "$file")" \
        '{name: $name, size: $size, sha256: $sha256}'
}

apk_info=$(artifact "$apk")
image_info=$(artifact "$image")
bundle_info=$(artifact "$bundle")
jq -n --arg tag "$tag" --arg repository "${GITHUB_REPOSITORY:?}" --arg commit "${GITHUB_SHA:?}" \
    --argjson apk "$apk_info" --argjson code "$code" --arg controller "$controller_version" \
    --argjson image "$image_info" --argjson bundle "$bundle_info" '
    {schema: 1, repository: $repository, commit: $commit, tag: $tag, target: "A400",
     touchscreen: {applicationId: "dev.snapmaker.reloaded", version: $tag[1:], versionCode: $code, apk: $apk},
     controller: {version: $controller, image: $image, bundle: $bundle}}
' > manifest.json
jq -r '.touchscreen.apk, .controller.image, .controller.bundle | "\(.sha256)  \(.name)"' manifest.json > SHA256SUMS
