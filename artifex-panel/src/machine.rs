use std::path::PathBuf;

// XY and Z feed rates in mm/s.
pub const JOG_SPEEDS: [&[u16]; 2] = [&[30, 60, 90, 120, 160, 200], &[20, 30, 40]];
pub fn jog_speed(delta: [f32; 3], [xy, z]: [u16; 2]) -> u16 {
    if delta[2] == 0. {
        xy
    } else if delta[0] == 0. && delta[1] == 0. {
        z
    } else {
        xy.min(z)
    }
}

pub const HOLD_PERCENT: [u32; 4] = [10, 25, 50, 100];
pub const Z_STEPS: [f32; 3] = [0.02, 0.05, 0.10];

pub fn temperature_limit(heater: usize, whole: bool) -> Option<u16> {
    match heater {
        0 | 1 => Some(300),
        2 if whole => Some(80),
        2 => Some(110),
        _ => None,
    }
}

pub const JOG_STEPS: [f32; 4] = [0.1, 1., 10., 100.];

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq, serde::Serialize)]
#[cfg_attr(not(feature = "machine"), allow(dead_code))]
#[serde(rename_all = "snake_case")]
pub enum Phase {
    #[default]
    Idle,
    Starting,
    Heating,
    Printing,
    Pausing,
    Paused,
    Resuming,
    Stopping,
    Complete,
    Standby,
    Waking,
    Stopped,
    Failed,
    BedHeating,
    Probing,
    MeshReady,
    Unconfirmed,
    MeasuringLeft,
    MeasuringRight,
    ZReady,
    Saving,
    Cancelling,
}
impl Phase {
    pub fn can_start(self, repeat: bool) -> bool {
        if repeat {
            matches!(self, Self::Complete | Self::Stopped | Self::Failed)
        } else {
            self == Self::Idle
        }
    }
}

#[derive(Clone, Debug, Default, PartialEq, serde::Serialize)]
pub struct Mesh {
    pub nx: usize,
    pub ny: usize,
    pub heights: Vec<f32>, // raw mm row-major
}
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Status {
    #[cfg(feature = "machine")]
    pub update: Option<crate::firmware::Update>,
    #[cfg(feature = "machine")]
    pub startup_updates: bool,
    #[cfg(feature = "machine")]
    pub offer: Option<crate::firmware::release::Offer>,
    #[cfg(feature = "machine")]
    pub checking: bool,
    #[cfg(feature = "machine")]
    pub check_error: Option<String>,
    pub connected: bool,
    pub read_only: bool,
    pub busy: bool,
    pub jog_completed: Option<std::time::Instant>,
    pub firmware: Option<String>,
    pub saved_mesh: Option<std::sync::Arc<Mesh>>,
    pub has_light: bool,
    pub brightness: Option<u8>,
    pub error: Option<String>,
    pub phase: Phase,
    pub xyz: Option<[f32; 3]>,
    pub tool: usize,
    pub actual: [f32; 3],
    pub outer_bed: f32,
    pub cool_and_idle: bool,
    pub targets: [u16; 3],
    pub offsets: [f32; 2],
    pub whole: bool,
    pub elapsed: u32,
    pub total_elapsed: u32,
    pub filament_used: Option<f32>,
    pub current_layer: Option<u32>,
    pub total_layers: Option<u32>,
    pub feedrate: Option<u16>,
    pub progress: f32, // fraction 0..1
    pub grid: usize,
    pub points: Vec<usize>, // 0-based row-major
    pub pending_mesh: Option<Mesh>,
}
impl Status {
    pub fn can_feed(&self, tool: usize) -> bool {
        tool < 2
            && tool == self.tool
            && self.actual[tool] > 180.
            && self.actual[tool] <= 300.
            && (self.actual[tool] - f32::from(self.targets[tool])).abs() <= 3.
    }

    pub fn ready(&self) -> bool {
        // The controller worker also reserves the connection for the final report.
        #[cfg(feature = "machine")]
        if self.update.is_some() {
            return false;
        }
        self.connected && !self.read_only && !self.busy
    }
}

pub fn remaining_seconds(estimated: Option<u32>, elapsed: u32, progress: f32) -> Option<u32> {
    let p = progress.clamp(0., 1.);
    match estimated {
        Some(est) => {
            let slicer = f64::from(est.saturating_sub(elapsed));
            if p < 0.02 || elapsed < 60 {
                return Some(slicer.round() as u32);
            }
            let pace = f64::from(elapsed) * f64::from(1. - p) / f64::from(p);
            let blended = slicer * f64::from(1. - p) + pace * f64::from(p);
            Some(blended.max(0.).round() as u32)
        }
        None if p > 0.01 && elapsed > 0 => {
            let pace = f64::from(elapsed) * f64::from(1. - p) / f64::from(p);
            Some(pace.max(0.).round() as u32)
        }
        None => None,
    }
}

#[derive(Debug)]
pub enum Command {
    #[cfg(feature = "machine")]
    Confirm(Box<Command>, crate::service::Reply),
    #[cfg(feature = "machine")]
    Software(crate::controller::software::Action),
    #[cfg(feature = "machine")]
    InstallUpdate,
    #[cfg(feature = "machine")]
    RecoverUpdate,
    #[cfg(feature = "machine")]
    CheckController,
    Light(u8),
    Home,
    #[cfg(feature = "machine")]
    HoldJog(std::sync::mpsc::Receiver<(std::time::Instant, u8, u16, u16)>),
    Jog {
        expires: std::time::Instant,
        delta: [f32; 3],
        speed: u16,
    },
    Switch(usize),
    Feed {
        tool: usize,
        unload: bool,
    },
    Target {
        heater: usize,
        celsius: u16,
    },
    LiveZ {
        tool: usize,
        mm: f32,
    }, // absolute
    Start {
        repeat: bool,
        path: PathBuf,
        whole: bool,
        revision: (u64, Option<std::time::SystemTime>),
    },
    Pause,
    Resume,
    Stop,
    EnterStandby,
    Wake,
    Finish, // Finish dismisses terminal
    Level {
        grid: usize,
        celsius: u16,
    },
    CalibrateZ,
    Save,
    Cancel,
    ClearError,
    DiscardRecovery,
    RestartController,
}
