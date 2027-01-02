//! Desktop and device preview. Never opens a serial port.
use crate::{
    gcode::{Entry, Info},
    machine::{Command, Mesh, Phase, Status},
};
use Phase::*;
use std::time::{Duration, Instant};

const MODELS: [(&str, u32, f32, u64, bool); 6] = [
    ("Helix vase", 8040, 84., 14_889_000, false),
    ("Cable clip × 6", 2280, 16., 3_984_000, false),
    ("Desk tray", 12300, 156., 22_649_000, true),
    ("Bearing spacer", 1140, 7., 1_992_000, false),
    ("Storage bin", 14820, 210., 29_779_000, true),
    ("Spool ring", 3300, 32., 6_710_000, false),
];
pub fn examples() -> Vec<Entry> {
    let now = std::time::SystemTime::now();
    MODELS
        .iter()
        .enumerate()
        .map(|(i, (name, _, _, size, _))| {
            let name = format!("{name}.gcode");
            Entry {
                path: name.clone().into(),
                name,
                folder: false,
                size: *size,
                modified: now.checked_sub(Duration::from_secs((i as u64 + 1) * 14_400)),
                children: None,
            }
        })
        .collect()
}
pub fn example(i: usize, display_name: &str) -> Info {
    let (_, seconds, grams, size, dual) = MODELS[i % MODELS.len()];
    let noz = if i.is_multiple_of(2) { 210 } else { 235 };
    Info {
        name: display_name.to_owned(),
        revision: (size, Some(std::time::SystemTime::now())),
        seconds: Some(seconds),
        grams: Some(grams),
        layers: Some(seconds / 14),
        material: Some(
            if dual {
                "PLA / PVA"
            } else if i.is_multiple_of(2) {
                "PLA"
            } else {
                "PETG"
            }
            .into(),
        ),
        dual,
        nozzle: Some(noz),
        nozzle_right: dual.then_some(205),
        bed: Some(if i.is_multiple_of(2) { 60 } else { 75 }),
        thumbnail: (i == 0).then(|| include_bytes!("../assets/helix.png").to_vec()),
        ..Default::default()
    }
}
#[derive(Default)]
pub struct Simulation {
    next: Option<Instant>,
    duration: u32,
    filament_total: Option<f32>,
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
            Light(level) => s.brightness = Some(level),
            Home => {
                s.xyz = Some([0.; 3]);
                s.busy = true;
                self.schedule(1500);
            }
            Jog {
                delta,
                speed,
                expires,
            } => {
                if Instant::now() >= expires {
                    return;
                }
                if let Some(xyz) = &mut s.xyz {
                    const LIMITS: [(f32, f32); 3] = [(-31.6, 375.4), (-2.6, 404.4), (0., 420.)];
                    let mut distance_sq = 0.;
                    for ((pos, step), (min, max)) in xyz.iter_mut().zip(delta).zip(LIMITS) {
                        let target = (*pos + step).clamp(min, max);
                        distance_sq += (target - *pos).powi(2);
                        *pos = target;
                    }
                    let seconds = distance_sq.sqrt() / f32::from(speed);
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
                // Apply actual temp on the next poll tick so the heat bar glides smoothly
                // after modal dismissal instead of snapping in the instant close commit.
                if matches!(s.phase, Printing | Paused) {
                    s.actual[heater] = celsius.max(24) as f32;
                } else {
                    self.schedule(24);
                }
            }
            LiveZ { tool, mm } => s.offsets[tool] = mm,
            Start {
                path,
                whole,
                revision,
                repeat,
            } => {
                if !s.phase.can_start(repeat) {
                    s.error = Some("Idle machine required".into());
                    return;
                }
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
                s.total_elapsed = 0;
                self.filament_total = i.filament_total;
                s.filament_used = i.filament_total.map(|_| 0.);
                s.total_layers = i.layers;
                s.current_layer = None;
                s.progress = 0.;
                self.duration = i.seconds.unwrap_or(3600).max(1);
                s.targets = [0, 0, i.bed.unwrap_or(60)];
                if i.dual {
                    s.targets[0] = i.nozzle.unwrap_or(215);
                    s.targets[1] = i.nozzle_right.unwrap_or(205);
                } else {
                    s.targets[s.tool] = i.nozzle.unwrap_or(210);
                }
                s.phase = Heating;
                self.schedule(1200)
            }
            EnterStandby if matches!(s.phase, Idle | Complete) && s.cool_and_idle => {
                s.phase = Standby;
                self.next = None;
            }
            Wake if s.phase == Standby => {
                s.phase = Waking;
                self.schedule(1000);
            }
            EnterStandby | Wake => {}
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
                s.pending_mesh = None;
                if celsius != 0 {
                    s.whole = true;
                    s.targets[0] = 150;
                    s.targets[2] = celsius;
                }
                self.schedule(1200)
            }
            Save if matches!(s.phase, MeshReady | ZReady) => {
                s.phase = Saving;
                s.busy = true;
                self.schedule(1500);
            }
            CalibrateZ => self.start_z(s),
            Save | Cancel | Finish => {
                s.pending_mesh = None;
                s.phase = Idle;
                s.progress = 0.;
                s.busy = false;
                self.next = None;
            }
            ClearError | DiscardRecovery | RestartController => {
                s.error = None;
                s.read_only = false;
            }
        }
        Self::update_idle(s);
    }
    fn update_idle(s: &mut Status) {
        if s.phase == Idle {
            s.cool_and_idle = s.targets == [0; 3] && s.actual.iter().all(|t| *t <= 45.);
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
                s.total_elapsed = s.elapsed;
                s.filament_used = self.filament_total.map(|total| total * s.progress);
                s.current_layer = s
                    .total_layers
                    .map(|layers| ((layers as f32 * s.progress).ceil() as u32).min(layers));
                if s.elapsed >= self.duration {
                    s.phase = Complete;
                    s.targets = [0; 3];
                    s.cool_and_idle = false;
                    self.schedule(500);
                } else {
                    self.schedule(500)
                }
            }
            Complete => {
                for temp in &mut s.actual {
                    *temp = (*temp - 15.).max(24.);
                }
                s.cool_and_idle = s.actual.iter().all(|t| *t <= 45.);
                if !s.cool_and_idle {
                    self.schedule(500);
                }
            }
            Waking => {
                s.phase = Idle;
                s.xyz = None;
                s.cool_and_idle = false;
            }
            Probing => {
                let n = s.grid;
                s.points.push(s.points.len());
                if s.points.len() == n * n {
                    s.pending_mesh = Some(Mesh {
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
            Saving => {
                if let Some(mesh) = s.pending_mesh.take() {
                    s.saved_mesh = Some(mesh.into());
                    self.start_z(s);
                } else {
                    s.phase = Idle;
                }
                s.busy = false;
            }
            MeasuringLeft => {
                s.phase = MeasuringRight;
                self.schedule(1500)
            }
            MeasuringRight => s.phase = ZReady,
            Idle => {
                s.jog_completed = Some(Instant::now());
                s.busy = false;
                for i in 0..3 {
                    s.actual[i] = s.targets[i].max(24) as f32;
                }
            }
            _ => s.busy = false,
        }
        Self::update_idle(s);
        if let Some(at) = self.next {
            tx.wake_after(at.saturating_duration_since(Instant::now()));
        }
        true
    }
}
