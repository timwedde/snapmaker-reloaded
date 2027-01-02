# Artifex Panel

![Artifex](../branding/artifex.svg)

Artifex Panel is the 1280 × 800 Android touchscreen app for the Snapmaker Artisan A400. It currently supports FDM printing and is built with Rust, [Rune](https://github.com/timwedde/rune/tree/artisan-panel) and GLES 3. Start in Files, inspect a G-code thumbnail, choose an inner or whole bed and manage the print. Move, Filament and Calibrate provide step jogging, nozzle controls, heated leveling, mesh inspection and automatic per-nozzle Z calibration. Saving a new mesh starts Z calibration. You can also calibrate Z separately using the saved mesh.

Install Rust, Node.js 24 and npm on the build machine. Cargo runs `npm ci` from the web lockfile on first build and after dependency changes, then embeds the Svelte dashboard in the simulator or APK. The printer needs no Node.js runtime or separate web server.

## Desktop simulator

Run `cargo run --locked` from this directory. The simulator uses sample jobs when the default Gcode folder is empty or missing. Point it at real files with `ARTISAN_FILES=/path/to/files ARTISAN_USB=/path/to/usb cargo run --locked`. The simulator never sends commands to hardware.

Run `cargo test --locked` for the UI and parser, and `cargo test --locked --features machine` for the controller and protocol. Benchmark preview parsing, PNG decoding, full job preparation and in-memory batch delivery from the local snapshot with

```sh
ARTISAN_GCODE=/path/to/file.gcode cargo test --release --locked --lib benchmark_file -- --ignored --nocapture
```

## Slicer and remote access

Enable **Moonraker** under **Settings → Remote access**. Access is off by default. Use a trusted LAN only. HTTP carries both the key and jobs unencrypted, and anyone with the key can move and heat the printer or start a print.

- **Browser** — Open `http://<printer-ip>:7125/` or use the printer’s DNS or `.local` hostname on the same port. Enter the panel’s API key to manage local G-code files, inspect previews, upload jobs, monitor progress, pause, resume or cancel.
- **Slicer** — Choose **Octo/Klipper** in Snapmaker Orca or OrcaSlicer. OrcaSlicer also supports **Moonraker**. Use **Browse** on the same LAN or enter the same URL manually. Add the API key and test the connection. For Orca’s **Device** tab, use the same `http://<printer-ip>:7125/` as the **Device UI** URL.
- **Discovery** — Android advertises the machine name over mDNS for Snapmaker, OctoPrint and Moonraker, and assigns the underlying `.local` hostname. The desktop simulator listens on the active private IPv4 address and `http://127.0.0.1:7125`, checks for network changes every five seconds and accepts local connections only when no private LAN address is available.

The dashboard keeps the key in memory by default. **Remember on this browser** saves it in local storage for that address. Leave it unchecked on shared devices. **Forget printer** clears the saved key from this browser. Orca’s Device tab signs in automatically when the slicer supplies its saved API key. The dashboard uses an in-memory session that expires after 90 seconds without requests or heartbeats. If the sign-in form appears, enter the panel key manually. To stop automatic sign-in, remove the key from Orca.

Tap **API key** to reveal it for one minute. New keys contain 32 hexadecimal characters. To replace an existing key, hold **Regenerate API key** and update your slicer. Disabling access or regenerating the key disconnects clients and leaves active prints running.

**Home Assistant** — The [Moonraker integration](https://moonraker-home-assistant.readthedocs.io/en/stable/install.html) requires a 32-character alphanumeric key. Regenerate a hyphenated key before pairing and update other clients. Set both the printer port and the thumbnail port to `7125`. Use Home all axes, set whole-degree heater targets, dim the enclosure light, or pause, resume and cancel a print. Home Assistant’s sliders extend past the printer limits. The panel rejects targets above 300 °C for either nozzle, 110 °C for the inner bed or 80 °C for the whole bed. Nonzero brightness rounds to the nearest supported 20% step, with a minimum of 20%.

Disable Home Assistant’s **Emergency stop** and individual axis homing buttons. The integration creates them unconditionally. Only the physical emergency stop triggers the controller’s emergency shutdown. The dual FDM head always homes all axes, so the panel rejects single-axis requests. `printer.gcode.script` accepts only the integration’s single-command forms of `G28`, `M104`, `M140` and `SET_LED` for the enclosure.

**Print telemetry** uses the controller’s consumed G-code lines. Layer numbers follow slicer markers and filament used is an estimate from commanded extrusion in millimetres, accounting for retractions. Print duration excludes pauses and warmup. Total duration includes both. Home Assistant combines progress and filament estimates to project the finish time. Print speed is the requested feedrate, which can differ from actual motion. The `gcode_move.speed` query reports mm/s for Home Assistant, unlike Klipper’s mm/min.

Moonraker reports host load and available memory from the touchscreen OS (or the desktop simulator host). History totals include finished and interrupted jobs. Filament totals sum available extrusion estimates only. Heater power is unavailable because the controller reports temperatures and targets without a duty cycle.

Upload FDM `.gcode` or `.gco` files up to 512 MiB to the local G-code library. Duplicate names get a numeric suffix. Remote starts use the inner bed when Orca’s marked object paths fit within X/Y 68–332 mm, including a 2 mm margin. Larger or unknown footprints use the whole bed. Conflicting bed-zone commands or temperatures above the chosen zone’s limit (80 °C whole, 110 °C inner) block remote starts. If an uploaded file passes validation but cannot start, it stays in Files for review. There is no queue. Auto standby follows the panel’s per-print setting.

**Machine** provides homing, step jogging, nozzle selection, filament loading and unloading, heater targets, enclosure brightness and the saved bed mesh. During a print you can change Auto standby for that job, tune temperatures and adjust the active nozzle’s live Z offset. Check the travel path before moving. Remote jogging uses one 0.1, 1, 10 or 100 mm step per request at the panel’s configured speed.

**History** records panel and remote prints in private app storage, even with remote access off. Elapsed print time excludes pauses and warmup. Filament weight estimates cover the full sliced job, including for a stopped print. Interrupted jobs retain their last checkpoint. Reprint requires an idle printer and the unchanged original local file. USB jobs appear in history but cannot be started remotely.

The **Octo/Klipper** host type uses the OctoPrint connection test (`GET /api/version`) and local upload (`POST /api/files/local`). Both use the same address, API key and print checks as Moonraker.

The [Moonraker API](https://moonraker.readthedocs.io/en/latest/external_api/introduction/) subset supports server and printer info, file lists, metadata, thumbnails, uploads, rename, delete, history, start, pause, resume, cancel and object queries. Use `X-Api-Key` for HTTP. JSON-RPC on `/websocket` also supports `server.connection.identify` with `api_key` and `printer.objects.subscribe` for live updates. There is no interactive G-code console.

Artisan-specific controls use authenticated `POST /printer/controls` with a JSON `action` of `home`, `jog`, `switch`, `feed`, `target`, `live_z`, `light` or `auto_standby`. See [the request fields](src/service.rs) for each action. `GET /printer/mesh` returns the saved grid in row-major millimetres or `null` if unavailable.

## Android

Install a JDK, Android SDK platform 36, Build Tools and NDK. Set ANDROID_HOME and put kotlinc on PATH or set KOTLIN_HOME. Run from this directory to apply Cortex-A53 settings.

```sh
rustup target add armv7-linux-androideabi
cargo install --locked --git https://github.com/timwedde/rune --rev f69fd49962b516d992c8c33644beded6fd52accd rune-cli
rune android build --release --abi armeabi-v7a --strip symbols --compile-sdk 36 --res res --skip-so-check -o target/android/simulator
```

NativeActivity loads the library directly. Rune signs locally with the debug key. On an idle test device, install the simulator and place G-code in its external files directory.

```sh
adb install -r target/android/simulator/artifex-panel-armeabi-v7a.apk
adb shell am start -n dev.snapmaker.artisanpanel/android.app.NativeActivity
adb shell mkdir -p /sdcard/Android/data/dev.snapmaker.artisanpanel/files/Gcode
adb push /path/to/file.gcode /sdcard/Android/data/dev.snapmaker.artisanpanel/files/Gcode/
```

Tap Local to refresh. The simulator has its own files and cannot access the controller.

## Machine build

Build the platform-signed APK with Android Build Tools 37.0.0, Python 3, OpenSSL, zip and the toolchain above. Use an idle Artisan A400 with a dual FDM head and two-zone bed. Finish all prints, calibration and updates first. The launcher stops the stock and Artifex apps before opening the controller port.

```sh
android/build.sh
android/install.sh
adb shell am start -n dev.snapmaker.artisanpanel.machine/.LaunchActivity
```

Settings are stored in device-protected private storage and are available at Direct Boot. Older external settings are not imported. Open local files from `/sdcard/Android/data/dev.snapmaker.artisanpanel.machine/files/Gcode` or browse a FAT32 USB drive. Startup checks telemetry and restores the enclosure brightness saved under **Settings → Hardware** (100% initially). Controls require the matching Artifex controller with a clear versioned fault report. If controls are locked, select a file and tap **Why are controls locked?** for details. Startup and idle connections retry automatically. An interrupted job or unconfirmed action requires operator review.

Open **Settings → Wi-Fi** to scan, switch the radio on or off, or join an open or WPA/WPA2 Personal network. The connected network appears first with its IPv4 address. Tap a saved network to reconnect or hold **Forget network** to remove it. Android stores credentials and handles reconnection. Changing networks or switching Wi-Fi off disconnects network ADB. The simulator uses sample networks and accepts any 8–63 character test passphrase except `wrongpass`, which exercises retry.

In **Settings → Standby**, hold **Standby now** to skip the countdown or set an idle timeout (off by default, 5, 15, 30 or 60 minutes). The timer runs while the printer is idle and cool. Tap anywhere during the idle countdown to restart the timeout.

After-print standby has a separate default (off). Both automatic modes share a countdown (default 30 seconds). Tap the preview or its sliders icon during a print to override standby for that job. Tap the orange indicator to disarm it. After successful completion, the panel waits for idle motion, zero heater targets and both nozzles and both bed zones at or below 45 °C. You can cancel during cooldown or the countdown. Standby uses the controller’s module replacement mode and blanks the backlight. Mains power stays connected. Tap once to restart the controller and reconnect. Homing is required again before jogging. No smart plug or network is needed.

Move defaults to **Step** (`01:37`). Select a distance and separate XY and Z speeds in mm/s. Touching a direction starts a step without waiting for release. Touch different axes within 32 ms to travel along a straight diagonal. Each axis moves the selected distance. Combined XY and Z moves use the slower selected speed. Each moving axis can buffer one repeat in the same direction. Its opposite direction stays disabled until all steps on that axis finish. Pending taps expire after 250 ms and are discarded on errors or loss of focus. XY defaults to 120 mm/s. Z offers 20, 30 and 40 mm/s and defaults to 40 mm/s. Short moves may finish before reaching the requested speed.

Select **Hold** below the coordinates for continuous jogging. Choose 10%, 25%, 50% (initial) or 100% of the configured speeds. Hold one or more direction buttons and lift each finger to stop that axis. Sliding off a button releases it. Leave room to decelerate. The controller keeps up to nine short segments queued for input shaping and braking. Release stops new segments once received, and the printer finishes the buffered path. Hold requires the matching controller with `01:38` (arm) and `01:39` (direction and speed). It stops adding motion after 120 ms without a fresh update.

Keep the panel in the foreground during a print. Android process death interrupts streaming and the panel cannot recover a saved job. To return to Artifex while idle, run

```sh
adb shell am force-stop dev.snapmaker.artisanpanel.machine
adb shell am start -n dev.snapmaker.reloaded/.touchscreen.MainActivity
```

The machine build is available as an Android Home app. Select the default while idle and verify the configured activity before rebooting.

```sh
adb shell cmd package set-home-activity --user 0 dev.snapmaker.artisanpanel.machine/.LaunchActivity
adb shell cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME
```

If Android shows a Home chooser, select Artifex Panel and tap **Always**. To restore Artifex as Home, use `dev.snapmaker.reloaded/.touchscreen.MainActivity` in the same command, then return to Artifex as above.

## Startup settings

Direct Boot is built into the machine APK. No additional installation step or permission is needed. Once Artifex Panel is the default Home app, it can connect to the controller before Android unlocks local storage. The file list refreshes when storage mounts.

**Settings → Startup video** controls the printer’s animation and sound starting with the next boot. It leaves Direct Boot enabled. On the Artisan Android 10 image, switching the video off selects a silent frame. Switching it on restores the stock animation.

The installer turns the startup video off by default on a fresh install. Updates preserve your choice, and existing custom animations are left alone. An APK-only installation supports Direct Boot but needs the silent ZIP at `/data/local/tmp/artisan-static-boot.zip` to switch off the video. Run `android/install.sh` while idle to restore the file.

Before uninstalling, turn the video back on to restore the stock animation. If the panel is unavailable and `adb shell getprop persist.sys.customanim.boot` points to the panel ZIP, run `adb shell 'setprop persist.sys.customanim.boot ""'`.

## Software updates

Install a platform-signed machine build with the updater once using ADB. For later releases, finish any job, turn off both nozzles and the bed, clear faults and open **Settings → System → Software updates**. Keep the printer powered throughout installation.

- **Check now** checks the latest stable GitHub release. Review versions, scroll the release notes and select the components to install directly in System settings.
- **Check USB** reads one signed release from the root of a USB drive or its `Update/` folder. Copy `manifest.json`, `manifest.json.sig` and the matching APK and/or `SM3_*.bin` for the components you want to install. Keep their original filenames.
- **Check on startup** is off by default. When enabled, Panel checks GitHub once Wi-Fi is connected and the printer is idle. Tap **Review** on the floating notification or open **Settings → System** later. Installation always requires confirmation.

Panel verifies the signature and checks each component independently. Android updates require a higher version code and the same package and platform signer. Controller updates require a newer firmware version. Select one component or **Install both**. A combined update verifies and stages both files, restarts Panel first, then asks you to review the controller serial, target version and commit. The controller is only written after you confirm on the touchscreen.

## Local controller updates

With the machine APK installed, connect one printer over ADB or set `ANDROID_SERIAL`. Choose one command from this directory. Both require jq, sha256sum and OpenSSL 3 or newer.

```sh
# Stage an existing signed manifest.json, manifest.json.sig and matching SM3_*.bin
android/deploy.sh --controller /path/to/signed-release

# Build the committed controller with Docker Compose, sign locally and stage
android/deploy.sh --controller
```

The build command requires a clean controller tree and the [release signing key](../BUILDING.md#signing-and-verification) stored as a base64-encoded PKCS#8 PEM in the macOS Keychain service `snapmaker-reloaded.release.ed25519`. Only the signed controller files go to the printer. Staging leaves the APK and running firmware untouched.

On an idle printer with heaters off and stable power, open **Settings → System → Review ADB bundle**. Check the serial, versions and commit before confirming. ADB-staged controller installs allow same-version builds and downgrades. Keep the panel open and powered until it reconnects. Completion requires an acknowledged transfer and the expected running version and serial. The controller cannot report the running commit. After a confirmed transfer, the panel removes older staged bundles and keeps the current signed release.

After an interruption the panel checks the controller against its private recovery copy. If the matching bootloader is waiting, tap **Recover controller** to retry. An unconfirmed result requires review even if the version matches. There is no automatic rollback.
