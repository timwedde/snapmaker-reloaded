#!/usr/bin/env bash
# Install only while the printer is idle.
set -euo pipefail
cd "$(dirname "$0")/.."
out=target/android/machine
file=artisan-static-boot.zip
installed=$(adb shell pm list packages --user 0 dev.snapmaker.artisanpanel.machine)
rm -f "$out/$file"
(cd android/boot && zip -0 -X "../../$out/$file" desc.txt part0/0000.png)
adb push "$out/$file" "/data/local/tmp/$file.new"
adb shell "cd /data/local/tmp && chmod 644 $file.new && mv $file.new $file"
adb install -r "$out/ArtifexPanel.apk"

# An empty override on an existing installation means the user chose the video.
if [[ -z "$installed" ]]; then
    adb shell 'test -n "$(getprop persist.sys.customanim.boot)" || setprop persist.sys.customanim.boot /data/local/tmp/artisan-static-boot.zip'
fi
