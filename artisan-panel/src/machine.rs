use std::path::PathBuf;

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
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Mesh {
    pub nx: usize,
    pub ny: usize,
    pub heights: Vec<f32>, // raw mm row-major
}
#[derive(Clone, Debug, Default, PartialEq)]
pub struct Status {
    pub connected: bool,
    pub read_only: bool,
    pub busy: bool,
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
        self.connected && !self.read_only && !self.busy
    }
}

#[derive(Clone, Debug)]
pub enum Command {
    Home,
    Jog {
        axis: usize,
        mm: f32,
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
