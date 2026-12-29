# Snapmaker Reloaded changelog

## Unreleased

The first Snapmaker Reloaded release pairs touchscreen 1.0.0 with controller V3.0.0 for the Artisan A400.

### Added

- Install Reloaded alongside the stock touchscreen app on the Snapmaker Artisan A400.
- Manage local and USB files, start jobs and monitor 3D printing, laser and CNC workflows.
- Follow guided bed leveling, nozzle calibration and tool setup.
- Connect through Luban or send print files from Snapmaker Orca.
- Install signed touchscreen and controller updates from GitHub or USB. When updating both, confirm the controller update after the touchscreen restarts.
- Explore the touchscreen in a simulator without connecting a machine.

### Fixed

- Preserve the status byte in controller responses about the current G-code file.
- Match CAN replies by module, bus and command so simultaneous responses stay separate.
- Keep laser door detection enabled and offer a checked controller restart after a flame alarm.
- Check for existing faults on connection to a Reloaded controller. Older controllers still report new faults as they occur.
- Turn off nozzle and bed heating when leaving idle 3D printing controls.
- Allow a manual recovery retry after the controller refuses to start because of filament runout or an open door.
