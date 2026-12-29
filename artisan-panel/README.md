# Artisan Panel

A standalone, simulated [Rune](https://github.com/timwedde/rune/tree/artisan-panel) dashboard for the Snapmaker Artisan’s 1280 × 800 touchscreen. It runs alongside Reloaded and never connects to the controller.

**Print** simulates a two-hour job with live temperatures, progress, speed, pause and enclosure controls. **Activity** shows the last 40 layers. The simulation updates once per second and stops requesting frames when paused and settled.

## Desktop

From this directory on macOS, use `cargo run --locked` or `cargo test --locked`. Use `cargo run --release --locked -- --offscreen` for the uncapped benchmark.

## Artisan touchscreen

Run these commands from this directory so Cargo applies the Cortex-A53 settings. Install a JDK, Android SDK platform 36, Build Tools and NDK. Set `ANDROID_HOME` and put `kotlinc` on PATH.

```sh
rustup target add armv7-linux-androideabi
cargo install --locked --git https://github.com/timwedde/rune --rev 38a4f8e9b61457ea73d48a1ef1bdbbffbc22b694 rune-cli
rune android build --release --abi armeabi-v7a --strip symbols --compile-sdk 36 --res res
```

Install only on an idle Artisan. With the printer selected in ADB, run

```sh
adb install -r target/android/artisan-panel/artisan-panel-armeabi-v7a.apk
adb shell am start -n dev.snapmaker.artisanpanel/dev.rune.RuneActivity
```

The optimized APK uses a local debug key. Preserve `target/android/debug.keystore` for in-place updates. Leave Reloaded and the Home app installed.

## Benchmarks

Keep the panel in the foreground for each 15-second test. **On screen** counts drawn frames at display pacing. **Offscreen** renders at 1280 × 800 without a display limit after eight warm-up frames. GPU timings require hardware timestamps and are unavailable on the Artisan’s CPU renderer.

The pinned Rune fork presents CPU frames asynchronously after the first frame. **After paint** measures time from encoding to the next frame start, including scheduling. Presentation can overlap the next frame. P95 and P99 describe frame-start intervals. Missed refreshes are estimates, not measured display drops.

### Experimental Android GLES renderer

This separate, noninteractive APK draws the benchmark dashboard directly with OpenGL ES 3.0. It supports the scene’s rectangles, lines, glyphs and preview image. Rune still handles layout and text shaping. The regular panel uses its normal renderer.

On an idle printer, run both 15-second passes with the same Android toolchain as above.

```sh
rune android build --release --abi armeabi-v7a --strip symbols --compile-sdk 36 -F gles-bench --android-manifest src/gles/AndroidManifest.xml --out-dir target/gles-apk --skip-so-check
adb install -r target/gles-apk/artisan-panel-armeabi-v7a.apk
adb shell am start -n dev.snapmaker.panelgles/android.app.NativeActivity
adb logcat -s PanelGLES:I
```

The test uses Android’s NativeActivity entry point, so the build skips RuneActivity’s symbol check. The renderer uses EGL buffer age to repaint changed areas, with a full redraw for new or untracked buffers. The offscreen pass reuses one framebuffer while the display holds the last frame. Its FPS measures incremental updates to this dashboard, not full-screen redraw throughput. GPU fences bound queued work and the final wait counts toward elapsed time. The activity closes after logging both results.
