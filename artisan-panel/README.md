# Artisan Panel

A standalone [Rune](https://github.com/anomalyco/rune) touchscreen prototype for the 1280 × 800 Snapmaker Artisan. All activity is simulated. It has no controller connection, network client, background service or Android Home role. Its package `dev.snapmaker.artisanpanel` can coexist with Reloaded.

## Desktop

From this directory, run `cargo run --locked` on macOS. Use `cargo test --locked` for the touch workflow or `cargo run --locked -- --scale 1 --snap target/print.png` for a headless snapshot. Add `--scene activity` or `--scene paused` to preview another state.

## Android

Use Rust with the ARMv7 Android target, a JDK, the Android SDK with platform 36, Build Tools and NDK, and `kotlinc` on PATH. Set `ANDROID_HOME` to the SDK. Build with the matching Rune CLI.

```sh
rustup target add armv7-linux-androideabi
cargo install --locked --git https://github.com/anomalyco/rune --rev 518873b6755564c9703e87b35865b14931af9c82 rune-cli
rune android build --release --abi armeabi-v7a --strip symbols --compile-sdk 36 --res res
```

This builds an optimized APK with a local debug signature under `target/android/artisan-panel/`. Install and launch only on an idle printer. Leave Reloaded installed and keep the current Home app.

## Trying the panel

- **Print** shows a simulated two-hour job already in progress. Pause for an idle baseline, resume, cycle the speed, or toggle the simulated enclosure light.
- **Activity** scrolls through the last 40 layers. The timestamps use print time at 100% speed.
- **Run 15s test** animates a scan over the preview and updates all three temperature graphs continuously. Leave Print visible for the full run. The result is the number of Rune frames marked Drawn per wall-clock second. It excludes skipped and unchanged callbacks. It does not measure display scanout or touch latency.
