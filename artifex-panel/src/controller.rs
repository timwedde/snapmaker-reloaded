//! One UART owner. Every blocking exchange pumps controller requests, including
//! indexed G-code pulls. Never retry a write with an uncertain outcome.
mod print;
pub(crate) mod software;
mod standby;
mod telemetry;
mod update;

pub(crate) fn staged_update() -> bool {
    update::staging().join("manifest.json").is_file()
}

use crate::{
    gcode::Job,
    machine::{Command, Phase, Status},
    sacp::{Frame, Link},
};
use Phase::*;
use std::{
    collections::VecDeque,
    path::PathBuf,
    sync::mpsc::{Receiver, TryRecvError},
    time::{Duration, Instant},
};

pub(crate) struct Session<'a> {
    pub(crate) status: Status,
    link: Link,
    commands: &'a Receiver<Command>,
    updates: &'a dyn Fn(&Status),
    events: VecDeque<Frame>,
    last_event: Vec<(u8, u8, u16)>,
    state: Option<(u8, bool, Instant)>,
    probe_seq: Option<u16>,
    lights: Vec<u8>,
    head: u8,
    bed: u8,
    fault: Option<String>,
    uncertain: bool,
    job: Option<Job>,
    pending: Option<print::Action>,
    running: Option<Instant>,
    elapsed: Duration,
    job_started: Option<Instant>,
    feedrate_at: Option<Instant>,
    stop_requested: bool,
    next_poll: Instant,
    pub(crate) refresh_mesh: bool,
}

enum SessionEnd {
    Wake,
    Shutdown,
    Installing,
    Restart(Result<(), String>),
}

pub fn run(
    path: PathBuf,
    commands: Receiver<Command>,
    updates: &dyn Fn(&Status),
) -> Result<(), String> {
    let mut report = if update::pending().try_exists().map_err(|e| e.to_string())? {
        Some(update::reconnect(
            &path,
            &commands,
            updates,
            Err("Panel restarted during update".into()),
        )?)
    } else {
        None
    };
    let mut software = software::Manager::default();
    if report.is_none() {
        report = software.reconcile(updates)?;
    }
    let mut waking = None;
    loop {
        let failure = match connect(&path, &commands, updates) {
            Ok(mut session) => {
                waking = None;
                session.status.update = report.take();
                software.connected(&mut session);
                session.publish();
                match serve(&mut session, &mut software) {
                    Ok(SessionEnd::Wake) => {
                        waking = Some(Instant::now());
                        continue;
                    }
                    Ok(SessionEnd::Shutdown) => return Ok(()),
                    Ok(SessionEnd::Installing) => {
                        drop(session);
                        report = software.reconcile(updates)?;
                        continue;
                    }
                    Ok(SessionEnd::Restart(result)) => {
                        drop(session);
                        report = Some(update::reconnect(&path, &commands, updates, result)?);
                        continue;
                    }
                    Err(e)
                        if session.job.is_none()
                            && session.status.phase == Idle
                            && !session.uncertain =>
                    {
                        e
                    }
                    Err(e) => return Err(e),
                }
            }
            Err(e) => e,
        };
        // Never carry a command across a disconnect.
        if waking.is_none_or(|start| start.elapsed() > Duration::from_secs(30)) {
            updates(&Status {
                error: Some(format!("{failure}. Retrying connection…")),
                ..Status::default()
            });
        }
        loop {
            match commands.recv_timeout(Duration::from_secs(2)) {
                Ok(_) => continue,
                Err(std::sync::mpsc::RecvTimeoutError::Disconnected) => return Ok(()),
                Err(std::sync::mpsc::RecvTimeoutError::Timeout) => break,
            }
        }
    }
}

fn connect<'a>(
    path: &std::path::Path,
    commands: &'a Receiver<Command>,
    updates: &'a dyn Fn(&Status),
) -> Result<Session<'a>, String> {
    let mut s = Session {
        link: Link::open(path)?,
        commands,
        updates,
        status: Status::default(),
        events: VecDeque::new(),
        last_event: vec![],
        state: None,
        probe_seq: None,
        lights: vec![],
        head: 0,
        bed: 0,
        fault: None,
        uncertain: false,
        job: None,
        pending: None,
        running: None,
        elapsed: Duration::ZERO,
        job_started: None,
        feedrate_at: None,
        stop_requested: false,
        next_poll: Instant::now(),
        refresh_mesh: false,
    };
    s.ok(1, 7, &[2])?;
    for set in [1, 0xac] {
        s.ok(1, 0, &[set, 0xa0, 244, 1])?;
    }
    s.lights = s.inventory()?;
    s.status.has_light = !s.lights.is_empty();
    // A non-versioned or non-empty report can never authorize machine controls.
    let inv = s.request(4, 2, &[0xf1])?;
    match crate::faults::describe_inventory(&inv) {
        Ok(None) => {}
        Ok(Some(msg)) => {
            s.status.read_only = true;
            s.status.error = Some(msg);
        }
        Err(()) => {
            s.status.read_only = true;
            s.status.error = Some("Unverified controller fault inventory".into());
        }
    }
    s.poll()?;
    s.require_state(0)?;
    s.status.firmware = crate::flash::product(&s.request(1, 0x21, &[])?).map(|p| p.version);
    crate::calibration::check_saved_mesh(&mut s);
    #[cfg(target_os = "android")]
    crate::gles::log(format!(
        "Idle controller, head {}, bed {}, temperatures {:?}, targets {:?}, offsets {:?}",
        s.head, s.bed, s.status.actual, s.status.targets, s.status.offsets
    ));
    // AC:A2 is optional. Its asynchronous subscription ACK is not a
    // motion confirmation and must never gate startup.
    let _ = s.link.send(1, 0, &[0xac, 0xa2, 244, 1]);
    s.status.connected = true;
    Ok(s)
}

fn serve(s: &mut Session<'_>, software: &mut software::Manager) -> Result<SessionEnd, String> {
    loop {
        if s.status.phase == Standby {
            return s.wait_for_wake();
        }
        if software.tick(s) {
            return Ok(SessionEnd::Installing);
        }
        // Pump UART events first, but don't sleep on a queued command.
        let queued = if std::mem::take(&mut s.stop_requested) {
            Ok(Command::Stop)
        } else {
            s.commands.try_recv()
        };
        s.receive(if queued.is_ok() {
            Duration::ZERO
        } else if s
            .status
            .jog_completed
            .is_some_and(|t| t.elapsed() < Duration::from_millis(500))
        {
            // Stay responsive during a burst without increasing idle wakeups.
            Duration::from_millis(3)
        } else {
            Duration::from_millis(20)
        })?;
        s.check_action();
        if matches!(s.status.phase, Idle | Complete)
            && s.job.is_none()
            && !s.uncertain
            && s.state
                .is_none_or(|(_, _, last)| last.elapsed() > Duration::from_secs(3))
        {
            return Err("Controller status stale".into());
        }
        let command = match queued.or_else(|_| s.commands.try_recv()) {
            Ok(c) => c,
            Err(TryRecvError::Empty) => {
                s.refresh_if_due();
                continue;
            }
            Err(TryRecvError::Disconnected) => {
                return s.ok(1, 7, &[2]).map(|_| SessionEnd::Shutdown);
            }
        };
        let (command, reply) = match command {
            Command::Confirm(command, reply) => (*command, Some(reply)),
            command => (command, None),
        };
        if reply.as_ref().is_some_and(|reply| reply.is_closed()) {
            s.publish();
            continue;
        }
        // Keep the command reserved while a due telemetry refresh publishes.
        s.status.busy = true;
        if !matches!(
            command,
            Command::Stop | Command::Pause | Command::Jog { .. } | Command::HoldJog(_)
        ) {
            s.refresh_if_due();
        }
        s.publish();
        s.events.clear();
        let prior_error = reply.as_ref().and_then(|_| s.status.error.clone());
        let jog = matches!(command, Command::Jog { .. });
        let previous_jog = s.status.jog_completed;
        let result = match command {
            Command::InstallUpdate
                if matches!(
                    s.status.update,
                    Some(crate::firmware::Update::Review { .. })
                ) =>
            {
                match software.install_controller(s) {
                    Ok(end) => return Ok(end),
                    Err(e) => {
                        s.status.update = None;
                        Err(e)
                    }
                }
            }
            Command::Software(_) if s.status.phase != Idle || s.job.is_some() => {
                Err("Finish the current job before updating".into())
            }
            Command::Software(action) => {
                if let Err(message) = software.action(s, action) {
                    s.status.update = Some(crate::firmware::Update::Report(message));
                }
                Ok(())
            }
            Command::Finish if s.status.update.is_some() => {
                software.close();
                s.status.update = None;
                Ok(())
            }
            Command::ClearError => s.execute(command),
            Command::RestartController if s.job.is_none() && s.status.update.is_none() => {
                match s.restart_controller() {
                    Ok(()) => return Ok(SessionEnd::Wake),
                    Err(e) => Err(e),
                }
            }
            _ if reply.is_some()
                && s.status.error.is_some()
                && !matches!(command, Command::Stop) =>
            {
                Err(s.status.error.clone().unwrap())
            }
            _ if s.status.update.is_some() => Err("Close the firmware review first".into()),
            _ => s.execute(command),
        };
        if let Err(e) = &result {
            if s.status.phase == Standby {
                return Err(format!(
                    "Standby entry unconfirmed. Check printer and power cycle. {e}"
                ));
            }
            if matches!(s.status.phase, Saving | Cancelling) {
                // A failed exit is not safe to repeat automatically.
                s.uncertain = true;
                s.status.phase = Phase::Unconfirmed;
            }
            s.status.error = Some(e.clone());
        }
        s.status.busy = false;
        s.publish();
        if let Some(reply) = reply {
            // Early completion can report failure before the acceptance reply.
            let result = match &s.status.error {
                Some(e) if prior_error.as_ref() != Some(e) => Err(e.clone()),
                _ if jog && result.is_ok() && previous_jog == s.status.jog_completed => {
                    Err("Jog expired".into())
                }
                _ => result,
            };
            let _ = reply.send(result);
        }
    }
}

fn accepted(data: &[u8]) -> Result<(), String> {
    if data == [0] {
        Ok(())
    } else {
        Err(format!("Controller rejected command ({data:?})"))
    }
}

impl Session<'_> {
    pub(crate) fn publish(&self) {
        (self.updates)(&self.status);
    }
    fn refresh_if_due(&mut self) {
        // The reboot announcement is still received via wait(), but the
        // peripheral rails are off until the next controller session.
        if self.status.phase != Waking && Instant::now() >= self.next_poll {
            if let Err(e) = self.poll() {
                self.status.error = Some(e);
            } else if self.refresh_mesh && self.status.phase == Idle {
                crate::calibration::check_saved_mesh(self);
            }
            self.publish();
        }
    }

    pub(crate) fn cancelled(&mut self) -> bool {
        loop {
            match self.commands.try_recv() {
                Ok(Command::Cancel) | Err(TryRecvError::Disconnected) => return true,
                Ok(Command::Stop) => self.stop_requested = true,
                Ok(_) => continue,
                Err(TryRecvError::Empty) => return false,
            }
        }
    }

    pub(crate) fn receive(&mut self, timeout: Duration) -> Result<Option<Frame>, String> {
        let Some(f) = self.link.recv(timeout)? else {
            return Ok(None);
        };
        match (f.ack, f.set, f.id) {
            (true, 1, 0xa0) => {
                self.state = match f.data.as_slice() {
                    [0, mode, queued @ 0..=1] => Some((*mode, *queued != 0, Instant::now())),
                    _ => None,
                };
                if matches!(self.state, Some((11 | 12, _, _))) {
                    self.fault = Some("Emergency stop or power loss".into());
                    if self.job.is_some() {
                        self.transition(Failed);
                    }
                    self.status.error = self.fault.clone();
                    self.publish();
                }
            }
            (true, 0xac, 0xa0) => self.progress(&f.data),
            (true, 0xac, 0xa2) => {
                if let [0, lo, hi] = f.data[..]
                    && self.status.phase == Printing
                {
                    self.status.feedrate = Some(u16::from_le_bytes([lo, hi]));
                    self.feedrate_at = Some(Instant::now());
                }
            }
            (true, 0xa0, 0xa1) if self.probe_seq == Some(f.seq) => self.enqueue(f)?,
            (true, _, _) => return Ok(Some(f)),
            (false, 0xac, 2) => self.pull(&f)?,
            (false, 4, 0) => {
                self.link.ack(&f, &[0])?;
                self.fault = Some(crate::faults::describe_raised(&f.data));
                self.status.error = self.fault.clone();
                self.publish();
            }
            (false, 4, 1) => {
                self.link.ack(&f, &[0])?;
                if crate::faults::cleared_has_no_restrictions(&f.data) {
                    self.fault = None;
                    self.status.error = None;
                    self.publish();
                }
            }
            (false, 0xac, 1 | 0x14..=0x18)
            | (false, 1, 4 | 0x33 | 0x36)
            | (false, 0x10, 0x0b | 0x0c)
            | (false, 0xa0, 0x0b..=0x0e | 0x17..=0x19) => {
                self.link.ack(&f, &[0])?;
                if let Some(last) = self
                    .last_event
                    .iter_mut()
                    .find(|e| (e.0, e.1) == (f.set, f.id))
                {
                    if last.2 == f.seq {
                        return Ok(None);
                    }
                    last.2 = f.seq;
                } else {
                    self.last_event.push((f.set, f.id, f.seq));
                }
                if f.set == 0xac {
                    self.notification(f.id, &f.data)
                } else {
                    self.enqueue(f)?;
                }
            }
            _ => {}
        }
        Ok(None)
    }
    fn enqueue(&mut self, f: Frame) -> Result<(), String> {
        if self.events.len() >= 128 {
            return Err("Unexpected completion flood".into());
        }
        self.events.push_back(f);
        Ok(())
    }

    pub(crate) fn request(&mut self, set: u8, id: u8, data: &[u8]) -> Result<Vec<u8>, String> {
        let read_only = matches!(
            (set, id),
            (1, 0x20 | 0x21 | 0x30 | 0x3b) | (0x10 | 0x14 | 0x15, 1) | (4, 2) | (0xa0, 0x16 | 0x1a)
        );
        self.exchange(set, id, data)
            .inspect_err(|_| self.uncertain |= !read_only)
    }

    fn exchange(&mut self, set: u8, id: u8, data: &[u8]) -> Result<Vec<u8>, String> {
        let seq = self.link.send(set, id, data)?;
        if (set, id) == (0xa0, 3) {
            self.probe_seq = Some(seq);
        }
        let deadline = Instant::now() + Duration::from_secs(2);
        while let Some(left) = deadline.checked_duration_since(Instant::now()) {
            if let Some(f) = self.receive(left)?
                && (f.set, f.id, f.seq) == (set, id, seq)
            {
                return Ok(f.data);
            }
        }
        Err(format!(
            "Missing ACK {set:02X}:{id:02X}. Check machine before reconnecting"
        ))
    }

    fn ok(&mut self, set: u8, id: u8, data: &[u8]) -> Result<(), String> {
        accepted(&self.request(set, id, data)?)
    }

    pub(crate) fn wait(&mut self, set: u8, id: u8, timeout: Duration) -> Result<Vec<u8>, String> {
        let deadline = Instant::now() + timeout;
        loop {
            if (set, id) == (0xa0, 0xa1) {
                self.safe()?;
            }
            if let Some(i) = self.events.iter().position(|f| (f.set, f.id) == (set, id)) {
                return Ok(self.events.remove(i).unwrap().data);
            }
            let Some(left) = deadline.checked_duration_since(Instant::now()) else {
                if (set, id) != (0xa0, 0xa1) {
                    self.uncertain = true;
                }
                return Err(format!("Missing completion {set:02X}:{id:02X}"));
            };
            self.receive(left.min(Duration::from_millis(500)))?;
            self.refresh_if_due();
        }
    }

    fn action(&mut self, set: u8, id: u8, data: &[u8], done: u8) -> Result<Vec<u8>, String> {
        self.events.retain(|f| (f.set, f.id) != (set, done));
        self.ok(set, id, data)?;
        let reply = self
            .wait(set, done, Duration::from_secs(120))
            .inspect_err(|_| self.uncertain = true)?;
        self.safe()?;
        Ok(reply)
    }

    pub(crate) fn home(&mut self) -> Result<(), String> {
        self.idle()?;
        accepted(&self.action(1, 0x35, &[0], 0x36)?)?;
        self.position()?.ok_or("Homing unconfirmed")?;
        Ok(())
    }

    pub(crate) fn target(
        &mut self,
        heater: usize,
        celsius: u16,
        whole: bool,
    ) -> Result<(), String> {
        self.adjustable()?;
        let whole = if self.job.is_some() {
            self.status.whole
        } else {
            whole
        };
        if crate::machine::temperature_limit(heater, whole).is_none_or(|max| celsius > max) {
            return Err("Invalid heater or temperature".into());
        }
        let [lo, hi] = celsius.to_le_bytes();
        match heater {
            0 | 1 => self.ok(0x10, 2, &[self.head, heater as u8, lo, hi])?,
            2 => {
                let mode = if self.job.is_some() { 255 } else { whole as u8 };
                self.ok(0x14, 4, &[self.bed, mode, lo, hi])?;
            }
            _ => return Err("Invalid heater or temperature".into()),
        }
        self.temperatures()?;
        if self.status.targets[heater] != celsius || (heater == 2 && self.status.whole != whole) {
            return Err("Temperature target not confirmed".into());
        }
        Ok(())
    }

    fn start_calibration(&mut self, command: Command) -> Result<(), String> {
        self.idle()?;
        self.events.clear();
        crate::calibration::execute(self, command)
    }

    fn jog_position(&mut self) -> Result<[f32; 3], String> {
        if self.status.phase != Idle || self.job.is_some() {
            return Err("Idle machine required".into());
        }
        self.verify_hardware()?;
        self.check_recovery()?;
        let xyz = self.position()?.ok_or("Home before moving")?;
        self.safe()?;
        if !matches!(self.state, Some((0, _, t)) if t.elapsed() < Duration::from_secs(1)) {
            return Err("Fresh idle state required".into());
        }
        Ok(xyz)
    }

    fn hold_jog(&mut self, updates: Receiver<(Instant, u8, u16, u16)>) -> Result<(), String> {
        self.jog_position()?;
        let arm = self.request(1, 0x38, &[])?;
        let &[0, lo, hi] = arm.as_slice() else {
            return Err(format!(
                "Hold jog refused ({arm:?}). Check controller firmware."
            ));
        };
        let mut last_position = Instant::now();
        let mut last_input = Instant::now();
        loop {
            if self.events.iter().any(|e| (e.set, e.id) == (1, 0x33)) {
                break;
            }
            // Never manufacture a heartbeat on the UART thread. Drain to the
            // latest UI contact, and give release priority over queued updates.
            let mut latest = None;
            let mut stop = self.safe().is_err()
                || !matches!(self.state, Some((0, _, t)) if t.elapsed() < Duration::from_secs(1));
            while !stop {
                match updates.try_recv() {
                    Ok(input) => latest = Some(input),
                    Err(TryRecvError::Empty) => break,
                    Err(TryRecvError::Disconnected) => stop = true,
                }
            }
            if let Some((at, _, _, _)) = latest {
                last_input = at;
            }
            stop |= last_input.elapsed() >= Duration::from_millis(90);
            if !stop && latest.is_none() {
                self.receive(Duration::from_millis(3))?;
                continue;
            }
            let (_, mask, xy_feed, z_feed) =
                latest.filter(|_| !stop).unwrap_or((last_input, 0, 0, 0));
            let [xa, xb] = xy_feed.to_le_bytes();
            let [za, zb] = z_feed.to_le_bytes();
            let reply = self.request(1, 0x39, &[lo, hi, mask, xa, xb, za, zb])?;
            // E_INVALID_STATE also occurs when we reach an edge during an update.
            if reply == [13] {
                break;
            }
            accepted(&reply)?;
            if stop {
                break;
            }
            if last_position.elapsed() >= Duration::from_millis(120) {
                self.position()?.ok_or("Lost homing during jog")?;
                self.publish();
                last_position = Instant::now();
            }
        }
        let done = self.wait(1, 0x33, Duration::from_secs(3))?;
        self.safe()?;
        let finished = telemetry::coordinates(&done)?;
        if finished.is_none() || self.position()? != finished {
            return Err("Hold jog readback mismatch".into());
        }
        Ok(())
    }

    fn execute(&mut self, command: Command) -> Result<(), String> {
        if self.status.read_only {
            return Err("Machine controls locked. Check controller firmware and faults.".into());
        }
        use Command::*;
        match command {
            ClearError => {
                self.verify_faults()?;
                self.status.error = None;
            }
            DiscardRecovery if self.job.is_none() && self.status.phase == Idle => {
                self.ok(0xac, 9, &[])?;
                self.check_recovery()?;
                self.status.error = None;
            }
            Light(level) if level <= 100 && !self.lights.is_empty() => {
                for i in 0..self.lights.len() {
                    let key = self.lights[i];
                    self.ok(0x15, 2, &[key, level])?;
                    let data = self.request(0x15, 1, &[key])?;
                    if !matches!(data.as_slice(), [0, k, _, value, ..] if *k == key && *value == level)
                    {
                        return Err(format!("Enclosure light not confirmed ({data:?})"));
                    }
                }
                self.status.brightness = Some(level);
            }
            Home => self.home()?,
            HoldJog(updates) => self.hold_jog(updates)?,
            Jog {
                delta,
                speed,
                expires,
            } => {
                let axes = delta.iter().filter(|&&d| d != 0.).count();
                if axes == 0
                    || delta
                        .iter()
                        .any(|d| *d != 0. && (!d.is_finite() || d.abs() < 0.05 || d.abs() > 100.))
                    || !crate::machine::JOG_SPEEDS[usize::from(delta[2] != 0.)].contains(&speed)
                {
                    return Err("Invalid jog step or speed".into());
                }
                let xyz = self.jog_position()?;
                let mut data = vec![axes as u8];
                for (axis, mm) in delta.into_iter().enumerate() {
                    if mm != 0. {
                        data.push(axis as u8);
                        data.extend((((xyz[axis] + mm) * 1000.).round() as i32).to_le_bytes());
                    }
                }
                data.extend((speed * 60).to_le_bytes());
                data.push(0); // logical coordinates
                // A slow UART check must never turn a stale tap into a late move.
                if Instant::now() >= expires {
                    return Ok(());
                }
                let finished = telemetry::coordinates(&self.action(1, 0x37, &data, 0x33)?)?;
                if finished.is_none() || self.position()? != finished {
                    return Err("Move readback mismatch".into());
                }
                self.status.jog_completed = Some(Instant::now());
            }
            Switch(tool) if tool < 2 => {
                self.idle()?;
                self.status.xyz.ok_or("Home before switching")?;
                accepted(&self.action(0x10, 5, &[self.head, tool as u8], 0x0b)?)?;
                self.temperatures()?;
                if self.status.tool != tool {
                    return Err("Tool change unconfirmed".into());
                }
            }
            Feed { tool, unload } => {
                self.adjustable()?;
                if self.job.is_some() && self.status.phase != Paused {
                    return Err("Pause before feeding".into());
                }
                if tool != self.status.tool {
                    return Err("Active nozzle changed".into());
                }
                if !self.status.can_feed(tool) {
                    return Err(
                        "Wait for the active nozzle to reach its target above 180 °C".into(),
                    );
                }
                let mut data = vec![self.head, 0];
                for v in if unload {
                    [10, 300, 100, 300]
                } else {
                    [90, 240, 0, 0]
                } {
                    data.extend((v * 1000_i32).to_le_bytes())
                }
                accepted(&self.action(0x10, 9, &data, 0x0c)?)?;
            }
            Target { heater, celsius } if self.status.phase != BedHeating => {
                self.target(heater, celsius, self.status.whole)?
            }
            LiveZ { tool, mm } if tool < 2 && mm.abs() <= 0.5 => {
                self.adjustable()?;
                if self.job.is_none() || self.status.tool != tool {
                    return Err("Confirm the active nozzle before adjusting live Z".into());
                }
                let mut data = vec![self.head, tool as u8];
                data.extend(((mm * 1000.).round() as i32).to_le_bytes());
                accepted(&self.action(0xa0, 0x15, &data, 0x19)?)?;
                self.offsets()?;
                if (self.status.offsets[tool] - mm).abs() > 0.0011 {
                    return Err("Live Z readback mismatch".into());
                }
            }
            Start {
                path,
                whole,
                revision,
                repeat,
            } => self.start(&path, whole, revision, repeat)?,
            Pause | Resume | Stop => self.control(command)?,
            Finish
                if matches!(self.status.phase, Complete | Stopped | Failed)
                    && self.job.is_none() =>
            {
                self.status.phase = Idle;
                self.status.progress = 0.;
                // A job may have changed leveling data via G-code.
                self.status.saved_mesh = None;
                self.refresh_mesh = true;
            }
            EnterStandby => self.enter_standby()?,
            Level { .. } | CalibrateZ => self.start_calibration(command)?,
            Save if self.status.phase == MeshReady && self.job.is_none() => {
                // Exit leveling and verify the saved grid before entering nozzle calibration.
                crate::calibration::execute(self, Save)?;
                self.start_calibration(CalibrateZ)
                    .map_err(|e| format!("Mesh saved. Z calibration failed: {e}"))?;
            }
            Save | Cancel if self.job.is_none() => {
                crate::calibration::execute(self, command)?;
            }
            _ => return Err("Command unavailable".into()),
        }
        Ok(())
    }
}
