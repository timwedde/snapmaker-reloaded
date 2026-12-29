#!/usr/bin/env bash
# Install only while the printer is idle. Leave the user's boot setting intact.
set -euo pipefail
cd "$(dirname "$0")/.."
out=target/android/machine
file=artisan-static-boot.zip
(cd android/boot && zip -0 -X "../../$out/$file" desc.txt part0/0000.png)
adb push "$out/$file" "/data/local/tmp/$file.new"
adb shell "cd /data/local/tmp && chmod 644 $file.new && mv $file.new $file"
adb install -r "$out/ArtisanPanel.apk"
