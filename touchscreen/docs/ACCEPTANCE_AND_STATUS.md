# Feature Status, Stock Reachability & Device Acceptance

## v1.0.0 (62) Capability Matrix

| Area | Implemented Behavior | Hardware Acceptance / Known Boundaries |
|---|---|---|
| **Startup & Home** | `MAIN/HOME/DEFAULT` manifest, automatic foreground `FORCE_STOP_PACKAGES` handover, welcome flow (greeting/name/Wi-Fi/dual-FDM setup offer), Home tiles, thumbnail, progress ring, ETA, pause/resume/stop. | Verified handover, launcher non-mutation, V3.2.0 connection. Default launcher selection & live remote/recovery home transitions need live check. |
| **Files & Transfer** | Local & FAT32 USB tree navigation, recursive work-type copy (empty folders preserved), SHA-256 USB export, collision overwrite prompt, Local display rename, 300 MiB reserve check, mutation mutex, USB hotplug. | FAT32 browse/preview/import & open-dialog hotplug accepted (ExFAT `UNMOUNTABLE` in `vold`). USB hot removal during copy & bulk/overwrite need test. |
| **FDM Printing** | Start review (toolhead/diameter/retraction warnings), `Whole`/`Inner` bed select, `AC:02` indexed batching, `AC:A0` executable-command progress + M73/slicer ETA + Preparing/Finishing, adjustments, paused refill, Print Again, `JobRunJournal` + `AC:07–09` recovery. | Supervised 0.29.0/0.29.2 Disc PETG prints completed (0.29.3 offline replay fixed 36% → 97–99% Finishing); 0.29.3 live progress/ETA, runout trip, Print Again & power-loss recovery await retest. |
| **Control & Accessories** | Idle homing/XYZ jogs/Park `(200,400,250)`, G53/G54 display, nozzle switch/heat/load/unload, heated bed modes, enclosure light/fan/door prefs, purifier settings/gear, filament dryer `18:*`. | Homing, jogs, Park, nozzle/bed heat, load/unload & enclosure door-pref verified on V3.2.0. Dryer/purifier absent on test unit; live door/offline trips untested. |
| **Calibration & Setup** | Auto/manual bed calibration (`3/5/9` clockwise spiral), auto/manual/sensor Z, generated XY rulers + verification frames + numeric offsets, 3-milestone dual-FDM setup. | 3×3 auto bed cal + 0.19.0 retest accepted. Manual bed, Z, XY & first-use setup untested on hardware. |
| **Replacement & E-Stop** | Hotend replacement (`01:22/3D/03` + animated guides), CNC/laser module assistant swap, global E-stop alert/alarm + GPIO `01:3B` + single restart + enclosure LED 100% restore. | Idle E-stop + 0.19.1 LED 100% restore accepted. Active-job E-stop & physical hotend/module swaps untested. |
| **Machining & Camera** | CNC (`50/200 W` spindle, origin/tool-change/rotary B), Laser (`1.6/2/10/20/40 W` focus, platform/rotary height, safety lock, lights/weak power), `1.6/10 W` Bluetooth SSTP camera + perspective correction. | Offline/simulator & machine-service UI tests only. Physical spindle, laser output, interlocks, rotary & BT camera untested. |
| **Orca** | OctoPrint version, device page and multipart FDM upload with optional start on TCP 8080. | 0.30.0 verified on the machine via HTTP (version, root, upload-only, receipt toast and Local listing). Simulator covers start, busy refusal and disabled access. Physical print start and Orca desktop UI untested. |
| **Luban & Settings** | UDP 20054 / TCP 8888, approval/trust/Safe Mode, `b0:00–0b/90/91`, `ac:04–06/1a`, peer-0 bridge, Wi-Fi, English UI, Machine Info, signed GitHub and local updates, System Logs USB export, factory reset `01:13`. | Luban auth/upload/print/disconnect/reconnect, Wi-Fi list, name & Machine Info verified. Combined signed USB and GitHub updates verified below. Remote CNC, laser and camera workflows, bootloader recovery, reinstall, rollback, Wi-Fi join, Clear Cache & `01:13` reset untested on machine. |

## Stock A400 Reachability & Source Anchors

- **Authority rules (`A400Application::initBaseServices`):** `A400Router` + `ARouter$$Group$${a400,machine_tools,print,file,settings,add_ons,welcome,guide_a400,remote}` define reachable A400 paths (`ControlContainerViewModel::getLeftSections` & `A400CalibrationFragment::getLeftSections` gate strictly on head ID; e.g. laser head `23` is excluded from Control). **Bundled J1/S20/S30 ARouter entries are NOT proof of Artisan reachability.** `Snapmaker2-Controller`/`Modules` repos are historical lookup only; `Controller2022-Marlin-a400-dev` governs wire/controller behavior.
- **Primary anchor map:** `HomeActivity` (`01:20/21/22/30`); `A400JogControlFragment` (`01:31–36`); `A400FilamentControlFragment` (`10:*`); `A400HeatedBedControlFragment` (`14:*`); `A400CNCControlFragment` (`11:*`, `A4:*`); `A400LaserControlFragment` (`12:*`, `A8`, `A9`); `A400{Enclosure,AirPurifier,DryBox}ControlFragment` (`15/17/18:*`); `leveling{Bed,Z,XY}` (`A0:*`); `BrowseA400Activity`/`NewBrowseFileListFragment`/`BrowseA400FileDetailFragment`; `PrintA400Activity`/`NewPrintController` (`AC:*`); `A400EmergencyStopActivity`/`ErrorController` (`04:*`, `01:3B`); `ReplaceHotendActivity`/`A400ReplaceModuleActivity` (`01:3D`); `UpdateController` (`AD:*`); `S30RemoteService`; `A400SettingsContainerFragment`.

## Combined update on Artisan A400 (2026-12-28)

Local Update accepted the signed USB manifest for a development build. Touchscreen 0.31.3 installed 0.31.4 (60), retained HOME and relaunched with a separate controller confirmation. The installed APK matched the signed SHA-256. The updater verified the controller after restart from V3.2.0 to V3.2.1. All nine modules returned online and reimporting the manifest offered neither component.

## GitHub update on Artisan A400 (2026-12-29)

The touchscreen discovered development build 0.31.5 on GitHub and downloaded both components. The installed 0.31.5 (61) APK matched the signed manifest. Reloaded relaunched as HOME, requested separate confirmation and verified controller V3.2.2 after restart. All nine modules returned online. A second GitHub check offered no further updates. Interrupted transfer recovery and rollback remain untested.

## Verified Hardware Ledger (Controller V3.2.0, Model 3, HW 0)

- **Passed on device:** Platform permissions (`FORCE_STOP_PACKAGES`, `NETWORK_SETTINGS`, `WRITE_MEDIA_STORAGE` GID 1023), auto stock handover, Overview telemetry + 0.19.2 refresh optimization (`100 ms → 67 ms`) + 0.19.6 latency profiling (`15.324 ms` median), peer-wide `01:07 [2]` disconnect/reconnect, homing (`-30.601, 403.406, 405.199`), XYZ jogs, Park `(200, 400, 250)`, nozzle/bed heat + load/unload + switch, enclosure light/fan/door-pref, FAT32 USB listing/preview/import + open-dialog hotplug, supervised Disc prints (pause/resume/stop, adjustments, paused refill, 0.29.0/0.29.2 PETG Disc), Luban discovery/auth/upload/print/disconnect/reconnect, 3×3 auto bed cal + 0.19.0 retest, idle E-stop + 0.19.1 enclosure LED 100% restore, name/Wi-Fi list, live Machine Info.
- **Explicitly untested / absent:** Air purifier & filament dryer (not present), manual bed/Z/XY cal, first-use setup, hotend/module swaps, active-job E-stop, power-loss recovery, CNC/laser/rotary/camera, ExFAT (`vold` unsupported), USB hot-removal mid-transfer, Wi-Fi join, firmware inspection, System Logs export, and an unresolved one-off Overview X/Y text overlap.

## On-Machine Acceptance Checklist (1.0.0)

**Only start when the machine is idle.** Keep stock installed and default launcher unchanged. Use a disposable FAT32 drive with known-good short jobs matching exact head/material/rotary setup.

- **5-minute gate:** (1) Record stock idle readings; install signed build & open once; confirm `1.0.0 (62)`, head, accessories, plausible readings without unexpected motion/heat. (2) Open Start → USB, preview file, copy to Local, re-copy and cancel overwrite; verify one copy + thumbnail/metadata + unrelated types hidden. (3) Check enclosure door image/control, Component versions, Local Update browse (no flash), Back → Home.
- **Idle FDM screen retest:** Check Control coordinate menu/gauges/enclosure/door list; Calibration mode pickers; Local sort/3-dot selection/bed menu (with USB unplugged); Settings Wi-Fi spacing, Modules, Verification checkmark, System Logs, About→More (Overview), Maintenance→More (Setup), Parameters.
- **Active checks (normal supervised jobs only):**
  - *FDM (`disc-petg-right-nozzle`):* verify *Preparing* → whole-minute ETA → Pause (matching Home/%/Paused) → Resume → *Finishing* at park → *Job Finished*.
  - *CNC + rotary:* verify module swap detection, Tool guide, B direction, diameter, origin, limits, live spindle readout & zero after stop.
  - *Flat laser:* verify focus/preview (and camera corners/correction if camera head), Pause requires fresh review before Resume, Repeat → Cancel, zero unintended emission.
