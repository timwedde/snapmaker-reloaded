# Snapmaker Reloaded changelog

## Unreleased

The first Snapmaker Reloaded release pairs touchscreen 1.0.0 with controller V3.0.0 for the Artisan A400.

### Added

- Try Artisan Panel, a separate Rune prototype with simulated print controls and on-screen and uncapped offscreen benchmarks for FPS, CPU and GPU timing, frame pacing and estimated missed refreshes.
- Benchmark the simulated dashboard on the Artisan’s GPU with a separate OpenGL ES 3.0 test app.
- Install Reloaded alongside the stock touchscreen app on the Snapmaker Artisan A400.
- Manage local and USB files, start jobs and monitor 3D printing, laser and CNC workflows.
- Follow guided bed leveling, nozzle calibration and tool setup.
- Connect through Luban or send print files from Snapmaker Orca.
- Install signed touchscreen and controller updates from GitHub or USB. When updating both, confirm the controller update after the touchscreen restarts.
- Explore the touchscreen in a simulator without connecting a machine.
- Jog, set work zero, adjust laser focus and trace a file boundary with the tool off during CNC and laser setup.
- Review third-party machining files with missing toolhead or rotary declarations. Check clearance explicitly for flat work with a rotary module attached.
- Unlock supported lasers, aim with a timed weak beam, calibrate 1.6 W focus and use the 10 W camera to measure stock thickness.
- Engrave a camera target and save calibration for each camera.
- Review interrupted flat CNC and laser jobs before resuming from a verified Reloaded controller checkpoint.
- Get setup prompts for new laser and CNC toolheads and rotary configurations, and handle print interruptions from Home.
- Export recent controller and touchscreen diagnostics to USB and clear cached diagnostics.
- Reset controller and touchscreen settings across tool types, including saved Wi-Fi networks and trusted clients.
- Send laser and CNC jobs from Luban and confirm starts and resumes on the touchscreen. Use Luban for camera capture, calibration and 10 W thickness measurement.
- Detect controller recovery mode at startup. Restore, reinstall or roll back controller firmware from verified USB media with explicit confirmation.
- Estimate missing file details from G-code moves, including duration, travel, heater targets and laser power. A final homing move preserves the estimate. Estimated travel is for preview only.
- Remember Basic or Advanced origin setup across flat CNC and laser jobs. Show the preferred method first in manual CNC tool setup.

### Changed

- Speed up the Artisan Panel GLES benchmark by redrawing only changed regions of each reused buffer.
- Make Artisan Panel smoother with live dashboard updates, instant page changes and asynchronous Android rendering.
- Open Home on first boot. Set the machine name and Wi-Fi network in Settings.
- Removed the FDM first-use guide. Filament loading and calibration remain available separately.
- Leave FDM Control immediately while the nozzles and bed turn off in the background.
- Reduced touchscreen APK size and runtime memory footprint by replacing heavy HTTP/crypto libraries with lightweight implementations, normalizing oversized vector drawables, and optimizing UI recomposition and G-code/SACP hot paths.
- Improved touchscreen UI responsiveness by shipping an ART baseline profile, replacing the animated Home background with a static cached render, pre-rendering heavy static illustrations as lossless WebP, moving button press feedback to the draw phase, and tightening root and keyboard recomposition scopes.

### Fixed

- Run Artisan Panel and both benchmarks with CPU rendering on touchscreens where Vulkan fails to start.
- Fix Snapmaker Orca uploads disconnecting after a successful OctoPrint connection test.
- Turn on the enclosure lights at full brightness when the touchscreen starts.
- Support original Artisan controllers for machining setup, camera and thickness workflows, laser unlock and factory reset. Guarded aiming, automatic 1.6 W test burns and machining recovery require Reloaded controller firmware.
- Preserve the status byte in controller responses about the current G-code file.
- Match CAN replies by module, bus and command so simultaneous responses stay separate.
- Keep laser door detection enabled and offer a checked controller restart after a flame alarm.
- Check for existing faults on connection to a Reloaded controller. Older controllers still report new faults as they occur.
- Turn off nozzle and bed heating when leaving idle 3D printing controls.
- Allow a manual recovery retry after the controller refuses to start because of filament runout or an open door.
- Warn about long dual-extruder retractions inferred from moves when slicer headers omit them.
