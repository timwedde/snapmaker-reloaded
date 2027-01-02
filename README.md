# ![Artifex](branding/artifex.svg)

Artifex (formerly Snapmaker Reloaded) provides community firmware and two Android touchscreen apps for the Snapmaker Artisan A400. This project is unaffiliated with Snapmaker.

- [Touchscreen](touchscreen/) supports 3D printing, CNC, laser workflows, calibration, file management and remote connections. The simulator runs without a machine.
- [Artifex Panel](artifex-panel/) is an alternative FDM touchscreen with a built-in web dashboard.
- [Controller](controller/) contains the A400 Marlin application and bootloader.

## Run the simulator

With JDK 27, the Android SDK and an Android 10 or newer emulator, open `touchscreen/` in Android Studio and run the `simulatorDebug` variant. See the [touchscreen guide](touchscreen/README.md) for SDK versions and tests.

## Build locally

From the repository root with Python 3.12 in a virtual environment and the Android tools installed:

```sh
python -m pip install -r controller/docker/requirements.txt
pio run -d controller
(cd touchscreen && ./gradlew :app:assembleMachineDebug :app:assembleSimulatorDebug)
```

Controller images go to `controller/release/` and APKs to `touchscreen/app/build/outputs/apk/`. These are development builds. The machine app requires privileged Android access for stock launcher handover. See [signing and release verification](BUILDING.md#signing-and-verification) before installing a build.

See [Linux builds and CI](BUILDING.md) for the Docker build, reproducibility checks and test commands.

## License

Original project software and tools are licensed under [GPL-3.0-or-later](LICENSE). Original illustrations and icons use [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/). See [third-party notices](THIRD_PARTY_NOTICES.md) for upstream code, artwork and audio.
