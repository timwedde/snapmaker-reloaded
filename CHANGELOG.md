# Artifex changelog

## Unreleased

### Changed

- Print jobs now start with a short, soft two-note sound and finish with a five-note marimba chime.

### Added

#### Artifex Panel

- Update Panel and the controller from GitHub or USB, with optional startup checks, inline version review and separate confirmation before flashing the controller.
- See uploads, remote commands and available updates in floating notifications that leave print controls in place.
- Browse local and USB G-code files, preview thumbnails and choose the inner or whole heated bed for each print.
- Level the heated bed, inspect measured heights in a grid or interactive 3D view and calibrate both nozzle offsets.
- Monitor print progress and estimated finish time, adjust temperatures and Z offset, and schedule standby after cooldown.
- Preview connected USB UVC cameras in Settings → Camera and during active prints, with tap-to-enlarge full screen, rotation, resolution, anti-flicker, and live UVC brightness, exposure and white balance tuning.
- Review print history and reprint local files.
- Approve browser access on the touchscreen to manage files, control the printer and monitor prints over the local network.
- Send prints from Snapmaker Orca or OrcaSlicer and connect Home Assistant through Moonraker.

#### Controller firmware

- Report existing faults when Panel connects and notify it of new faults during operation.
- Support continuous multi-axis jogging with independent XY and Z speeds and a watchdog that stops motion if commands stop arriving.
- Review and confirm signed controller updates on the touchscreen and retry interrupted transfers in recovery mode.
