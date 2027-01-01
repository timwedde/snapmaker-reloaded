//! Single admission point between remote clients and the panel's printer loop.
//! The network sees immutable snapshots. Only the owner can issue UART commands.
use crate::{
    gcode::{Entry, Info},
    machine::Status,
};
use std::net::Ipv4Addr;
use std::path::PathBuf;
use std::sync::{Arc, Mutex, mpsc};
use tokio::sync::{oneshot, watch};

#[derive(Clone, Default, PartialEq)]
pub struct Snapshot {
    pub status: Status,
    pub filename: String,
    pub usb: bool,
    pub estimated_time: Option<u32>,
    pub idle_minutes: u64,
    pub name: String,
    pub auto_standby: bool,
    pub controls_ready: bool,
    pub dark: bool,
    pub jog_speed: [u16; 2],
    pub standby_default: bool,
    pub standby_delay: u64,
    pub can_standby_now: bool,
    pub startup_video: Option<bool>,
    pub wifi_ssid: String,
    pub wifi_ip: String,
    pub files_revision: u64,
}

#[derive(serde::Deserialize)]
#[serde(rename_all = "lowercase")]
pub enum Axis {
    X,
    Y,
    Z,
}

#[derive(serde::Deserialize)]
#[serde(tag = "action", rename_all = "snake_case", deny_unknown_fields)]
pub enum Control {
    Home {},
    Jog { axis: Axis, mm: f32 },
    Switch { tool: usize },
    Target { heater: usize, celsius: u16 },
    Feed { tool: usize, unload: bool },
    LiveZ { tool: usize, delta: f32 },
    Light { brightness: u8 },
    AutoStandby { enabled: bool },
    MachineName { name: String },
    PanelTheme { dark: bool },
    JogSpeed { group: usize, speed: u16 },
    IdleTimeout { minutes: u64 },
    StandbyDefault { enabled: bool },
    StandbyDelay { seconds: u64 },
    StandbyNow {},
    WakeNow {},
    StartupVideo { enabled: bool },
}

pub enum Action {
    Control {
        operation: Control,
        issued: std::time::Instant,
        phase: crate::machine::Phase,
    },
    Uploaded {
        path: PathBuf,
    },
    Edit {
        entry: Entry,
        destination: Option<PathBuf>,
    },
    Start {
        path: PathBuf,
        info: Info,
        whole: bool,
    },
    Pause,
    Resume,
    Cancel,
    HoldJog {
        mask: u8,
        percent: u16,
    },
    Pair {
        code: String,
        client: String,
    },
}

pub type Reply = oneshot::Sender<Result<(), String>>;
pub struct Request {
    pub action: Action,
    pub dir: PathBuf,
    pub image: Option<rune_codecs::png::DecodedPng>,
    pub reply: Reply,
}

type Wake = Arc<Mutex<dyn Fn() + Send>>;

#[derive(Clone)]
pub struct Printer {
    pub history: crate::history::History,
    pub root: PathBuf,
    pub lan_ip: Option<Ipv4Addr>,
    pub status: watch::Receiver<Snapshot>,
    commands: mpsc::SyncSender<Request>,
    wake: Wake,
}

impl Printer {
    pub async fn request(&self, action: Action) -> Result<(), String> {
        let dir = match &action {
            Action::Start { path, .. }
            | Action::Uploaded { path }
            | Action::Edit {
                entry: Entry { path, .. },
                ..
            } => {
                let relative = path
                    .strip_prefix(&self.root)
                    .map_err(|_| "Outside G-code library")?;
                if !relative
                    .components()
                    .all(|p| matches!(p, std::path::Component::Normal(_)))
                {
                    return Err("Invalid G-code path".into());
                }
                relative.parent().ok_or("Missing filename")?.to_owned()
            }
            _ => PathBuf::new(),
        };
        let (action, image) = match action {
            Action::Start { path, info, whole } => {
                let preview =
                    tokio::task::spawn_blocking(move || crate::app::Preview::decode(info).fit())
                        .await
                        .map_err(|_| "Preview worker failed")?;
                (
                    Action::Start {
                        path,
                        info: preview.info,
                        whole,
                    },
                    preview.image,
                )
            }
            other => (other, None),
        };
        let (reply, result) = oneshot::channel();
        self.commands
            .try_send(Request {
                action,
                dir,
                reply,
                image,
            })
            .map_err(|_| "Printer unavailable or busy")?;
        self.wake.lock().unwrap()();
        result
            .await
            .map_err(|_| "Printer did not confirm the command".to_string())?
    }
}

#[cfg(test)]
pub fn test_printer(root: PathBuf, snapshot: Snapshot) -> (Printer, mpsc::Receiver<Request>) {
    let (commands, requests) = mpsc::sync_channel(4);
    let status = watch::channel(snapshot).1;
    (
        Printer {
            history: Default::default(),
            root,
            lan_ip: None,
            status,
            commands,
            wake: Arc::new(Mutex::new(|| {})),
        },
        requests,
    )
}

// Each generation has a separate queue. Revocation drops it synchronously,
// including any requests that had passed authentication but not yet run.
pub struct Endpoint {
    pub requests: mpsc::Receiver<Request>,
    pub status: watch::Sender<Snapshot>,
    pub failure: mpsc::Receiver<String>,
}
type Binding = (Printer, String, mpsc::SyncSender<String>);

pub struct Service {
    pub history: crate::history::History,
    wake: Wake,
    worker: Option<watch::Sender<Option<Binding>>>,
    pub endpoint: Option<Endpoint>,
}

impl Service {
    pub fn new(wake: impl Fn() + Send + 'static) -> Self {
        Self {
            history: Default::default(),
            wake: Arc::new(Mutex::new(wake)),
            worker: None,
            endpoint: None,
        }
    }

    pub fn disable(&mut self) {
        self.endpoint = None;
        if let Some(worker) = &self.worker {
            worker.send_replace(None);
        }
    }

    pub fn enable(
        &mut self,
        root: PathBuf,
        key: String,
        snapshot: Snapshot,
        lan_ip: Option<Ipv4Addr>,
    ) -> Result<(), String> {
        if self.worker.is_none() {
            let (worker, changes) = watch::channel(None);
            std::thread::Builder::new()
                .name("moonraker".into())
                .spawn(move || supervise(changes))
                .map_err(|e| e.to_string())?;
            self.worker = Some(worker);
        }
        let (commands, requests) = mpsc::sync_channel(4);
        let (status, rx) = watch::channel(snapshot);
        let (failed, failure) = mpsc::sync_channel(1);
        let printer = Printer {
            history: self.history.clone(),
            root,
            lan_ip,
            status: rx,
            commands,
            wake: self.wake.clone(),
        };
        self.endpoint = Some(Endpoint {
            requests,
            status,
            failure,
        });
        self.worker
            .as_ref()
            .unwrap()
            .send(Some((printer, key, failed)))
            .map_err(|_| "Network worker stopped".into())
    }
}

// Reset the entire runtime on disable or key rotation. This closes existing
// WebSockets and in-flight HTTP handlers before the next listener can bind.
fn supervise(mut changes: watch::Receiver<Option<Binding>>) {
    loop {
        let Ok(runtime) = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
        else {
            return;
        };
        if runtime.block_on(changes.wait_for(Option::is_some)).is_err() {
            return;
        }
        let Some((mut printer, key, failure)) = changes.borrow_and_update().clone() else {
            continue;
        };
        let wake = printer.wake.clone();
        let result = runtime.block_on(async {
            tokio::select! {
                biased;
                _ = changes.changed() => None,
                result = async {
                    std::fs::create_dir_all(&printer.root).map_err(|e|e.to_string())?;
                    printer.root = printer.root.canonicalize().map_err(|e|e.to_string())?;
                    crate::remote::serve(printer, key).await
                } => Some(result),
            }
        });
        if let Some(result) = result {
            let _ = failure.try_send(
                result
                    .err()
                    .unwrap_or_else(|| "Network server stopped".into()),
            );
            wake.lock().unwrap()();
            if runtime.block_on(changes.changed()).is_err() {
                return;
            }
        }
        if changes.has_changed().is_err() {
            return;
        }
    }
}
