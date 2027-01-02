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

## Artifex Panel

Follow the [Android setup](artifex-panel/README.md#android) for Rust, Rune, Node.js, Kotlin and the Android SDK. The tag workflow uses the Rune revision in `artifex-panel/Cargo.toml`, Android platform 36, NDK 30.0.16248370 and Build Tools 37.0.0. From `artifex-panel/`, run

```sh
npm ci --prefix web
npm run check --prefix web
cargo test --locked
cargo test --locked --features machine
android/build.sh
```

The signed machine APK is `target/android/machine/ArtifexPanel.apk`. CI checks the Cargo version and the built APK against the tag, verifies the package ID `dev.snapmaker.artisanpanel.machine` and records the APK’s version code in the signed manifest. The published file is named `Artifex-<tag>.apk`. Only controller images are compared byte for byte.

## Signing and verification

The machine APK uses the same public AOSP test certificate as the Artisan Android 10 platform. [sign-apk.sh](packaging/sign-apk.sh) downloads both files from a pinned AOSP revision, checks their hashes, aligns the APK, signs it with Android Build Tools 37.0.0 and verifies the signer, application ID and embedded release key. The public platform key grants device compatibility. Anyone can use it, so it cannot establish who built the APK.

Artifex signs the exact bytes of `manifest.json` with a separate Ed25519 key. The manifest binds the repository, commit, tag and machine model to the APK, controller image and controller-only bundle. It records versions, filenames, byte counts and SHA-256 digests. The detached signature is `manifest.json.sig`. The app includes the [public verification key](packaging/keys/release-ed25519.pub) for the updater.

Download the APK, both BINs, `manifest.json`, `manifest.json.sig` and `SHA256SUMS` to one directory. From a trusted checkout, use OpenSSL 3 or newer, jq and sha256sum to check the expected tag and all three payloads before installation:

```sh
packaging/verify-release.sh /path/to/downloads v1.1.0
```

The verifier checks the signature first, then compares the checksum list to the signed manifest and hashes the files. A valid signature alone does not establish that a release is current. Confirm the intended tag independently.

### Key management

The GitHub Actions repository secret `RELEASE_ED25519_KEY_B64` contains a base64-encoded PKCS#8 private PEM. Only the manifest-signing step receives it. No build or publish job needs it. Restrict repository write access and review workflow and signing changes before tagging. A contributor able to change workflows could access a repository secret.

Keep a protected recovery copy outside Git. To restore the **same key** from a secure PEM backup, first compare its public half with the committed key. Never replace the public key for an ordinary release.

```sh
openssl pkey -in "$BACKUP_PEM" -pubout | cmp - packaging/keys/release-ed25519.pub &&
  openssl base64 -A -in "$BACKUP_PEM" | gh secret set RELEASE_ED25519_KEY_B64 --repo timwedde/artifex
```

## Installation and recovery checks

Use an idle Artisan A400 with stable power. Keep ADB access and known-good recovery media available. Verify the six release files before installing anything.

1. Install the verified APK with `adb install -r /path/to/Artifex-v1.0.0.apk`, substituting the release tag. Launch Artifex Panel and check the version in Settings, retained preferences and controller connection.
2. Test [software updates](artifex-panel/README.md#software-updates) with a newer signed release on USB. Check that the offered components match the installed versions. Repeat with the latest stable GitHub release when available.
3. For a combined upgrade, confirm that Panel relaunches with its settings intact and waits for a separate controller confirmation. Verify the target serial, version and commit before proceeding. Check the reported controller version after reconnecting.
4. Use the [ADB staging procedure](artifex-panel/README.md#local-controller-updates) to test controller rollback with a known-good signed bundle. Recheck calibration and interlocks before use.

If a transfer is interrupted, keep power connected and follow the panel’s recovery prompt. Recovery requires the matching bootloader and a verified local copy. There is no automatic rollback.
