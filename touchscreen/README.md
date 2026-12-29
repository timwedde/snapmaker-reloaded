# Snapmaker Reloaded

Independent English-only Kotlin/Compose touchscreen application (**1.0.0 / versionCode 62**) for the Snapmaker Artisan A400. It covers FDM printing, local/USB file management, Luban and Snapmaker Orca remote integration, idle controls, calibration (auto/manual bed, dual-nozzle Z, XY), first-use setup, hotend/module replacement, emergency-stop recovery, firmware bundle inspection, and CNC/laser/rotary/camera workflows.

- **Package IDs:** `dev.snapmaker.reloaded` (machine release/debug), `.simulator` (simulator flavor), `.benchmark` (R8 profileable builds).
- **Launcher & Handover:** The machine APK declares `MAIN/HOME/DEFAULT` (0.27.0+) and `:firmware` is linked into `:app` (0.29.0+). Opening the platform-signed build stops the stock app via `FORCE_STOP_PACKAGES` once foregrounded and starts the shared controller connection automatically without modifying the system's default Home choice unless explicitly selected.

## Artwork

Edit the Android vectors in `app/src/main/res/drawable` and `app/src/machine/res/drawable` directly. Their `pathData` uses SVG path syntax. Many resource names keep the `stock_` prefix to identify the corresponding control in the reference UI.

Standard icons use [Lucide](https://lucide.dev/) 1.96.0 with [license notices packaged in the APK](app/src/main/assets/licenses/lucide.txt). Machine controls and technical illustrations use custom paths. Check the instructional drawings against the physical setup before release. Home and Welcome use animated gradients. The filament, hotend and CNC origin guides use native vector animations. The five Soft sound effects use the samples generated on a paid ElevenLabs subscription with the existing event names. Verify volume and emergency alarm audibility on the physical touchscreen.

Large drawables keep their layout dimensions and use per-resource `VectorRaster` exceptions to Android lint's 200 dp icon guideline. Check rendering latency on the Artisan when changing these illustrations, especially on the Home and job screens.

## Third-party notices

The APK includes the [SLF4J API 2.0.20 MIT notice](app/src/main/assets/licenses/slf4j.txt) and the [Lucide and Feather notices](app/src/main/assets/licenses/lucide.txt). The Gradle wrapper and launch scripts use the [Apache License 2.0](gradle/wrapper/LICENSE).

## Documentation Index

- [HARDWARE_AND_ANDROID.md](docs/HARDWARE_AND_ANDROID.md) — Appliance environment, HOME/stock handover, serial POSIX/JNI driver, USB/storage/library rules, Settings/Wi-Fi/UI geometry, raw trace diagnostics, and latency profiling/baselines.
- [SACP_PROTOCOL.md](docs/SACP_PROTOCOL.md) — SACP v1 framing, CRC8/checksum, read-only & effectful command catalogs, `ControllerSession` concurrency/sequence retirement, `01:A0` states, `01:07 [2]` unsubscribe fix, and `0xAD` firmware bundle format.
- [FAULTS_AND_SAFETY.md](docs/FAULTS_AND_SAFETY.md) — `04:00`/`04:01` fault observation, binary-confirmed `04:02` defect in 2.8.0 firmware, native ban indices `0–14`, per-command native guards, and emergency-stop recovery.
- [JOB_EXECUTION.md](docs/JOB_EXECUTION.md) — `0xAC` job wire protocol, `JobArtifact` indexing/batching, `GcodeParser` 9-toolhead header map, `AC:A0` progress/ETA/`ObservedJobClock`, in-print adjustments, pause/stop/issue codes, and `AC:07–09` power-loss recovery.
- [CONTROLS_AND_ACCESSORIES.md](docs/CONTROLS_AND_ACCESSORIES.md) — Idle admission, `01:34/35` motion/homing/soft limits, idle & paused filament workflows, heated bed `14:*`, enclosure `15:*`, purifier `17:*`, dryer `18:*`, hotend replacement `01:3D`/`01:03`, and laser/CNC/rotary/camera.
- [CALIBRATION.md](docs/CALIBRATION.md) — Auto/manual bed calibration & spiral grid, dual-nozzle Z modes 52/53/54, generated XY rulers and verification frames, numeric maintenance offsets, and first-use 3-milestone dual-FDM setup.
- [LUBAN_REMOTE.md](docs/LUBAN_REMOTE.md) — UDP 20054 discovery, TCP 8888 SACP server, auth/trust/Safe Mode, `RemoteControllerBridge`, `RemotePrintFiles`, pinned Luban audit (`db573f5d`), and Orca HTTP 8080.
- [ACCEPTANCE_AND_STATUS.md](docs/ACCEPTANCE_AND_STATUS.md) — Current v1.0.0 capability matrix, stock A400 reachability & source anchors, verified V3.2.0 hardware ledger, and on-machine smoke/acceptance checklist.

## Module Graph & Flavor Isolation

```text
app (Android / Compose / Foreground Service / Lifecycle)
 ├── machine            (Kotlin JVM: read-only MachineSession, shared SacpConnection)
 │    └── protocol      (Kotlin JVM: SACP codec, payload packing, read-only & report decoders)
 ├── serial             (machine flavor only: Android JNI + C++17 POSIX termios /dev/ttyMSM2)
 ├── simulator          (simulator flavor only: synthetic SACP controller & job peer)
 ├── jobs               (Kotlin JVM: immutable JobArtifact, metadata, ExecutableLines)
 ├── firmware           (Kotlin JVM: bundle inspection & A400 controller flashing)
 ├── remote             (Kotlin JVM: Luban UDP/TCP discovery, auth, upload, bridge, Orca HTTP)
 └── job-runtime        (shared: JobSession, XyCalibrationSession, FdmSetupSession, journals)
      └── controller-runtime (shared: ControllerSession, workflow/calibration/maintenance sessions)
           └── controller-api (Kotlin JVM: typed effectful commands & calibration helpers)
```

`:app:verifyConnectionDependencies` and `:verifyApkIsolation` enforce that `:simulator` never enters `machine` builds and `:serial` / `Ldev/snapmaker/reloaded/serial/SerialPort;` / `/dev/ttyMSM2` never enter `simulator` APKs.

## Build, Verify & Toolchain

Pinned host requirements (`gradle/libs.versions.toml`, SHA-256 verified wrapper):

| Component | Pinned Version |
|---|---|
| Gradle / AGP | `9.8.0` / `9.4.1` (built-in Kotlin) |
| Kotlin & Compose compiler | `2.4.20` (Kotlin 2.4.20 ceiling note: Gradle/AGP 9.8/9.4 validated) |
| Build JDK / JVM target | JDK `27` / JVM `17` target |
| Compile / Target / Min SDK | `37.2` / `37` / `29` (`armeabi-v7a`) |
| Build Tools / NDK / CMake | `37.0.0` / `r30` (`30.0.16248370`, Clang 21) / `4.1.2` |
| Compose BOM / Activity / Lifecycle / Core | `2026.09.00` (UI 1.12.1, M3 1.4.0) / `1.13.0` / `2.11.0` / `1.19.1` |
| Coroutines / Robolectric / JUnit 4 | `1.11.0` / `4.17` / `4.13.2` |

`ANDROID_HOME` (or `local.properties` `sdk.dir`) and a host C++17 compiler (`c++`) are required. Lint uses `warningsAsErrors = true` (disabling only `ChromeOsAbiSupport`, `AndroidGradlePluginVersion`, `GradleDependency`, `NewerVersionAvailable`).

```sh
cd touchscreen
./gradlew --no-parallel verifyDebug               # Debug APKs, tests, lint and flavor isolation
./gradlew verify                                  # Builds debug+benchmark APKs, runs all JVM/Robolectric/lint/PTY/isolation tests (never touches ADB)
./gradlew :app:assembleMachineRelease             # Optimized ARM32 release APK
release=app/build/outputs/apk/machine/release
../packaging/sign-apk.sh "$release/app-machine-release-unsigned.apk" "$release/app-machine-release-platform.apk"
./gradlew :firmware:inspectBundle -Pbundle=<path> # Offline firmware bundle inspection
./gradlew :machine:inspectTrace -Ptrace=<path>    # Offline SACPLOG1 trace decoder
```

Machine builds need the appliance platform signature for privileged access. The [signing helper](../packaging/sign-apk.sh) uses the public AOSP test key. Verify downloaded releases using the [independent release signature](../BUILDING.md#signing-and-verification). Keep signing identities consistent across installs to preserve app data and platform grants. Never deploy or run `./gradlew installMachineDebug` while a physical machine job is active.

## On-Device Deployment & Stock Handover

Confirm the machine is **idle** first. Replace `<serial>` with the current ADB target:

```sh
adb -s <serial> install -r app/build/outputs/apk/machine/release/app-machine-release-platform.apk
adb -s <serial> shell am start -n dev.snapmaker.reloaded/.touchscreen.MainActivity
adb -s <serial> shell pidof com.snapmaker.fabscreena400   # Verify stock stopped

# Restore stock when finished:
adb -s <serial> shell am force-stop dev.snapmaker.reloaded   # Or .benchmark if testing benchmark
adb -s <serial> shell am start -n com.snapmaker.fabscreena400/com.snapmaker.fabscreena400.module.home.MainActivity
```

## Testing & Regression Policy

- **Run `:app:testMachineDebugUnitTest` and `:app:testSimulatorDebugUnitTest` sequentially** (or via `./gradlew verify`), never in parallel Gradle invocations, because both bind TCP port 8888.
- **Visual regression (`ArtisanScreenTest`)**: Renders 19 `1280×800` API 29 Robolectric views using the real `MainActivity` + `MachinePrintService` and compares 16 stable views against reviewed baselines in `app/src/testMachine/screens/` (`160×100` grid of `8×8` cell averages, channel diff ≤ 24, changed cells < 320).
- **Speed**: `SimulationReportClock` advances simulator report timers in virtual time so tests run without real 500ms wall-clock waits.
- **Scope**: Test real protocol vectors (independently generated from C routines), state-machine guards, cancellation/teardown races, file/hash integrity, and recovery safety — not trivial getters, wording, or layout constants. Keep large user toolpaths out of Git.

## Simulator & Synthetic Flash Checkpoint (v8)

`Snapmaker Reloaded Simulator` (`dev.snapmaker.reloaded.simulator`) exercises the full SACP codec, `JobSession`, and `ControllerSession` over synthetic `ByteTransport` peers (`Scenario` profiles for dashboard; `JobScenario` profiles `NORMAL`, `REJECT_START`, `MISSING_COMPLETION`, `DROP_LINK_ON_START`, `EARLY_COMPLETION`, `REPEATED_BATCH`, `NOTIFICATIONS`, etc. for `SimulatedJobController`). It models wire state/guards, not G-code kinematics or thermal physics; `advance()`, `repeatLastBatch()`, and `powerLoss()` are explicit. USB fixtures read `files/usb`.

`SimulatedRecoveryStore` persists synthetic flash state in format **`ARTISAN-SIMULATED-RECOVERY-8`** (no migration). To discard an incompatible simulator checkpoint without erasing `files/jobs` or app journals, stop the simulator app and delete only:

- `files/simulation/simulated-controller.bin`
- `files/simulation/simulated-controller.pending`
