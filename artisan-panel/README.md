# Artisan Panel

A standalone, simulated [Rune](https://github.com/timwedde/rune/tree/artisan-panel) dashboard for the Snapmaker Artisan’s 1280 × 800 touchscreen. It runs alongside Reloaded and never connects to the controller.

**Print** simulates a two-hour job with live temperatures, progress, speed, pause and enclosure controls. **Activity** shows the last 40 layers. The simulation updates once per second and stops requesting frames when paused and settled.

## Desktop

From this directory on macOS, use `cargo run --locked` or `cargo test --locked`. Use `cargo run --release --locked -- --offscreen` for the uncapped benchmark.

## Artisan touchscreen

This build uses Android NativeActivity and the panel’s OpenGL ES 3.0 renderer. Rune handles layout, gestures and text shaping. GLES repaints changed regions in a persistent framebuffer, then copies the completed frame to the display.

Run these commands from this directory so Cargo applies the Cortex-A53 settings. Install a JDK, Android SDK platform 36, Build Tools and NDK. Set `ANDROID_HOME` and put `kotlinc` on PATH.

```sh
rustup target add armv7-linux-androideabi
cargo install --locked --git https://github.com/timwedde/rune --rev 38a4f8e9b61457ea73d48a1ef1bdbbffbc22b694 rune-cli
rune android build --release --abi armeabi-v7a --strip symbols --compile-sdk 36 --res res --skip-so-check
```

The build skips Rune’s JNI entry-point check because NativeActivity loads the library directly. Install only on an idle Artisan. With the printer selected in ADB, run

```sh
adb install -r target/android/artisan-panel/artisan-panel-armeabi-v7a.apk
adb shell am start -n dev.snapmaker.artisanpanel/android.app.NativeActivity
```

The optimized APK uses a local debug key. Preserve `target/android/debug.keystore` for in-place updates. Leave Reloaded and the Home app installed.

## Benchmarks

Keep the panel in the foreground for each 15-second test. **On screen** runs the dashboard animation at display pacing. **Offscreen** runs it uncapped on a separate 1280 × 800 framebuffer after eight warm-up frames. Both measure incremental dashboard updates. Stop either test with the top-right button.

On Android, CPU mean covers updates and draw submission. After draw includes presentation and scheduling. GPU timestamps are unavailable. P95 and P99 describe frame-start intervals. Missed refreshes are estimates.
