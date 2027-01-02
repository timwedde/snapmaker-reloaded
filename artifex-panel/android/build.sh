#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."
out=target/android/machine
rune android build --release --features machine --abi armeabi-v7a --strip symbols \
    --compile-sdk 36 --res res --android-manifest android/AndroidManifest.xml \
    --source android/LaunchActivity.java --source android/PanelWifi.java --source android/PanelCamera.java --source android/PanelUpdates.java --skip-so-check -o "$out"
../packaging/sign-apk.sh "$out/artifex-panel-armeabi-v7a.apk" "$out/ArtifexPanel.apk" artifex-panel
