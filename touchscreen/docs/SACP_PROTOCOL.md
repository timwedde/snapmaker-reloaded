# SACP Protocol, Sessions & Firmware Bundle Format

Leading controller reference: `controller/snapmaker/src/`.

## SACP v1 Framing & Payload Encoding

- **Frame format (`host/sacp.cpp`, `host/sacp.h`):** 1024-byte UART max frame (`WIRE_MAX_FRAME_SIZE` = 65542 on Luban TCP). Header sequence and length are little-endian despite `_H`/`_L` constant names.
  - **Header CRC8:** poly `0x07`, init `0x00`.
  - **Payload checksum:** sum big-endian uint16 pairs + unshifted odd byte, fold carry, bitwise complement, stored **little-endian**.
- **`SacpStreamDecoder`:** fixed 1024-byte UART buffer (configurable max for TCP), validates candidate header once, verifies checksum in-buffer, recovers from noise/bad CRCs one byte at a time, preserves incomplete valid headers until body completes or `reset()` is called.
- **Packed scalars:** signed int32 little-endian **thousandths** (`FixedPoint`, rounding ties toward `+∞`, matching `FloatProp.java`); temperatures signed int16 °C (hotend/bed); strict boolean bytes (`0`/`1` only); UTF-8 `StringProp` (`uint16` byte length + UTF-8 bytes, never char counts).
- **Module IDs (`module/base.h`):** FDM `0` (single) / `13` (dual), Artisan bed `515`, CNC `1` / `15`, Lasers `2` / `14` / `19` / `20` / `23`, Enclosure `5` / `16`, Purifier `7`, Dryer `17`, Emergency Stop `517`. Unknown IDs stay numeric.

## Audited Command & Subscription Catalog

### Read-Only Queries (`protocol/ReadOnlyCommands.kt`)

| Set:ID | Query | Request / Response Notes & Controller Anchor |
|---|---|---|
| `01:20` | Modules | `module.cpp:report_module_info`. All modules including offline/unknown. |
| `01:21` | Product / firmware | `snapmaker.cpp:hmi_cb_get_machine_info`. Machine model, serial, version. |
| `01:22` | Axis dimensions | `snapmaker.cpp:261–283`. **Quirk:** assigns float `home_offset` directly to int32 words without ×1000 scaling (`homeOffsetWords`). |
| `01:30` | Coordinates | `00` logical. `motion_platform.cpp`. Inverted all-homed flag (`0` = all homed), system `id+1`, origin offsets (`position_shift` only). |
| `01:3B` | E-Stop GPIO | `emergency_stop_virt.cpp`. `0` released, `1` pressed (read-only). |
| `10:01` | FDM extruders/fans | `toolhead_fdm.cpp`. **Stale mask bug:** `filament_detect_mask` is unassigned in source; use `10:A0` for live sensor enablement. |
| `10:08` | Right-nozzle offsets | `toolhead_fdm.cpp:813–857`. Ignores echoed module key; no key in reply; float×1000 truncated to int32. |
| `11:01` | CNC spindle | `toolhead_cnc.cpp`. Run state (`0` off, `1` on, `2` stopping), mode (`0` power, `1` RPM), `uint8` power, `uint32` RPM; `head_active` always `false`. |
| `12:0A` | Laser safety lock | `toolhead_laser.cpp`. Cached software safety lock only (no echoed key); `12:01` omitted (blocks 500 ms CAN + triggers unsolicited `12:06` BT MAC). |
| `14:01` | Bed zones / mode | `bed_virt.cpp`. Zones `0` center, `1` outer; mode `0` center, `1` whole. |
| `15:01` | Enclosure | `enclosure.cpp`. Light/fan `0..100`, raw door-open flag, `(workType, enabled)` pairs (`0` FDM, `1` Laser, `2` CNC). |
| `17:01` | Air purifier | `purifier.cpp`. External power, fan working, gear `0..3`, filter present, lifetime **level** (`0` low, `1` med, `2` normal, `3` invalid). |
| `18:01` | Filament dryer | `drybox.cpp:279–341`. 28-byte keyed reply (heating, chamber/heater temps, humidity, remaining/target/accumulated s, cover, power). |

### Effectful Commands (`controller-api`) & Accessory/Calibration Families

| Set:ID | Command | Payload / Completion & Semantics |
|---|---|---|
| `01:00` / `01:01` | Subscribe / Unsubscribe | Register/remove `[set, id, periodMs:u16]`. Minimum period 500 ms. See `01:07` bug below. |
| `01:03` / `01:04` | Restart / Announcement | `01:03` ACKs then emits empty `01:04` request before rebooting (`snapmaker.cpp:191–210`). |
| `01:07` | Bulk unsubscribe peer | `[peer:u8]`. Screen uses `[2]` at open/close; Luban bridge uses `[0]`. |
| `01:13` | FDM factory reset | Disruptive controller reset; not an ordinary fault clear. |
| `01:31` / `01:32` | Coord system / Origin | `01:31`: `0` G53, `1` G54. `01:32`: count + `(axis, thousandths)`, persists settings. |
| `01:34` → `01:33` | Absolute move → Coords | 1–5 axes (`C` rejected), speed `0` keeps current; `speed/60` uint16 truncation; `01:33` returns coordinates. |
| `01:35` → `01:36` | Home → Result | Axis `0..3` (`all/X/Y/Z`; `4=B` rejected). `01:36`: `0` ok, `1` wrapper failure, `2` homed flags unset. |
| `01:3D` | Replacement power | `[keepEnclosure:bool]`. **Not a toggle:** enters state 13, cuts motive/toolhead/bed power (`false` also cuts 4P/enclosure). |
| `10:02/04/06` | Nozzle temp / sensor / fan | Signed `i16` temp; `10:04` polarity **0 = enabled, 1 = disabled**; fan `0/1` linked, `2` automatic nozzle fan. |
| `10:05` → `10:0B` | Select extruder → Result | Dual head `0/1` (`>` bounds bug in native allows `2`; blocked by API). Ignores CAN return. Requires homed axes. |
| `10:07` | Set right-nozzle offset | Keyed `(extruder, axis, thousandths)`; ignores key/extruder; sequential non-atomic; float vs double endpoint quirks. |
| `10:09` → `10:0C` | Extrude → Result | 4 thousandths values (`len1, spd1, len2, spd2`); native `÷1000` truncates to whole mm & mm/min (`10:0A` is change-nozzle!). |
| `14:02/03/04` | Bed temp / mode | `14:03` mode (`0` Center clears outer, `1` Whole copies center & caps `(80,80)`). `14:04` `0xFF` keeps mode. |
| `15:02/03/04` | Enclosure fan/door/light | Accessory work types **FDM=0, LASER=1, CNC=2** (differs from job ordering!). `15:03` triggers async `M500`. |
| `17:02–07` | Purifier fan/gear/auto | Getters `17:05/07` omit key & workType; `65535` stop delay = disabled sentinel; async `M500`. |
| `18:02/03/04` | Dryer temp / time / heat | Native `18:02` ORs temperature bytes without shifting high byte (safe `<256°C`); preheat fixed 80°C. |
| `11:*` / `A4:*` | CNC spindle & setup | `uint32` wire RPM clamped `uint16` internally; `A4:00/01` calibration modes. |
| `12:*` / `A8` / `A9` | Laser & camera | `12:0B/10` ACK even on CAN failure (`12:0C/11` readback required); `12:13` weak power; `12:06` unsolicited BT MAC. |
| `A0:*` | Calibration & Live Z | Modes `2/3/52/53/54/101`; progress `A0:A1`; completions `A0:0B/0C/0E/17/18/19`. See [CALIBRATION.md](CALIBRATION.md). |

*Deliberately excluded:* `01:37/38` raw motor switch controls (absent from supplied A400 `sacp.h` / motion handlers) and passive `12:01` laser info (triggers CAN + `12:06`).

## Subscriptions, Controller State (`01:A0`) & `01:07` Cleanup

- **Report streams (ACK attribute `1`, never host-ACKed, independently sequenced):** `01:A0` (controller state, 500 ms), `AC:A0` (job consumed lines, 2000 ms), `10:A0` (FDM, 500 ms), `10:A3` (fans, 1000 ms), `14:A0` (bed, 500 ms), `15:A0` (enclosure, 1000 ms), `12:A0` (laser safety), `18:A0` (dryer, 1500 ms, keyless 26-byte concatenated records).
- **`01:A0` layout (`snapmaker.cpp:181,471`):** `[result:u8, systemState:u8, motionQueued:u8]` where `motionQueued = planner.has_blocks_queued()`. Unregistered `sys_hardtick_sub_cb` is unusable.
  - **`snapmaker.h:95` state enum:** `0` IDLE, `1–13` job/pause/stop/error/E-stop(11)/power-loss/replace(13), `31–37` FDM XY/auto-bed/manual-bed/auto-Z/manual-Z/sensor-Z calibration, `63–68` laser, `95` CNC calibration, `127` app upgrade, `128` generic upgrade. Note: native print finish/stop transitions (`STOPPED=6`, `COMPLETED=8`) settle back to `IDLE (0)`.
- **Native unsubscribe bug (`host/sacp_hmi.cpp:1685–1722`):** `01:01` individual removal fails to advance its linked-list pointer when an earlier client shares peer/channel with a different node, returning error `6` (`parameter error`). `ControllerSession` works around this by sending peer-wide `01:07 [2]` on screen connect and clean disconnect.

## `ControllerSession` Concurrency Contract (`controller-runtime`)

1. Register completion routes **before** connecting; registrations persist for the session lifetime.
2. Reserve pending operations under the session monitor before preflight, marking sent at UART dispatch. Immediate `ACK != 0` always fails even if an early completion packet arrived before the ACK.
3. Incoming completion/fault requests are ACKed (with incoming sequence, attribute `1`) **before** delivering state updates; callbacks (`onControllerState`, `onFaults`, `onFrame` for repeated-sequence `A0:A1`) run synchronously under the monitor and must never await a request on the same reader thread.
4. Forward-only modular uint16 sequence retirement (`ControllerSession` + `JobSession` notification cache) preserves duplicate-retry protection safely across `65535 → 0` wrap.
5. Cancellation after transmission aborts and closes the transport without retrying.

## Firmware Bundle & `0xAD` Spec (`:firmware`)

- **Bundle format (`boot.h`, `utility.cpp`):** Outer table lists entries `(type:u8, offset:u32, size:u32)` — 2.8.0 reference (`144,855,144` bytes): type `1` modules @ `66`, type `0` controller @ `88970` (internal `V2.3.3`), type `3` APK @ `490430`.
- **Inner controller header (256 bytes):** protocol `1`, A400 package type `2`, run address `0x08010000`, body length, and `uint32` complement of summed BE `uint16` words (with unshifted odd byte) — **not a cryptographic signature**. Touchscreen APK entries check only the leading ZIP magic.
- **`0xAD` bootloader descriptors (`UpdateController.java`, `boot_upgrade.cpp`, `upgrade_controller.cpp`):**
  - `01` start (attr `0`): `uint16(256)` + 256-byte controller header.
  - `02` chunk req (attr `0`) / reply (attr `1`): request `[byteOffset:u32, maxSpace:u16]`; reply `[0, byteOffset:u32, actualLen:u16, bytes]` or `[1]` at/beyond EOF. Note: bootloader requests **2000-byte** chunks, exceeding the 1024-byte application SACP codec limit. Descriptors preserve `uint32` offsets (fixing stock signed Java cast).
  - `03` finish (attr `0`/`1`): `[result:u8]` → `[0]`.
- Opening a standalone bundle only inspects it. The [updater](../../BUILDING.md#testing-the-updater) accepts a signed controller-only SM3 bundle with one A400 application at offset 48. It verifies both the bundle and the inner image, then serves the body from memory. Only the dedicated update writer uses a 2048-byte frame limit.
- Reloaded records the controller serial, target version and bundle digest before sending start. The bootloader can erase the application before requesting data. A lost session requires checking identity and mode before a user can restart the transfer. Never send start automatically. Allow the bootloader time to jump before probing with `01:21`, since an early query can keep it in update mode.
