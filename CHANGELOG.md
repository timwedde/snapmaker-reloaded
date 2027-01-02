# Artifex changelog

## Unreleased

The first Artifex release pairs touchscreen 1.0.0 with controller firmware V3.0.0 for the Snapmaker Artisan A400.

### Added

#### Touchscreen

- Install Artifex alongside the stock touchscreen app, or try it in the simulator without a machine.
- Preview files from local storage or USB, run 3D printing, CNC and laser jobs, and monitor progress.
- Follow guided bed leveling, nozzle calibration and toolhead setup.
- Set the work origin, trace job boundaries with the tool off and configure rotary work. Supported lasers also offer camera calibration and material thickness measurement.
- Send jobs from Luban or upload prints from Snapmaker Orca. Confirm remote CNC and laser starts on the touchscreen.

#### Controller and updates

- Check for existing controller faults at startup and export touchscreen and controller diagnostics to USB.
- Review interrupted flat CNC and laser jobs and resume from a saved checkpoint after verifying the work origin. Rotary jobs cannot resume.
- Install signed touchscreen and controller updates from GitHub or USB. Recover or roll back controller firmware from verified USB media.

#### Artifex Panel

Artifex Panel is an experimental touchscreen for 3D printing. It requires a separate build and matching Artifex controller firmware.

- Browse G-code thumbnails, choose the heated bed zone, inspect the bed mesh in 2D or 3D and adjust Z offset during a print.
- Review print history, reprint local files and schedule standby after cooldown.
- Approve browser access on the touchscreen to manage files, control the printer and monitor temperatures and print progress over the local network.
- Send prints from OrcaSlicer and connect Home Assistant through Moonraker.
