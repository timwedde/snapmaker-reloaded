# Hardware, Android Platform & Performance

## Appliance Environment & Startup Handover

Live read-only inspection of the Artisan A400 touchscreen established:
- **OS / SoC:** Android 10 (API 29), `msm8937_32`, `armeabi-v7a`, `1280×800` landscape @ 160 dpi, ~870 MiB usable RAM, ~1.7 GiB free `/data`.
- **Serial node:** `/dev/ttyMSM2`, mode `0666`, SELinux permissive.
- **Stock Home:** `com.snapmaker.fabscreena400/.module.home.MainActivity` holds the `MAIN/HOME/DEFAULT` role (`always=true`). Only other candidate is `com.android.settings/.FallbackHome`; no device owner/admin or lock-task mode is set. `pm set-home-activity --user 0 <pkg>` switches default Home; no stock autostart command was found in inspected `init*.rc` files.
- **Handover order:** Switching Android launchers does not kill stock's background UART client. Starting with 0.21.0, our Activity calls `FORCE_STOP_PACKAGES` on stock **after** our window reaches foreground (preventing `ActivityManager` from immediately relaunching stock Home), waits for controller handover, and then starts Luban UDP/TCP (avoiding an `EADDRINUSE` bind race with stock's closing sockets). Failed handovers show Retry without replaying commands.

## Shared Connection & Android Service Ownership

`MachinePrintService` (API 29 `connectedDevice` foreground type + partial wake lock without arbitrary timeout) owns `MachineConnection`, process-wide controller admission (`ControllerAccess`), `LubanOwner`, and all workflow owners. Navigation and Activity recreation keep the connection alive; leaving a workflow releases idle/finished sessions automatically, while active workflows retain exclusive `ControllerLease` ownership until completed, cancelled, or closed.

On `RECONNECT_REQUIRED`, emergency/hotend workflows reopen and verify the same controller without replaying the restart command. `01:07 [2]` cleans up screen subscriptions on open and close (see [SACP_PROTOCOL.md](SACP_PROTOCOL.md)).

## Native Serial Driver (`:serial`)

Built via CMake/C++17 as `libartisan_serial.so` (`serial/src/main/cpp/serial_port.cpp`, `serial_jni.cpp`; ProGuard/R8 keeps JNI entry points):
- Opens `/dev/ttyMSM2` raw **115200 baud 8N1**, no flow control, `HUPCL` cleared (no root/chmod).
- Acquires advisory `flock` + Linux `TIOCEXCL` (rejects ordinary competing opens, though `CAP_SYS_ADMIN` bypasses it and existing FDs are not evicted; close clears `TIOCNXCL`).
- Supports cancellable reads/writes (`close()` wakes blocked I/O and joins before closing FD). Failed/partial writes throw `IOException` and force connection teardown instead of blind retries.
- **Host PTY test:** `./gradlew :serialHostTest` (or `c++ -std=c++17 -Wall -Wextra -Werror -pthread -I serial/src/main/cpp ...`) tests binary I/O, cancellation, and reopen against a PTY. Note: macOS XNU `ptsopen` does not enforce `TIOCEXCL` `EBUSY` on subsequent opens the way Linux does.

## USB Storage, File Browser & Local Library

- **API 29 / OEM constraints:** The appliance lacks SAF (`OPEN_DOCUMENT`/`CREATE_DOCUMENT`) activities. Stock uses `android.uid.system` + hidden `StorageManager.getVolumes()`. Android mounts USB drives with `mountFlags=0` solely at `/mnt/media_rw/<uuid>` (no `/storage/<uuid>`). Our platform-signed APK requests `WRITE_MEDIA_STORAGE` (mapped to GID 1023 `media_rw`) and `requestLegacyExternalStorage`, uses `StorageVolume.getPathFile()` (`greylist`; `getInternalPath()` is `greylist-max-o` and avoided), and reads partitions directly.
- **Filesystem support:** `vold` rejects **ExFAT** (`UNMOUNTABLE: unsupported filesystem exfat`). Use **FAT32** (`vfat`) media.
- **Hotplug:** Device broadcasts **data-less** `android.os.storage.action.VOLUME_STATE_CHANGED` (states `0` unmounted, `2` mounted, `5` ejecting, `8` bad-removal) gated by `WRITE_MEDIA_STORAGE`; `MEDIA_*` / `file:` receivers do not fire.
- **Safety & sorting:** Excludes symlinks, dot-entries, and `System Volume Information`; checks canonical path containment and source `(size, mtime, fileKey)` at close; checks `300 MiB` local reserve; supports recursive work-type copy (preserving empty folders), SHA-256 verified USB export with overwrite confirmation, Local display-only rename (preserving immutable controller filename/MD5/index), and a process-wide `artifactMutation` mutex guarding preparation through READY journal publication against delete/rename.
- **Stock browser anchors:** `BrowseA400Activity` → `testPlatform/NewBrowseFileListFragment` (`:723–876`) / `NewBrowseViewModel` (`:509–636`), `FileManagerService.java:142–160`, `BrowseA400FileDetailFragment` (1184×640 dp detail dialog, 454 dp image column, 258 dp thumbnail, 2-col metadata; Orca per-nozzle length/weight summing), `BrowseFileDetailViewModel.getShowData`.

## Settings, Wi-Fi & Stock UI Alignment

- **Target SDK / Signing:** `compileSdk 37.2` / `targetSdk 37` / `minSdk 29`; platform-signed for `NETWORK_SETTINGS` + `WRITE_MEDIA_STORAGE` + `FORCE_STOP_PACKAGES` without `android.uid.system`.
- **Settings map (`A400SettingsContainerFragment:64–71`):**
  - *Wi-Fi (`WifiSettingsOwner`)*: requests `ACCESS_FINE_LOCATION` only when `NETWORK_SETTINGS` isn't held; trims/dedups SSIDs preserving scan order with active/connecting APs sorted first (no RSSI sort); −75/−85 dBm signal bands; 8–63 UTF-16 passwords with prefill; in-app `CustomKeyboardUtil` (107×80 dp stagger keys; callback fires on Done); 20s connect timeout; 5s status poll; wrong-password/disconnect clears only our saved credential while preserving unrelated saved networks (unlike stock `NetworkManager`). Anchors: `WifiConnectionViewModel:92–110,154–182,323–340,381–417`, `NetworkManager:92–111,201–252,286–326`, `NetworkController:101–110`.
  - The touchscreen uses English throughout. The app opens on Home. Change the machine name in Settings → About and connect to a network in Settings → Wi-Fi.
  - *Firmware Update*: Component versions, [signed GitHub and USB updates](../../BUILDING.md#testing-the-updater) and offline inspection of individual bundles.
  - *About Machine (`A400SettingsAboutMachineFragment:106–123`, `BaseSettingsAboutFragment`)*: Machine Name truncated to **32 UTF-16 units** on Done, rejecting `@`, `|`, and control chars (Luban delimiter safety); System Logs exports diagnostics/readings to USB (Luban receiver unavailable); More opens Overview/Diagnostics.
  - *Maintenance → More*: Laser and CNC setup, Emergency Stop recovery, confirmed factory reset for supported heads (`01:13`, then clear Reloaded settings, camera references, trusted clients and system Wi-Fi networks before reboot), Clear Cache (removes rotated diagnostics and export archives while preserving jobs, journals and uploads), Calibration Parameters.
- **UI geometry & audio anchors:** Home follows `activity_home.xml` with an original animated gradient; 350 dp left sidebar (`fragment_a400_section_and_detail_container.xml`); 114×68 dp switches; Machine Information orders axes `X, Y1, Y2, Z1, Z2` and leaves missing sensor/camera/dryer-fan fields Unknown instead of stock hardcoded placeholders. Soft sound cues fire once on live state transitions and stay silent on state restoration.

## Raw Diagnostics (`SACPLOG1`) & Latency Profiling

- **Raw trace (`DIAGNOSTICS`):** Opt-in recording on the diagnostic connection writes `SACPLOG1` + UTF source (`MACHINE`/`SIMULATOR`) + big-endian records (`kind:u8` [0=rx, 1=write-attempt, 2=write-done, 3=closed], `elapsedNanos:i64`, `len:i32`, `bytes`). Exports atomically to external `Documents/traces` for `adb pull ...` and offline decoding via `./gradlew :machine:inspectTrace -Ptrace=<path>`. Covers the diagnostic connection only (does not wrap active prints).
- **Latency profiling (`PERFORMANCE`):**
  ```sh
  adb shell setprop log.tag.ArtisanLatency DEBUG
  adb logcat -s ArtisanLatency:D '*:S' -v brief > latency.log
  uv run touchscreen/scripts/summarize_latency.py latency.log
  adb shell setprop log.tag.ArtisanLatency INFO   # Reconnect to disable
  ```
- **Measured hardware baselines (V3.2.0, 115200 8N1):**
  - 0.19.2 shared `10:A0`/`14:A0`/`10:A3`/`15:A0` subscriptions cut steady-state sweep queries from 6 → 3 and reduced idle full-refresh median from **100 ms → 67 ms** (−33%).
  - 0.19.6 warmed `01:30` coordinate queries (16B req + 71B reply; 7.552 ms wire floor): **15.324 ms median** (mean 15.656 ms, p95 19.772 ms, host overhead outside serial wait **2.422 ms**, decode **0.040 ms**).
