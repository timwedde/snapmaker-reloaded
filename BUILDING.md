# Linux builds and releases

[Build release](.github/workflows/release.yml) runs only for pushed version tags such as `v1.1.0`. See [Cutting a release](AGENTS.md#cutting-a-release) for the procedure. The workflow verifies the app version and extracts the matching dated section from [CHANGELOG.md](CHANGELOG.md). Missing, duplicate or empty entries stop the release before compilation. Two read-only jobs then build on Ubuntu 24.04 x86-64. After both pass, a separate read-only job signs the manifest. Only the publish job can write releases. It publishes the changelog notes and all six files together as the latest stable release. A rerun can complete an interrupted upload and refuses to replace a published tag. Intermediate Actions artifacts expire after seven days. Publishing never installs anything on a machine.

## Controller

Use a fresh checkout. The A400 toolchain requires x86-64 on Linux. Docker Compose selects that architecture even on an ARM host with x86-64 emulation.

```sh
export SOURCE_DATE_EPOCH="$(git log -1 --format=%ct)"
docker compose -f controller/docker-compose.yml run --rm --build marlin
```

For native Linux, use Python 3.12.16 and the commands in the [README](README.md) with the same environment variable. PlatformIO and its STM32 packages are pinned in [requirements.txt](controller/docker/requirements.txt) and [stm32f4.ini](controller/ini/stm32f4.ini). Compose caches the downloaded packages and discards intermediate objects on exit. For native builds, run `pio run -d controller -t clean` before rebuilding with a different epoch.

GCC uses the epoch for the compiled date and time. The packer uses its UTC date in filenames and the outer header. Without an epoch a developer build uses the current time. CI rebuilds from an exported copy of the same commit with a separate PlatformIO installation and time zone, then checks the names and SHA-256 digests of the three images in `controller/release/`.

- `A400_MC_*.bin` contains the controller application and its update header.
- `SM3_*.bin` wraps that image in the upstream update format.
- `A400_BOOT_APP.bin` combines the bootloader and application for factory programming. CI compares it and excludes it from downloads.

## Touchscreen

Install JDK 27, a C++17 compiler and the Android SDK packages listed in the workflow. Set `ANDROID_HOME`. From `touchscreen/`, choose the appropriate task.

- **Release** — `./gradlew --no-parallel verifyRelease` runs the machine, protocol, controller API, controller runtime and firmware JVM tests, the native serial test and the dependency isolation check. It builds the optimized machine APK. Tag builds use this task and skip both simulator suites, Android debug builds and Robolectric.
- **Development** — `./gradlew --no-parallel verifyDebug` builds both debug APKs, checks flavor isolation, runs lint, all JVM and Robolectric tests including both simulator suites, and tests serial transport against a pseudo-terminal. The test suites share TCP port 8888. Run them sequentially. The separate `verify` task also builds optimized benchmark APKs.

CI checks that the optimized APK has application ID `dev.snapmaker.reloaded` and its version matches the tag. Only the controller images are compared byte for byte. Debug APKs use a local debug key and stay out of the release. The optimized APK requires the appliance platform signature for privileged access.

For a local ADB deployment, [install the signed APK with its ART baseline profile](touchscreen/README.md#install-a-local-release-with-its-art-baseline-profile) and verify compilation on the touchscreen.

## Signing and verification

The machine APK uses the same public AOSP test certificate as the Artisan Android 10 platform. [sign-apk.sh](packaging/sign-apk.sh) downloads both files from a pinned AOSP revision, checks their hashes, aligns the APK, signs it with Android Build Tools 37.0.0 and verifies the signer, application ID and embedded release key. The public platform key grants device compatibility. Anyone can use it, so it cannot establish who built the APK.

Reloaded signs the exact bytes of `manifest.json` with a separate Ed25519 key. The manifest binds the repository, commit, tag and machine model to the APK, controller image and controller-only bundle. It records versions, filenames, byte counts and SHA-256 digests. The detached signature is `manifest.json.sig`. The app includes the [public verification key](touchscreen/app/src/machine/assets/release-ed25519.pub) for the updater.

Download the APK, both BINs, `manifest.json`, `manifest.json.sig` and `SHA256SUMS` to one directory. From a trusted checkout, use OpenSSL 3 or newer, jq and sha256sum to check the expected tag and all three payloads before installation:

```sh
packaging/verify-release.sh /path/to/downloads v1.1.0
```

The verifier checks the signature first, then compares the checksum list to the signed manifest and hashes the files. A valid signature alone does not establish that a release is current. Confirm the intended tag independently.

### Key management

The GitHub Actions repository secret `RELEASE_ED25519_KEY_B64` contains a base64-encoded PKCS#8 private PEM. Only the manifest-signing step receives it. No build or publish job needs it. Restrict repository write access and review workflow and signing changes before tagging. A contributor able to change workflows could access a repository secret.

Keep a protected recovery copy outside Git. To restore the **same key** from a secure PEM backup, first compare its public half with the committed key. Never replace the public key for an ordinary release.

```sh
openssl pkey -in "$BACKUP_PEM" -pubout | cmp - touchscreen/app/src/machine/assets/release-ed25519.pub &&
  openssl base64 -A -in "$BACKUP_PEM" | gh secret set RELEASE_ED25519_KEY_B64 --repo timwedde/snapmaker-reloaded
```

## Testing the updater

Use an idle Artisan A400 with stable power. Keep ADB access and known-good recovery media available. Combined touchscreen and controller installation passed on an Artisan A400 through both signed USB and GitHub releases. Interrupted transfers and bootloader recovery still need device validation.

1. Verify the starting release as above. Install its platform-signed APK once via ADB and launch Reloaded. The package is `dev.snapmaker.reloaded`. It can coexist with the stock app. Debug builds and earlier prototypes with different package IDs cannot self-update into this package.
2. Prepare a second signed release with a higher Android version code. In **Settings → Firmware Update**, choose **Check for updates** for the latest public stable GitHub release. The app has no GitHub credentials. Optional daily checks run while Reloaded is running and idle. They never install automatically.
3. For a private repository or offline test, copy `manifest.json`, `manifest.json.sig` and the matching APK and/or `SM3_*.bin` into one USB folder without renaming them. Select **Local Update → manifest.json**. Reloaded stages the supplied components locally. Standalone bundles open for inspection. The recognized stock image also offers a separate controller recovery action.
4. Review the versions, disconnect remote clients, finish jobs and workflows, clear faults and turn off heaters and tools. Test the touchscreen alone first. Verify automatic relaunch, the new version, retained settings, HOME selection and reconnection. Confirm that checking the same release again offers no APK.
5. Test the ordinary upgrade path with an independently newer, validated A400 application. For example, a running `V2.3.3-1210` already matches `V2.3.3`. Rebuilding with a new date will not offer it again. When both components are selected, the app stages both, installs the APK first and asks again before erasing the controller application. Check the reported version after restart. External modules and the bootloader are excluded.

### Controller recovery and rollback

Keep power connected and keep Reloaded open during recovery. If verification is interrupted, use **Check controller**. When the dashboard cannot connect at startup, Reloaded probes for the A400 bootloader. One automatic retry is allowed only for a journaled upgrade with a matching controller serial, previous lower version, target and verified cached signed bundle. Reloaded consumes that retry before dispatch. There is no automatic rollback.

Under **Settings → Firmware Update → Local Update**, select a signed release manifest with its matching controller file to repair an interrupted transfer, reinstall the same version or confirm an older controller version. Bootloader recovery can use USB even without an existing update record. Verify the controller identity and requested version before confirming. An older version can remove safety fixes or invalidate calibration. Recheck machine settings and interlocks before operating.

For stock recovery, select the original `Artisan_V2.8.0_20260210.bin`. Reloaded verifies the pinned V2.3.3 application payload and writes only that application. The stock APK, module payloads and bootloader are excluded. Other standalone bundles remain inspection-only. Switching launchers leaves the controller firmware unchanged. Reloaded detects stock firmware from the fault query response. Ordinary touchscreen operation does not require a controller update. Timed aiming, the automatic 1.6 W test burn and CNC or laser power-loss recovery require the extra guards in Reloaded firmware. Manual focus and FDM recovery remain available.
