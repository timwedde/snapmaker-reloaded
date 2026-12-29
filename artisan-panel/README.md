# Artisan Panel

A standalone [Rune](https://github.com/anomalyco/rune) touchscreen prototype for the 1280 × 800 Snapmaker Artisan. All activity is simulated. It has no controller connection, network client, background service or Android Home role. Its package `dev.snapmaker.artisanpanel` can coexist with Reloaded.

## Desktop

From this directory, run `cargo run --locked` on macOS. Use `cargo test --locked` for the touch workflow or `cargo run --locked -- --scale 1 --snap target/print.png` for a headless snapshot. Add `--scene activity`, `--scene bench` or `--scene paused` to preview another state.

## Android

Build from this directory so Cargo applies the Artisan Cortex-A53 CPU settings, including NEON. The APK targets this processor and is unsuitable for older ARMv7 chips. Use Rust with the ARMv7 Android target, a JDK, the Android SDK with platform 36, Build Tools and NDK, and `kotlinc` on PATH. Set `ANDROID_HOME` to the SDK. Build with the matching Rune CLI.

```sh
rustup target add armv7-linux-androideabi
cargo install --locked --git https://github.com/anomalyco/rune --rev 518873b6755564c9703e87b35865b14931af9c82 rune-cli
rune android build --release --abi armeabi-v7a --strip symbols --compile-sdk 36 --res res
```

This builds an optimized APK with a local debug signature under `target/android/artisan-panel/`. Install and launch only on an idle printer. Leave Reloaded installed and keep the current Home app.

## Trying the panel

- **Print** shows a simulated two-hour job already in progress. Pause for an idle baseline, resume, cycle the speed, or toggle the simulated enclosure light.
- **Activity** scrolls through the last 40 layers. The timestamps use print time at 100% speed.
- **Benchmarks** keeps the latest results for each mode side by side. Keep the app in the foreground. Stop test or loss of window focus cancels the run and preserves previous results.

## Measuring performance

Use an optimized build (`cargo run --release --locked` on macOS). Both tests animate the scan line and temperature graphs for 15 seconds. Leave the controls alone during measurement. The benchmark screen identifies the renderer. On the Artisan tested here, Vulkan initialization fails, so Rune uses its CPU painter for both tests. Offscreen CPU rendering writes to a reusable pixel buffer without presenting it to Android.

- **On screen** counts Rune's drawn frames at the current window size and display pacing. Missed refreshes estimate the shortfall between the reported target Hz × elapsed time and drawn frames. They are unavailable without a refresh target. For CPU rendering, the footer splits mean frame time into Rune’s UI update, paint, Android surface presentation (including pixel conversion), and the gap until the next drawn frame starts. This does not measure physical scanout, compositor drops or touch latency.
- **Offscreen** renders the dashboard at 1280 × 800 on a worker without a display surface or frame limiter. Eight warm-up frames are excluded. On GPU runs, the queue drains every eight frames and at the end, with waits included in FPS. GPU timestamps are collected separately over 30 more frames after two warm-ups because Rune waits for query readback. The run can take longer than 15 seconds. To run just this test from a desktop terminal use `cargo run --release --locked -- --offscreen`.
- **CPU mean** is update and encode wall time per frame, including software rasterization on CPU runs. **GPU mean** uses hardware timestamps when available. The two can overlap. **P95/P99** are nearest-rank percentiles of consecutive frame start intervals, including stalls between frames. Offscreen intervals include the periodic queue drains. Missing samples appear as unavailable.
