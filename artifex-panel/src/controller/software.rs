//! All installation decisions run on the UART owner. Network, USB and APK
//! preparation run off-thread so heartbeat, fault and temperature polling continue.
use super::{Session, SessionEnd, update};
use crate::{
    firmware::{
        Package, Update, platform,
        release::{self, Offer, Source, Staged},
    },
    flash::Product,
    machine::{Phase, Status},
};
use serde_json::json;
use std::{
    fs,
    path::PathBuf,
    thread::{self, JoinHandle},
    time::{Duration, Instant},
};

#[derive(Debug)]
pub enum Action {
    Open,
    Online,
    Usb,
    Adb,
    Daily,
    Stage { panel: bool, controller: bool },
}

enum Task {
    Check(JoinHandle<Result<Offer, String>>, bool),
    Stage(JoinHandle<Result<Staged, String>>, Product),
}

#[derive(Default)]
pub(super) struct Manager {
    task: Option<Task>,
    reviewed: Option<Package>,
    next_check: Option<Instant>,
    available: bool,
    resume: bool,
}

fn daily() -> PathBuf {
    release::workdir().join("daily")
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
        s.status.daily_updates = daily().exists();
        s.status.update_available = self.available;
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
        self.available = false;
        result
    }

    pub(super) fn action(&mut self, s: &mut Session, action: Action) -> Result<(), String> {
        if s.status.read_only || s.uncertain {
            return Err("Idle printer required".into());
        }
        match (&s.status.update, action) {
            (None, Action::Open) => s.status.update = Some(Update::Menu),
            (Some(Update::Menu), Action::Daily) => {
                if s.status.daily_updates {
                    fs::remove_file(daily()).map_err(|e| e.to_string())?;
                } else {
                    fs::create_dir_all(release::workdir()).map_err(|e| e.to_string())?;
                    fs::File::create(daily())
                        .and_then(|f| f.set_modified(std::time::UNIX_EPOCH))
                        .map_err(|e| e.to_string())?;
                }
                s.status.daily_updates = !s.status.daily_updates;
                self.next_check = None;
            }
            (Some(Update::Menu), Action::Adb) => {
                let package = Package::load(&update::staging())?;
                let product = update::preflight(s)?;
                self.review(s, package, product);
            }
            (Some(Update::Menu), source @ (Action::Online | Action::Usb)) => {
                if self.task.is_some() {
                    return Err("A check is already running. Try again shortly.".into());
                }
                self.check(s, matches!(source, Action::Usb), false)?;
                s.status.update = Some(Update::Working("Checking signed release…"));
            }
            (Some(Update::Offer(offer)), Action::Stage { panel, controller }) => {
                if !(panel || controller)
                    || (panel && !offer.panel)
                    || (controller && !offer.controller)
                {
                    return Err("Check for updates again.".into());
                }
                let mut selected = offer.clone();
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
            None if s.status.daily_updates
                && self.next_check.is_none_or(|t| Instant::now() >= t)
                && s.status.ready()
                && s.status.phase == Phase::Idle
                && s.status.error.is_none() =>
            {
                self.next_check = Some(Instant::now() + Duration::from_secs(3600));
                let due = daily()
                    .metadata()
                    .and_then(|m| m.modified())
                    .ok()
                    .and_then(|t| t.elapsed().ok())
                    .is_none_or(|age| age.as_secs() >= 86400);
                // Failed checks also count, including when no release exists yet.
                if due && self.check(s, false, true).is_ok() {
                    let _ = fs::write(daily(), []);
                }
                return false;
            }
            _ => return false,
        }
        match self.task.take().unwrap() {
            Task::Check(job, background) => {
                let result = job
                    .join()
                    .unwrap_or_else(|_| Err("Release check failed".into()));
                if let Ok(offer) = &result
                    && offer.online()
                {
                    self.available = offer.panel || offer.controller;
                    s.status.update_available = self.available;
                    if !background && s.status.daily_updates {
                        let _ = fs::write(daily(), []);
                    }
                }
                if !background && matches!(s.status.update, Some(Update::Working(_))) {
                    s.status.update =
                        Some(result.map(Update::Offer).unwrap_or_else(Update::Report));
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
