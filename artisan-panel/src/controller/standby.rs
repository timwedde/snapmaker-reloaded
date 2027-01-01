use super::*;

const REPLACING: u8 = 13;

impl Session<'_> {
    pub(super) fn enter_standby(&mut self) -> Result<(), String> {
        if !matches!(self.status.phase, Idle | Complete)
            || self.job.is_some()
            || self.pending.is_some()
            || self.status.error.is_some()
            || self.uncertain
        {
            return Err("Standby requires an idle printer or a completed print".into());
        }
        self.require_state(0)?;
        self.verify_faults()?;
        self.check_recovery()?;
        let modules = self.request(1, 0x20, &[])?;
        let (head, bed, lights) = telemetry::hardware(&modules, true)?;
        if head != self.head || bed != self.bed || lights != self.lights {
            return Err("Standby cancelled. Hardware changed.".into());
        }
        self.temperatures()?;
        self.safe()?;
        if !self.status.cool_and_idle || self.status.error.is_some() {
            return Err("Standby cancelled. Check temperatures and machine state.".into());
        }
        // Replacement mode disconnects all peripheral rails but leaves the HMI powered.
        // After sending this write an uncertain response must never return
        // the UI to the normal job controls or automatically retry the write.
        self.status.phase = Standby;
        self.ok(1, 0x3d, &[0])?;
        self.require_state(REPLACING)?;
        let head = self.request(0x10, 1, &[self.head])?;
        if !matches!(head.as_slice(), [0, key, 5, ..] if *key == self.head) {
            return Err("Toolhead power-down unconfirmed. Check printer before restarting.".into());
        }
        self.status.xyz = None;
        self.status.brightness = None;
        self.status.cool_and_idle = false;
        Ok(())
    }

    pub(super) fn wait_for_wake(&mut self) -> Result<SessionEnd, String> {
        // Keep processing heartbeats and faults, but never poll offline modules.
        loop {
            self.receive(Duration::from_millis(100))?;
            self.safe()?;
            if !matches!(self.state, Some((REPLACING,false,t)) if t.elapsed() < Duration::from_secs(3))
            {
                return Err("Lost standby confirmation. Check the printer and restart.".into());
            }
            match self.commands.try_recv() {
                Ok(Command::Wake) => break,
                Ok(Command::Confirm(cmd, reply)) if matches!(*cmd, Command::Wake) => {
                    let _ = reply.send(Ok(()));
                    break;
                }
                Err(TryRecvError::Disconnected) => return Ok(SessionEnd::Shutdown),
                _ => {}
            }
        }
        self.require_state(REPLACING)?;
        self.status.phase = Waking;
        self.status.busy = true;
        self.publish();
        self.events.clear();
        // One reboot request only. The announcement precedes actual restart.
        self.ok(1, 3, &[])?;
        self.wait(1, 4, Duration::from_secs(3))?;
        Ok(SessionEnd::Wake)
    }
}
