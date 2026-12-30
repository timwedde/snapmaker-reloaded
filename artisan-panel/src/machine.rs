use std::path::PathBuf;

// XY and Z feed rates in mm/s. Only guarded manual Z moves can exceed the normal 40 mm/s limit.
pub const JOG_SPEEDS: [[u16; 6]; 2] = [[30, 60, 90, 120, 160, 200], [30, 40, 50, 60, 70, 80]];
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
pub const JOG_STEPS: [f32; 4] = [0.1, 1., 10., 100.];

#[derive(Clone, Copy, Debug, Default, PartialEq, Eq)]
#[cfg_attr(not(feature = "machine"), allow(dead_code))]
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
    Stopped,
    Failed,
    BedHeating,
    Probing,
    MeshReady,
    SavedMesh,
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
            matches!(self, Self::Idle | Self::SavedMesh)
        }
    }
}

#[derive(Clone, Debug, Default, PartialEq)]
pub struct Mesh {
    pub nx: usize,
    pub ny: usize,
    pub heights: Vec<f32>, // raw mm row-major
}
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Status {
    #[cfg(feature = "machine")]
    pub update: Option<crate::firmware::Update>,
    pub connected: bool,
    pub read_only: bool,
    pub busy: bool,
    pub jog_completed: Option<std::time::Instant>,
    pub firmware: Option<String>,
    pub has_mesh: bool,
    pub has_light: bool,
    pub brightness: Option<u8>,
    pub error: Option<String>,
    pub phase: Phase,
    pub xyz: Option<[f32; 3]>,
    pub tool: usize,
    pub actual: [f32; 3],
    pub targets: [u16; 3],
    pub offsets: [f32; 2],
    pub whole: bool,
    pub elapsed: u32,
    pub progress: f32, // fraction 0..1
    pub grid: usize,
    pub points: Vec<usize>, // 0-based row-major
    pub mesh: Option<Mesh>,
}
impl Status {
    pub fn ready(&self) -> bool {
        // The controller worker also reserves the connection for the final report.
        #[cfg(feature = "machine")]
        if self.update.is_some() {
            return false;
        }
        self.connected && !self.read_only && !self.busy
    }
}

#[derive(Debug)]
pub enum Command {
    #[cfg(feature = "machine")]
    ReviewUpdate,
    #[cfg(feature = "machine")]
    InstallUpdate,
    #[cfg(feature = "machine")]
    RecoverUpdate,
    #[cfg(feature = "machine")]
    CheckController,
    Light(u8),
    Home,
    #[cfg(feature = "machine")]
    HoldJog(std::sync::mpsc::Receiver<(std::time::Instant, u8, u16)>),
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
    Finish, // Finish dismisses terminal
    Level {
        grid: usize,
        celsius: u16,
    },
    ReadMesh,
    CalibrateZ,
    Save,
    Cancel,
    ClearError,
}
