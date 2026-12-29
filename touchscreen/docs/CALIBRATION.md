# Calibration & Offsets (`A0:*`)

Leading native reference: `controller/snapmaker/src/service/bed_level.cpp` & `module/toolhead_fdm.cpp`.

## Shared `A0:*` Semantics & Side Effects

- **`A0:00 [mode]`** enters: `2` Auto Bed (state 33), `3` Manual Bed (state 34), `52` Auto Z (state 35), `53` Manual Z (state 36), `54` Sensor Z (state 37), `101` XY Calibration (state 31). **Side effect:** runs `M204 S1000` *before* checking IDLE/leveling bans `{0, 1, 2, 5, 8}` (`bed_level.cpp:54–64`).
- **`A0:03 [grid]`** clears both live-Z offsets permanently via `pre_bedlevel_clear_live_z_offset` (`:1561–1575`) and saves settings; Cancel does not restore them.
- **`A0:06 [save]` → `A0:0C`** exits calibration (raising Z `+100` capped `400`, restoring leveling, returning IDLE).
- **`A0:07`** returns **one bare Boolean** (`bedMeshValid` = `leveling_is_valid()`, nonzero grid spacing check) — NOT `leveling_active` or calibration completion proof.
- Controller-state callbacks in all calibration sessions synchronously latch unexpected modes/faults before flow conflation so rapid invalid→valid glitches cannot mask interruptions.

## Bed mesh snapshot (`A0:1A`)

Send one byte, `0` for the valid controller mesh while idle or `1` for the completed automatic grid before Save. Wait for the last point report, then retry a busy response with a fresh sequence. The motion queue serializes reads with probing and exit. A retry must use a fresh sequence because the duplicate cache retains only a result byte.

A successful ACK contains `[0, source, nx, ny]` followed by signed little-endian 32-bit micrometers for origin X, origin Y, spacing X, spacing Y and `nx × ny` raw heights. X changes fastest, starting at the grid origin. Length must equal `20 + 4 × nx × ny` bytes (up to 504). Heights exclude nozzle compensation and live Z. Subtract the center sample for a relative view of an odd grid. The controller does not record acquisition temperature.

Errors contain one result byte. Reject incomplete replies. A missing or invalid mesh never returns synthetic heights.

## Automatic & Manual Bed Calibration

- **Shared `BedCalibrationGrid`:** native `2..11` (stock UI `3, 5, 9`), 1-based row-major IDs visited in **clockwise spiral** (3×3 order: `1, 2, 3, 6, 9, 8, 7, 4, 5`). Dual span: `X 3..372, Y 3..390` (left nozzle reaches X375.399, rear row stops at Y390 for clamp clearance). Marlin extrapolates beyond the probe grid across the 400 × 400 mm bed. Keep print paths clear of clamps. Run leveling and save to replace the previous grid. Single: `X 49.7..349.6, Y 41..342.6` (`RAW_X/Y_POSITION` transforms + probe offsets owned by firmware).
- **Automatic (`AutoBedCalibrationSession`, head `13` only):**
  - Preheat `0–80°C` (default `70°C` Whole + left nozzle `150°C`; `0` skips heating). Per-heater readiness latches on first reach to avoid threshold flicker (fixed 0.18.2).
  - `A0:03 [grid]` emits `A0:A1 [result, row*grid+col+1, 0]` ACK-attribute reports reusing the initiating `A0:03` sequence (never host-ACKed). UI marks completed points and highlights the *next* spiral point.
  - Probe failure (NaN) emits no terminal progress, raises fault `(toolhead, code=13)` with empty bans, and leaves the grid incomplete; session latches failure even with empty bans. Cancel sends `A0:09` → `A0:0E` abort, then `A0:06 [0]` → `A0:0C`. Save/Cancel cool **bed only** (retaining nozzle targets per stock).
- **Manual (`ManualBedCalibrationSession`):**
  - Z steps `0.02, 0.1, 1, 5 mm` @ `1800 mm/min`. `A0:04 [point]` → `A0:0B` captures previous Z (+3 mm lift capped 20 mm; point 1 resets left tool / Z 20 mm). Invalid point returns success no-op; duplicate calls increment native visit counter; `A0:06 [1]` captures final point before checking `count == grid²` and exits even on failed save. Native `20 mm` sample array persists across runs. Immediate `17` vs execution `17` remain distinct.

## Dual-Nozzle Z Calibration (`ZCalibrationSession`, Head `13`)

| Mode (`A0:00`) | Steps (`A0:12` → `17` / `A0:13` → `18`) | Nozzle Z Offset Formula | Mesh Adjustment |
|---|---|---|---|
| **Auto (`52`)** | `A0:12 [0]` left, `A0:12 [1]` right, `A0:06 [1]` | `(detL + compL) − (detR + compR)` | `detL + compL − M` |
| **Manual (`53`)** | `A0:12 [0]`, Z jog L, `A0:12 [1]`, Z jog R, `A0:06 [1]` | `touchL − touchR` | `touchL − M` |
| **Sensor (`54`)** | `A0:13 [0]` L trig, `[1]` R trig, `[2]` enable R jog, `[3]` cap R, `A0:06 [1]` | `touchL − touchR` (`comp = touch − 0.1 − trig`) | `touchL − 0.1 − M` |

- Auto mode probes each nozzle independently against the bed. Entering mode 52 or remeasuring left invalidates both prior readings. Right requires a finite left measurement. An unsuccessful tool change or non-finite contact fails the step. Save rejects incomplete pairs and skips mesh adjustment if the offset cannot be sent to the toolhead. A successful send does not verify flash persistence.
- Z calibration uses the active mesh’s center sample (nominally `187.5 / 196.5` for new odd grids); manual steps `0.02/0.1/1/5 mm` (default `0.1`), downward block `200`. Sensor save checks nominal `[-2.7, -0.3]` (float vs double literals; NaN bypasses native comparison; `detected` array uninitialized; CAN save failures ignored; `A0:13` installs 3×3 mesh before checking mode). Session checks `10:08` RAM readback (`ACCEPTED` = ACK + finite readback, not physical accuracy/flash durability). Cancel exits + cools bed only; Save keeps heaters as-is.

## XY Calibration (`XyCalibrationSession`, Mode `101`)

- **Targets & readiness:** PLA `210/210/60`, PETG `230/230/80`, ABS `235/235/80`, or custom; ready at `≥ target − 3°C`.
- **Native lifecycle:** `A0:00 [101]` → state `31` → start enters `32` directly → pause `3/4` → finish/stop returns `31` (does NOT enter `STOPPING 5`). **Paused-exit trap:** exiting while paused resets IDLE without finishing the job; Stop and confirm before `A0:06`. Power-loss backup excludes the calibration print (`status_before_start = 31`) while including the optional `0.4/0.4` verification frames (controller name `calibrationXY.gcode`).
- **Offsets (`10:07` / `10:08`):** ruler `−10..10 × 0.08 mm = ±0.8 mm`. `10:07` (head 13 only, ignores key/extruder) writes X `24.2–27.8`, Y `−1.8..1.8`, Z `−2.7..−0.3` sequentially without atomic rollback (`XyOffsetAdjustment` skips untouched Z and checks `10:08` truncated readback).

### Generated calibration jobs

**Experimental.** Generator and simulator checks do not establish physical clearance, extrusion quality or measured alignment. Start hardware validation with a supervised 0.4/0.4 run. Check adhesion, tool changes, prime strips and the direction of each correction before saving offsets. Verify independently before testing mixed diameters.

- `:jobs` builds Center stripe rulers for the 16 ordered combinations of 0.2, 0.4, 0.6 and 0.8 mm. XY calibration generates the rulers once before starting. The job journal retains the exact indexed artifact for recovery. No stock jobs or embedded thumbnails are needed. Compose draws the same model paths.
- T0 prints the base at 5 mm pitch. T1 prints the upper stripe at 4.92 mm pitch. The nominal centers coincide at zero. At index i the designed shift is −0.08 × i mm, cancelling a placement error of +0.08 × i mm. Hold the tabs down and the stripes facing you. One tab identifies X and two identify Y. Count from the tallest tooth toward the right for positive values. Compare the exposed margins on each side.
- The session checks machine coordinates, homing and selected heat before the first job. Initial nozzle targets are 170–300°C and the bed target is 0–80°C. Each tool deposits a layer of min(0.20 mm, 60% of nozzle diameter). The writer assumes 1.75 mm filament and rectangular bead area. It uses absolute XYZ, relative E, 20 mm/s deposition, a 1 mm travel lift above the model layer and fresh two-pass prime strips on the bed. The workflow files depend on the session's preconditions and are unsuitable for standalone printing.
- Clear both rulers and all strips before confirming the optional Nested frames print. Verification starts after leaving calibration mode and uses the original material targets. Five alternating frames use three perimeters each and six 0.2 mm layers. Inspect opposing gaps on the bed before lifting the separate frames. Both jobs request cooldown at the end.
- Test geometry with `./gradlew :jobs:test --tests '*XyCalibrationFilesTest'`. App integration tests cover the correction workflow, cancellation and retention of verification artifacts for recovery.

## Numeric Offsets

- **Numeric offsets (`MaintainConfigParamsFragment`):** `A0:16` / `A0:15` / `A0:19` live Z (±0.5 mm; active nozzle moves Z at 5 mm/s idle/paused vs babystepping printing; inactive stores without moving; async `M500`) and `10:08` / `10:07` right-nozzle X/Y. Float-divide / float×1000-truncate quantization means `0.251 → 0.250`. Active-Z requires homing + motion guards; inactive-Z/XY require idle-only.
