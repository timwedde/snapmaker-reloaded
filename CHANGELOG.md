# Artifex changelog

## Unreleased

The first Artifex release pairs touchscreen 1.0.0 with controller V3.0.0 for the Artisan A400.

### Added

- Give Artifex Panel a shared launcher icon, dashboard favicon, and matching artwork on the pairing screen and dashboard header.
- Add tactile UI and machine notification sound design to Artifex Panel (preloaded via Android `SoundPool`) covering key taps, swipe ticks, toggles, hold locks, print milestones, calibration, slicer uploads, pairing prompts, remote actions, and faults, with persisted `Sounds` (`Off | Alerts | All`) and stepped `Sound volume` controls in Settings → General.
- Add Approve-on-Screen pairing between the web dashboard and Rune touchscreen (replacing manual API key entry on the browser sign-in screen) plus one-click API key copy in Settings → Remote access for OrcaSlicer and Home Assistant.
- Automatically detect and apply the local IANA timezone on startup and Wi-Fi network changes in Artifex Panel so print finish times match local time without manual setup.
- Show the estimated local finish time (`Done HH:MM` or `Done Day HH:MM`) next to elapsed time on the Rune touchscreen’s active print screen.
- Serve a rolling 5-minute server-side temperature history (`/server/temperature_store`) and interactive hover inspection on the web dashboard’s temperature chart.
- Replicate the 2-column Rune Settings screen in the web dashboard (`General`, `Wi-Fi`, `Hardware`, `Standby`, `System`, `Remote access`) with independent per-browser Bright/Dark (OP-XY) appearance and remote controls for machine name, panel theme, jog speeds, standby settings, and startup video.
- Home all axes, set heater targets and dim the enclosure light from Home Assistant’s Moonraker integration.
- Expose job totals, idle state, host load and memory to Moonraker clients.
- Report layer progress, estimated filament use, print timing and commanded feedrate to Home Assistant through Moonraker.
- Inspect individual bed mesh heights on the dashboard by touch or keyboard, including dense grids on smaller screens.
- Use the dashboard’s Machine tab to home and jog, manage nozzles, filament, heaters and lights, view the bed mesh, and adjust live Z and Auto standby during a print.
- Review print outcomes, elapsed time and slicer estimates in dashboard history, and reprint unchanged local files.
- Open the Artifex Panel dashboard in a browser or slicer to manage G-code files, monitor temperatures and progress, and start, pause, resume or stop prints.
- Preview Orca thumbnails and rename or delete local G-code files remotely while keeping the active print file protected.
- Discover Artifex Panel by machine name in slicers over mDNS while remote access is enabled.
- Connect Snapmaker Orca or OrcaSlicer using **Octo/Klipper** to upload or start prints with the existing Artifex Panel address and API key.
- Show the desktop simulator’s active private LAN address in Remote access and accept Moonraker connections there when enabled.
- Enable Moonraker access in Artifex Panel to upload, start, monitor and control prints over a trusted LAN. Remote starts choose the heated bed zone automatically.
- Manage Wi-Fi from Artifex Panel, including scanning, connecting, viewing the current IP address and forgetting saved networks.
- Hold **Standby now** in Settings → Standby or choose an idle timeout of 5, 15, 30 or 60 minutes. Idle standby is off by default.
- Set Auto standby defaults for new prints and choose a countdown from 15 seconds to 5 minutes. Defaults are off and 30 seconds.
- Enable Auto standby for a single print from the preview. After cooldown and a cancellable countdown, the printer turns off peripherals and the backlight. Tap to wake.
- Drag the 3D bed mesh to rotate and tilt it, with a front-edge marker and a reset button.
- Slide across the Move screen’s step distances or hold speeds to preview a value and release to select it.
- Switch between Step and Hold below the coordinates in Move. Hold supports continuous multi-axis jogging at four speed levels with a controller watchdog.
- Jog X, Y and Z together with simultaneous touches on Artifex Panel. Each direction accepts one pending repeat and stale taps expire.
- Set enclosure brightness in Artifex Panel’s Hardware settings and restore it on reconnect.
- See the connected controller’s firmware version below Panel build in System settings.

- Stage signed controller firmware over ADB and confirm installation or recovery in Artifex Panel.
- Turn the printer’s startup video and sound on or off in Artifex Panel settings.
- Install Artifex Panel alongside Artifex with optional Home support, controller handover, idle reconnect, USB access and enclosure lighting. Controls stay locked without a clear versioned fault report.
- Read measured bed heights from the controller before or after saving an automatic leveling run.
- Try the Files-first Artifex Panel FDM prototype with Orca thumbnails, print controls, step jogging, filament handling, heated leveling and automatic nozzle calibration. Simulator and controller builds are separate.
- Benchmark G-code previews and job preparation.
- Install Artifex alongside the stock touchscreen app on the Snapmaker Artisan A400.
- Manage local and USB files, start jobs and monitor 3D printing, laser and CNC workflows.
- Follow guided bed leveling, nozzle calibration and tool setup.
- Connect through Luban or send print files from Snapmaker Orca.
- Install signed touchscreen and controller updates from GitHub or USB. When updating both, confirm the controller update after the touchscreen restarts.
- Explore the touchscreen in a simulator without connecting a machine.
- Jog, set work zero, adjust laser focus and trace a file boundary with the tool off during CNC and laser setup.
- Review third-party machining files with missing toolhead or rotary declarations. Check clearance explicitly for flat work with a rotary module attached.
- Unlock supported lasers, aim with a timed weak beam, calibrate 1.6 W focus and use the 10 W camera to measure stock thickness.
- Engrave a camera target and save calibration for each camera.
- Review interrupted flat CNC and laser jobs before resuming from a verified Artifex controller checkpoint.
- Get setup prompts for new laser and CNC toolheads and rotary configurations, and handle print interruptions from Home.
- Export recent controller and touchscreen diagnostics to USB and clear cached diagnostics.
- Reset controller and touchscreen settings across tool types, including saved Wi-Fi networks and trusted clients.
- Send laser and CNC jobs from Luban and confirm starts and resumes on the touchscreen. Use Luban for camera capture, calibration and 10 W thickness measurement.
- Detect controller recovery mode at startup. Restore, reinstall or roll back controller firmware from verified USB media with explicit confirmation.
- Estimate missing file details from G-code moves, including duration, travel, heater targets and laser power. A final homing move preserves the estimate. Estimated travel is for preview only.
- Remember Basic or Advanced origin setup across flat CNC and laser jobs. Show the preferred method first in manual CNC tool setup.

### Changed

- Move the repository to `timwedde/artifex` and the panel to `artifex-panel/`. Install the updated app manually before using signed updates from the new repository.

- Rename Snapmaker Reloaded to Artifex and Artisan Panel to Artifex Panel. Both Android apps keep their existing package IDs.

- Increase the hold time for multi-select in Artifex Panel’s Files view from 420 to 800 ms to reduce accidental selections.
- Make Print history cards more compact on mobile (`≤ 540px`) and display the filament material inline next to the gram estimate.
- Hide the web dashboard’s Filament and Move tabs while a print is active (showing `Print · History · Settings`), switch phone screens (`≤ 540px`) to a fixed single-row bottom hardware dock with icons, and fix header title truncation on medium-width screens like iPad Mini.
- Match Rune’s active-print status indicator (`● PRINTING · INNER BED` in phase accent color without a divider), horizontal Auto standby Print Options card/rocker, and `[Z offset, Pause, Stop]` button order in the web dashboard.
- Replace layout-shifting error, connection, and upload banners in the web dashboard with floating bottom-right OLED toasts (visible across all tabs for uploads), a header `Reconnecting…` status pill, and in-place OLED status badges.
- Align the web dashboard’s Saved bed mesh view with the Rune touchscreen: side-by-side Heights and interactive draggable 3D surface views (with Front marker and Reset view), Range/Lowest/Highest OLED stats, and non-selectable height cells.
- Require holding the Pause button to pause an active print on both the Rune touchscreen and web dashboard, matching Stop.
- Align remaining and estimated finish times across the Rune touchscreen and web dashboard using a single shared progress-weighted blend of slicer estimate and live print pace.
- Tune Live Z offset, nozzle/bed temperatures, and Auto standby directly from the web dashboard’s active print view using Rune-matched in-place modals without switching tabs.
- Auto-refresh the web dashboard’s Files and Print history views live over WebSocket (`files_revision` and print state updates) and on window focus, removing the manual Refresh buttons.
- Automatically pre-select Inner bed or Whole bed on the Rune touchscreen from first-layer contact when selecting a G-code file, while preserving manual overrides.
- Add hold-and-swipe selection (preview while dragging, commit on release) to the web dashboard’s Step/Hold, jog step, hold speed, Live Z step, and Enclosure light selectors.
- Add a Heated Bed target strip to the Rune Filament screen, lock nozzle switching while a switch is in progress, clamp step jogs to remaining travel distance (`0..400 mm`) on both the touchscreen and web UI, and stream smooth continuous Hold-mode jogging over WebSocket.
- Align the Artifex Panel web dashboard with the Rune touchscreen UI: 5-tab dock (`Files`, `Filament`, `Move`, `History`, `Settings`), `IBM Plex Mono`, hold-to-act controls for Print, Stop, Delete, Home and Reprint, square XY/Z jog pad, dual-nozzle Filament screen, Settings rows for Enclosure light, Auto standby and Bed mesh, and 3-stop diverging bed mesh heatmap.
- Artifex Panel builds now use Node.js and npm to bundle the dashboard into the simulator and APK.
- Generate 32-character hexadecimal API keys for Home Assistant’s Moonraker integration. Existing keys stay valid until regenerated.
- Shortened the Standby now button’s prompt to “Hold”.
- Simplified Standby settings to match the other settings pages.
- Print options glide into the preview. Tap or drag the Auto standby switch to select on release, and tap the animated standby indicator to cancel.
- Hold to start standalone Z offset calibration and release early to cancel the gesture.
- Calibration Save buttons expand into the progress strip. Both Z calibration workflows omit the cancel button during measurement and show Save and Discard once both nozzles are measured.
- Artifex Panel opens the saved mesh from memory, keeps results visible while saving and removes repeated temperatures from the probing grid.
- Offer 20, 30 and 40 mm/s for Z jogging, default to 40 mm/s and start Hold at 50%. The matching controller supports Hold down to 2 mm/s.
- Disable the opposite Step direction on each axis while its moves are queued or running.
- Store panel preferences privately from boot and sync each save to disk. Existing installations start with defaults.
- Remove older staged controller bundles after a verified update.
- Remove the duplicate Calibration tab from Settings. Grid and bed temperature remain adjustable in leveling setup.
- Tap or slide across the theme and XY and Z jog speed selectors to preview a choice, then release to apply it.
- Tap or drag the enclosure light selector and release to apply the brightness.

- Start Artifex Panel with the inner bed selected.
- Align Home with the step selector and show coordinates beside the jog pads.
- Start manual jogs on touch-down and shorten the controller’s initial planning delay for jogs.

- Retain each Artifex Panel tab’s layout and file scroll position across switches. Refresh controls from current printer state on return.
- Pre-render Artifex Panel tabs while idle and reuse their graphics on return, refreshing live controls before display.
- Speed up scrolling and reduce drawing work for keypads and controls in Artifex Panel.
- Keep Artifex Panel responsive while renaming or deleting files and saving settings. Renamed files stay selected after the folder refreshes.
- Scale oversized G-code previews to the panel before uploading them to the GPU.
- Browse large folders in Artifex Panel while storage checks run in the background. Thumbnails load as you scroll, including past the first 128 files.
- Reuse the initial G-code preview, load folder counts in the background and batch thumbnail refreshes in Artifex Panel.
- Slide cached dialogs and keyboards over live content and restore spring timing to Settings. Cancel holds when touch leaves a control or the panel loses focus.

- Crossfade cached Settings screens in Artifex Panel and redraw only changed controls between transitions. Main tabs remain instant.
- Redesign Artifex Panel with a tactile animated bright/dark keycap interface, file thumbnail grid with long-press rename and batch delete, hold-to-act print/stop/home controls, unified single/dual nozzle print controls, persisted categorized settings and an on-screen keyboard.
- Choose jog speeds independently in Artifex Panel, with defaults of 120 mm/s for XY and 60 mm/s for Z. The controller checks idle state at dispatch, removing the wait for the next heartbeat. Manual Z jogging can reach 80 mm/s without changing print limits.
- Swap Artifex Panel’s Y jog buttons so up moves the bed away from you and down moves it toward you.
- Artifex Panel automatically measures both nozzle Z offsets after saving a heated bed mesh. Standalone Z calibration remains available.
- Extend dual-nozzle bed leveling to X3–372 and Y3–390 mm. Run leveling and save to use the wider mesh. Z calibration follows the saved grid’s center sample.
- Check for jog readiness during hardware verification and respond to cancellation while waiting for the bed to heat.
- Enlarge Artifex Panel navigation, show USB only when available, and simplify the file list, print and filament controls. The largest jog step is now 100 mm.
- Turn off the startup video and sound by default on fresh Artifex Panel installs. Updates preserve your preference.

- Start Artifex Panel during Android Direct Boot and load local G-code as soon as storage mounts.
- Prepare prints faster with parallel G-code validation. Skip comments and blank lines when sending commands and calculating print progress.
- Remove the experimental rendering benchmarks from Artifex Panel.
- Use OpenGL ES 3.0 for Artifex Panel’s interactive controls on the touchscreen.
- Open Home on first boot. Set the machine name and Wi-Fi network in Settings.
- Removed the FDM first-use guide. Filament loading and calibration remain available separately.
- Leave FDM Control immediately while the nozzles and bed turn off in the background.
- Reduced touchscreen APK size and runtime memory footprint by replacing heavy HTTP/crypto libraries with lightweight implementations, normalizing oversized vector drawables, and optimizing UI recomposition and G-code/SACP hot paths.
- Improved touchscreen UI responsiveness by shipping an ART baseline profile, replacing the animated Home background with a static cached render, pre-rendering heavy static illustrations as lossless WebP, moving button press feedback to the draw phase, and tightening root and keyboard recomposition scopes.

### Fixed

- Show each bed mesh height to three decimal places on the web dashboard, including 9×9 grids and narrow screens.

- Show the most recently modified G-code file at the top left of Artifex Panel’s Local and USB grids, with folders after files.
- Keep each axis at its full configured speed during multi-axis hold jogging (including independent XY and Z speeds) instead of dividing speed across axes or throttling XY down to Z.
- Allow step-mode jogging (on both the touchscreen and web dashboard) and web hold-mode jogging to travel across the controller’s full homed soft-endstop range (including negative X/Y home offsets) instead of clamping at `0..400 mm`.
- Decode controller fault notifications and inventories into readable messages (e.g., `Left nozzle heating fault`), allow dismissing latched fault dialogs without looping back open, and add **Hold to restart controller** / **Hold to discard saved recovery** actions directly in the dialog.
- Poll Android Wi-Fi status in the background when remote access is enabled so the web dashboard’s Settings → Wi-Fi view shows the connected SSID and IP even before Settings is opened on the touchscreen.

- Correct the web dashboard printer illustration with a square bed and matching tower mounts.
- Skip the dashboard login form while restoring a browser or Orca session.
- Sign in automatically with Orca’s saved printer key and prevent duplicate API headers from rejecting dashboard sign-in and uploads.
- Keep the Standby now button’s Done state visible for the same duration as Print and Stop before blanking the screen.
- Keep Hold jogs moving smoothly by allowing for input shaping and braking in the controller’s motion queue.
- Dim Home all axes for the entire homing move without flashing it during jogs.
- Restore enclosure brightness after the controller update report closes.
- Trigger hold actions when the sweep fills at 550 ms, then show a checkmark and DONE for 400 ms. Releasing early still cancels the action.
- Keep the file preview and controls in place while the next G-code file loads. Printing stays locked until the selection is ready.
- Make hold progress visible on dark buttons, including Home after homing.
- Keep Home visually steady while jogging and block homing until motion finishes.
- Show sample jobs in the desktop simulator when the default Gcode folder is empty.

- Disable View mesh when the controller has no saved mesh.
- Center the knob in Artifex Panel’s startup video switch.

- Open refreshed folders at the top even when the previous selection moved to the end of the list.
- Keep the panel running when large character sets need additional font textures.
- Draw Artifex Panel borders and shadows once per edge, reducing page-switch delays and overly dark dialog shadows.
- Stop G-code preparation when cancelled in Artifex Panel, check for cancellation before starting the printer and serve print batches faster.
- Fix Print Again dropping the start request after a completed, stopped or failed print in Artifex Panel.
- Fix Artifex Panel restarting when navigating tabs and settings on the printer.
- Reopen a running Artifex Panel without prompting for controller takeover and rebuild the silent boot animation without stale files.
- Restore Android rendering surfaces cleanly and skip display updates when the panel is unchanged.
- Turn off the left nozzle and bed after leveling, leave heaters alone during Z calibration, and show the reported bed target.
- Retry idle telemetry failures and replace stale print or calibration readings with a disconnect notice.
- Allow up to 30 minutes for print resume to reheat, clear cancelled preparation requests, and stage USB prints during Direct Boot.
- Make Artifex Panel selectable as Home on the Artisan touchscreen without enabling a hidden component.
- Keep the latest file selection while previews load and handle controller events during print preparation.
- Require fresh measurements from both nozzles before saving automatic Z calibration and report toolhead communication failures.
- Prevent failed or interrupted automatic leveling runs from saving incomplete grids.
- Fix Snapmaker Orca uploads disconnecting after a successful OctoPrint connection test.
- Turn on the enclosure lights at full brightness when the touchscreen starts.
- Support original Artisan controllers for machining setup, camera and thickness workflows, laser unlock and factory reset. Guarded aiming, automatic 1.6 W test burns and machining recovery require Artifex controller firmware.
- Preserve the status byte in controller responses about the current G-code file.
- Match CAN replies by module, bus and command so simultaneous responses stay separate.
- Keep laser door detection enabled and offer a checked controller restart after a flame alarm.
- Check for existing faults on connection to an Artifex controller. Older controllers still report new faults as they occur.
- Turn off nozzle and bed heating when leaving idle 3D printing controls.
- Allow a manual recovery retry after the controller refuses to start because of filament runout or an open door.
- Warn about long dual-extruder retractions inferred from moves when slicer headers omit them.
