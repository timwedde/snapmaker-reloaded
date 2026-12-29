//! Desktop and device preview. Never opens a serial port.
use crate::{
    gcode::{Entry, Info},
    machine::{Command, Mesh, Phase, Status},
};
use Phase::*;
use std::time::{Duration, Instant};

const MODELS: [(&str, u32, f32); 6] = [
    ("Helix vase", 8040, 84.),
    ("Cable clip × 6", 2280, 16.),
    ("Desk tray", 12300, 156.),
    ("Bearing spacer", 1140, 7.),
    ("Storage bin", 14820, 210.),
    ("Spool ring", 3300, 32.),
];
pub fn examples() -> Vec<Entry> {
    MODELS
        .iter()
        .map(|(name, _, _)| {
            let name = format!("{name}.gcode");
            Entry {
                path: name.clone().into(),
                name,
                folder: false,
            }
        })
        .collect()
}
pub fn example(i: usize) -> Info {
    let (name, seconds, grams) = MODELS[i];
    Info {
        name: format!("{name}.gcode"),
        seconds: Some(seconds),
        grams: Some(grams),
        layers: Some(seconds / 14),
        material: Some(if i.is_multiple_of(2) { "PLA" } else { "PETG" }.into()),
        nozzle: Some(if i.is_multiple_of(2) { 210 } else { 235 }),
        bed: Some(if i.is_multiple_of(2) { 60 } else { 75 }),
        thumbnail: (i == 0).then(|| include_bytes!("../assets/helix.png").to_vec()),
        ..Default::default()
    }
}
#[derive(Default)]
pub struct Simulation {
    saved: Option<Mesh>,
    next: Option<Instant>,
    duration: u32,
}
impl Simulation {
    fn schedule(&mut self, ms: u64) {
        self.next = Some(Instant::now() + Duration::from_millis(ms))
    }
    fn start_z(&mut self, s: &mut Status) {
        s.phase = MeasuringLeft;
        s.offsets = [0.; 2];
        self.schedule(1500)
    }
    pub fn execute(&mut self, s: &mut Status, cmd: Command, info: Option<&Info>) {
        use Command::*;
        if matches!(cmd, Save | Cancel) && matches!(s.phase, BedHeating | Probing | MeshReady) {
            s.targets[0] = 0;
            s.targets[2] = 0;
        }
        match cmd {
            Home => s.xyz = Some([0.; 3]),
            Jog { axis, mm, speed } => {
                if let Some(xyz) = &mut s.xyz {
                    let target = (xyz[axis] + mm).clamp(0., 400.);
                    let seconds = (target - xyz[axis]).abs() / f32::from(speed);
                    xyz[axis] = target;
                    s.busy = true;
                    self.schedule((seconds * 1000.) as u64);
                }
            }
            Switch(i) => s.tool = i,
            Feed { tool, unload } => {
                if tool != s.tool {
                    return;
                }
                s.busy = true;
                self.schedule(if unload { 1800 } else { 1500 });
            }
            Target { heater, celsius } => {
                s.targets[heater] = celsius;
                s.actual[heater] = celsius.max(24) as f32
            }
            LiveZ { tool, mm } => s.offsets[tool] = mm,
            Start {
                path,
                whole,
                revision,
            } => {
                let Some(i) = info else { return };
                if path.is_absolute()
                    && path
                        .metadata()
                        .map_or(true, |m| (m.len(), m.modified().ok()) != revision)
                {
                    s.error = Some("File unavailable".into());
                    return;
                }
                s.whole = whole;
                s.elapsed = 0;
                s.progress = 0.;
                self.duration = i.seconds.unwrap_or(3600).max(1);
                s.targets = [0, 0, i.bed.unwrap_or(60)];
                s.targets[s.tool] = i.nozzle.unwrap_or(210);
                s.phase = Heating;
                self.schedule(1200)
            }
            Pause => {
                s.phase = Paused;
                self.next = None
            }
            Resume => {
                s.phase = Printing;
                self.schedule(500)
            }
            Stop => {
                s.phase = Stopped;
                s.targets = [0; 3];
                self.next = None
            }
            Level { grid, celsius } => {
                s.phase = BedHeating;
                s.grid = grid;
                s.points.clear();
                s.mesh = None;
                if celsius != 0 {
                    s.whole = true;
                    s.targets[0] = 150;
                    s.targets[2] = celsius;
                }
                self.schedule(1200)
            }
            ReadMesh => {
                if self.saved.is_some() {
                    s.phase = SavedMesh;
                    s.mesh = self.saved.clone()
                } else {
                    s.error = Some("Level the bed to save a mesh first.".into())
                }
            }
            Save if s.phase == MeshReady => {
                self.saved = s.mesh.take();
                self.start_z(s);
            }
            CalibrateZ => self.start_z(s),
            Save | Cancel | Finish => {
                s.phase = Idle;
                s.busy = false;
                self.next = None;
            }
            ClearError => s.error = None,
        }
    }
    pub fn tick(&mut self, s: &mut Status, tx: &mut rune::Tx) -> bool {
        let Some(at) = self.next else { return false };
        if Instant::now() < at {
            tx.wake_after(at.saturating_duration_since(Instant::now()));
            return false;
        }
        self.next = None;
        match s.phase {
            Heating | BedHeating => {
                s.actual = s.targets.map(|t| t.max(24) as f32);
                if s.phase == Heating {
                    s.phase = Printing
                } else {
                    s.phase = Probing;
                    s.offsets = [0.; 2]
                }
                self.schedule(300)
            }
            Printing => {
                s.elapsed = (s.elapsed + self.duration.div_ceil(90)).min(self.duration);
                s.progress = s.elapsed as f32 / self.duration as f32;
                if s.elapsed >= self.duration {
                    s.phase = Complete;
                    s.targets = [0; 3]
                } else {
                    self.schedule(500)
                }
            }
            Probing => {
                let n = s.grid;
                s.points.push(s.points.len());
                if s.points.len() == n * n {
                    s.mesh = Some(Mesh {
                        nx: n,
                        ny: n,
                        heights: (0..n * n)
                            .map(|i| {
                                let x = (i % n) as f32 / (n - 1) as f32;
                                let y = (i / n) as f32 / (n - 1) as f32;
                                0.18 * x - 0.09 * y + 0.04 * (x * 6. + y).sin()
                            })
                            .collect(),
                    });
                    s.phase = MeshReady
                } else {
                    self.schedule(120)
                }
            }
            MeasuringLeft => {
                s.phase = MeasuringRight;
                self.schedule(1500)
            }
            MeasuringRight => s.phase = ZReady,
            _ => s.busy = false,
        }
        if let Some(at) = self.next {
            tx.wake_after(at.saturating_duration_since(Instant::now()));
        }
        true
    }
}
