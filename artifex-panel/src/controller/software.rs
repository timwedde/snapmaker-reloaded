//! All installation decisions run on the UART owner. Network, USB and APK
//! preparation run off-thread so heartbeat, fault and temperature polling continue.
use super::{Session, SessionEnd, update};
use crate::{
    firmware::{
        Package, Update, platform,
        release::{self, Offer, Source, Staged},
    },
    flash::Product,
    machine::Status,
};
use serde_json::json;
use std::{
    fs,
    path::PathBuf,
    thread::{self, JoinHandle},
    time::Duration,
};

#[derive(Debug)]
pub enum Action {
    Startup,
    Online,
    Usb,
    Adb,
    ToggleStartup,
    Stage {
        offer: Offer,
        panel: bool,
        controller: bool,
    },
}

enum Task {
    Check(JoinHandle<Result<Offer, String>>, bool),
    Stage(JoinHandle<Result<Staged, String>>, Product),
}

#[derive(Default)]
pub(super) struct Manager {
    task: Option<Task>,
    reviewed: Option<Package>,
    resume: bool,
}

fn startup() -> PathBuf {
    release::workdir().join("check-on-startup")
}
fn next_controller() -> PathBuf {
    release::workdir().join("next-controller")
}
fn code() -> Result<i64, String> {
    platform::call(json!({"action":"code"}))?
        .parse()
        .map_err(|_| "Unknown Android version code".into())
}

impl Manager {
    // No normal machine commands may race a committed Android session, even
    // when the process was killed before the installer callback arrived.
    pub(super) fn reconcile(
        &mut self,
        publish: &dyn Fn(&Status),
    ) -> Result<Option<Update>, String> {
        if !cfg!(target_os = "android") {
            return Ok(None);
        }
        loop {
            match platform::call(json!({"action":"status"}))?.as_str() {
                "idle" => return Ok(None),
                "installing" => {
                    publish(&Status {
                        busy: true,
                        update: Some(Update::Working("Installing Panel…")),
                        ..Status::default()
                    });
                    thread::sleep(Duration::from_secs(1));
                }
                "installed" => {
                    self.resume = next_controller().is_dir();
                    if self.resume {
                        return Ok(None);
                    }
                    platform::call(json!({"action":"clear"}))?;
                    return Ok(Some(Update::Report(format!(
                        "Artifex Panel {} installed.",
                        env!("CARGO_PKG_VERSION")
                    ))));
                }
                _ => {
                    self.close();
                    platform::call(json!({"action":"clear"}))?;
                    return Ok(Some(Update::Report(
                        "Panel installation failed or was interrupted. Check for updates again."
                            .into(),
                    )));
                }
            }
        }
    }

    pub(super) fn connected(&mut self, s: &mut Session) {
        s.status.startup_updates = startup().exists();
        s.status.checking = matches!(self.task, Some(Task::Check(..)));
        if self.resume {
            let result = self.resume_controller(s);
            if let Err(message) = result {
                s.status.update = Some(Update::Report(format!(
                    "Panel installed. Controller not updated: {message}"
                )));
            }
        }
    }

    fn resume_controller(&mut self, s: &mut Session) -> Result<(), String> {
        let dir = next_controller();
        let package = Package::load(&dir)?;
        let product = update::preflight(s)?;
        if !package.matches_panel(code()?)
            || fs::read(dir.join("serial")).map_err(|e| e.to_string())?
                != product.serial.to_le_bytes()
        {
            return Err("Panel or controller identity changed. Check for updates again.".into());
        }
        self.review(s, package, product);
        Ok(())
    }

    pub(super) fn close(&mut self) {
        self.reviewed = None;
        if self.resume {
            self.resume = false;
            let _ = platform::call(json!({"action":"clear"}));
        }
        let _ = fs::remove_dir_all(next_controller());
    }

    fn review(&mut self, s: &mut Session, package: Package, product: Product) {
        s.status.update = Some(package.review(product));
        self.reviewed = Some(package);
    }

    pub(super) fn install_controller(&mut self, s: &mut Session) -> Result<SessionEnd, String> {
        let package = self.reviewed.take().ok_or("Review the controller again")?;
        let result = update::begin(s, &package);
        self.close();
        s.status.offer = None;
        result
    }

    pub(super) fn action(&mut self, s: &mut Session, action: Action) -> Result<(), String> {
        if s.status.read_only || s.uncertain {
            return Err("Idle printer required".into());
        }
        match (&s.status.update, action) {
            (None, Action::ToggleStartup) => {
                if s.status.startup_updates {
                    fs::remove_file(startup()).map_err(|e| e.to_string())?;
                } else {
                    fs::create_dir_all(release::workdir()).map_err(|e| e.to_string())?;
                    fs::write(startup(), []).map_err(|e| e.to_string())?;
                }
                s.status.startup_updates = !s.status.startup_updates;
            }
            (None, Action::Adb) if self.task.is_none() => {
                let package = Package::load(&update::staging())?;
                let product = update::preflight(s)?;
                self.review(s, package, product);
            }
            (None, source @ (Action::Online | Action::Usb | Action::Startup))
                if self.task.is_none() =>
            {
                let background = matches!(source, Action::Startup);
                if background && !s.status.startup_updates {
                    return Ok(());
                }
                self.check(s, matches!(source, Action::Usb), background)?;
                s.status.checking = true;
                s.status.check_error = None;
                s.status.offer = None;
            }
            (
                None,
                Action::Stage {
                    offer,
                    panel,
                    controller,
                },
            ) if self.task.is_none() && s.status.offer.as_ref() == Some(&offer) => {
                if !(panel || controller)
                    || (panel && !offer.panel)
                    || (controller && !offer.controller)
                {
                    return Err("Check for updates again.".into());
                }
                let mut selected = offer;
                selected.panel = panel;
                selected.controller = controller;
                let product = update::preflight(s)?;
                if product.version != selected.installed {
                    return Err("Controller changed. Check again.".into());
                }
                self.task = Some(Task::Stage(
                    thread::spawn(move || selected.stage()),
                    product,
                ));
                s.status.update = Some(Update::Working("Preparing and verifying update…"));
            }
            _ => return Err("Check for updates again.".into()),
        }
        Ok(())
    }

    fn check(&mut self, s: &Session, usb: bool, background: bool) -> Result<(), String> {
        let current = s
            .status
            .firmware
            .clone()
            .ok_or("Controller version unavailable")?;
        self.task = Some(Task::Check(
            thread::spawn(move || {
                let source = if usb { release::usb()? } else { Source::GitHub };
                release::check(source, current, code()?)
            }),
            background,
        ));
        Ok(())
    }

    fn finish_stage(
        &mut self,
        s: &mut Session,
        mut staged: Staged,
        expected: Product,
    ) -> Result<bool, String> {
        if let Some(id) = staged.session {
            if let Some(package) = &staged.controller {
                package
                    .journal(&next_controller(), expected.serial)
                    .map_err(|e| e.to_string())?;
            }
            if update::preflight(s)? != expected {
                return Err("Controller changed. Check again.".into());
            }
            platform::call(json!({"action":"commit","id":id}))?;
            staged.session = None;
            return Ok(true);
        }
        let product = update::preflight(s)?;
        if product != expected {
            return Err("Controller changed. Check again.".into());
        }
        self.review(
            s,
            staged
                .controller
                .take()
                .ok_or("Missing controller bundle")?,
            product,
        );
        Ok(false)
    }

    // True transfers ownership to Android until the install is reconciled.
    pub(super) fn tick(&mut self, s: &mut Session) -> bool {
        match &self.task {
            Some(Task::Check(job, _)) if job.is_finished() => {}
            Some(Task::Stage(job, _)) if job.is_finished() => {}
            _ => return false,
        }
        match self.task.take().unwrap() {
            Task::Check(job, background) => {
                let result = job
                    .join()
                    .unwrap_or_else(|_| Err("Release check failed".into()));
                s.status.checking = false;
                match result {
                    Ok(offer) if s.status.firmware.as_ref() == Some(&offer.installed) => {
                        s.status.offer = Some(offer);
                    }
                    _ if background => {}
                    Ok(_) => s.status.check_error = Some("Controller changed. Check again.".into()),
                    Err(message) => s.status.check_error = Some(message),
                }
            }
            Task::Stage(job, expected) => {
                if !matches!(s.status.update, Some(Update::Working(_))) {
                    return false;
                }
                match job
                    .join()
                    .unwrap_or_else(|_| Err("Update preparation failed".into()))
                    .and_then(|staged| self.finish_stage(s, staged, expected))
                {
                    Ok(true) => return true,
                    Ok(false) => {}
                    Err(message) => {
                        self.close();
                        s.status.update = Some(Update::Report(message));
                    }
                }
            }
        }
        s.publish();
        false
    }
}
