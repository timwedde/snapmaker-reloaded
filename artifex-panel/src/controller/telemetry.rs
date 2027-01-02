use super::*;

fn fixed(v: &[u8]) -> f32 {
    i32::from_le_bytes(v[..4].try_into().unwrap()) as f32 / 1000.
}

pub(super) fn coordinates(d: &[u8]) -> Result<Option<[f32; 3]>, String> {
    // A400 always reports five positions and five origin offsets.
    if d.len() != 56
        || d[0] != 0
        || d[1] > 1
        || d[2] > 1
        || d[4] != 5
        || d[30] != 5
        || d[5] != 0
        || d[10] != 1
        || d[15] != 2
    {
        return Err("Invalid machine coordinates".into());
    }
    Ok((d[1] == 0).then(|| [fixed(&d[6..]), fixed(&d[11..]), fixed(&d[16..])]))
}

pub(super) fn hardware(d: &[u8], strict: bool) -> Result<(u8, u8, Vec<u8>), String> {
    let Some(([0, count], mut tail)) = d.split_first_chunk() else {
        return Err("Missing module list".into());
    };
    let mut lights = Vec::new();
    let (mut head, mut bed) = (None, None);
    for _ in 0..*count {
        if tail.len() < 12 {
            return Err("Truncated module".into());
        }
        let id = u16::from_le_bytes([tail[1], tail[2]]);
        if strict && (tail[4] != 2 || !matches!(id, 5 | 13 | 16 | 515..=517)) {
            return Err("Offline or unsupported module".into());
        }
        if tail[4] == 2 {
            match id {
                5 | 16 => lights.push(tail[0]),
                13 if head.is_none() => head = Some(tail[0]),
                515 if bed.is_none() => bed = Some(tail[0]),
                0..=2 | 13..=15 | 19 | 20 | 23 | 515 => {
                    return Err("Unexpected tool or duplicate module".into());
                }
                _ => {}
            }
        }
        let size = u16::from_le_bytes([tail[10], tail[11]]) as usize;
        tail = tail.get(12 + size..).ok_or("Truncated module version")?;
    }
    match (head, bed) {
        (Some(h), Some(b)) if h != b && tail.is_empty() => Ok((h, b, lights)),
        _ => Err("Online dual extruder and Artisan heated bed required".into()),
    }
}

impl Session<'_> {
    pub(super) fn inventory(&mut self) -> Result<Vec<u8>, String> {
        let (head, bed, lights) = hardware(&self.request(1, 0x20, &[])?, false)?;
        self.head = head;
        self.bed = bed;
        Ok(lights)
    }

    pub(super) fn position(&mut self) -> Result<Option<[f32; 3]>, String> {
        let d = self.request(1, 0x30, &[0])?;
        let xyz = coordinates(&d)?;
        self.status.xyz = if d[2] == 0 { xyz } else { None };
        Ok(self.status.xyz)
    }

    pub(super) fn temperatures(&mut self) -> Result<(), String> {
        let d = self.request(0x10, 1, &[self.head])?;
        if d.len() < 40 || d[..5] != [0, self.head, 2, 1, 2] || d.len() != 40 + 3 * d[39] as usize {
            return Err("Invalid dual extruder telemetry".into());
        }
        let mut active = None;
        let mut nozzles_off = true;
        for (i, e) in d[5..39].as_chunks::<17>().0.iter().enumerate() {
            if e[0] as usize != i
                || e[3] > 1
                || e[4] == 255
                || fixed(&e[5..]) <= 0.
                || (e[3] == 1 && active.replace(i).is_some())
            {
                return Err("Check installed nozzles".into());
            }
            self.status.actual[i] = fixed(&e[9..]);
            let target = fixed(&e[13..]);
            nozzles_off &= target == 0.;
            self.status.targets[i] = target.round() as u16;
        }
        self.status.tool = active.ok_or("No active nozzle")?;
        let b = self.request(0x14, 1, &[self.bed])?;
        if b.len() != 18 || b[..4] != [0, self.bed, 2, 0] || b[10] != 1 || b[17] > 1 {
            return Err("Invalid bed telemetry".into());
        }
        self.status.actual[2] = fixed(&b[4..]);
        self.status.targets[2] = u16::from_le_bytes([b[8], b[9]]);
        self.status.whole = b[17] != 0;
        self.status.outer_bed = fixed(&b[11..]);
        let outer = u16::from_le_bytes([b[15], b[16]]);
        if outer
            != if self.status.whole {
                self.status.targets[2]
            } else {
                0
            }
        {
            return Err("Bed zone targets disagree".into());
        }
        self.status.cool_and_idle = matches!(self.status.phase, Idle | Complete)
            && nozzles_off
            && self.status.targets[2] == 0
            && self
                .status
                .actual
                .iter()
                .copied()
                .chain([self.status.outer_bed])
                .all(|t| t > 0. && t <= 45.)
            && matches!(self.state, Some((0,false,t)) if t.elapsed() < Duration::from_secs(1));
        Ok(())
    }

    pub(super) fn offsets(&mut self) -> Result<(), String> {
        let d = self.request(0xa0, 0x16, &[self.head])?;
        if d.len() != 13 || d[..4] != [0, self.head, 2, 0] || d[8] != 1 {
            return Err("Missing live Z offsets".into());
        }
        self.status.offsets = [fixed(&d[4..]), fixed(&d[9..])];
        Ok(())
    }

    pub(crate) fn poll(&mut self) -> Result<(), String> {
        self.next_poll = Instant::now() + Duration::from_millis(700);
        self.temperatures()?;
        if matches!(self.status.phase, Starting | Heating) {
            let warming = self
                .status
                .actual
                .iter()
                .zip(self.status.targets)
                .any(|(actual, target)| *actual + 3. < f32::from(target));
            self.status.phase = if warming { Heating } else { Starting };
        }
        self.position()?;
        self.offsets()?;
        if let Some(start) = self.job_started {
            self.status.total_elapsed = start.elapsed().as_secs() as u32;
        }
        if self
            .feedrate_at
            .is_some_and(|t| t.elapsed() > Duration::from_secs(2))
        {
            self.status.feedrate = None;
        }
        self.status.elapsed = (self.elapsed
            + self.running.map_or(Duration::ZERO, |start| start.elapsed()))
        .as_secs() as u32;
        self.safe()
    }

    pub(super) fn safe(&self) -> Result<(), String> {
        if self.uncertain {
            return Err("Action unconfirmed. Check controller and reconnect".into());
        }
        if let Some(e) = &self.fault {
            return Err(e.clone());
        }
        Ok(())
    }

    pub(super) fn verify_hardware(&mut self) -> Result<(), String> {
        self.inventory()?;
        self.verify_faults()
    }

    pub(super) fn verify_faults(&mut self) -> Result<(), String> {
        // A live event during the query takes precedence over the snapshot.
        self.fault = None;
        let reply = self.request(4, 2, &[0xf1])?;
        if self.fault.is_none() {
            match crate::faults::describe_inventory(&reply) {
                Ok(None) => {}
                Ok(Some(msg)) => self.fault = Some(msg),
                Err(()) => self.fault = Some("Unverified controller fault inventory".into()),
            }
        }
        self.safe()
    }

    pub(super) fn restart_controller(&mut self) -> Result<(), String> {
        self.status.phase = Waking;
        self.status.busy = true;
        self.status.error = None;
        self.publish();
        self.events.clear();
        // One reboot request only. The announcement precedes actual restart.
        self.ok(1, 3, &[])?;
        self.wait(1, 4, Duration::from_secs(3))?;
        Ok(())
    }

    pub(super) fn require_state(&mut self, mode: u8) -> Result<(), String> {
        self.require_state_since(mode, Instant::now())
    }

    pub(super) fn require_state_since(&mut self, mode: u8, after: Instant) -> Result<(), String> {
        while self
            .state
            .is_none_or(|(_, _, t)| t < after || t.elapsed() >= Duration::from_secs(1))
        {
            let left = Duration::from_millis(1500)
                .checked_sub(after.elapsed())
                .ok_or("Controller status stale")?;
            self.receive(left)?;
            self.safe()?;
        }
        match self.state {
            Some((m, queued, _)) if m == mode && (!queued || mode == 2) => Ok(()),
            _ => Err("Controller busy or in unexpected mode".into()),
        }
    }

    pub(crate) fn calibration_guard(&mut self, mode: u8) -> Result<(), String> {
        self.verify_hardware()?;
        self.poll()?;
        self.require_state(mode)
    }

    pub(super) fn check_recovery(&mut self) -> Result<(), String> {
        if self.request(0xac, 7, &[])? != [208] {
            return Err("Resolve saved recovery first".into());
        }
        Ok(())
    }

    pub(super) fn idle(&mut self) -> Result<(), String> {
        if self.status.phase != Idle || self.job.is_some() {
            return Err("Idle machine required".into());
        }
        // A400 heartbeats are at least 500 ms apart. Count one received
        // during this command's inventory checks, never a cached idle report.
        let after = Instant::now();
        self.verify_hardware()?;
        self.require_state_since(0, after)?;
        self.check_recovery()?;
        let d = self.request(1, 0x30, &[0])?;
        coordinates(&d)?;
        self.safe()?;
        if d[2] == 1 {
            self.ok(1, 0x31, &[0])?;
            self.require_state(0)?;
            let d = self.request(1, 0x30, &[0])?;
            coordinates(&d)?;
            if d[2] != 0 {
                return Err("G53 not confirmed".into());
            }
        }
        self.poll()?;
        match self.state {
            Some((0, false, t)) if t.elapsed() < Duration::from_secs(1) => Ok(()),
            _ => Err("Fresh idle state required".into()),
        }
    }

    pub(super) fn adjustable(&mut self) -> Result<(), String> {
        match self.status.phase {
            BedHeating => self.calibration_guard(33),
            Printing | Paused if self.job.is_some() => {
                let phase = self.status.phase;
                self.calibration_guard(if phase == Paused { 4 } else { 2 })?;
                if self.status.phase != phase {
                    return Err("Print state changed".into());
                }
                Ok(())
            }
            _ => self.idle(),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn only_one_online_dual_head_and_bed() {
        let mut modules = vec![
            0, 2, 7, 13, 0, 0, 2, 0, 0, 0, 0, 0, 1, 0, b'v', 8, 3, 2, 0, 2, 0, 0, 0, 0, 0, 0, 0,
        ];
        assert_eq!(hardware(&modules, false), Ok((7, 8, vec![])));
        for len in 0..modules.len() {
            assert!(hardware(&modules[..len], false).is_err());
        }
        modules[6] = 5;
        assert!(hardware(&modules, false).is_err());
        modules[6] = 2;
        modules[1] = 3;
        modules.extend_from_within(2..15);
        assert!(hardware(&modules, false).is_err());
    }
}
