# Controls, Maintenance & Accessories

## Idle Admission, Homing & Manual XYZ Motion

- **Idle gate (`IDLE_MAINTENANCE`):** `01:A0` `IDLE` + `motionQueued == 0` alone does not prove safety (ignores busy motion workers, pending home, heaters). `MaintenanceSession` owns exclusive `ControllerLease`, forces `01:31` G53 (`0`) when needed, requires fresh `01:A0 IDLE` + `motionQueued == 0`, and requires exact `AC:07 == [208]` (no pending native recovery) before control actions.
- Leaving idle FDM Control via Back, the dryer handoff or simulator Close sets each installed nozzle and both online bed zones to zero, then verifies target readback before releasing the lease. Navigation is immediate. The next workflow waits for background cooldown and lease release, even if cooldown fails. Non-idle or queued motion skips cooldown. Generic teardown and emergency handoff issue no heater commands.
- **Homing (`01:35` → `01:36`):** supports `0=all, 1=X, 2=Y, 3=Z` (`4=B` rejected; immediate `12` ban / `6` invalid / `17` worker busy; `01:36` `0=ok, 1=fail, 2=unset`). Native `G28` (`G28.cpp:220–227`) can return silently under bans while preserving pre-existing flags; `01:30` homed byte is **inverted** (`0` = all homed). No idle home-cancel command exists.
- **Manual jog (`01:34` → `01:33`):** steps `0.1/1/10/100 mm` (default `1`) at `1800 mm/min`; **Park Toolhead & Bed** homes if needed and moves to `(200, 400, 250)` @ `1800 mm/min`. Work vs Machine display subtracts `position_shift` (`S30JogControlViewModel`); FDM stays in controller G53.
  - Native soft limits (`Configuration.h:1420–1436`, `motion.cpp`) combine `407×407×420 mm` maxima, dual-FDM home offsets `(-31.601, -2.594, 0)`, tool/live-Z offsets, and `position_shift`; `01:22` truncates float `home_offset` into `homeOffsetWords`, so the app relies on controller clamping and verifies `01:33` + `01:30` agreement (`current_position`, not encoder proof, and clamping may adjust unrequested axes).

## Idle & Paused Filament Workflows

- **Idle (`IdleFilamentControls`):** default `200°C` (`160–300°C` dual / `160–275°C` single, `5°C` steps), readiness `target ±3°C` AND `≥ 170°C` cold-extrusion floor (sensor presence NOT required). Load: `90 mm @ 240 mm/min`; Unload: `10 mm @ 300` then retract `100 mm @ 300`.
- **Paused refill (`PrintA400Fragment`):** prepares targets (setting `0 → 210°C` on both nozzles), waits for active nozzle `≥ target − 5°C` and `≥ 170°C`. **Sensor polarity (`runout.h`, `toolhead_fdm.cpp`):** **`1/true` = absent (runout), `0/false` = present**. Transition: wait absent (`1`) → prompt insert → wait present (`0`) → single auto `100 mm @ 240 mm/min` load (no replay; Resume stays manual; fixes stock dead `setIsFailureState` & active-nozzle mismatch).
- **Nozzle switch (`10:05` → `10:0B`):** dual head only, requires homed axes even for same nozzle (`toolhead_fdm.cpp:1820`), ignores CAN return (`:1859,1912`). Native bounds bug (`>` vs `>=` index 2) is guarded by API (`LEFT=0`, `RIGHT=1`).

## Heated Bed (`14:*`)

- `14:02` sets center `0`, outer `1`, or both `>=2`; `14:03` sets mode (`0` Inner clears outer, `1` Whole copies center to outer) and **clamps targets** (`110°C` single-zone max; `80°C` cap whenever both zones are positive, e.g. `(110,0) → Whole(80,80) → Inner(80,0)`). `14:04` `0xFF` keeps active mode (used in print & idle Stop). Prestart Whole/Inner default applies on Continue (fixing stock mismatch-override skip). Idle draft starts `60°C`, `5°C` steps.

## Enclosure (`15:*`) & Air Purifier (`17:*`)

- **Accessory work-type indices:** **FDM = `0`, LASER = `1`, CNC = `2`** (differs from job ordering!).
- **Enclosure:** default door-check mask `0x02` (Laser-only). Stock forces LASER switch on & non-clickable. Door open rejects start/resume `227` and pauses running work with issue `16` (closing never auto-resumes). Module offline for `>5000 ms` raises pause regardless of mask (except upgrade). Setters call async `M500`.
- **Purifier (`purifier.cpp`):** defaults auto-start Laser-only, stop delays `0/300/0 s`. Lifecycle hooks `STARTED`/`RESUME` → fan on, `PAUSED`/`STOPPED` → stop (`2 × 500 ms` ticks/s; opening fan cancels countdown; `65535` = disabled sentinel, does not cancel active countdown). Fixes stock `480 s` ("8 min") mislabeled "10 min" and `0`/unknown displayed as "3 min". `17:02/03` manual blower/gear queue async CAN work and await matching readback.

## Filament Dryer (`18:*`, Device `17`)

- **Presets:** `25/50/75°C`, `0.5–24 h` (`1800–86400 s` floored to half-hour steps). Heated preheat fixed `80°C`. Available under any head; cover `0` = open, power `0` = unavailable.
- **Native defects (`drybox.cpp`, `drybox.h`):** (1) `18:02` temperature setter ORs low/high bytes without shifting high byte (`safe <256°C` only); (2) RAM updates before CAN send; (3) `drybox_fault_state` macros are non-assigning (mask always `0`); (4) `28`-byte keyed `18:01` query vs **keyless 26-byte concatenated `18:A0`** reports (owner pins one unique dryer and refreshes via `18:01` on report); (5) `5 s` temp/humidity timeout sets offline `5` + fault `(17, 3)`; (6) broken FAULT exception trigger (`prev==0`) and constructor defaults (`heating=1` while `IDLE`). Our UI avoids stock's feedback-driven writes and target/accumulated-time confusion.

## Hotend Replacement (`01:22`, `01:3D`, `01:03/04`)

- **Sequence:** checks `AC:07 == [208]`, queries `01:22`, homes if needed, moves XY to half-size `(203.5, 203.5)` @ `6000` then Z `210` @ `2400` (with native clamping/readback check), heats `160–300°C` (default `200°C`, `target−5°C` readiness; assisted unload `50 mm @ 200` + retract `100 mm @ 150` strictly gated `≥170°C`), turns off targets and enables both module fans until both nozzles `≤45°C`, sends `01:3D [keepEnclosure]`, and performs once-only `01:03` restart + `reconnectAndVerify()`.
- **Power-down (`01:3D`) & deinit:** enters state `13`, sets FDM `OFFLINE(5)` (retaining cached temps/IDs), clears bed targets, powers off purifier, and keeps/cuts 4P enclosure per `keepEnclosure`. Never retry uncertain power-down/restart.
- **CAN hotend ID → `(model, diameter)` (`toolhead_fdm.cpp:1334`):** `0 → (2, 0.4)`, `1 → (1, 0.6)`, `2 → (1, 0.8)`, `3 → (1, 0.4)`, `4 → (1, 0.2)`, other → `(255, 0)`. The unloading and replacement drawings animate while the activity is resumed.

## CNC, Laser, Rotary & Camera (`LASER`, `MACHINING`)

- Local preparation supports guarded jog, setting work zero, moving to focus and tracing a computed XY or BY outline with the tool off. The operator checks clearance for the entire path. Header bounds cannot prove every move is safe. Missing head or rotation metadata requires manual review. Flat work with an installed rotary needs XYZ bounds and a separate clearance check. Flat files containing B moves are rejected.
- Machining recovery uses the Reloaded controller's extended `AC:07` checkpoint and binds `AC:08` to that checkpoint. The operator must verify tooling, stock and safe travel for homing. The controller checks the persisted G54 origin before homing and the active origin afterward. Rotary, 1.6 W and unverifiable checkpoints remain ineligible.
- **CNC (`11:*`, `A4:*`):** head-specific spindle targets (`50 W` % vs `200 W` RPM), contact guides, tool change, monitored start/stop, rotary B-axis jog & unwrapped origin review (no separate B homing command).
- **Laser (`12:*`, `A8`, `A9`):**
  - `12:01` reports `0` actual power when PWM is `0` and retains cached focal length on CAN fail; `12:06` reports unsolicited BT MAC on `1.6/10 W` camera heads; `12:0B/10` require `12:0C/11` readbacks; `12:13` weak power min `0.5%` (`1.6/10 W`) / `0.2%` (`20/40 W`); `20/40 W` fire sensitivity read-only; the last four product serial characters unlock the software lock. Weak aiming has a ten-second touchscreen and controller timeout. On stock firmware use manual focus. Timed aiming and the 1.6 W test burn require the additional controller safeguards. The 1.6 W head uses output and lock readback with enclosure and fault checks because it lacks the safety subscription. Its flat calibration engraves 21 lines using A8:04 and saves the selected focus after completion. Head `23` (2 W) excluded from Control menu per stock.
  - Platform height = `Z - shiftZ - 10 mm` (`10 W` also sets `10 mm` focus); rotary center = `machineZ - diameter/2` (`1–300 mm`); job work-Z adds material thickness / radius (`10 W` also adds focal length).
- **Camera (`1.6/10 W` flat):** Bluetooth SSTP capture (`CameraSstp`), trapezoid corner detection & homography correction (`CameraPerspective`), per-camera calibration from an engraved 100 mm target, and 10 W spot measurement at calibrated heights. Validate the first measurement against known stock before using it for focus.
