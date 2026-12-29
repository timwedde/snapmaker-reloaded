# Artisan Panel

A 1280 × 800 FDM touchscreen prototype for the Snapmaker Artisan A400, built with Rust, [Rune](https://github.com/timwedde/rune/tree/artisan-panel) and GLES 3 on Android. Start in Files, inspect a G-code thumbnail, choose an inner or whole bed and manage the print. Move, Filament and Calibrate provide step jogging, nozzle controls, heated leveling, mesh inspection and automatic per-nozzle Z calibration.

## Desktop simulator

Run `cargo run --locked` from this directory. The simulator uses sample jobs when no local Gcode directory exists. Point it at real files with `ARTISAN_FILES=/path/to/files ARTISAN_USB=/path/to/usb cargo run --locked`. The simulator never sends commands to hardware.

Run `cargo test --locked` for the UI and parser, and `cargo test --locked --features machine` for the controller and protocol. Benchmark preview parsing, PNG decoding, full job preparation and in-memory batch delivery from the local snapshot with

```sh
ARTISAN_GCODE=/path/to/file.gcode cargo test --release --locked --lib benchmark_file -- --ignored --nocapture
```

The separate rendering benchmark uses `cargo run --release --locked --features benchmark` or append `-- --offscreen` for uncapped rendering.

## Android

Install a JDK, Android SDK platform 36, Build Tools and NDK. Set ANDROID_HOME and put kotlinc on PATH or set KOTLIN_HOME. Run from this directory to apply Cortex-A53 settings.

```sh
rustup target add armv7-linux-androideabi
cargo install --locked --git https://github.com/timwedde/rune --rev 38a4f8e9b61457ea73d48a1ef1bdbbffbc22b694 rune-cli
rune android build --release --abi armeabi-v7a --strip symbols --compile-sdk 36 --res res --skip-so-check -o target/android/simulator
```

NativeActivity loads the library directly. Rune signs locally with the debug key. On an idle test device, install the simulator and place G-code in its external files directory.

```sh
adb install -r target/android/simulator/artisan-panel-armeabi-v7a.apk
adb shell am start -n dev.snapmaker.artisanpanel/android.app.NativeActivity
adb shell mkdir -p /sdcard/Android/data/dev.snapmaker.artisanpanel/files/Gcode
adb push /path/to/file.gcode /sdcard/Android/data/dev.snapmaker.artisanpanel/files/Gcode/
```

Tap Local to refresh. USB reads FAT32 volumes under /mnt/media_rw and requires the appliance's privileged WRITE_MEDIA_STORAGE grant. Ordinary debug signing does not grant this access.

## Controller build

For bench testing only. Replace `-o target/android/simulator` with `--features machine -o target/android/machine` in the build command. Both builds use the same package ID. Installing one replaces the other. The machine build opens /dev/ttyMSM2 directly at 115200 baud. On desktop set ARTISAN_UART to a test serial port.

Use the matching Reloaded controller firmware with the fault inventory and A0:1A mesh command, a dual FDM head and two-zone bed. Only start with the printer idle and other UART clients (including stock Home and Reloaded) stopped. The panel cannot evict an existing serial owner or resolve pending power-loss recovery. Keep the app in the foreground. A dedicated worker serves indexed G-code during rendering, but Android process death interrupts streaming. No persistent recovery or launcher handover is implemented. Verify on supervised hardware before relying on motion, temperatures or printing.
