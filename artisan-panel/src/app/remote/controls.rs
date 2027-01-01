use super::*;
use crate::{machine, service::Control};

impl State {
    pub(in crate::app) fn controls_ready(&self) -> bool {
        self.status.ready()
            && self.local_available()
            && matches!(
                self.status.phase,
                Phase::Idle | Phase::Heating | Phase::Printing | Phase::Paused
            )
            && !self.print_options
            && self.selector_preview.is_none()
            && self.pending_light.is_none()
            && !self.homing
    }

    pub(super) fn control(
        &mut self,
        operation: Control,
        issued: Instant,
        phase: Phase,
    ) -> Result<Option<Command>, &'static str> {
        use Phase::*;
        let s = &self.status;
        if s.phase != phase || issued.elapsed() >= Duration::from_secs(2) {
            return Err("Printer state changed or command expired");
        }
        if matches!(operation, Control::WakeNow {}) {
            if s.phase == Standby && s.connected && !s.busy && s.error.is_none() && self.error.is_none() {
                self.idle_input();
                return Ok(Some(Command::Wake));
            }
            return Err("Printer is not in standby");
        }
        if !self.controls_ready() {
            return Err("Printer state changed or command expired");
        }
        let command = match operation {
            Control::Home {} if phase == Idle => Command::Home,
            Control::Jog { axis, mm } if phase == Idle => {
                let xyz = s.xyz.ok_or("Home before moving")?;
                let expires = issued + JOG_EXPIRY;
                if Instant::now() >= expires {
                    return Err("Jog expired");
                }
                let index = axis as usize;
                let current = xyz[index];
                let next = current + mm;
                let in_range = (-0.06..=400.06).contains(&next)
                    || (current < 0. && mm > 0. && next <= 400.06)
                    || (current > 400. && mm < 0. && next >= -0.06);
                let valid_step = machine::JOG_STEPS.contains(&mm.abs())
                    || (mm.abs() >= 0.05
                        && mm.abs() <= 100.
                        && (next.abs() < 0.06 || (next - 400.).abs() < 0.06));
                if !in_range || !valid_step {
                    return Err("Invalid step or outside travel range");
                }
                let clamped = if current > 0. && next < 0. {
                    -current
                } else if current < 400. && next > 400. {
                    400. - current
                } else {
                    mm
                };
                let mut delta = [0.; 3];
                delta[index] = clamped;
                Command::Jog {
                    delta,
                    expires,
                    speed: machine::jog_speed(delta, self.jog_speed),
                }
            }
            Control::Switch { tool } if phase == Idle && tool < 2 => {
                if s.xyz.is_none() {
                    return Err("Home before switching nozzles");
                }
                if s.tool == tool {
                    return Err("Nozzle is already active");
                }
                Command::Switch(tool)
            }
            Control::Target { heater, celsius } if matches!(phase, Idle | Printing | Paused) => {
                if machine::temperature_limit(heater, s.whole).is_none_or(|max| celsius > max) {
                    return Err("Invalid heater or temperature");
                }
                Command::Target { heater, celsius }
            }
            Control::Feed { tool, unload } if matches!(phase, Idle | Paused) => {
                if !s.can_feed(tool) {
                    return Err("Wait for the active nozzle to stabilize above 180 °C");
                }
                Command::Feed { tool, unload }
            }
            Control::LiveZ { tool, delta } if matches!(phase, Printing | Paused) => {
                if tool >= 2 || tool != s.tool || !machine::Z_STEPS.contains(&delta.abs()) {
                    return Err("Invalid Z step or inactive nozzle");
                }
                let mm = ((s.offsets[tool] + delta) * 100.).round() / 100.;
                if !(-0.5..=0.5).contains(&mm) {
                    return Err("Live Z limit reached");
                }
                Command::LiveZ { tool, mm }
            }
            Control::Light { brightness }
                if s.has_light && brightness <= 100 && brightness.is_multiple_of(20) =>
            {
                Command::Light(brightness)
            }
            Control::AutoStandby { enabled }
                if matches!(phase, Heating | Printing | Paused) && self.print_active =>
            {
                if enabled {
                    self.auto_standby = true;
                } else {
                    self.cancel_standby();
                }
                return Ok(None);
            }
            Control::MachineName { name } => {
                let trimmed = name.trim();
                if trimmed.is_empty()
                    || trimmed.chars().count() > 32
                    || trimmed.chars().any(char::is_control)
                {
                    return Err("Invalid machine name");
                }
                self.machine_name = trimmed.to_owned();
                self.save_settings();
                self.idle_input();
                return Ok(None);
            }
            Control::PanelTheme { dark } => {
                self.dark = dark;
                self.save_settings();
                self.idle_input();
                return Ok(None);
            }
            Control::JogSpeed { group, speed } => {
                if group >= 2 || !machine::JOG_SPEEDS[group].contains(&speed) {
                    return Err("Invalid jog speed");
                }
                self.set_jog_speed(group, speed);
                self.idle_input();
                return Ok(None);
            }
            Control::IdleTimeout { minutes } => {
                if !crate::settings::IDLE_MINUTES.contains(&minutes) {
                    return Err("Invalid idle timeout");
                }
                self.idle_minutes = minutes;
                self.idle_deadline = None;
                self.save_settings();
                self.idle_input();
                return Ok(None);
            }
            Control::StandbyDefault { enabled } => {
                self.standby_default = enabled;
                self.save_settings();
                self.idle_input();
                return Ok(None);
            }
            Control::StandbyDelay { seconds } => {
                if !crate::settings::STANDBY_DELAYS.contains(&seconds) {
                    return Err("Invalid standby delay");
                }
                self.standby_delay = seconds;
                self.save_settings();
                self.idle_input();
                return Ok(None);
            }
            Control::StandbyNow {} if phase == Idle && self.can_standby_now() => {
                Command::EnterStandby
            }
            Control::StartupVideo { enabled } => {
                #[cfg(all(target_os = "android", feature = "machine"))]
                {
                    let current =
                        crate::boot_video::enabled().map_err(|_| "Startup video unavailable")?;
                    if current != enabled {
                        crate::boot_video::toggle().map_err(|_| "Startup video unavailable")?;
                    }
                    self.idle_input();
                    return Ok(None);
                }
                #[cfg(not(all(target_os = "android", feature = "machine")))]
                {
                    let _ = enabled;
                    return Err("Startup video is only available on printer hardware");
                }
            }
            _ => return Err("Control unavailable in the current printer state"),
        };
        self.idle_input();
        Ok(Some(command))
    }
}

#[cfg(all(test, not(feature = "machine")))]
#[test]
fn controls_recheck_live_interlocks_and_never_replay_motion() {
    use crate::service::Axis;
    use Control::*;
    use Phase::*;
    let mut panel = State::new();
    let send = |s: &mut State, op| s.control(op, Instant::now(), s.status.phase);
    let jog = || Jog {
        axis: Axis::Z,
        mm: 10.,
    };
    let feed = || Feed {
        tool: 0,
        unload: false,
    };
    let bed = || Target {
        heater: 2,
        celsius: 100,
    };
    assert!(send(&mut panel, jog()).is_err());
    panel.status.xyz = Some([40.; 3]);
    panel.status.actual[0] = 192.;
    panel.status.targets[0] = 200;
    assert!(send(&mut panel, feed()).is_err());
    panel.status.actual[0] = 200.;
    panel.modal = Some(Modal::Temperature(0));
    for op in [bed(), jog(), feed()] {
        assert!(send(&mut panel, op).is_err());
    }
    panel.modal = None;
    assert!(
        panel
            .control(jog(), Instant::now() - JOG_EXPIRY, Idle)
            .is_err()
    );
    panel.status.xyz = Some([395.; 3]);
    assert!(send(&mut panel, jog()).is_err());
    panel.status.xyz = Some([-30.6, 403.4, 385.0]);
    assert!(
        send(
            &mut panel,
            Jog {
                axis: Axis::X,
                mm: 10.,
            }
        )
        .is_ok()
    );
    assert!(
        send(
            &mut panel,
            Jog {
                axis: Axis::X,
                mm: -10.,
            }
        )
        .is_err()
    );
    assert!(
        send(
            &mut panel,
            Jog {
                axis: Axis::Y,
                mm: -10.,
            }
        )
        .is_ok()
    );
    assert!(
        send(
            &mut panel,
            Jog {
                axis: Axis::Y,
                mm: 10.,
            }
        )
        .is_err()
    );
    panel.status.xyz = Some([4.6, 403.4, 395.0]);
    assert!(
        send(
            &mut panel,
            Jog {
                axis: Axis::X,
                mm: -4.6,
            }
        )
        .is_ok()
    );
    assert!(
        send(
            &mut panel,
            Jog {
                axis: Axis::Z,
                mm: 5.0,
            }
        )
        .is_ok()
    );
    assert!(
        send(
            &mut panel,
            Jog {
                axis: Axis::Z,
                mm: 10.0,
            }
        )
        .is_err()
    );
    panel.status.xyz = Some([40.; 3]);
    panel.idle_deadline = Some(Instant::now());
    assert!(matches!(
        send(&mut panel, jog()),
        Ok(Some(Command::Jog {
            delta: [0., 0., 10.],
            ..
        }))
    ));
    assert!(panel.idle_deadline.is_none());
    panel.status.phase = Printing;
    assert!(send(&mut panel, jog()).is_err());
    assert!(send(&mut panel, feed()).is_err());
    panel.status.whole = true;
    assert!(send(&mut panel, bed()).is_err());
    panel.status.whole = false;
    assert!(send(&mut panel, bed()).is_ok());
    panel.status.phase = Paused;
    assert!(send(&mut panel, feed()).is_ok());
    panel.status.tool = 1;
    assert!(send(&mut panel, feed()).is_err());
    let raise = |tool| LiveZ { tool, delta: 0.02 };
    assert!(send(&mut panel, raise(0)).is_err());
    panel.status.offsets[1] = 0.50;
    assert!(send(&mut panel, raise(1)).is_err());
    panel.status.offsets[1] = 0.48;
    assert!(matches!(
        send(&mut panel, raise(1)),
        Ok(Some(Command::LiveZ { tool: 1, mm: 0.5 }))
    ));
}
