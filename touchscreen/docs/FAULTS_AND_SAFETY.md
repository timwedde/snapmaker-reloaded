# Faults, Native Guards & Emergency Stop Safety

## Fault Reporting & Native Defects (`04:00` / `04:01` / `04:02`)

- **Wire format (`service/system.cpp:14–18`, `sacp.h:132–137`):** Each packed fault is `[level:u8, owner:u16 LE, code:u8]`; `get_bans()` emits **bit indices** (`u8`), not bitmasks.
  - `04:00` (Controller → App): 1 fault + counted `bans: array<u8>`.
  - `04:01` (Controller → App): counted `faults` + counted `bans: array<u8>`.
  - `04:02` (App → Controller) identifies the inventory format when each A400 connection opens. Stock `ErrorController.queryException()` sends an empty request for a result byte, counted faults and counted bans. Reloaded sends `F1` and expects `00 F1` followed by those same two arrays. The corrected handler scans both banks including holes and reserves the ban count byte. Empty requests still receive the standard layout.
  - Stock ignores the selector and can return at most 128 faults, so its count cannot be mistaken for `F1`. Unmarked, rejected or malformed replies leave live observations intact. The reader merges untouched (owner, code) pairs before processing later frames. Live raises and clears take precedence over the snapshot and supply the latest ban list. An inventory fault for owner 517 records an emergency without inferring the GPIO position.
  - The connection pins the reply format until disconnect. A malformed or rejected startup response leaves the format unknown. For a stock layout, preflight sends the original empty request and requires exactly `00 00 00`. Any reported fault, restriction, live emergency or unexpected reply blocks this check. Stock can skip occupied slots after a hole, so its empty reply alone cannot prove safety. The touchscreen keeps live event, telemetry, lock, output and enclosure checks. After a flame restart the stock UI result confirms reconnection only.
  - `FaultReceiver` ACKs with `[0]` (preserving incoming sequence) **before** publishing state; ACK never clears a fault or resets bans. No set-04 fault-reset command exists (`01:03` restart and `01:13` factory reset are separate).
- **Native source defects:**
  1. **`clear_exception_by_owner` truncation (`system.cpp:478–482`):** passes `4 * count + 1 + banCount` instead of `4 * count + 2 + banCount`, producing a 1-byte truncated packet (single-fault clear at `:396–405` uses `6 + banCount`). Strict decoder rejects truncated payloads rather than guessing.
  2. **Silent merging & suppression (`system.cpp:125–156, 295–297`):** new bans can merge into an existing `(owner, code)` fault without emitting `04:00`, and fault raises are suppressed during replacement/emergency states. A null/empty observation never proves a fault-free machine.
  3. **Broken `04:02` get-all handler (`hmi_cb_get_exceptions`, `system.cpp:552–603`):** **binary-confirmed in shipped 2.8.0 controller firmware** — its unmarked reply is never trusted as an initial inventory:
     - **Reference files (not distributed):** `Artisan_V2.8.0_20260210.bin` (`144,855,144` B, SHA-256 `1d7125cbae1392dcfc0787a06f3365c6ad2aaa6e91922aea03124c46dfefcdcb`); `Artisan_V2.8.0_20260210_controller_raw.bin` (`401,204` B, offset `0x15c8a`, load addr `0x08010000`, SHA-256 `1465e7774550da4239e4646017f72569cd0d868ed837645bab7b13302fd378d7`).
     - **Defect (`0x08035fd4` `get_bans`, `0x08036000` `hmi_cb_get_exceptions`):**
       ```text
       080360f6  bl    08035fd4       ; get_bans(data + 4*count + 2, ...) writes bans starting at [data+r9]
       080360fc  mov   r4, r0         ; ban count
       08036108  ldr   r3, [r5, #24]
       0803610c  strb.w r4, [r3, r9]  ; overwrites the FIRST ban index with ban count!
       08036110  adds  r3, r6, #3
       08036112  add   r3, r4
       08036116  strh  r3, [r5, #20]  ; advertises 1 unwritten tail byte
       ```
       And when 0 bans are present, `r4` retains the stale loop index (`64` when dynamic nodes exist), writing bogus trailing bytes.
     - **Repro:** `arm-none-eabi-objdump -D -b binary -m arm -M force-thumb --adjust-vma=0x08010000 --start-address=0x08035fd4 --stop-address=0x0803615c Artisan_V2.8.0_20260210_controller_raw.bin`

## Native Ban Indices & Per-Command Permission Predicates

| Ban Index | Meaning (`snapmaker.h:25–30`, `system.cpp:645–720`) |
|---|---|
| `0..5` | Power-domain disable bans: `0` motive, `1` toolhead 8P, `2` motor 8P, `3` addon 4P, `4` bed, `5` HMI |
| `6, 7` | Reserved power-domain bits |
| `8, 9` | `8` moving, `9` working |
| `10, 11` | `10` hotend heating, `11` bed heating |
| `12, 13, 14` | `12` laser on, `13` CNC on, `14` homing |

### Native Per-Command Guards (`FDM_NATIVE_GUARDS`)

- **Positive hotend target (`10:02`):** guards `{0, 1, 10}`; `0°C` cooldown skips heating guard.
- **Positive bed target (`14:02/04`):** guards `{0, 4, 11}` + bed inserted; `0°C` skips guard (`14:03` mode change has no heating guard yet can raise targets).
- **Home (`01:35`):** guards `{0, 2, 8, 14}`.
- **Jog (`01:34`):** guards `{0, 2, 8}` + Z-drop restriction (`200`), then separate `01:33` coords (`current_position`, not encoder proof).
- **Leveling (`A0:*`):** entry, start, and save check `{0, 1, 2, 5, 8}` (`bed_level.cpp:66,169,312`); individual points don't recheck.
- **Work admission (`AC:03`):** checks `{0..5, 8, 9}` (and `{10, 11}` for FDM), system state, toolhead `prepare_start()`, and enclosure. `BLOCKED_WITH_MOTION (17)` rejects an occupied callback worker (`sacp_hmi.cpp:951–971`).
- **Extrusion (`10:09`):** **NO callback-level ban, temperature, homing, or job-state guard** (`toolhead_fdm.cpp:859–913`); always emits `10:0C` success `0`, while Marlin's 170°C cold-extrusion check (`Marlin/Configuration.h:724–725`, `planner.cpp:2110–2117`) can silently discard E steps while advancing logical E.
- **Separate namespaces:** Job issue codes (`client_node.h`, e.g. `16` = door open) are distinct from action error codes (`common/error.h`, e.g. `16` = unhomed). Laser faults: `3` = tilt, `10` = board temp, `2/20/40 W` flame keeps the alarm active while minimized. The operator must confirm the hazard is resolved before an idle, unclaimed machine can restart. A fresh connection must confirm the same product, safe output and an empty verified inventory. Stock replies cannot verify recovery.

## Emergency Stop Recovery (`517`, `01:3B`, `01:03`/`01:04`)

- **Hardware & native behavior (`module/emergency_stop_virt.cpp`, `service/emergency_handler.cpp`):**
  - Virtual module `517`; `01:3B` reads `[0, gpio]` (`0` released, `1` pressed). Read-only; never clears faults.
  - `emergency_handler.cpp:348–398,684–705`: cuts power and stops motion immediately, entering controller state `11` only if still pressed once working/stopping settle — **early release can bypass mode `11`**, so restart must NOT require mode `11`. Restart-free recovery is disabled (`:707–729`).
  - Stock `A400EmergencyStopActivity` & JADX-verified live APK `ErrorController` (`fabscreena400-live.apk` SHA-256 `66b0aa27a7b702245379a70c2a1e0bf7966e6600a8522b2fe90c180cd3f65b6b`): `IS_TRIGGERED_ON_POWER_UP` actually selects the *released* view; packaged alarm MP3 SHA-256 `f91cee6ff0e39f8e2aa4f06bebe3a1ba6df05bfa814aa5a9a320e95274345843`.
- **Rebuild behavior (`EmergencyStopSession`, `EmergencyPresentation`):**
  - Synchronous `EmergencyObserver` records validated owner-`517` faults, mode `11`, and job issue `8` before StateFlow conflation/teardown. Overview also polls `01:3B` when model `3` + module `517` are present (catches boot-held stops without relying on unsolicited reports).
  - App-wide alert pauses/takes precedence over Diagnostics and workflows; opening Emergency Recovery joins the prior connection (leaving interrupted print artifacts/journals intact!).
  - Once-only `01:03` restart requires confirmed GPIO release (`0`) and operator confirmation; missing `01:04`/disconnect never replays restart. `reconnectAndVerify()` connects to the same idle controller, confirms released GPIO, and **explicitly restores all online enclosure LEDs to 100%** (matching stock `Enclosure.init()`, which stock gets implicitly by restarting its process — verified in 0.19.1 device retest).
