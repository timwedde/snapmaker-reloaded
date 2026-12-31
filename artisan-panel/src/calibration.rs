use crate::{
    controller::Session,
    machine::{Command, Mesh, Phase},
};
use std::thread::sleep;
use std::time::{Duration, Instant};

const CAL: u8 = 0xa0;

fn success(id: u8, reply: &[u8]) -> Result<(), String> {
    match reply {
        [0] => Ok(()),
        [code] => Err(format!("Calibration A0:{id:02X} failed (code {code})")),
        _ => Err(format!("Invalid A0:{id:02X} reply")),
    }
}

fn send(s: &mut Session, id: u8, data: &[u8]) -> Result<(), String> {
    success(id, &s.request(CAL, id, data)?)
}

fn completion(s: &mut Session, id: u8) -> Result<(), String> {
    success(id, &s.wait(CAL, id, Duration::from_secs(120))?)
}

fn parse_mesh(data: &[u8], pending: Option<usize>) -> Result<Mesh, String> {
    if let [code] = data {
        return Err(format!("Mesh unavailable (A0:1A returned {code})"));
    }
    let [0, source, nx @ 2..=11, ny @ 2..=11, ..] = *data else {
        return Err("Invalid mesh header".into());
    };
    let (nx, ny) = (nx as usize, ny as usize);
    if source != u8::from(pending.is_some())
        || pending.is_some_and(|grid| nx != grid || ny != grid)
        || data.len() != 20 + 4 * nx * ny
    {
        return Err("Unexpected mesh source, dimensions or length".into());
    }
    let mut values = data[12..]
        .as_chunks::<4>()
        .0
        .iter()
        .copied()
        .map(i32::from_le_bytes);
    // Skip the XY origin. Both spacing fields must be positive.
    if values.by_ref().take(2).any(|spacing| spacing <= 0) {
        return Err("Invalid mesh spacing".into());
    }
    Ok(Mesh {
        nx,
        ny,
        heights: values.map(|um| um as f32 / 1000.).collect(),
    })
}

pub(crate) fn check_saved_mesh(s: &mut Session) {
    // Retry a busy controller on the next idle poll, without holding up commands.
    let reply = s.request(CAL, 0x1a, &[0]);
    s.refresh_mesh = matches!(reply.as_deref(), Ok([11 | 17]));
    // A missing grid is normal on a fresh machine.
    s.status.saved_mesh = reply
        .ok()
        .and_then(|data| parse_mesh(&data, None).ok())
        .map(Into::into);
}

fn mesh(s: &mut Session, pending: Option<usize>) -> Result<Mesh, String> {
    let start = Instant::now();
    loop {
        // A busy reply is cached by sequence. Each retry needs a new request.
        let data = s.request(CAL, 0x1a, &[u8::from(pending.is_some())])?;
        if !matches!(data.as_slice(), [11 | 17]) || start.elapsed() >= Duration::from_secs(10) {
            return parse_mesh(&data, pending);
        }
        sleep(Duration::from_millis(200));
    }
}

fn phase(s: &mut Session, phase: Phase) {
    s.status.phase = phase;
    s.publish();
}

fn guard(s: &mut Session, mode: u8) -> Result<(), String> {
    s.calibration_guard(mode)?;
    if s.status.xyz.is_none() {
        return Err("Homing unconfirmed".into());
    }
    Ok(())
}

fn check_targets(s: &Session, celsius: u16) -> Result<(), String> {
    if celsius != 0
        && (!s.status.whole || s.status.targets[2] != celsius || s.status.targets[0] != 150)
    {
        return Err("Calibration heater targets changed".into());
    }
    Ok(())
}

fn heat(s: &mut Session, celsius: u16) -> Result<bool, String> {
    if celsius == 0 {
        return Ok(true);
    }
    s.target(2, celsius, true)?;
    s.target(0, 150, false)?;
    let start = Instant::now();
    let (mut bed, mut left) = (false, false);
    while start.elapsed() < Duration::from_secs(1800) {
        if s.cancelled() {
            return Ok(false);
        }
        s.poll()?;
        s.publish();
        check_targets(s, celsius)?;
        bed |= s.status.actual[2] >= f32::from(celsius);
        left |= s.status.actual[0] >= 150.;
        if bed && left {
            return Ok(true);
        }
        let next_poll = Instant::now() + Duration::from_millis(500);
        while let Some(left) = next_poll.checked_duration_since(Instant::now()) {
            if s.cancelled() {
                return Ok(false);
            }
            s.receive(left.min(Duration::from_millis(200)))?;
        }
    }
    Err("Calibration heating timed out".into())
}

fn record_point(points: &mut Vec<usize>, grid: usize, report: &[u8]) -> Result<bool, String> {
    let [0, point @ 1..=121, 0] = *report else {
        return Err("Failed or malformed bed probe report".into());
    };
    let index = usize::from(point) - 1;
    if index >= grid * grid {
        return Err("Probe point outside selected grid".into());
    }
    if points.contains(&index) {
        return Ok(false);
    }
    points.push(index);
    Ok(true)
}

fn level(s: &mut Session, grid: usize, celsius: u16) -> Result<(), String> {
    s.status.grid = grid;
    phase(s, Phase::BedHeating);
    if s.cancelled() || !heat(s, celsius)? {
        return cancel(s);
    }
    guard(s, 33)?;
    if s.cancelled() {
        return cancel(s);
    }
    check_targets(s, celsius)?;
    // A lost start ACK may still leave the machine probing. Attempt abort
    // before any exit move. Firmware persists the live Z reset even on cancel.
    phase(s, Phase::Probing);
    send(s, 3, &[grid as u8])?;
    s.status.offsets = [0.; 2];
    let mut last_point = Instant::now();
    while s.status.points.len() < grid * grid {
        if s.cancelled() {
            return cancel(s);
        }
        let remaining = Duration::from_secs(120).saturating_sub(last_point.elapsed());
        if remaining.is_zero() {
            return Err("Bed probe stopped reporting points".into());
        }
        // Pump the UART in short intervals so Cancel can interrupt a long pass.
        let report = match s.wait(CAL, 0xa1, remaining.min(Duration::from_millis(250))) {
            Err(e) if e.starts_with("Missing completion") => continue,
            result => result?,
        };
        if record_point(&mut s.status.points, grid, &report)? {
            last_point = Instant::now();
            s.status.progress = s.status.points.len() as f32 / (grid * grid) as f32;
            s.publish();
        }
    }
    if s.cancelled() {
        return cancel(s);
    }
    s.status.pending_mesh = Some(mesh(s, Some(grid))?);
    guard(s, 33)?;
    if s.status.offsets != [0.; 2] || s.status.tool != 0 {
        return Err("Left nozzle or live Z reset unconfirmed".into());
    }
    phase(s, Phase::MeshReady);
    Ok(())
}

fn calibrate_z(s: &mut Session) -> Result<(), String> {
    for (tool, step) in [Phase::MeasuringLeft, Phase::MeasuringRight]
        .into_iter()
        .enumerate()
    {
        phase(s, step);
        guard(s, 35)?;
        if s.cancelled() {
            return cancel(s);
        }
        send(s, 0x12, &[tool as u8])?;
        completion(s, 0x17)?;
        s.poll()?;
        if s.status.tool != tool {
            return Err("Unexpected active nozzle after Z probe".into());
        }
        if s.status.offsets != [0.; 2] {
            return Err("Live Z reset unconfirmed".into());
        }
        s.status.progress = (tool + 1) as f32 / 2.;
    }
    if s.cancelled() {
        return cancel(s);
    }
    guard(s, 35)?;
    phase(s, Phase::ZReady);
    Ok(())
}

fn cancel(s: &mut Session) -> Result<(), String> {
    let bed = matches!(
        s.status.phase,
        Phase::Probing | Phase::MeshReady | Phase::BedHeating
    );
    let probing = s.status.phase == Phase::Probing && s.status.points.len() < s.status.grid.pow(2);
    phase(s, Phase::Cancelling);
    if probing {
        // Only an immediate 10 means the probe already stopped.
        let ack = s.request(CAL, 9, &[])?;
        if ack != [10] {
            success(9, &ack)?;
            completion(s, 0x0e)?;
        }
    }
    guard(s, if bed { 33 } else { 35 })?;
    exit(s, false, bed)
}

fn exit(s: &mut Session, save: bool, bed: bool) -> Result<(), String> {
    if save {
        guard(s, if bed { 33 } else { 35 })?;
        if s.status.offsets != [0.; 2] || s.status.tool != usize::from(!bed) {
            return Err("Nozzle state changed before save".into());
        }
        // Never expose the previous grid after an uncertain write.
        if bed {
            s.status.saved_mesh = None;
        }
        phase(s, Phase::Saving);
    }
    send(s, 6, &[u8::from(save)])?;
    let result = completion(s, 0x0c);
    s.calibration_guard(0)?;
    s.status.phase = Phase::Idle;
    s.status.points.clear();
    let pending = s.status.pending_mesh.take();
    s.status.progress = 0.;
    if bed {
        // Attempt both shutdowns even if the first readback fails.
        let nozzle_off = s.target(0, 0, false);
        let bed_off = s.target(2, 0, true);
        nozzle_off
            .and(bed_off)
            .map_err(|e| format!("Calibration cooldown unconfirmed: {e}"))?;
    }
    result?;
    if save && bed {
        let saved = mesh(s, None)?;
        if pending.as_ref() != Some(&saved) {
            return Err("Saved mesh differs from the probed grid".into());
        }
        s.refresh_mesh = false;
        s.status.saved_mesh = Some(saved.into());
    } else if save {
        // The dual head ignores the query key and returns right nozzle XYZ.
        let data = s.request(0x10, 8, &[0])?;
        if data.len() != 20 || data[..2] != [0, 3] {
            return Err("Invalid nozzle offset readback".into());
        }
        let mut axes = [false; 3];
        for value in data[2..].as_chunks::<6>().0 {
            let axis = usize::from(value[1]);
            if value[0] != 1 || axis >= axes.len() || axes[axis] {
                return Err("Invalid right nozzle axes".into());
            }
            axes[axis] = true;
        }
    }
    s.poll()
}

pub(crate) fn execute(s: &mut Session, command: Command) -> Result<(), String> {
    use Phase::*;
    match (s.status.phase, command) {
        (Idle, cmd @ (Command::Level { .. } | Command::CalibrateZ)) => {
            let mode = match cmd {
                Command::Level {
                    grid: 3 | 5 | 9,
                    celsius: 0..=80,
                } => 2,
                Command::CalibrateZ => 52,
                _ => return Err("Invalid leveling grid or bed temperature".into()),
            };
            if s.status.xyz.is_none() {
                s.home()?;
            }
            if s.cancelled() {
                return Ok(());
            }
            guard(s, 0)?;
            send(s, 0, &[mode])?;
            s.status.points.clear();
            s.status.pending_mesh = None;
            s.status.progress = 0.;
            let result = if let Command::Level { grid, celsius } = cmd {
                level(s, grid, celsius)
            } else {
                calibrate_z(s)
            };
            // Never replay an uncertain exit. An active probe must be aborted
            // before requesting the exit move, even after a malformed report.
            if let Err(error) = &result
                && matches!(
                    s.status.phase,
                    BedHeating | Probing | MeasuringLeft | MeasuringRight
                )
                && let Err(cleanup) = cancel(s)
            {
                return Err(format!("{error}. Calibration exit unconfirmed: {cleanup}"));
            }
            result
        }
        (ready @ (MeshReady | ZReady), Command::Save) => exit(s, true, ready == MeshReady),
        (MeshReady | ZReady, Command::Cancel) => cancel(s),
        _ => Err("Invalid calibration action for this phase".into()),
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn snapshot_requires_exact_geometry_source_and_signed_row_major_samples() {
        let mut data = vec![0, 1, 3, 3];
        for value in [
            49000_i32, 49000, 150000, 150000, -125, 0, 245, 4, 5, 6, 7, 8, 9,
        ] {
            data.extend(value.to_le_bytes());
        }
        let mesh = parse_mesh(&data, Some(3)).unwrap();
        assert_eq!(&mesh.heights[..4], &[-0.125, 0., 0.245, 0.004]);
        assert!(parse_mesh(&data, None).is_err());
        assert!(parse_mesh(&data, Some(5)).is_err());
        data[1] = 0;
        assert_eq!(parse_mesh(&data, None).unwrap(), mesh);
        assert!(parse_mesh(&data[..data.len() - 1], None).is_err());
        data[12..16].fill(0);
        assert!(parse_mesh(&data, None).is_err());
    }
}
