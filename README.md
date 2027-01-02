# ![Artifex](branding/artifex.svg)

Artifex is an independent community project for the Snapmaker Artisan A400. The first release will include two components.

- [Artifex Panel](artifex-panel/) is the Android touchscreen app with a built-in web dashboard. It currently supports FDM printing, including dual-nozzle calibration, bed leveling and print monitoring.
- [Controller](controller/) contains the Marlin firmware and bootloader for the A400. Panel requires matching Artifex controller firmware to operate the machine.

The [legacy Kotlin touchscreen](touchscreen/) is kept for reference only. Its CNC and laser workflows are outside the current Panel feature set.

## Try Artifex Panel

Install Rust, Node.js 24 and npm. From the repository root, run the desktop simulator with sample jobs. It never sends commands to a machine.

```sh
(cd artifex-panel && cargo run --locked)
```

See the [Panel guide](artifex-panel/README.md) for slicer connections, browser access and Home Assistant setup.

## Build for the A400

Follow the [Android toolchain setup](artifex-panel/README.md#android) and [machine build instructions](artifex-panel/README.md#machine-build) to build the signed Panel APK.

For the controller, use a Python 3.12 virtual environment on x86-64 Linux. From the repository root, run

```sh
python -m pip install -r controller/docker/requirements.txt
pio run -d controller
```

Controller images go to `controller/release/`. See the [Docker build instructions](BUILDING.md#controller) and [signed controller update guide](artifex-panel/README.md#local-controller-updates).

## License

Original project software and tools are licensed under [GPL-3.0-or-later](LICENSE). Original illustrations and icons use [CC BY 4.0](https://creativecommons.org/licenses/by/4.0/). See [third-party notices](THIRD_PARTY_NOTICES.md) for upstream code, artwork and audio.

Artifex is unaffiliated with Snapmaker.
