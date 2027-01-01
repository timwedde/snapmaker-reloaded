//! UI and machine notification sounds played through Android SoundPool.

#[derive(Clone, Copy, PartialEq, Eq, Debug, Default)]
pub enum SoundMode {
    Off = 0,
    Alerts = 1,
    #[default]
    All = 2,
}

impl SoundMode {
    pub fn from_index(index: usize) -> Self {
        match index {
            0 => Self::Off,
            1 => Self::Alerts,
            _ => Self::All,
        }
    }

    pub fn index(self) -> usize {
        self as usize
    }

    pub fn subtitle(self) -> &'static str {
        match self {
            Self::Off => "Muted",
            Self::Alerts => "Print, upload & fault alerts",
            Self::All => "UI clicks & alerts",
        }
    }
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
#[repr(u8)]
pub enum Sound {
    Tap = 0,
    Tick = 1,
    ToggleOn = 2,
    ToggleOff = 3,
    HoldConfirm = 4,
    PrintStart = 5,
    PrintComplete = 6,
    PrintPaused = 7,
    PrintStopped = 8,
    CalibrationDone = 9,
    SlicerUpload = 10,
    PairRequest = 11,
    RemoteAction = 12,
    Fault = 13,
}

impl Sound {
    pub const fn is_ui(self) -> bool {
        matches!(
            self,
            Self::Tap | Self::Tick | Self::ToggleOn | Self::ToggleOff | Self::HoldConfirm
        )
    }

    pub fn should_play(self, mode: SoundMode, volume: u8) -> bool {
        if volume == 0 || mode == SoundMode::Off {
            return false;
        }
        !self.is_ui() || mode == SoundMode::All
    }
}
