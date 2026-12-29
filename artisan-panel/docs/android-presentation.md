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
