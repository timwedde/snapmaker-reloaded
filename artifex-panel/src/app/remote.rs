use super::*;
use crate::service::{Action, Request, Snapshot};

mod controls;

impl State {
    #[cfg(all(feature = "machine", target_os = "android"))]
    pub(crate) fn discovery_name(&self) -> &str {
        if self.service.endpoint.is_some() {
            &self.machine_name
        } else {
            ""
        }
    }

    pub fn toggle_remote(&mut self) {
        if self.remote_enabled {
            self.remote_enabled = false;
            self.reveal_key_until = None;
            self.respond_pair(false);
            self.service.disable();
        } else if self.remote_key.is_empty() {
            return self.rotate_key();
        } else {
            self.remote_enabled = true;
        }
        self.save_settings();
    }

    pub fn toggle_key_visibility(&mut self) {
        self.reveal_key_until = self
            .reveal_key_until
            .is_none()
            .then(|| Instant::now() + Duration::from_secs(60));
    }

    pub(super) fn rotate_key(&mut self) {
        let Ok(key) = settings::new_remote_key() else {
            self.error = Some("Unable to generate a secure API key".into());
            return;
        };
        self.service.disable();
        self.remote_key = key;
        self.remote_enabled = true;
        self.reveal_key_until = None;
        self.save_settings();
    }

    #[cfg(all(target_os = "android", feature = "machine"))]
    fn startup_video() -> Option<bool> {
        crate::boot_video::enabled().ok()
    }

    #[cfg(not(all(target_os = "android", feature = "machine")))]
    fn startup_video() -> Option<bool> {
        None
    }

    fn snapshot(&self) -> Snapshot {
        use Phase::*;
        let filename = if matches!(
            self.status.phase,
            Starting
                | Heating
                | Printing
                | Pausing
                | Paused
                | Resuming
                | Stopping
                | Complete
                | Stopped
                | Failed
        ) {
            self.info
                .as_ref()
                .map(|info| self.dir.join(&info.name).to_string_lossy().into_owned())
                .unwrap_or_default()
        } else {
            String::new()
        };
        Snapshot {
            status: self.status.clone(),
            idle_minutes: self.idle_minutes,
            usb: !filename.is_empty() && self.usb,
            estimated_time: if filename.is_empty() {
                None
            } else {
                self.info.as_ref().and_then(|i| i.seconds)
            },
            filename,
            name: self.machine_name.clone(),
            auto_standby: self.auto_standby,
            controls_ready: self.controls_ready(),
            dark: self.dark,
            jog_speed: self.jog_speed,
            standby_default: self.standby_default,
            standby_delay: self.standby_delay,
            can_standby_now: self.can_standby_now(),
            startup_video: Self::startup_video(),
            wifi_ssid: self
                .wifi
                .status
                .connected
                .as_ref()
                .map(|n| n.ssid.clone())
                .unwrap_or_default(),
            wifi_ip: self.wifi.status.ip.clone(),
            files_revision: self.files_revision,
        }
    }

    pub(super) fn publish_status(&self) {
        if let Some(endpoint) = &self.service.endpoint {
            let previous = endpoint.status.borrow();
            let startup_video = Self::startup_video();
            let can_standby_now = self.can_standby_now();
            let wifi_ssid = self
                .wifi
                .status
                .connected
                .as_ref()
                .map(|n| n.ssid.as_str())
                .unwrap_or("");
            if previous.status == self.status
                && previous.idle_minutes == self.idle_minutes
                && previous.name == self.machine_name
                && previous.auto_standby == self.auto_standby
                && previous.controls_ready == self.controls_ready()
                && previous.dark == self.dark
                && previous.jog_speed == self.jog_speed
                && previous.standby_default == self.standby_default
                && previous.standby_delay == self.standby_delay
                && previous.can_standby_now == can_standby_now
                && previous.startup_video == startup_video
                && previous.wifi_ssid == wifi_ssid
                && previous.wifi_ip == self.wifi.status.ip
                && previous.files_revision == self.files_revision
            {
                return;
            }
            drop(previous);
            endpoint.status.send_replace(self.snapshot());
        }
    }

    pub(super) fn poll_remote(&mut self, tx: &mut Tx) -> bool {
        let mut dirty = false;
        if let Some(prompt) = &self.pair_request {
            let remaining = prompt.expires.saturating_duration_since(Instant::now());
            if remaining.is_zero() || prompt.reply.is_closed() {
                self.respond_pair(false);
                dirty = true;
            } else {
                tx.wake_after(remaining.min(Duration::from_secs(1)));
            }
        }
        if let Some(deadline) = self.reveal_key_until {
            let remaining = deadline.saturating_duration_since(Instant::now());
            if remaining.is_zero()
                || self.page != 4
                || self.settings_cat != 5
                || self.status.phase != Phase::Idle
                || self.standby_seconds.is_some()
            {
                self.reveal_key_until = None;
                dirty = true;
            } else {
                tx.wake_after(remaining);
            }
        }
        // Never replace a live job's metadata or invalidate a local interaction.
        if self.uploaded.is_some()
            && self.idle_for_start()
            && !tx.input_waiting()
            && let Some((dir, path)) = self.uploaded.take()
        {
            self.browse(false, dir);
            self.renamed = Some(path);
            dirty = true;
        }
        if !self.remote_enabled || self.waiting_for_storage {
            return dirty;
        }
        if !cfg!(feature = "machine") {
            let now = Instant::now();
            if self.service.endpoint.is_none() || now >= self.next_ip_check {
                self.next_ip_check = now + Duration::from_secs(5);
                let ip = crate::remote::lan_ip();
                if self.remote_ip != ip {
                    self.service.disable();
                    self.remote_ip = ip;
                    dirty = true;
                }
            }
            tx.wake_after(self.next_ip_check.saturating_duration_since(now));
        }
        let error = if let Some(endpoint) = &self.service.endpoint {
            match endpoint.failure.try_recv() {
                Ok(error) => Some(error),
                Err(mpsc::TryRecvError::Disconnected) => Some("Network worker stopped".into()),
                Err(mpsc::TryRecvError::Empty) => None,
            }
        } else {
            self.service
                .enable(
                    library(false),
                    self.remote_key.clone(),
                    self.snapshot(),
                    self.remote_ip,
                )
                .err()
        };
        if let Some(error) = error {
            self.toggle_remote();
            self.error = Some(format!("Remote access unavailable: {error}"));
            return true;
        }
        // Rune polls before delivering queued touches. Let local input reserve
        // the printer or revoke the key before admitting another request.
        if tx.input_waiting() {
            tx.wake_after(Duration::ZERO);
            return dirty;
        }
        if let Some(endpoint) = &self.service.endpoint
            && let Ok(request) = endpoint.requests.try_recv()
        {
            // At most one command per turn, so local gestures stay responsive.
            tx.wake_after(Duration::ZERO);
            if request.reply.is_closed() {
                return dirty;
            }
            self.handle_remote(request, tx);
            return true;
        }
        dirty
    }

    fn idle_for_start(&self) -> bool {
        self.status.phase == Phase::Idle && self.standby_seconds.is_none() && self.local_available()
    }

    fn local_available(&self) -> bool {
        !self.status.busy
            && !self.changing_files
            && self.status.error.is_none()
            && self.error.is_none()
            && self.hold.is_none()
            && self.completed_hold.is_none()
            && self.modal.is_none()
            && self.osk.is_none()
            && !self.batch_mode
            && self.calibration_page.is_none()
            && self.jogs.is_empty()
            && self.active_jog.is_none()
            && self.continuous.is_none()
            && !self.wifi.status.joining
            && !self.waiting_for_storage
    }

    fn handle_remote(&mut self, request: Request, tx: &mut Tx) {
        use Phase::*;
        let Request {
            action,
            dir,
            reply,
            image,
        } = request;
        if let Action::Pair { code, client } = action {
            if matches!(self.status.phase, Standby | Waking) || self.standby_seconds.is_some() {
                let _ = reply.send(Err("Wake the printer to pair".into()));
                return;
            }
            if let Some(prev) = self.pair_request.take() {
                let _ = prev.reply.send(Err("Superseded by another pairing request".into()));
            }
            self.pair_request = Some(PairPrompt {
                code,
                client,
                expires: Instant::now() + Duration::from_secs(60),
                reply,
            });
            self.play(crate::sound::Sound::PairRequest);
            tx.wake_after(Duration::from_secs(1));
            return;
        }
        if let Action::HoldJog { mask, percent } = action {
            let result = self.remote_hold_jog(mask, percent, tx);
            let _ = reply.send(result.map_err(String::from));
            return;
        }
        if let Action::Uploaded { path } = action {
            self.notify(
                "File received",
                path.file_name()
                    .unwrap_or_default()
                    .to_string_lossy()
                    .into_owned(),
                false,
            );
            self.uploaded = Some((dir, path));
            self.files_revision = self.files_revision.wrapping_add(1);
            self.play(crate::sound::Sound::SlicerUpload);
            let _ = reply.send(Ok(()));
            return;
        }
        if let Action::Edit { entry, destination } = action {
            // Reserve the writer on the panel thread. No job can start from stale
            // rows until the edit completes. Keep a live job's preview intact.
            let active = match self.status.phase {
                Idle if self.idle_for_start() => None,
                Printing | Paused | Heating if !self.changing_files && !self.status.busy => {
                    let Some(job) = self.selected.and_then(|i| self.files.get(i)) else {
                        let _ = reply.send(Err("Print file unavailable".into()));
                        return;
                    };
                    Some(job.path.clone())
                }
                _ => {
                    let _ = reply.send(Err("Printer or file browser is busy".into()));
                    return;
                }
            };
            let refresh = !self.usb && (self.dir == dir || dir.parent() == Some(&self.dir));
            let focus = self
                .selected
                .and_then(|i| self.files.get(i))
                .filter(|f| f.path != entry.path)
                .map(|f| f.path.clone())
                .or_else(|| destination.clone())
                .unwrap_or_else(|| entry.path.clone());
            if self
                .writes
                .send(Write::RemoteEdit {
                    entry,
                    destination,
                    active,
                    reply,
                })
                .is_err()
            {
                return;
            }
            self.changing_files = true;
            if refresh {
                if self.status.phase == Idle {
                    self.reset_files();
                }
                self.uploaded = Some((self.dir.clone(), focus));
            }
            return;
        }
        if !self.status.ready()
            || self.calibration_page.is_some()
            || ((self.status.error.is_some() || self.error.is_some())
                && !matches!(action, Action::Cancel))
        {
            let _ = reply.send(Err("Printer unavailable or busy".into()));
            return;
        }
        let phase = self.status.phase;
        let command = match action {
            Action::Control {
                operation,
                issued,
                phase,
            } => {
                use crate::service::Control::*;
                let detail = match &operation {
                    Home {} => "Home axes",
                    Jog { .. } => "Jog axis",
                    Switch { .. } => "Switch nozzle",
                    Target { .. } => "Set temperature",
                    Feed { unload: true, .. } => "Unload filament",
                    Feed { .. } => "Load filament",
                    LiveZ { .. } => "Adjust Z offset",
                    Light { .. } => "Enclosure light",
                    AutoStandby { .. } => "Auto standby",
                    MachineName { .. } => "Machine name",
                    PanelTheme { .. } => "Panel theme",
                    JogSpeed { .. } => "Jog speed",
                    IdleTimeout { .. } => "Idle timeout",
                    StandbyDefault { .. } => "Standby after printing",
                    StandbyDelay { .. } => "Standby delay",
                    StandbyNow {} => "Enter standby",
                    WakeNow {} => "Wake printer",
                    StartupVideo { .. } => "Startup video",
                };
                let result = match self.control(operation, issued, phase) {
                    Ok(result) => result,
                    Err(e) => {
                        let _ = reply.send(Err(e.into()));
                        return;
                    }
                };
                self.play(crate::sound::Sound::RemoteAction);
                self.notify("Remote command received", detail.into(), false);
                let Some(command) = result else {
                    let _ = reply.send(Ok(()));
                    return;
                };
                command
            }
            Action::Start { path, info, whole } if self.idle_for_start() => {
                self.reset_files();
                self.usb = false;
                self.dir = dir;
                self.whole_bed = whole;
                #[cfg(not(target_os = "android"))]
                self.enter_page(0);
                let revision = info.revision;
                self.files.push(Entry {
                    path: path.clone(),
                    name: info.name.clone(),
                    folder: false,
                    size: revision.0,
                    modified: revision.1,
                    children: None,
                });
                self.selected = Some(0);
                self.set_info(Preview { info, image });
                // Reload the full directory when the user returns to Files.
                self.uploaded = Some((self.dir.clone(), path.clone()));
                Command::Start {
                    path,
                    whole,
                    revision,
                    repeat: false,
                }
            }
            Action::Pause if phase == Printing => Command::Pause,
            Action::Resume if phase == Paused => Command::Resume,
            Action::Cancel
                if matches!(
                    phase,
                    Starting | Heating | Printing | Pausing | Paused | Resuming
                ) =>
            {
                Command::Stop
            }
            _ => {
                let _ = reply.send(Err("Command not allowed in current printer state".into()));
                return;
            }
        };
        let home = matches!(command, Command::Home);
        self.dispatch(command, Some(reply));
        if home {
            self.homing = self.status.busy;
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use tokio::sync::oneshot;

    fn start(state: &mut State) -> oneshot::Receiver<Result<(), String>> {
        let (reply, result) = oneshot::channel();
        state.handle_remote(
            Request {
                action: Action::Start {
                    path: "part.gcode".into(),
                    info: Info {
                        name: "part.gcode".into(),
                        ..Info::default()
                    },
                    whole: true,
                },
                dir: "plate".into(),
                image: None,
                reply,
            },
            &mut Tx::default(),
        );
        result
    }

    #[cfg(not(feature = "machine"))]
    #[test]
    fn immediate_start_supersedes_background_listing_and_preserves_job() {
        let mut panel = State::new();
        panel.standby_default = true;
        panel.calibration_page = Some(CalibrationPage::Setup);
        assert!(start(&mut panel).try_recv().unwrap().is_err());
        panel.calibration_page = None;
        panel.status.read_only = true;
        assert!(start(&mut panel).try_recv().unwrap().is_err());
        panel.status.read_only = false;
        start(&mut panel).try_recv().unwrap().unwrap();
        panel.poll(0., &mut Tx::default());
        let job = panel.snapshot();
        assert_eq!(job.filename, "plate/part.gcode");
        assert!(job.auto_standby && job.status.whole);
        assert_eq!(job.status.phase, Phase::Heating);
        assert!(start(&mut panel).try_recv().unwrap().is_err());
        assert!(panel.snapshot() == job);
    }

    #[cfg(all(unix, not(feature = "machine")))]
    #[tokio::test]
    async fn edits_preserve_paused_jobs_and_reject_file_aliases() {
        let temp = tempfile::tempdir().unwrap();
        let root = temp.path().canonicalize().unwrap();
        let job = root.join("job.gcode");
        std::fs::write(&job, "G28").unwrap();
        std::fs::hard_link(&job, root.join("alias.gcode")).unwrap();
        std::fs::write(root.join("other.gcode"), "G90").unwrap();
        let entries = gcode::entries(&root, std::path::Path::new("")).unwrap();
        let index = |name: &str| entries.iter().position(|e| e.name == name).unwrap();
        let edit = |name: &str| {
            let mut s = State::new();
            s.reset_files();
            s.status.phase = Phase::Paused;
            s.selected = Some(index("job.gcode"));
            s.files = entries.clone();
            let (reply, result) = oneshot::channel();
            s.handle_remote(
                Request {
                    action: Action::Edit {
                        entry: entries[index(name)].clone(),
                        destination: None,
                    },
                    dir: PathBuf::new(),
                    reply,
                    image: None,
                },
                &mut Tx::default(),
            );
            assert_eq!(s.files[s.selected.unwrap()].path, job);
            assert!(s.uploaded.is_some() && s.changing_files);
            (s, result)
        };
        let (_panel, alias) = edit("alias.gcode");
        assert!(alias.await.unwrap().is_err());
        let (_panel, other) = edit("other.gcode");
        other.await.unwrap().unwrap();
        assert!(
            job.exists() && root.join("alias.gcode").exists() && !root.join("other.gcode").exists()
        );
    }

    #[cfg(feature = "machine")]
    #[test]
    fn remote_start_requires_controller_acknowledgement() {
        let (commands, rx) = mpsc::channel();
        let mut panel = State::init(|| {}, commands, Arc::new(Mutex::new(Status::default())));
        panel.status.connected = true;
        *panel.updates.lock().unwrap() = panel.status.clone();
        let mut response = start(&mut panel);
        let Command::Confirm(command, reply) = rx.try_recv().unwrap() else {
            panic!()
        };
        assert!(matches!(
            *command,
            Command::Start {
                whole: true,
                repeat: false,
                ..
            }
        ));
        assert_eq!(
            response.try_recv(),
            Err(oneshot::error::TryRecvError::Empty)
        );
        assert!(start(&mut panel).try_recv().unwrap().is_err());
        assert!(rx.try_recv().is_err());
        reply.send(Err("controller rejected print".into())).unwrap();
        assert!(response.try_recv().unwrap().is_err());
    }
}
