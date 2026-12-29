# Artisan CPU presentation measurements

Tested on an idle Artisan touchscreen with Android 10, a 1280 × 800 surface at 60 Hz and the ARMv7 Cortex-A53 release build at `e4f16f0`. Rune revision `518873b6` used its CPU renderer after Vulkan initialization failed. Reloaded remained in the background.

Each build ran the Print dashboard benchmark for 15 seconds, then the uncapped offscreen benchmark for 15 seconds. The control was rebuilt without patches and run last. Each row represents one pair of runs.

| Android path | On-screen FPS | P99 interval | Update | Paint | Present | Gap | Offscreen FPS |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Standard RGBA | 29.8 | 34.87 ms | 6.54 ms | 8.04 ms | 8.21 ms | 10.59 ms | 94.2 |
| Direct BGRA, full redraw | 19.9 | 51.27 ms | 6.45 ms | 31.17 ms | 0.92 ms | 11.56 ms | 79.4 |
| Retained BGRA, row copy | 30.8 | 34.95 ms | 6.61 ms | 8.26 ms | 5.99 ms | 11.45 ms | 94.1 |

## Interpreting the results

The four stage times are on-screen means. The gap runs from presentation returning to the next drawn frame starting. It includes scheduling and waiting for refresh. The offscreen worker never presents. It shares CPU resources with the visible benchmark page, so differences in its throughput cannot be attributed directly to the cost of the surface copy.

Both experiments changed Rune's Android CPU presenter in `crates/rune/src/platform/android/surface/cpu/native.rs`. This device accepted BGRA8888 (format 5) with a 1,312-pixel stride.

- **Direct draw** locked the window before painting, initialized its pixels, called `CpuPainter::forget` and painted with `Target::with_stride`. Android can rotate buffers, so this test made no assumptions about prior contents. Lock and initialization time moved into Paint. Present only measured the final unlock and post. The full redraw cost more than the copy it eliminated.
- **Row copy** kept Rune's retained pixel buffer. It copied 1,280 BGRA pixels per row into the locked surface, skipping padding. Avoiding channel conversion saved 2.22 ms per frame in Present. Update, paint and present still took 20.86 ms together, exceeding the 16.67 ms refresh budget.

Keep the standard presenter. Neither experiment achieved consistent 60 Hz delivery. The 1 FPS difference with row copies is too small to justify maintaining a device-specific Rune patch on this evidence.

## Worker, ARMv7 and OpenGL ES trials

The same printer ran the same pair of tests with the variants below. Each on-screen test also captured a short SurfaceFlinger sample about 12 seconds into the run. The compositor column uses the first and last completed presentation timestamps for the Rune SurfaceView, excluding zero and pending values. It covers roughly two to three seconds, so it can differ from Rune's 15-second rate.

| Variant | On screen | P95 interval | P99 interval | Offscreen | Compositor sample |
| --- | ---: | ---: | ---: | ---: | ---: |
| BGRA worker | 56.5 FPS | 32.77 ms | 33.65 ms | 94.6 FPS | 57.5 FPS |
| BGRA worker + ARMv7 NEON | 57.4 FPS | 17.32 ms | 33.61 ms | 95.2 FPS | 55.9 FPS |
| Synchronous GLES 3 + ARMv7 NEON | 40.5 FPS | 34.23 ms | 35.03 ms | 94.4 FPS | 41.6 FPS |
| BGRA worker + ARMv7 NEON + smaller batches | 58.6 FPS | 17.18 ms | 33.26 ms | 100.2 FPS | 59.4 FPS |
| Standard RGBA worker + smaller batches | 58.6 FPS | 17.20 ms | 33.35 ms | 100.1 FPS | 59.4 FPS |
| Standard RGBA worker, repeat | 58.7 FPS | 17.20 ms | 33.35 ms | 99.9 FPS | 58.9 FPS |

The worker keeps one post in flight. Rune paints into its usual retained image and copies the changed rectangles into a second 3.91 MiB snapshot after the previous post finishes. The worker locks, converts and posts the full Android buffer while the UI thread can start the next frame. **Present** on the benchmark screen now measures the handoff, including any wait for the previous job. It no longer measures completion of the Android post. The FPS counter measures drawn frames and does not establish touch latency.

The ARMv7 experiment adapted Rune’s AArch64 vector blend kernels. The GLES experiment kept the CPU painter and updated changed rectangles of a persistent texture on the Adreno 308, swapping on the UI thread. The smaller batches changed the threshold for each additional raster thread from 24 to 12 dirty tiles. Samples often showed 40–60 dirty tiles out of 500, enough to use all four cores with the lower threshold.

The [experimental Rune patch](../experiments/async.patch) keeps only the standard RGBA worker and smaller batches. It targets the pinned Rune revision and leaves the normal Cargo build unchanged. The worker reports post errors on the next handoff. The results screen was pixel-identical before and after a background/resume cycle. Long-running thermal behavior, input latency, and failure recovery remain untested.

### Reproduce the standard RGBA worker build

From `artisan-panel/`, use the Android prerequisites in the [README](../README.md) and a clean local Rune checkout at the pinned revision. These commands create an isolated build under `target/` without modifying the checkout or Cargo's dependency cache. Build the regular APK first to create its local debug key, which the trial reuses for in-place installs. Set `RUNE_SRC` to the Rune repository path first.

```sh
set -eu
mkdir -p target
trial=$(mktemp -d "$PWD/target/panel.XXXXXX")
mkdir "$trial/rune" "$trial/app"
git -C "$RUNE_SRC" archive 518873b6755564c9703e87b35865b14931af9c82 | tar -x -C "$trial/rune"
git -C "$trial/rune" apply "$PWD/experiments/async.patch"
cp -R src assets res AndroidManifest.xml Cargo.lock "$trial/app/"
sed -E 's#^(rune(-codecs)?) = \{ git = "[^"]+", rev = "[^"]+"#\1 = { path = "../rune/crates/\1"#' Cargo.toml > "$trial/app/Cargo.toml"
mkdir -p "$trial/app/target/android"
ln -s "$PWD/target/android/debug.keystore" "$trial/app/target/android/debug.keystore"
cd "$trial/app"
rune android build --release --abi armeabi-v7a --strip symbols --compile-sdk 36 --res res
```

Cargo reads the parent project's Cortex-A53 flags. Install this APK only on the idle Artisan. Reinstall the regular APK to return to the synchronous implementation.

## Slow-frame and idle tests

These 15-second on-screen runs used the standard RGBA worker and 12-tile threshold above as the control. The test builds recorded update, paint, snapshot copy, worker wait and previous post durations in memory. They emitted traces after measurement. Android discarded parts of some logs, so the table uses the dashboard's complete run summaries. P99 measures Rune frame-start intervals.

| Change from control | FPS | Mean UI update | P99 | Estimated misses |
| --- | ---: | ---: | ---: | ---: |
| Control | 58.9 | 5.22 ms | 32.99 ms | 17 |
| Three painter threads | 56.3 | 5.36 ms | 33.68 ms | 55 |
| ARMv7 NEON pixel conversion | 58.3 | 5.24 ms | 33.37 ms | 26 |
| Fixed-width countdown and no progress spring | 58.9 | 5.18 ms | 33.38 ms | 17 |
| Above plus live charts, temperatures, scan line and test bar | 58.7 | 3.07 ms | 33.25 ms | 20 |
| All live, including countdown and job labels and progress | 59.4 | 2.97 ms | 17.48 ms | 8 |
| All live, repeat | 59.4 | 2.98 ms | 17.30 ms | 8 |
| All live plus NEON pixel conversion | 59.4 | 3.00 ms | 18.12 ms | 9 |

The control's mean worker time was 7.13 ms. Explicit NEON channel conversion reduced it to 4.32 ms. No wait exceeded 1 ms in either trace. In the control, only one of 11 intervals over 25 ms followed a frame whose paint began while the previous post was still running. Reducing the painter pool to three threads also slowed a second trial to 56.4 FPS. The thread limit does not pin CPU affinity.

Moving only the fast animations to live bindings left a cluster of slow frames roughly one second apart. The best variant also updated the clocks, percentage, layer and progress directly with Rune live bindings, avoiding regular dashboard rebuilds. Separate screenshots confirmed movement and label changes. Both all-live runs had 125 single-refresh intervals out of 125 in their short SurfaceFlinger samples, about 59.85 Hz. The app estimates misses against 60 Hz across 15 seconds. Neither observation establishes zero drops for a sustained session. These tests did not change the default build.

With the previously installed RGBA worker prototype, the running simulation submitted ten new frames in ten seconds. After pausing and allowing animations to settle, the SurfaceView presentation history and process CPU tick counters were unchanged over 12 seconds. This is on-demand rendering on a fixed-refresh display.
