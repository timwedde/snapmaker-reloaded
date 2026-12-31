use super::*;
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use std::thread;

pub(super) struct Action {
    id: u8,
    previous: Phase,
    deadline: Instant,
    accepted: bool,
    early: Option<u8>,
}

fn issue(phase: Phase, code: u8) -> Phase {
    match code {
        8 => Failed,
        4 | 12 | 20 => Stopped,
        22 => Stopping,
        0 => Complete,
        _ if phase == Stopping => Stopping,
        1 | 3 | 16..=19 => Paused,
        21 if matches!(phase, Paused | Resuming) => Printing,
        21 => phase,
        _ => Failed,
    }
}

impl Session<'_> {
    pub(super) fn transition(&mut self, phase: Phase) {
        if let Some(start) = self.running.take() {
            self.elapsed += start.elapsed();
        }
        if phase == Printing {
            self.running = Some(Instant::now())
        }
        self.status.elapsed = self.elapsed.as_secs() as u32;
        self.status.phase = phase;
        if phase != Printing {
            self.status.feedrate = None;
        }
        if let Some(start) = self.job_started {
            self.status.total_elapsed = start.elapsed().as_secs() as u32;
        }

        self.status.cool_and_idle = false;
        if matches!(phase, Complete | Stopped | Failed) {
            if phase == Complete
                && let Some(job) = self.job.as_ref()
            {
                self.progress_at(job.lines());
                self.status.progress = 1.;
            }
            self.job_started = None;
            self.job = None;
            self.pending = None;
        }
        self.publish()
    }

    pub(super) fn progress(&mut self, d: &[u8]) {
        if let [0, a, b, c, d] = d {
            self.progress_at(u32::from_le_bytes([*a, *b, *c, *d]));
        }
    }

    fn progress_at(&mut self, consumed: u32) {
        if let Some(job) = &self.job
            && consumed <= job.lines()
            && job.lines() > 0
        {
            self.status.progress = (consumed as f32 / job.lines() as f32).min(0.99);
            (self.status.current_layer, self.status.filament_used) = job.usage(consumed);
        }
    }

    pub(super) fn pull(&mut self, f: &Frame) -> Result<(), String> {
        if let Some(job) = self.job.as_mut() {
            match job.batch(&f.data) {
                Ok(data) => return self.link.ack(f, &data),
                Err(e) => {
                    self.status.error = Some(e);
                    self.transition(Failed);
                }
            }
        }
        let start = f
            .data
            .get(..4)
            .map_or(0, |v| u32::from_le_bytes(v.try_into().unwrap()));
        let mut reply = vec![1];
        reply.extend(start.to_le_bytes());
        reply.extend(start.wrapping_sub(1).to_le_bytes());
        reply.extend([0, 0]);
        self.link.ack(f, &reply)
    }

    pub(super) fn notification(&mut self, id: u8, data: &[u8]) {
        if self.job.is_none() {
            return;
        }
        let [code] = *data else {
            self.status.error = Some("Malformed job notification".into());
            self.transition(Failed);
            return;
        };
        if id == 1 {
            let phase = issue(self.status.phase, code);
            if !matches!(code, 0 | 1 | 12 | 20 | 21) {
                self.status.error = Some(format!("Print issue {code}"));
            }
            if code != 21 || phase != self.status.phase {
                self.pending = None;
                self.transition(phase);
            }
        } else if let Some(a) = self.pending.as_mut().filter(|a| a.id + 0x11 == id) {
            if a.accepted {
                self.completed(code)
            } else {
                a.early = Some(code)
            }
        }
    }

    fn completed(&mut self, code: u8) {
        let Some(a) = self.pending.take() else { return };
        if code != 0 {
            self.status.error = Some(format!("Print action {} failed ({code})", a.id));
        }
        self.transition(match (a.id, code) {
            (3 | 5, 0) => Printing,
            (4, 0) | (5, 9 | 216..=222 | 227) => Paused,
            (6, 0) => Stopped,
            (6, 11) => Stopping,
            (4 | 6, 9) => a.previous,
            _ => Failed,
        })
    }

    pub(super) fn check_action(&mut self) {
        if self
            .pending
            .as_ref()
            .is_some_and(|p| Instant::now() >= p.deadline)
        {
            self.pending = None;
            self.uncertain = true;
            self.status.error = Some("Print action unconfirmed. Check machine or stop".into());
            self.publish();
        }
    }

    fn dispatch(&mut self, id: u8, data: &[u8], phase: Phase) -> Result<(), String> {
        let previous = self.status.phase;
        self.pending = Some(Action {
            id,
            previous,
            // Resume completes only after the bed and hotends reheat.
            deadline: Instant::now() + Duration::from_secs(if id == 5 { 1800 } else { 180 }),
            accepted: false,
            early: None,
        });
        self.transition(phase);
        let response = self.request(0xac, id, data)?;
        if let Err(e) = accepted(&response) {
            if self.pending.take().is_some() {
                self.transition(if id == 3 { Failed } else { previous });
            }
            return Err(e);
        }
        if let Some(a) = &mut self.pending {
            a.accepted = true;
            if let Some(code) = a.early {
                self.completed(code);
            }
        }
        Ok(())
    }

    fn check_preparation(&mut self) -> Result<(), String> {
        self.safe()?;
        if self.cancelled() || self.stop_requested {
            self.stop_requested = false;
            return Err("Print preparation cancelled".into());
        }
        Ok(())
    }

    pub(super) fn start(
        &mut self,
        path: &Path,
        whole: bool,
        revision: (u64, Option<std::time::SystemTime>),
        repeat: bool,
    ) -> Result<(), String> {
        self.safe()?;
        if self.job.is_some()
            || !self.status.phase.can_start(repeat)
            || self
                .state
                .is_some_and(|(mode, queued, _)| mode != 0 || queued)
        {
            return Err("Idle machine required".into());
        }
        let cancelled = AtomicBool::new(false);
        let job = thread::scope(|scope| -> Result<Job, String> {
            let worker = thread::Builder::new()
                .name("prepare-print".into())
                .spawn_scoped(scope, || {
                    #[cfg(target_os = "android")]
                    let cache =
                        PathBuf::from("/data/user_de/0/dev.snapmaker.artisanpanel.machine/cache");
                    #[cfg(not(target_os = "android"))]
                    let cache = std::env::temp_dir();
                    #[cfg(target_os = "android")]
                    std::fs::create_dir_all(&cache).map_err(|e| e.to_string())?;
                    Job::open_in(path, &cache, &cancelled)
                })
                .map_err(|e| e.to_string())?;
            // Keep acknowledging controller traffic while the final USB read unwinds.
            let mut result = Ok(());
            while !worker.is_finished() {
                if let Err(e) = self.receive(Duration::from_millis(10)) {
                    cancelled.store(true, Ordering::Relaxed);
                    return Err(e);
                }
                if result.is_ok() {
                    result = self.check_preparation();
                    if result.is_err() {
                        cancelled.store(true, Ordering::Relaxed);
                    }
                }
            }
            let job = worker.join().map_err(|_| "Print preparation failed")?;
            result?;
            self.check_preparation()?;
            job
        })?;
        let info = job.info();
        if info.revision != revision {
            return Err("File changed. Select it again before printing.".into());
        }
        if info.tool.is_some_and(|t| t != 13)
            || info.bed.is_some_and(|t| t > if whole { 80 } else { 110 })
            || info.nozzle.is_some_and(|t| t > 300)
        {
            return Err("File incompatible with selected bed or dual FDM head".into());
        }
        // Dismiss the previous result only after validating the file. The
        // physical idle check and the rest of preflight still run for every job.
        if repeat {
            self.status.phase = Idle;
        }
        self.idle()?;
        self.check_preparation()?;
        self.ok(0x14, 3, &[self.bed, whole as u8])?;
        self.temperatures()?;
        if self.status.whole != whole {
            return Err("Bed mode not confirmed".into());
        }
        self.require_state(0)?;
        self.check_preparation()?;
        let data = job.start_payload();
        self.elapsed = Duration::ZERO;
        self.job_started = Some(Instant::now());
        self.status.total_layers = job.info().layers;
        self.job = Some(job);
        self.progress_at(0);
        self.dispatch(3, &data, Starting)
    }

    pub(super) fn control(&mut self, c: Command) -> Result<(), String> {
        if self.job.is_none() {
            return Err("No owned print".into());
        }
        match c {
            Command::Stop if self.status.phase != Stopping => self.dispatch(6, &[], Stopping),
            Command::Pause if self.status.phase == Printing => self.dispatch(4, &[], Pausing),
            Command::Resume if self.status.phase == Paused => {
                self.adjustable()?;
                self.dispatch(5, &[], Resuming)
            }
            _ => Err("Invalid print transition".into()),
        }
    }
}
