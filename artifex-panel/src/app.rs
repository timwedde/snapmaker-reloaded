use crate::{
    gcode::{self, Entry, Info},
    machine::{Command, Phase, Status},
    settings::{self, Saved},
    sound::{Sound, SoundMode},
    view,
};
use rune::{App, AppSpec, Curve, Easing, Pixels, Tx};
use std::sync::{Arc, Mutex};
use std::{
    collections::{BTreeMap, VecDeque},
    path::PathBuf,
    sync::mpsc::{self, Receiver},
    time::{Duration, Instant},
};

mod hold_jog;
mod remote;
mod standby;

pub const MESH_ANGLES: [f32; 2] = [-0.62, 0.56];

pub const MONO_BOLD: &[u8] = include_bytes!("../assets/IBMPlexMono-Bold.ttf");

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum CalibrationPage {
    Setup,
    Mesh,
}

#[derive(Clone, Copy, PartialEq, Eq)]
pub enum Modal {
    Temperature(usize),
    Offset(usize),
    Wifi,
    CameraTune,
}

#[derive(Clone, Copy, PartialEq, Eq)]
pub enum HoldAction {
    StartPrint,
    PrintAgain,
    PausePrint,
    StopPrint,
    Standby,
    CalibrateZ,
    Home,
    DeleteSelected,
    ClearOsk,
    ForgetWifi,
    RotateKey,
    DiscardRecovery,
    RestartController,
}

const HOLD_DURATION: Duration = Duration::from_millis(550);
const HOLD_FEEDBACK: Duration = Duration::from_millis(400);

#[derive(Clone, PartialEq, Eq)]
pub enum OskField {
    RenameFile(usize),
    MachineName,
    Wifi,
}

#[derive(Clone)]
pub struct OskState {
    pub field: OskField,
    pub label: String,
    pub value: String,
    pub secret: bool,
    pub shift: bool,
    pub symbols: u8,
}

pub struct PairPrompt {
    pub code: String,
    pub client: String,
    pub expires: Instant,
    pub reply: crate::service::Reply,
}

pub(crate) struct Preview {
    pub info: Info,
    pub image: Option<rune_codecs::png::DecodedPng>,
}

impl Preview {
    pub fn decode(mut info: Info) -> Self {
        let image = info.thumbnail.take().and_then(|png| {
            rune_codecs::png::decode_rgba8(
                &png,
                rune_codecs::DecodeLimits {
                    max_width: 2048,
                    max_height: 2048,
                    ..Default::default()
                },
            )
            .ok()
        });
        Self { info, image }
    }

    // Keep full-size PNGs off the UI thread and out of the image atlases.
    pub fn fit(mut self) -> Self {
        if let Some(img) = &mut self.image
            && img.info.width.max(img.info.height) > 640
        {
            (img.info.width, img.info.height, img.pixels) =
                downscale_rgba(img.info.width, img.info.height, &img.pixels, 640, 640);
        }
        self
    }
}

pub struct TilePreview {
    pub seconds: Option<u32>,
    pub material: Option<String>,
    pub thumb: Option<(Pixels, f32)>,
}

struct TileRaw {
    seconds: Option<u32>,
    material: Option<String>,
    thumb: Option<(u32, u32, Vec<u8>)>,
}

fn downscale_rgba(w: u32, h: u32, src: &[u8], max_w: u32, max_h: u32) -> (u32, u32, Vec<u8>) {
    if w <= max_w && h <= max_h {
        return (w, h, src.to_vec());
    }
    let scale = (max_w as f32 / w as f32).min(max_h as f32 / h as f32);
    let dw = ((w as f32 * scale).round() as u32).max(1);
    let dh = ((h as f32 * scale).round() as u32).max(1);
    let mut dst = vec![0u8; (dw * dh * 4) as usize];
    for y in 0..dh {
        let y0 = (y * h) / dh;
        let y1 = (((y + 1) * h) / dh).max(y0 + 1).min(h);
        for x in 0..dw {
            let x0 = (x * w) / dw;
            let x1 = (((x + 1) * w) / dw).max(x0 + 1).min(w);
            let mut sum = [0u32; 4];
            let mut n = 0u32;
            for sy in y0..y1 {
                for sx in x0..x1 {
                    let p = ((sy * w + sx) * 4) as usize;
                    for c in 0..4 {
                        sum[c] += u32::from(src[p + c]);
                    }
                    n += 1;
                }
            }
            let out = ((y * dw + x) * 4) as usize;
            for c in 0..4 {
                dst[out + c] = (sum[c] / n) as u8;
            }
        }
    }
    (dw, dh, dst)
}

impl Preview {
    fn tile(&self) -> TileRaw {
        TileRaw {
            seconds: self.info.seconds,
            material: self.info.material.clone(),
            thumb: self
                .image
                .as_ref()
                .map(|img| downscale_rgba(img.info.width, img.info.height, &img.pixels, 144, 96)),
        }
    }
}

impl TilePreview {
    fn from_raw(raw: TileRaw) -> Self {
        let thumb = raw.thumb.map(|(w, h, rgba)| {
            let px = Pixels::new();
            px.set(w, h, rgba);
            (px, w as f32 / h.max(1) as f32)
        });
        Self {
            seconds: raw.seconds,
            material: raw.material,
            thumb,
        }
    }
}

fn read_preview((_index, path): (usize, PathBuf)) -> Result<Preview, String> {
    #[cfg(not(feature = "machine"))]
    if path.is_relative() {
        return Ok(Preview::decode(crate::simulator::example(
            _index,
            &path.to_string_lossy(),
        )));
    }
    gcode::inspect(&path).map(Preview::decode)
}

struct TileBatch {
    generation: u64,
    entries: Vec<(usize, PathBuf, bool)>,
}

enum Tile {
    File(TileRaw),
    Folder(Option<usize>),
}
type TileResult = (u64, usize, Tile);

fn tile_worker(
    wake: impl Fn() + Send + 'static,
) -> (mpsc::Sender<TileBatch>, Receiver<TileResult>) {
    let (tx, rx) = mpsc::channel::<TileBatch>();
    let (results, tiles) = mpsc::channel();
    std::thread::spawn(move || {
        let mut pending = None;
        while let Some(batch) = pending.take().or_else(|| rx.recv().ok()) {
            let batch = rx.try_iter().last().unwrap_or(batch);
            let mut last_wake = Instant::now();
            for (idx, path, folder) in batch.entries {
                if let Ok(newer) = rx.try_recv() {
                    pending = Some(newer);
                    break;
                }
                let tile = if folder {
                    Tile::Folder(gcode::child_count(&path))
                } else {
                    let Ok(preview) = read_preview((idx, path)) else {
                        continue;
                    };
                    Tile::File(preview.tile())
                };
                if results.send((batch.generation, idx, tile)).is_err() {
                    return;
                }
                if last_wake.elapsed() >= Duration::from_millis(50) {
                    wake();
                    last_wake = Instant::now();
                }
            }
            wake();
        }
    });
    (tx, tiles)
}

// Each request owns its reply channel. Replacing it drops stale replies, even
// when a previous USB call is still blocked in the kernel.
struct Reader<I, O> {
    requests: mpsc::Sender<(I, mpsc::Sender<O>)>,
    pending: Option<Receiver<O>>,
}

impl<I: Send + 'static, O: Send + 'static> Reader<I, O> {
    fn new(wake: impl Fn() + Send + 'static, read: fn(I) -> O) -> Self {
        let (requests, rx) = mpsc::channel::<(I, mpsc::Sender<O>)>();
        std::thread::spawn(move || {
            while let Ok(request) = rx.recv() {
                let (input, reply) = rx.try_iter().last().unwrap_or(request);
                if reply.send(read(input)).is_ok() {
                    wake();
                }
            }
        });
        Self {
            requests,
            pending: None,
        }
    }

    fn request(&mut self, input: I) {
        let (tx, rx) = mpsc::channel();
        self.pending = Some(rx);
        let _ = self.requests.send((input, tx));
    }

    fn take(&mut self) -> Option<O> {
        let result = self.pending.as_ref()?.try_recv();
        if matches!(result, Err(mpsc::TryRecvError::Empty)) {
            return None;
        }
        self.pending = None;
        result.ok()
    }
}

enum Write {
    History(crate::history::History, crate::history::Record),
    Settings(Saved),
    Delete(Vec<Entry>),
    Rename(Entry, PathBuf),
    RemoteEdit {
        entry: Entry,
        destination: Option<PathBuf>,
        active: Option<PathBuf>,
        reply: crate::service::Reply,
    },
}

enum Written {
    RemoteEdit,
    Settings(std::io::Result<()>),
    Files(Result<Option<PathBuf>, String>),
}

// Local and network edits share the writer, validity check and no-overwrite
// rule. Compare file identity as sdcardfs may resolve distinct case aliases.
fn edit_file(
    entry: &Entry,
    destination: Option<&std::path::Path>,
    active: Option<&std::path::Path>,
) -> Result<(), String> {
    let _guard = gcode::LIBRARY_WRITE.lock().unwrap();
    // Library entries originate under a canonical root. Recheck the parent
    // after queueing as it may have been replaced by a link in the meantime.
    let folder = entry.path.parent().ok_or("Missing library directory")?;
    if folder.canonicalize().as_deref().ok() != Some(folder) {
        return Err("Library directory changed".into());
    }
    let meta = entry.path.symlink_metadata().map_err(|e| e.to_string())?;
    if !meta.is_file() || meta.len() != entry.size || meta.modified().ok() != entry.modified {
        return Err(format!(
            "{} changed or disappeared. Reload the folder.",
            entry.name
        ));
    }
    if let Some(path) = active {
        let job = path
            .metadata()
            .map_err(|_| "Cannot verify the active print file")?;
        #[cfg(unix)]
        let same = {
            use std::os::unix::fs::MetadataExt;
            (job.dev(), job.ino()) == (meta.dev(), meta.ino())
        };
        #[cfg(not(unix))]
        let same = path.canonicalize().ok() == entry.path.canonicalize().ok();
        if same {
            return Err("The active print file cannot be changed".into());
        }
    }
    let Some(path) = destination else {
        return std::fs::remove_file(&entry.path)
            .map_err(|e| format!("Could not delete {}: {e}", entry.name));
    };
    if path.parent() != entry.path.parent() {
        return Err("Expected the same folder".into());
    }
    if path != entry.path {
        match path.symlink_metadata() {
            Err(e) if e.kind() == std::io::ErrorKind::NotFound => (),
            Err(e) => return Err(format!("Rename failed: {e}")),
            Ok(_) => return Err("A file with that name already exists.".into()),
        }
        std::fs::rename(&entry.path, path).map_err(|e| format!("Rename failed: {e}"))?;
    }
    Ok(())
}

fn rename(entry: Entry, path: PathBuf) -> Result<Option<PathBuf>, String> {
    edit_file(&entry, Some(&path), None)?;
    Ok(Some(path))
}

fn delete(entries: Vec<Entry>) -> Result<Option<PathBuf>, String> {
    let mut result = Ok(None);
    for entry in entries {
        if let Err(e) = edit_file(&entry, None, None) {
            result = Err(e);
        }
    }
    result
}

fn record_history(history: &crate::history::History, writes: &mpsc::Sender<Write>, status: &Status) {
    if let Some(record) = history.observe(status) {
        let _ = writes.send(Write::History(history.clone(), record));
    }
}

// Unlike reads, writes must run exactly once and in submission order.
fn writer(wake: impl Fn() + Send + 'static) -> (mpsc::Sender<Write>, Receiver<Written>) {
    let (tx, requests) = mpsc::channel();
    let (done, rx) = mpsc::channel();
    std::thread::spawn(move || {
        for request in requests {
            let result = match request {
                Write::RemoteEdit {
                    entry,
                    destination,
                    active,
                    reply,
                } => {
                    if !reply.is_closed() {
                        let _ = reply.send(edit_file(&entry, destination.as_deref(), active.as_deref()));
                    }
                    Written::RemoteEdit
                }
                Write::History(history, record) => {
                    // History persistence must never interrupt a running print.
                    if let Err(e) = history.save(&record) {
                        eprintln!("Could not save print history: {e}");
                    }
                    continue;
                }
                Write::Settings(saved) => Written::Settings(settings::save(&saved)),
                Write::Delete(entries) => Written::Files(delete(entries)),
                Write::Rename(entry, path) => Written::Files(rename(entry, path)),
            };
            if done.send(result).is_ok() {
                wake();
            }
        }
    });
    (tx, rx)
}

fn list_files((usb, dir): (bool, PathBuf)) -> Result<Vec<Entry>, String> {
    let root = library(usb);
    if !usb {
        std::fs::create_dir_all(&root).map_err(|e| e.to_string())?;
    }
    let entries = gcode::entries(&root, &dir).map_err(|e| {
        format!(
            "{} storage unavailable. {e}",
            if usb { "USB" } else { "Local" }
        )
    })?;
    #[cfg(not(feature = "machine"))]
    if !usb
        && dir.as_os_str().is_empty()
        && entries.is_empty()
        && std::env::var_os("ARTISAN_FILES").is_none()
    {
        return Ok(crate::simulator::examples());
    }
    Ok(entries)
}

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Selector {
    JogMode,
    StepSize,
    HoldSpeed,
    Light,
    Jog(usize),
    Theme,
    SoundMode,
    SoundVolume,
    IdleTimeout,
    StandbyDelay,
    CamRotate,
    CamRes,
    CamFlicker,
    CamBright,
    CamExp,
    CamWb,
}

// Group fingers landing together into one coordinated planner line.
const JOG_WINDOW: Duration = Duration::from_millis(32);
const JOG_EXPIRY: Duration = Duration::from_millis(250);
struct Jog {
    delta: [f32; 3],
    at: Instant,
}

pub struct State {
    pub toast: Option<Toast>,
    #[cfg(feature = "machine")]
    pub startup_pending: bool,
    #[cfg(feature = "machine")]
    pub update_selection: Option<(bool, bool)>,
    #[cfg(feature = "machine")]
    pub staged_update: bool,
    pub status: Status,
    pub dark: bool,
    pub page: usize,
    #[cfg(target_os = "android")]
    pub next_page: Option<usize>,
    pub settings_cat: usize,
    pub wifi: crate::wifi::Wifi,
    pub camera: crate::camera::Camera,
    camera_wake: Arc<Mutex<Box<dyn Fn() + Send>>>,
    pub machine_name: String,
    pub remote_enabled: bool,
    pub remote_ip: Option<std::net::Ipv4Addr>,
    next_ip_check: Instant,
    pub remote_key: String,
    pub reveal_key_until: Option<Instant>,
    service: crate::service::Service,
    uploaded: Option<(PathBuf, PathBuf)>,
    pub tool: usize,
    pub step: usize,
    pub hold_mode: bool,
    pub hold_speed: usize,
    continuous: Option<hold_jog::Continuous>,
    pub jog_speed: [u16; 2],
    pub z_step: usize,
    pub whole_bed: bool,
    zone_manual: bool,
    brightness: u8,
    pub sound_mode: SoundMode,
    pub sound_volume: u8,
    pending_sounds: Vec<(Sound, f32)>,
    pub selector_preview: Option<(Selector, usize)>,
    pub pending_light: Option<u8>,
    restore_light: bool,
    pub homing: bool,
    active_jog: Option<Jog>,
    jogs: VecDeque<Jog>,
    pub print_options: bool,
    pub standby_preview: Option<bool>,
    pub idle_minutes: u64,
    idle_deadline: Option<Instant>,
    pub standby_default: bool,
    pub standby_delay: u64,
    print_active: bool,
    pub auto_standby: bool,
    standby_deadline: Option<Instant>,
    pub standby_seconds: Option<u64>,
    pub calibration_page: Option<CalibrationPage>,
    pub calibration_save_pending: bool,
    pub grid: usize,
    pub bed_temp: u16,
    pub surface: bool,
    pub mesh_angles: [f32; 2],
    pub modal: Option<Modal>,
    pub pair_request: Option<PairPrompt>,
    pub osk: Option<OskState>,
    pub hold: Option<(HoldAction, Instant)>,
    completed_hold: Option<(HoldAction, Instant, Phase)>,
    pub draft: u16,
    pub fresh: bool,
    pub usb: bool,
    pub usb_available: bool,
    next_usb_check: Instant,
    pub waiting_for_storage: bool,
    pub dir: PathBuf,
    pub files: Vec<Entry>,
    pub tiles: BTreeMap<usize, TilePreview>,
    pub selected: Option<usize>,
    preview_deadline: Option<Instant>,
    pub batch_mode: bool,
    pub batch_sel: Vec<usize>,
    pub info: Option<Info>,
    pub previous_info: Option<Info>,
    pub preview: Pixels,
    pub ratio: Option<f32>,
    pub error: Option<String>,
    dismissed_error: Option<String>,
    writes: mpsc::Sender<Write>,
    written: Receiver<Written>,
    changing_files: bool,
    files_revision: u64,
    renamed: Option<PathBuf>,
    previews: Reader<(usize, PathBuf), Result<(Preview, TileRaw, Option<bool>), String>>,
    listing: Reader<(bool, PathBuf), Result<Vec<Entry>, String>>,
    probe: Reader<Option<PathBuf>, StorageProbe>,
    tile_window: std::ops::Range<usize>,
    tile_req: mpsc::Sender<TileBatch>,
    tile_rx: Receiver<TileResult>,
    pub tile_gen: u64,
    #[cfg(feature = "machine")]
    commands: mpsc::Sender<Command>,
    #[cfg(feature = "machine")]
    updates: Arc<Mutex<Status>>,
    #[cfg(not(feature = "machine"))]
    sim: crate::simulator::Simulation,
}

// During Direct Boot the user storage mount can lag behind the launcher.
fn local_storage_ready() -> bool {
    !cfg!(all(target_os = "android", feature = "machine"))
        || std::path::Path::new("/sdcard/Android/data").is_dir()
}

pub(crate) fn library(usb: bool) -> PathBuf {
    if cfg!(target_os = "android") {
        return PathBuf::from(if usb {
            "/mnt/media_rw"
        } else {
            if cfg!(feature = "machine") {
                "/sdcard/Android/data/dev.snapmaker.artisanpanel.machine/files/Gcode"
            } else {
                "/sdcard/Android/data/dev.snapmaker.artisanpanel/files/Gcode"
            }
        });
    }
    std::env::var_os(if usb { "ARTISAN_USB" } else { "ARTISAN_FILES" })
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from(if usb { "USB" } else { "Gcode" }))
}
const USB_INTERVAL: Duration = Duration::from_secs(1);

pub struct Toast {
    pub title: &'static str,
    pub detail: String,
    pub review: bool,
    pub expires: Instant,
}

impl Toast {
    pub fn bounds(&self, w: f32, h: f32) -> (f32, f32, f32, f32) {
        let width = if self.review { 564. } else { 466. };
        (
            (w + crate::view::FULL_W) / 2. - width - 20.,
            (h - crate::view::FULL_H) / 2. + 62.,
            width,
            96.,
        )
    }
}

struct StorageProbe {
    available: bool,
    valid: bool,
    #[cfg(feature = "machine")]
    staged: bool,
}

fn usb_available() -> bool {
    let root = library(true);
    // The Artisan keeps /mnt/media_rw even when the last drive is removed.
    // On desktop the configured directory itself represents a drive.
    let Ok(entries) = root.read_dir() else {
        return false;
    };
    !cfg!(target_os = "android")
        || entries.flatten().any(|entry| {
            !entry.file_name().as_encoded_bytes().starts_with(b".")
                && entry.file_type().is_ok_and(|kind| kind.is_dir())
                && entry.path().read_dir().is_ok()
        })
}

impl State {
    pub fn new() -> Self {
        Self::with_wake(|| {})
    }
    pub fn with_wake(wake: impl Fn() + Clone + Send + 'static) -> Self {
        #[cfg(not(feature = "machine"))]
        { Self::init(wake) }
        #[cfg(feature = "machine")]
        {
            let (commands, rx) = mpsc::channel();
            let shared = Arc::new(Mutex::new(Status::default()));
            let panel = Self::init(wake.clone(), commands, shared.clone());
            let history = panel.service.history.clone();
            let writes = panel.writes.clone();
            std::thread::spawn(move || {
                let path = std::env::var_os("ARTISAN_UART")
                    .map(PathBuf::from)
                    .unwrap_or_else(|| "/dev/ttyMSM2".into());
                let publish = |next: &Status| {
                    record_history(&history, &writes, next);
                    let mut current = shared.lock().unwrap();
                    if *current != *next {
                        current.clone_from(next);
                        drop(current);
                        wake();
                    }
                };
                if let Err(e) = crate::controller::run(path, rx, &publish) {
                    let mut state = shared.lock().unwrap();
                    state.update = None;
                    state.saved_mesh = None;
                    state.connected = false;
                    state.xyz = None;
                    state.busy = false;
                    state.error = Some(e);
                    record_history(&history, &writes, &state);
                    drop(state);
                    wake();
                }
            });
            panel
        }
    }

    fn init(
        wake: impl Fn() + Clone + Send + 'static,
        #[cfg(feature = "machine")] commands: mpsc::Sender<Command>,
        #[cfg(feature = "machine")] updates: Arc<Mutex<Status>>,
    ) -> Self {
        let previews = Reader::new(wake.clone(), |(index, path): (usize, PathBuf)| {
            let preview = read_preview((index, path.clone()))?.fit();
            let tile = preview.tile();
            let zone = {
                #[cfg(not(feature = "machine"))]
                if path.is_relative() {
                    None
                } else {
                    gcode::detect_zone(&path)
                }
                #[cfg(feature = "machine")]
                {
                    gcode::detect_zone(&path)
                }
            };
            Ok((preview, tile, zone))
        });
        let listing = Reader::new(wake.clone(), list_files);
        let probe = Reader::new(wake.clone(), |dir: Option<PathBuf>| {
            let available = usb_available();
            StorageProbe {
                available,
                valid: available && dir.is_none_or(|d| library(true).join(d).is_dir()),
                #[cfg(feature = "machine")]
                staged: crate::controller::staged_update(),
            }
        });
        let (writes, written) = writer(wake.clone());
        let service = crate::service::Service::new(wake.clone());
        let camera_wake: Arc<Mutex<Box<dyn Fn() + Send>>> =
            Arc::new(Mutex::new(Box::new(wake.clone())));
        let (tile_req, tile_rx) = tile_worker(wake);
        let saved = settings::load();
        let mut s = Self {
            status: Status::default(),
            dark: saved.dark,
            page: 0,
            #[cfg(target_os = "android")]
            next_page: None,
            settings_cat: 0,
            wifi: Default::default(),
            camera: crate::camera::Camera::new(saved.camera),
            camera_wake,
            machine_name: saved.machine_name,
            service,
            uploaded: None,
            remote_enabled: saved.remote_enabled && !cfg!(test),
            remote_key: saved.remote_key,
            remote_ip: None,
            next_ip_check: Instant::now(),
            reveal_key_until: None,
            tool: 0,
            step: 2,
            hold_mode: false,
            hold_speed: 2,
            continuous: None,
            jog_speed: saved.jog_speed,
            z_step: 0,
            whole_bed: false,
            zone_manual: false,
            brightness: saved.brightness,
            sound_mode: saved.sound_mode,
            sound_volume: saved.sound_volume,
            pending_sounds: Vec::new(),
            selector_preview: None,
            pending_light: None,
            restore_light: true,
            homing: false,
            active_jog: None,
            jogs: VecDeque::new(),
            print_options: false,
            standby_preview: None,
            idle_minutes: saved.idle_minutes,
            idle_deadline: None,
            standby_default: saved.standby_default,
            standby_delay: saved.standby_delay,
            print_active: false,
            auto_standby: false,
            standby_deadline: None,
            standby_seconds: None,
            calibration_page: None,
            calibration_save_pending: false,
            grid: saved.grid,
            bed_temp: saved.bed_temp,
            surface: false,
            mesh_angles: MESH_ANGLES,
            modal: None,
            toast: None,
            #[cfg(feature = "machine")]
            startup_pending: true,
            #[cfg(feature = "machine")]
            update_selection: None,
            #[cfg(feature = "machine")]
            staged_update: false,
            pair_request: None,
            osk: None,
            hold: None,
            completed_hold: None,
            draft: 0,
            fresh: true,
            usb: false,
            usb_available: false,
            next_usb_check: Instant::now(),
            waiting_for_storage: false,
            dir: Default::default(),
            files: vec![],
            tiles: BTreeMap::new(),
            selected: None,
            preview_deadline: None,
            batch_mode: false,
            batch_sel: Vec::new(),
            info: None,
            previous_info: None,
            preview: Pixels::new(),
            ratio: None,
            error: None,
            dismissed_error: None,
            writes,
            written,
            changing_files: false,
            files_revision: 0,
            renamed: None,
            previews,
            listing,
            probe,
            tile_window: 0..0,
            tile_req,
            tile_rx,
            tile_gen: 0,
            #[cfg(feature = "machine")]
            commands,
            #[cfg(feature = "machine")]
            updates,
            #[cfg(not(feature = "machine"))]
            sim: Default::default(),
        };
        #[cfg(not(feature = "machine"))]
        {
            s.wifi.examples();
            s.status.connected = true;
            s.status.has_light = true;
            s.status.brightness = Some(s.brightness);
            s.status.actual = [24., 24., 23.];
            s.status.cool_and_idle = true;
        }
        s.browse(false, PathBuf::new());
        s
    }
    pub fn browse(&mut self, usb: bool, dir: PathBuf) {
        if self.status.busy || self.changing_files {
            return;
        }
        self.usb = usb;
        self.dir = dir;
        self.reset_files();
        self.waiting_for_storage = !usb && !local_storage_ready();
        if !self.waiting_for_storage {
            self.listing.request((usb, self.dir.clone()));
        }
    }

    fn reset_files(&mut self) {
        self.renamed = None;
        if matches!(
            self.osk.as_ref().map(|o| &o.field),
            Some(OskField::RenameFile(_))
        ) {
            self.osk = None;
        }
        self.previews.pending = None;
        self.zone_manual = false;
        self.selected = None;
        self.batch_mode = false;
        self.batch_sel.clear();
        self.info = None;
        self.previous_info = None;
        self.error = None;
        self.ratio = None;
        self.tile_gen = self.tile_gen.wrapping_add(1);
        self.files.clear();
        self.tiles.clear();
        self.hold = None;
        self.probe.pending = None;
        self.listing.pending = None;
        self.request_tiles(0..0);
    }

    fn change_files(&mut self, request: Write) {
        if self.writes.send(request).is_err() {
            self.error = Some("Storage writer stopped.".into());
            return;
        }
        // Invalidate held actions, selected preview and all row callbacks before
        // returning to the input loop. Only the completion can reload this folder.
        self.reset_files();
        self.changing_files = true;
    }

    pub fn listing_files(&self) -> bool {
        self.changing_files || self.listing.pending.is_some()
    }

    pub fn request_tiles(&mut self, visible: std::ops::Range<usize>) {
        // Keep a few screens for reverse scrolling. Decode visible entries first.
        self.tile_window =
            visible.start.saturating_sub(24)..(visible.end + 24).min(self.files.len());
        self.tiles.retain(|i, _| self.tile_window.contains(i));
        let before = visible.start.saturating_sub(6)..visible.start;
        let after = visible.end..(visible.end + 6).min(self.files.len());
        let entries = visible
            .chain(after)
            .chain(before.rev())
            .filter_map(|i| {
                let e = self.files.get(i)?;
                if self.tiles.contains_key(&i)
                    || e.children.is_some()
                    || (self.selected == Some(i) && self.previews.pending.is_some())
                {
                    return None;
                }
                Some((i, e.path.clone(), e.folder))
            })
            .collect();
        let _ = self.tile_req.send(TileBatch {
            generation: self.tile_gen,
            entries,
        });
    }

    pub fn preview_pending(&self) -> bool {
        self.previews.pending.is_some()
    }

    pub fn show_loading(&self) -> bool {
        self.preview_pending() && self.preview_deadline.is_none()
    }

    pub fn select(&mut self, i: usize) {
        if self.status.busy {
            return;
        }
        let Some(file) = self.files.get(i) else {
            return;
        };
        if file.folder {
            self.browse(self.usb, self.dir.join(&file.name));
            return;
        }
        // Keep the last complete preview visible until the latest read finishes.
        if let Some(info) = self.info.take() {
            self.previous_info = Some(info);
        }
        self.selected = Some(i);
        self.preview_deadline = Some(Instant::now() + Duration::from_millis(150));
        self.hold = None;
        self.zone_manual = false;
        self.previews.request((i, file.path.clone()));
    }
    pub fn enter_batch(&mut self, i: usize) {
        if self.status.busy || self.files.get(i).is_none_or(|e| e.folder) {
            return;
        }
        self.hold = None;
        self.batch_mode = true;
        self.batch_sel.clear();
        self.batch_sel.push(i);
    }
    pub fn toggle_batch_item(&mut self, i: usize) {
        if self.files.get(i).is_none_or(|e| e.folder) {
            return;
        }
        self.hold = None;
        match self.batch_sel.binary_search(&i) {
            Ok(pos) => {
                self.batch_sel.remove(pos);
            }
            Err(pos) => self.batch_sel.insert(pos, i),
        }
    }
    pub fn file_indices(&self) -> std::ops::Range<usize> {
        // Directory listings sort folders before files.
        self.files.partition_point(|e| e.folder)..self.files.len()
    }
    pub fn toggle_batch_all(&mut self) {
        self.hold = None;
        let files = self.file_indices();
        if self.batch_sel.len() == files.len() {
            self.batch_sel.clear();
        } else {
            self.batch_sel = files.collect();
        }
    }

    pub fn notify(&mut self, title: &'static str, detail: String, review: bool) {
        self.toast = Some(Toast {
            title,
            detail,
            review,
            expires: Instant::now() + Duration::from_secs(if review { 14 } else { 7 }),
        });
    }

    pub fn update_available(&self) -> bool {
        #[cfg(feature = "machine")]
        return self
            .status
            .offer
            .as_ref()
            .is_some_and(|o| o.panel || o.controller);
        #[cfg(not(feature = "machine"))]
        false
    }

    pub fn navigate(&mut self, page: usize, tx: &mut Tx) {
        if self.status.busy {
            return;
        }
        #[cfg(target_os = "android")]
        if self.page != page {
            // Complete the input dispatch on the old tree before changing tabs.
            self.next_page = Some(page);
            tx.live_only();
            return;
        }
        self.enter_page(page);
        tx.instant();
    }

    pub fn enter_page(&mut self, page: usize) {
        self.cancel_jogs();
        self.exit_batch();
        self.toast = None;
        self.page = page;
        self.reveal_key_until = None;
        self.tool = self.status.tool;
    }

    pub fn exit_batch(&mut self) {
        self.hold = None;
        self.batch_mode = false;
        self.batch_sel.clear();
    }
    pub fn delete_selected_files(&mut self) {
        if self.status.busy
            || self.status.phase != Phase::Idle
            || !self.batch_mode
            || self.batch_sel.is_empty()
        {
            return;
        }
        if self.files.first().is_some_and(|e| e.path.is_absolute()) {
            let entries = self
                .batch_sel
                .iter()
                .filter_map(|&i| self.files.get(i))
                .filter(|e| !e.folder)
                .cloned()
                .collect();
            self.change_files(Write::Delete(entries));
            return;
        }
        for i in self.batch_sel.drain(..).rev() {
            self.files.remove(i);
        }
        self.tile_gen += 1;
        self.tile_window = 0..0;
        self.tiles.clear();
        self.previews.pending = None;
        self.zone_manual = false;
        self.batch_mode = false;
        self.selected = None;
        self.info = None;
        self.previous_info = None;
        self.ratio = None;
        if let Some(first) = self.file_indices().next() {
            self.select(first);
        }
    }
    pub fn toggle_standby_default(&mut self) {
        self.standby_default = !self.standby_default;
        self.save_settings();
    }
    fn save_settings(&mut self) {
        if self
            .writes
            .send(Write::Settings(Saved {
                dark: self.dark,
                machine_name: self.machine_name.clone(),
                remote_enabled: self.remote_enabled,
                remote_key: self.remote_key.clone(),
                camera: self.camera.config,
                grid: self.grid,
                bed_temp: self.bed_temp,
                jog_speed: self.jog_speed,
                brightness: self.brightness,
                sound_mode: self.sound_mode,
                sound_volume: self.sound_volume,
                idle_minutes: self.idle_minutes,
                standby_default: self.standby_default,
                standby_delay: self.standby_delay,
            }))
            .is_err()
        {
            self.error = Some("Storage writer stopped.".into());
        }
    }
    pub fn apply_selector(&mut self, kind: Selector, index: usize) {
        match kind {
            Selector::JogMode => {
                if self.jog_configurable() {
                    self.hold_mode = index == 1;
                }
            }
            Selector::StepSize => {
                if !self.hold_mode {
                    self.step = index;
                }
            }
            Selector::HoldSpeed => {
                if self.hold_mode && self.jog_configurable() {
                    self.hold_speed = index;
                }
            }
            Selector::IdleTimeout => {
                self.idle_minutes = settings::IDLE_MINUTES[index];
                self.idle_deadline = None;
                self.save_settings();
            }
            Selector::StandbyDelay => {
                self.standby_delay = settings::STANDBY_DELAYS[index];
                self.save_settings();
            }
            Selector::Theme => self.set_dark(index == 1),
            Selector::SoundMode => {
                let next = SoundMode::from_index(index);
                if self.sound_mode != next {
                    self.sound_mode = next;
                    self.save_settings();
                    self.play(Sound::Tap);
                }
            }
            Selector::SoundVolume => {
                let level = (index as u8 * 20).min(100);
                if self.sound_volume != level {
                    self.sound_volume = level;
                    self.save_settings();
                    self.play_at(Sound::Tap, level);
                }
            }
            Selector::Jog(group) => {
                self.set_jog_speed(group, crate::machine::JOG_SPEEDS[group][index])
            }
            Selector::Light => {
                let level = index as u8 * 20;
                if self.status.brightness != Some(level) && self.status.ready() {
                    self.send(Command::Light(level));
                    self.pending_light = self.status.busy.then_some(level);
                }
            }
            Selector::CamRotate => {
                self.camera.config.rotate = (index as u8).min(3);
                self.camera.sync_config();
                self.save_settings();
            }
            Selector::CamRes => {
                self.camera.config.resolution = (index as u8).min(2);
                self.camera.sync_config();
                self.save_settings();
            }
            Selector::CamFlicker => {
                self.camera.config.flicker = (index as u8).min(2);
                self.camera.sync_config();
                self.save_settings();
            }
            Selector::CamBright => {
                self.camera.config.brightness = (index as u8).min(4);
                self.camera.sync_config();
                self.save_settings();
            }
            Selector::CamExp => {
                self.camera.config.exposure = (index as u8).min(4);
                self.camera.sync_config();
                self.save_settings();
            }
            Selector::CamWb => {
                self.camera.config.white_balance = (index as u8).min(4);
                self.camera.sync_config();
                self.save_settings();
            }
        }
    }

    pub fn cycle_camera_rotation(&mut self) {
        self.camera.config.rotate = (self.camera.config.rotate + 1) % 4;
        self.camera.sync_config();
        self.save_settings();
    }

    pub fn reset_camera_tuning(&mut self) {
        self.camera.config.reset_tuning();
        self.camera.sync_config();
        self.save_settings();
    }

    pub fn toggle_camera_light(&mut self) {
        let on = self.pending_light.or(self.status.brightness).unwrap_or(self.brightness) > 0;
        let level = if on { 0 } else { 100 };
        if self.status.ready() && self.status.has_light {
            self.send(Command::Light(level));
            self.pending_light = self.status.busy.then_some(level);
        }
    }

    fn poll_camera(&mut self, tx: &mut Tx) -> bool {
        let in_job = matches!(
            self.status.phase,
            Phase::Starting
                | Phase::Heating
                | Phase::Printing
                | Phase::Pausing
                | Phase::Paused
                | Phase::Resuming
        );
        let on_cam_settings = self.status.phase == Phase::Idle
            && self.calibration_page.is_none()
            && self.page == 4
            && self.settings_cat == 3;
        let watch_presence = in_job
            || (self.status.phase == Phase::Idle
                && self.calibration_page.is_none()
                && self.page == 4);
        let want_stream = self.standby_seconds.is_none()
            && !matches!(self.status.phase, Phase::Standby | Phase::Waking)
            && (self.camera.full
                || on_cam_settings
                || (in_job && self.camera.print_view && !self.print_options));
        let light_on = self
            .pending_light
            .or(self.status.brightness)
            .unwrap_or(self.brightness)
            > 0;
        let wake_slot = self.camera_wake.clone();
        let wake = move || {
            if let Ok(cb) = wake_slot.lock() {
                cb();
            }
        };
        let dirty = self
            .camera
            .tick(want_stream, watch_presence, light_on, &wake, tx);
        if !self.camera.connected && self.modal == Some(Modal::CameraTune) {
            self.modal = None;
        }
        dirty
    }

    fn set_dark(&mut self, dark: bool) {
        if self.dark != dark {
            self.dark = dark;
            self.save_settings();
        }
    }
    pub fn set_grid(&mut self, grid: usize) {
        if self.grid != grid {
            self.grid = grid;
            self.save_settings();
        }
    }
    pub fn set_bed_temp(&mut self, celsius: u16) {
        let clamped = celsius.clamp(50, 80);
        if self.bed_temp != clamped {
            self.bed_temp = clamped;
            self.save_settings();
        }
    }
    pub(in crate::app) fn set_jog_speed(&mut self, group: usize, speed: u16) {
        if self.jog_speed[group] != speed {
            self.jog_speed[group] = speed;
            self.save_settings();
        }
    }
    pub fn toggle_whole_bed(&mut self) {
        self.zone_manual = true;
        self.whole_bed = !self.whole_bed;
    }
    pub fn open_osk(
        &mut self,
        field: OskField,
        label: impl Into<String>,
        value: impl Into<String>,
    ) {
        self.open_osk_with(field, label, value, false);
    }
    pub fn open_osk_secret(
        &mut self,
        field: OskField,
        label: impl Into<String>,
        value: impl Into<String>,
    ) {
        self.open_osk_with(field, label, value, true);
    }
    fn open_osk_with(
        &mut self,
        field: OskField,
        label: impl Into<String>,
        value: impl Into<String>,
        secret: bool,
    ) {
        self.modal = None;
        self.osk = Some(OskState {
            field,
            label: label.into(),
            value: value.into(),
            secret,
            shift: false,
            symbols: 0,
        });
    }
    pub fn commit_osk(&mut self) {
        let Some(osk) = self.osk.take() else {
            return;
        };
        let val = osk.value.trim();
        match osk.field {
            OskField::Wifi => self.connect_wifi(&osk.value),
            _ if val.is_empty() => {}
            OskField::MachineName => {
                self.machine_name = val.to_owned();
                self.save_settings();
            }
            OskField::RenameFile(i) => self.rename_file(i, val),
        }
    }
    fn rename_file(&mut self, i: usize, raw_name: &str) {
        if self.status.busy
            || self.status.phase != Phase::Idle
            || !self.batch_mode
            || self.batch_sel != [i]
        {
            return;
        }
        let Some(entry) = self.files.get(i).cloned() else {
            return;
        };
        if raw_name.contains('/') || raw_name.contains('\\') || raw_name == "." || raw_name == ".."
        {
            self.error = Some("Invalid filename.".into());
            return;
        }
        let ext = entry
            .path
            .extension()
            .and_then(|e| e.to_str())
            .unwrap_or("gcode");
        let lower = raw_name.to_ascii_lowercase();
        let final_name = if lower.ends_with(".gcode") || lower.ends_with(".gco") {
            raw_name.to_owned()
        } else {
            format!("{raw_name}.{ext}")
        };
        if entry.path.is_absolute() {
            let path = entry.path.with_file_name(final_name);
            self.change_files(Write::Rename(entry, path));
            return;
        }
        self.files[i].path = PathBuf::from(&final_name);
        self.files[i].name = final_name;
        self.tile_gen += 1;
        self.batch_mode = false;
        self.batch_sel.clear();
        self.select(i);
    }
    pub fn hold_completed(&self, action: HoldAction) -> bool {
        self.completed_hold.is_some_and(|(a, _, _)| a == action)
    }

    // Only the presentation lingers. Commands and telemetry use the live phase.
    pub fn feedback_phase(&self) -> Option<Phase> {
        match self.completed_hold {
            Some((
                HoldAction::StartPrint
                | HoldAction::PrintAgain
                | HoldAction::PausePrint
                | HoldAction::StopPrint
                | HoldAction::CalibrateZ
                | HoldAction::Standby
                | HoldAction::DiscardRecovery
                | HoldAction::RestartController,
                _,
                phase,
            )) => Some(phase),
            _ => None,
        }
    }

    pub fn hold_progress(&self, action: HoldAction) -> f32 {
        match self.hold {
            Some((a, start)) if a == action => {
                (start.elapsed().as_secs_f32() / HOLD_DURATION.as_secs_f32()).clamp(0., 1.)
            }
            _ => 0.,
        }
    }
    pub fn set_hold(&mut self, action: HoldAction, pressing: bool, tx: &mut Tx) {
        if pressing && action == HoldAction::Home && !self.jogs.is_empty() {
            return;
        }
        if pressing && action == HoldAction::StartPrint && self.preview_pending() {
            return;
        }
        if pressing {
            self.completed_hold = None;
            self.hold = Some((action, Instant::now()));
            tx.wake_after(Duration::from_millis(16));
        } else if self.hold.is_some_and(|(a, _)| a == action) {
            self.hold = None;
            tx.instant();
        }
    }
    pub fn play(&mut self, sound: Sound) {
        if sound.should_play(self.sound_mode, self.sound_volume) {
            self.play_at(sound, self.sound_volume);
        }
    }

    pub fn play_at(&mut self, sound: Sound, volume: u8) {
        if volume == 0 {
            return;
        }
        if self.pending_sounds.len() < 8 {
            self.pending_sounds.push((sound, f32::from(volume) / 100.));
        }
    }

    pub fn play_toggle(&mut self, on: bool) {
        self.play(if on { Sound::ToggleOn } else { Sound::ToggleOff });
    }

    pub fn play_selector_preview(&mut self, kind: Selector, index: usize) {
        if kind == Selector::SoundVolume {
            let level = (index as u8 * 20).min(100);
            if level > 0 && self.sound_mode != SoundMode::Off {
                self.play_at(Sound::Tick, level);
            }
        } else {
            self.play(Sound::Tick);
        }
    }

    pub fn has_pending_sound(&self) -> bool {
        !self.pending_sounds.is_empty()
    }

    #[cfg(all(target_os = "android", feature = "machine"))]
    pub fn take_sounds(&mut self) -> Vec<(Sound, f32)> {
        std::mem::take(&mut self.pending_sounds)
    }

    fn fire_hold(&mut self, action: HoldAction) {
        match action {
            HoldAction::StartPrint | HoldAction::PrintAgain => {
                if self.status.read_only {
                    self.error = Some(
                        "The controller did not confirm a clear, versioned fault report. Check for faults and install matching Artifex controller firmware before using machine controls."
                            .into(),
                    );
                    self.play(Sound::Fault);
                } else {
                    let limited = self
                        .info
                        .as_ref()
                        .and_then(|i| i.bed)
                        .is_some_and(|t| t > 80);
                    let whole = !limited && self.whole_bed;
                    self.start_job(whole, action == HoldAction::PrintAgain);
                }
            }
            HoldAction::Standby => {
                if self.can_standby_now() && self.page == 4 && self.settings_cat == 4 {
                    self.play(Sound::HoldConfirm);
                    self.send(Command::EnterStandby);
                }
            }
            HoldAction::PausePrint => {
                if self.status.ready() && self.status.phase == Phase::Printing {
                    self.play(Sound::HoldConfirm);
                    self.send(Command::Pause);
                }
            }
            HoldAction::StopPrint => {
                self.play(Sound::HoldConfirm);
                self.modal = None;
                self.send(Command::Stop);
            }
            HoldAction::CalibrateZ => {
                if self.status.ready() && self.status.phase == Phase::Idle {
                    self.play(Sound::HoldConfirm);
                    self.send(Command::CalibrateZ);
                }
            }
            HoldAction::Home => {
                if self.status.ready() {
                    self.play(Sound::HoldConfirm);
                    self.send(Command::Home);
                    self.homing = self.status.busy;
                }
            }
            HoldAction::DeleteSelected => {
                self.play(Sound::HoldConfirm);
                self.delete_selected_files();
            }
            HoldAction::ForgetWifi => {
                self.play(Sound::HoldConfirm);
                self.forget_wifi();
            }
            HoldAction::RotateKey => {
                if self.remote_enabled && self.page == 4 && self.settings_cat == 6 {
                    self.play(Sound::HoldConfirm);
                    self.rotate_key();
                }
            }
            HoldAction::ClearOsk => {
                if let Some(osk) = &mut self.osk {
                    osk.value.clear();
                    self.play(Sound::HoldConfirm);
                }
            }
            HoldAction::DiscardRecovery => {
                if self.status.connected {
                    self.play(Sound::HoldConfirm);
                    self.dismissed_error = None;
                    self.send(Command::DiscardRecovery);
                }
            }
            HoldAction::RestartController => {
                if self.status.connected {
                    self.play(Sound::HoldConfirm);
                    self.dismissed_error = None;
                    self.send(Command::RestartController);
                }
            }
        }
    }
    fn set_info(&mut self, Preview { info, image }: Preview) {
        self.ratio = None;
        if let Some(img) = image {
            self.ratio = Some(img.info.width as f32 / img.info.height as f32);
            self.preview
                .set(img.info.width, img.info.height, img.pixels);
        }
        self.info = Some(info);
    }
    pub fn edit_target(&mut self, i: usize) {
        self.draft = self.status.targets[i];
        self.fresh = true;
        self.modal = Some(Modal::Temperature(i));
    }
    fn start_job(&mut self, whole: bool, repeat: bool) {
        if let Some(i) = self.selected
            && let Some(info) = &self.info
        {
            self.modal = None;
            self.send(Command::Start {
                path: self.files[i].path.clone(),
                whole,
                revision: info.revision,
                repeat,
            });
        }
    }
    pub fn respond_pair(&mut self, approve: bool) {
        if let Some(prompt) = self.pair_request.take() {
            let _ = prompt.reply.send(if approve {
                Ok(())
            } else {
                Err("Declined on printer".into())
            });
        }
    }

    pub fn visible_error(&self) -> Option<&str> {
        if let Some(e) = self.error.as_deref() {
            return Some(e);
        }
        let e = self.status.error.as_deref()?;
        if self.dismissed_error.as_deref() == Some(e) {
            None
        } else {
            Some(e)
        }
    }

    pub fn dismiss(&mut self) {
        if self.pair_request.is_some() {
            self.respond_pair(false);
            return;
        }
        if self.print_options && self.visible_error().is_none() && self.modal.is_none() {
            self.print_options = false;
            self.standby_preview = None;
            return;
        }
        if self.osk.take().is_some() {
            self.hold = None;
            return;
        }
        if self.error.take().is_some() {
            return;
        }
        if let Some(err) = self.status.error.clone() {
            if self.dismissed_error.as_deref() != Some(err.as_str()) {
                self.dismissed_error = Some(err);
                if self.status.connected && !self.status.busy {
                    self.send(Command::ClearError)
                }
                return;
            }
        }
        self.modal = None;
    }
    fn jog_ready_for(&self, remote: bool) -> bool {
        let st = &self.status;
        (remote || self.page == 2)
            && st.connected
            && !st.read_only
            && st.phase == Phase::Idle
            && st.xyz.is_some()
            && st.error.is_none()
            && self.error.is_none()
            && self.hold.is_none()
            && (!st.busy || self.active_jog.is_some() || self.continuous.is_some())
    }

    fn jog_ready(&self) -> bool {
        self.jog_ready_for(false)
    }

    pub fn jog_button(&self, axis: usize, sign: f32) -> (bool, bool) {
        if self.hold_mode {
            return self.continuous_button(axis, sign);
        }
        let active = self.active_jog.as_ref().map_or(0., |j| j.delta[axis] * sign);
        let queued = self
            .jogs
            .iter()
            .find(|j| j.delta[axis] != 0.)
            .map_or(0., |j| j.delta[axis] * sign);
        // Lock the opposing direction from the first tap through completion.
        // The controller clamps every move to its live soft endstops.
        let enabled = self.jog_ready()
            && active >= 0.
            && queued >= 0.
            && !(active > 0. && queued > 0.);
        (enabled, active > 0. || queued > 0.)
    }

    pub fn jog(&mut self, axis: usize, sign: f32, tx: &mut Tx) {
        if self.hold_mode
            || !self.jog_button(axis, sign).0
            || self.jogs.iter().any(|j| j.delta[axis] != 0.)
        {
            return;
        }
        let mm = sign * crate::machine::JOG_STEPS[self.step];
        if let Some(last) = self.jogs.back_mut()
            && last.at.elapsed() < JOG_WINDOW
            && last.delta[axis] == 0.
        {
            last.delta[axis] = mm;
        } else {
            let mut delta = [0.; 3];
            delta[axis] = mm;
            self.jogs.push_back(Jog {
                delta,
                at: Instant::now(),
            });
        }
        tx.instant();
        tx.wake_after(JOG_WINDOW);
    }

    pub fn cancel_jogs(&mut self) {
        self.jogs.clear();
        self.release_continuous();
    }

    fn poll_jogs(&mut self, tx: &mut Tx) -> bool {
        let mut changed = false;
        if !self.status.busy
            && let Some(active) = self.active_jog.take()
        {
            if !self
                .status
                .jog_completed
                .is_some_and(|done| done >= active.at)
            {
                self.cancel_jogs();
            }
            changed = true;
        }
        if self.jogs.is_empty() {
            return changed;
        }
        // A pending cancel or navigation event takes precedence over motion.
        if tx.input_waiting() {
            tx.wake_after(Duration::ZERO);
            return changed;
        }
        if !self.jog_ready() {
            self.cancel_jogs();
            return true;
        }
        while self
            .jogs
            .front()
            .is_some_and(|j| j.at.elapsed() >= JOG_EXPIRY)
        {
            self.jogs.pop_front();
            changed = true;
        }
        if let Some(j) = self.jogs.front() {
            let age = j.at.elapsed();
            if self.status.busy {
                tx.wake_after(JOG_EXPIRY.saturating_sub(age));
            } else if age < JOG_WINDOW {
                tx.wake_after(JOG_WINDOW - age);
            } else {
                let Jog { delta, at: tapped } = self.jogs.pop_front().unwrap();
                let at = Instant::now();
                self.send(Command::Jog {
                    expires: tapped + JOG_EXPIRY,
                    delta,
                    speed: crate::machine::jog_speed(delta, self.jog_speed),
                });
                if self.status.busy {
                    self.active_jog = Some(Jog { delta, at });
                    tx.wake_after(Duration::ZERO);
                } else {
                    self.cancel_jogs();
                }
                return true;
            }
        }
        changed
    }

    pub fn send(&mut self, cmd: Command) {
        self.dispatch(cmd, None);
    }

    fn dispatch(&mut self, cmd: Command, reply: Option<crate::service::Reply>) {
        if matches!(cmd, Command::Stop | Command::Start { .. } | Command::Finish) {
            self.cancel_standby();
            self.print_options = false;
        }
        if self.listing_files() && matches!(cmd, Command::Start { .. }) {
            return;
        }
        if self.status.busy && !matches!(cmd, Command::Cancel | Command::Stop) {
            return;
        }
        if let Command::Start { repeat, .. } = &cmd
            && self.status.phase.can_start(*repeat)
            && let Some(info) = self.info.as_ref()
        {
            self.service.history.prepare(&self.dir, self.usb, info);
        }
        #[cfg(feature = "machine")]
        {
            let mut shared = self.updates.lock().unwrap();
            if (!shared.connected && !matches!(cmd, Command::CheckController))
                || (shared.read_only
                    && !(shared.update.is_some() && matches!(cmd, Command::Finish)))
                || (shared.busy && !matches!(cmd, Command::Stop | Command::Cancel))
            {
                return;
            }
            let cmd = match reply {
                Some(reply) => Command::Confirm(Box::new(cmd), reply),
                None => cmd,
            };
            if self.commands.send(cmd).is_err() {
                self.error = Some("Connection closed. Restart the panel to reconnect.".into())
            } else {
                self.status.busy = true;
                shared.busy = true;
            }
        }
        #[cfg(not(feature = "machine"))]
        {
            let jog = matches!(cmd, Command::Jog { .. });
            self.sim.execute(&mut self.status, cmd, self.info.as_ref());
            record_history(&self.service.history, &self.writes, &self.status);
            if let Some(reply) = reply {
                let result = if jog && !self.status.busy {
                    Err("Jog expired".into())
                } else {
                    self.status.error.clone().map_or(Ok(()), Err)
                };
                let _ = reply.send(result);
            }
        }
    }
    pub(crate) fn poll(&mut self, _: f64, tx: &mut Tx) -> bool {
        let mut dirty = false;
        if let Some((action, start)) = self.hold {
            // Rune polls before dispatching queued release/cancel events.
            if tx.input_waiting() {
                tx.wake_after(Duration::ZERO);
            } else {
                let elapsed = start.elapsed();
                if elapsed >= HOLD_DURATION {
                    self.hold = None;
                    let phase = self.status.phase;
                    self.fire_hold(action);
                    self.completed_hold = Some((action, Instant::now(), phase));
                } else {
                    tx.wake_after((HOLD_DURATION - elapsed).min(Duration::from_millis(16)));
                }
            }
            dirty = true;
        }
        if let Some((_, fired, _)) = self.completed_hold {
            let remaining = HOLD_FEEDBACK.saturating_sub(fired.elapsed());
            if remaining.is_zero() {
                self.completed_hold = None;
                dirty = true;
            } else {
                tx.wake_after(remaining);
            }
        }
        while let Ok(result) = self.written.try_recv() {
            match result {
                Written::RemoteEdit => {
                    self.changing_files = false;
                    self.files_revision = self.files_revision.wrapping_add(1);
                }
                Written::Settings(Ok(())) => continue,
                Written::Settings(Err(e)) => self.error = Some(format!("Settings not saved: {e}")),
                Written::Files(result) => {
                    self.changing_files = false;
                    match result {
                        Ok(path) => {
                            self.renamed = path;
                            self.files_revision = self.files_revision.wrapping_add(1);
                        }
                        Err(e) => self.error = Some(e),
                    }
                    self.listing.request((self.usb, self.dir.clone()));
                }
            }
            dirty = true;
        }
        // The System page also watches for USB and staged controller releases.
        if (self.page == 0 || (self.page == 4 && self.settings_cat == 5))
            && self.status.phase == Phase::Idle
            && !self.status.busy
            && !self.changing_files
        {
            let now = Instant::now();
            if let Some(probe) = self.probe.take() {
                let StorageProbe {
                    available, valid, ..
                } = probe;
                #[cfg(feature = "machine")]
                {
                    dirty |= self.staged_update != probe.staged;
                    self.staged_update = probe.staged;
                }
                dirty |= self.usb_available != available;
                self.usb_available = available;
                if self.usb && !valid {
                    self.browse(false, PathBuf::new());
                    dirty = true;
                }
            }
            if now >= self.next_usb_check {
                self.next_usb_check = now + USB_INTERVAL;
                if self.probe.pending.is_none() {
                    self.probe.request(self.usb.then(|| self.dir.clone()));
                }
            }
            #[cfg(not(target_os = "android"))]
            if self.probe.pending.is_some() {
                tx.wake_after(Duration::from_millis(16));
            }
            tx.wake_after(self.next_usb_check.saturating_duration_since(now));
        }
        if self.waiting_for_storage {
            if !self.status.busy && local_storage_ready() {
                self.browse(false, PathBuf::new());
                dirty = true;
            } else {
                tx.wake_after(Duration::from_millis(250));
            }
        }
        #[cfg(not(target_os = "android"))]
        if self.listing_files() || self.previews.pending.is_some() {
            tx.wake_after(Duration::from_millis(16));
        }
        if !self.status.busy
            && let Some(listing) = self.listing.take()
        {
            match listing {
                Ok(files) => {
                    self.files = files;
                    tx.scroll_to(
                        format!("entries-{}-{}", self.usb, self.dir.display()),
                        0.,
                        0.,
                    );
                    let renamed = self.renamed.take().and_then(|path| {
                        self.files.iter().position(|e| !e.folder && e.path == path)
                    });
                    if let Some(i) = renamed.or_else(|| self.file_indices().next()) {
                        self.select(i);
                    }
                }
                Err(e) => self.error = Some(e),
            }
            dirty = true;
        }
        if let Some(result) = self.previews.take() {
            self.previous_info = None;
            dirty = true;
            match result {
                Ok((preview, tile, zone)) => {
                    if let Some(i) = self.selected
                        && (self.tile_window.is_empty() || self.tile_window.contains(&i))
                    {
                        self.tiles.insert(i, TilePreview::from_raw(tile));
                    }
                    if !self.zone_manual
                        && let Some(whole) = zone
                    {
                        self.whole_bed = whole;
                    }
                    self.set_info(preview);
                }
                Err(e) => {
                    self.selected = None;
                    self.ratio = None;
                    self.error = Some(e)
                }
            }
        } else if self.preview_pending()
            && let Some(deadline) = self.preview_deadline
        {
            let remaining = deadline.saturating_duration_since(Instant::now());
            if remaining.is_zero() {
                self.preview_deadline = None;
                dirty = true;
            } else {
                tx.wake_after(remaining);
            }
        }
        while let Ok((generation, idx, tile)) = self.tile_rx.try_recv() {
            if generation != self.tile_gen || !self.tile_window.contains(&idx) {
                continue;
            }
            match tile {
                Tile::File(raw) => {
                    self.tiles.insert(idx, TilePreview::from_raw(raw));
                }
                Tile::Folder(count) => self.files[idx].children = count,
            }
            dirty |= self.page == 0 && self.status.phase == Phase::Idle;
        }
        let mut telemetry_changed = false;
        let previous = self.status.phase;
        let previous_error = self.status.error.clone();
        #[cfg(feature = "machine")]
        let previous_offer = self.status.offer.clone();
        #[cfg(feature = "machine")]
        {
            let next = self.updates.lock().unwrap();
            // Keep raw sensor readings current, including across safety thresholds.
            // Idle pages that do not display them need no commit for sensor noise.
            if self.status.phase == Phase::Idle
                && self.calibration_page.is_none()
                && self.page != 1
                && self.modal.is_none()
            {
                self.status.actual = next.actual;
                self.status.outer_bed = next.outer_bed;
            }
            if self.status != *next {
                if (self.status.busy && !next.busy) || !next.connected || next.error.is_some() {
                    self.pending_light = None;
                }
                if !next.connected {
                    self.calibration_page = None;
                    self.restore_light = true;
                    self.modal = None;
                }
                self.status.clone_from(&*next);
                dirty = true;
                telemetry_changed = true;
            }
            #[cfg(not(target_os = "android"))]
            tx.wake_after(Duration::from_millis(if self.status.busy {
                45
            } else {
                200
            }));
        }
        #[cfg(not(feature = "machine"))]
        {
            if self.sim.tick(&mut self.status, tx) {
                record_history(&self.service.history, &self.writes, &self.status);
                dirty = true;
                telemetry_changed = true;
            }
        }
        if previous != self.status.phase {
            match self.status.phase {
                Phase::Starting | Phase::Heating | Phase::Printing
                    if matches!(
                        previous,
                        Phase::Idle | Phase::Complete | Phase::Stopped | Phase::Failed
                    ) =>
                {
                    self.play(Sound::PrintStart);
                }
                Phase::Complete => self.play(Sound::PrintComplete),
                Phase::Paused => self.play(Sound::PrintPaused),
                Phase::Stopped => self.play(Sound::PrintStopped),
                Phase::Failed => self.play(Sound::Fault),
                Phase::MeshReady | Phase::ZReady => self.play(Sound::CalibrationDone),
                _ => {}
            }
        }
        if self.status.error.is_some()
            && self.status.error != previous_error
            && self.status.phase != Phase::Failed
        {
            self.play(Sound::Fault);
        }
        #[cfg(target_os = "android")]
        if self.status.phase == Phase::Idle
            && matches!(previous, Phase::Complete | Phase::Stopped | Phase::Failed)
        {
            self.navigate(0, tx);
        }
        dirty |= self.poll_remote(tx);
        dirty |= self.poll_wifi(tx);
        #[cfg(feature = "machine")]
        {
            if self.startup_pending
                && self.status.startup_updates
                && self.status.ready()
                && !self.status.checking
                && self.status.phase == Phase::Idle
                && self.status.error.is_none()
                && self.wifi.status.connected.is_some()
                && self.status.firmware.is_some()
            {
                self.startup_pending = false;
                self.send(Command::Software(
                    crate::controller::software::Action::Startup,
                ));
                dirty = true;
            }
            if !self.status.checking
                && (previous_offer != self.status.offer
                    || self.status.check_error.is_some() && self.update_selection.is_some())
            {
                if let Some(offer) = &self.status.offer
                    && self.update_available()
                    && self.status.check_error.is_none()
                {
                    if self.update_selection.is_some() && self.page == 4 && self.settings_cat == 5 {
                        self.update_selection = Some((offer.panel, offer.controller));
                    } else {
                        self.update_selection = None;
                        let mut versions = Vec::new();
                        if offer.panel {
                            versions
                                .push(format!("Panel {}", offer.panel_version().unwrap_or("—")));
                        }
                        if offer.controller {
                            versions.push(format!("Controller {}", offer.controller_version()));
                        }
                        self.notify("Updates available", versions.join(" · "), true);
                    }
                } else {
                    self.update_selection = None;
                    if self.toast.as_ref().is_some_and(|t| t.review) {
                        self.toast = None;
                    }
                }
            }
        }
        if let Some(toast) = &self.toast {
            let remaining = toast.expires.saturating_duration_since(Instant::now());
            if remaining.is_zero() {
                self.toast = None;
                dirty = true;
            } else {
                tx.wake_after(remaining);
            }
        }
        dirty |= self.poll_camera(tx);
        dirty |= self.poll_standby(tx);
        // Bridge the tap and the controller's acknowledgement of the save.
        if !self.status.busy || !matches!(self.status.phase, Phase::MeshReady | Phase::ZReady) {
            self.calibration_save_pending = false;
        }
        if !self.status.busy || !self.status.connected {
            self.homing = false;
        }
        let jog_changed = self.poll_jogs(tx) || self.renew_jog(tx, false);
        dirty |= jog_changed;
        if self.status.has_light
            && self.status.ready()
            && self.status.error.is_none()
            && matches!(
                self.status.phase,
                Phase::Idle | Phase::Heating | Phase::Printing | Phase::Paused
            )
        {
            match self.status.brightness {
                None if self.restore_light && self.status.phase == Phase::Idle => {
                    self.restore_light = false;
                    self.send(Command::Light(self.brightness));
                    dirty = true;
                }
                Some(level) if level != self.brightness => {
                    self.brightness = level;
                    self.save_settings();
                }
                _ => {}
            }
        }
        if previous != self.status.phase
            && matches!(
                self.status.phase,
                Phase::Complete | Phase::Stopped | Phase::Failed
            )
        {
            self.modal = None;
        }
        if self.status.error.is_none() {
            self.dismissed_error = None;
        }
        // Stop and RestartController are also available inside the error dialog.
        let error = self.visible_error().is_some();
        if !self.status.connected
            || (error
                && !self.hold_completed(HoldAction::StopPrint)
                && !self.hold_completed(HoldAction::DiscardRecovery)
                && !self.hold_completed(HoldAction::RestartController))
            || (self.status.phase == Phase::Failed && previous != Phase::Failed)
        {
            dirty |= self.completed_hold.take().is_some();
        }
        self.publish_status();
        if dirty {
            if telemetry_changed
                && !jog_changed
                && (previous == self.status.phase || self.status.phase == Phase::Saving)
                && self.hold.is_none()
            {
                tx.animated();
                tx.motion_curve(Curve::tween(0.22, Easing::cubic(0.22, 1.0, 0.36, 1.0)));
            } else {
                tx.instant();
            }
        }
        dirty
    }
}
pub fn start() {
    let app = App::new(AppSpec {
        fonts: &[MONO_BOLD],
        families: ("Inter", "IBM Plex Mono"),
        poll: Some(State::poll),
        min_size: Some((1280., 800.)),
        ..AppSpec::new("Artifex Panel", (1280., 800.), State::new, view::view)
    });
    let wake = app.handle();
    app.init(move || State::with_wake(move || wake.wake())).run();
}

#[cfg(all(test, not(feature = "machine")))]
mod tests {
    use super::*;
    use rune::{Env, Runtime};
    #[test]
    fn simultaneous_jogs_form_one_line_and_unconfirmed_moves_drop_repeats() {
        let mut s = State::new();
        s.page = 2;
        s.step = 2;
        s.status.xyz = Some([0.; 3]);
        let mut rt = Runtime::new(s, view::view, (1280., 800.), Env::new(true, 1.));
        rt.poll = Some(State::poll);
        rt.frame(0.);
        for (id, x, y) in [(1, 892., 397.), (2, 758., 531.), (3, 1090., 263.)] {
            rt.touch(id, rune::TouchPhase::Started, x, y, 0.01);
        }
        rt.frame(0.016);
        assert_eq!(rt.state.jogs.len(), 1);
        assert_eq!(rt.state.jogs[0].delta, [10.; 3]);
        assert_eq!(rt.state.jog_button(2, -1.), (false, false));
        rt.update(|s, tx| s.jog(2, -1., tx));
        assert_eq!(rt.state.jogs.len(), 1);
        rt.state.jogs[0].at -= JOG_WINDOW;
        rt.frame(0.016);
        assert_eq!(rt.state.status.xyz, Some([10.; 3]));
        rt.update(|s, tx| {
            s.jog(0, 1., tx);
            s.jog(0, 1., tx);
        });
        assert_eq!(rt.state.jogs.len(), 1);
        assert_eq!(rt.state.jog_button(0, 1.), (false, true));
        assert_eq!(rt.state.jog_button(1, -1.), (false, false));
        rt.update(|s, tx| s.jog(1, -1., tx));
        assert_eq!(rt.state.jogs[0].delta, [10., 0., 0.]);
        rt.state.status.busy = false;
        rt.state.status.error = Some("Move readback mismatch".into());
        rt.frame(0.016);
        assert!(rt.state.jogs.is_empty());
        assert_eq!(rt.state.status.xyz, Some([10.; 3]));
        rt.state.status.error = None;
        assert_eq!(rt.state.jog_button(1, -1.), (true, false));
        rt.update(|s, tx| s.jog(1, 1., tx));
        rt.state.jogs[0].at -= JOG_EXPIRY;
        rt.frame(0.016);
        assert!(rt.state.jogs.is_empty());
        assert_eq!(rt.state.status.xyz, Some([10.; 3]));
    }

    #[test]
    fn selectors_preview_then_commit_only_on_release() {
        use rune::TouchPhase::*;
        let mut s = State::new();
        s.page = 4;
        s.settings_cat = 2;
        s.status.brightness = Some(100);
        s.jog_speed = [120, 20];
        s.dark = false;
        let (writes, saved) = mpsc::channel();
        s.writes = writes;
        let mut rt = Runtime::new(s, view::view, (1280., 800.), Env::new(true, 1.));
        rt.frame(0.);
        let mut time = 0.;
        let mut touch = |rt: &mut Runtime<State>, phase, x, y| {
            time += 0.05;
            rt.touch(1, phase, x, y, time);
            rt.frame(0.016);
        };
        touch(&mut rt, Started, 900., 64.);
        touch(&mut rt, Ended, 900., 64.);
        assert_eq!(rt.state.status.brightness, Some(0));
        touch(&mut rt, Started, 900., 64.);
        touch(&mut rt, Moved, 1155., 64.);
        assert_eq!(rt.state.selector_preview, Some((Selector::Light, 4)));
        touch(&mut rt, Cancelled, 1155., 64.);
        assert_eq!(rt.state.status.brightness, Some(0));
        assert_eq!(rt.state.selector_preview, None);

        for (y, speeds) in [(168., [200, 20]), (272., [200, 40])] {
            touch(&mut rt, Started, 840., y);
            touch(&mut rt, Moved, 1100., y);
            assert!(saved.try_recv().is_err());
            touch(&mut rt, Ended, 1260., y);
            assert!(matches!(saved.try_recv(), Ok(Write::Settings(s)) if s.jog_speed == speeds));
        }
        rt.update(|s, tx| {
            s.settings_cat = 0;
            tx.instant();
        });
        rt.frame(0.016);
        touch(&mut rt, Started, 1040., 168.);
        touch(&mut rt, Moved, 1200., 168.);
        assert_eq!(rt.state.selector_preview, Some((Selector::Theme, 1)));
        assert!(!rt.state.dark);
        touch(&mut rt, Ended, 1200., 168.);
        assert!(matches!(saved.try_recv(), Ok(Write::Settings(s)) if s.dark));

        rt.update(|s, tx| {
            s.enter_page(2);
            s.status.xyz = Some([10.; 3]);
            tx.instant();
        });
        rt.frame(0.016);
        let initial = rt.state.step;
        touch(&mut rt, Started, 550., 60.);
        touch(&mut rt, Moved, 1160., 60.);
        assert_eq!(rt.state.selector_preview, Some((Selector::StepSize, 3)));
        assert_eq!(rt.state.step, initial);
        touch(&mut rt, Ended, 1160., 60.);
        assert_eq!(rt.state.step, 3);

        touch(&mut rt, Started, 120., 635.);
        touch(&mut rt, Moved, 330., 635.);
        touch(&mut rt, Ended, 330., 635.);
        assert!(rt.state.hold_mode);
        let speed = rt.state.hold_speed;
        touch(&mut rt, Started, 550., 60.);
        touch(&mut rt, Moved, 1160., 60.);
        touch(&mut rt, Cancelled, 1160., 60.);
        assert_eq!(rt.state.hold_speed, speed);
        touch(&mut rt, Started, 1160., 60.);
        touch(&mut rt, Moved, 550., 60.);
        touch(&mut rt, Ended, 550., 60.);
        assert_eq!((rt.state.hold_speed, rt.state.step), (0, 3));
        assert!(rt.state.jogs.is_empty() && rt.state.continuous.is_none());
    }

    fn jobs_with_same_timestamp(first: &str) -> tempfile::TempDir {
        let dir = tempfile::tempdir().unwrap();
        for (name, code) in [("a.gcode", first), ("b.gcode", "G28")] {
            let path = dir.path().join(name);
            std::fs::write(&path, code).unwrap();
            std::fs::File::open(path)
                .unwrap()
                .set_modified(std::time::UNIX_EPOCH)
                .unwrap();
        }
        dir
    }

    #[test]
    fn rapid_selection_only_displays_the_latest_preview() {
        let dir = jobs_with_same_timestamp("M3");
        let (wake, events) = mpsc::channel();
        let mut state = State::with_wake(move || {
            let _ = wake.send(());
        });
        state.listing.pending = None;
        state.files = gcode::entries(dir.path(), std::path::Path::new("")).unwrap();
        state.set_info(Preview::decode(crate::simulator::example(
            0,
            "previous.gcode",
        )));
        state.select(0);
        state.select(1);
        assert!(state.info.is_none() && state.ratio.is_some());
        assert_eq!(state.previous_info.as_ref().unwrap().name, "previous.gcode");
        state.fire_hold(HoldAction::StartPrint);
        assert_eq!(state.status.phase, Phase::Idle);
        let mut rt = Runtime::new(state, view::view, (1280., 800.), Env::new(true, 1.));
        rt.poll = Some(State::poll);
        while rt.state.previews.pending.is_some() {
            events.recv_timeout(Duration::from_secs(2)).unwrap();
            rt.frame(0.016);
        }
        assert_eq!(rt.state.info.as_ref().unwrap().name, "b.gcode");
        assert!(rt.state.ratio.is_none() && rt.state.previous_info.is_none());
        assert!(rt.state.error.is_none());
    }

    #[test]
    fn replaced_file_is_neither_renamed_nor_deleted() {
        let dir = tempfile::tempdir().unwrap();
        let path = dir.path().join("part.gcode");
        std::fs::write(&path, "G28").unwrap();
        let mut state = State::new();
        state.listing.pending = None;
        state.files = gcode::entries(dir.path(), std::path::Path::new("")).unwrap();
        state.enter_batch(0);
        std::fs::write(&path, "G1 X10").unwrap();
        let entry = state.files[0].clone();
        assert!(rename(entry, dir.path().join("new.gcode")).is_err());
        state.delete_selected_files();
        assert!(matches!(
            state.written.recv_timeout(Duration::from_secs(2)),
            Ok(Written::Files(Err(_)))
        ));
        assert_eq!(std::fs::read_to_string(path).unwrap(), "G1 X10");
    }

    #[test]
    fn rename_invalidates_old_actions_and_reselects_by_path_after_sorting() {
        let dir = jobs_with_same_timestamp("G28");
        let mut state = State::new();
        state.listing = Reader::new(
            || {},
            |(_, dir)| gcode::entries(&dir, std::path::Path::new("")),
        );
        state.dir = dir.path().to_owned();
        state.files = gcode::entries(&state.dir, std::path::Path::new("")).unwrap();
        state.select(0);
        state.enter_batch(0);
        state.rename_file(0, "z");
        state.delete_selected_files();
        state.browse(true, PathBuf::new());
        assert!(state.changing_files && !state.usb && state.selected.is_none());
        let mut rt = Runtime::new(state, view::view, (1280., 800.), Env::new(true, 1.));
        rt.poll = Some(State::poll);
        let deadline = Instant::now() + Duration::from_secs(3);
        while rt.state.listing_files() || rt.state.previews.pending.is_some() {
            assert!(Instant::now() < deadline);
            rt.frame(0.016);
        }
        assert_eq!(rt.state.selected, Some(1));
        assert_eq!(rt.state.info.as_ref().unwrap().name, "z.gcode");
        assert!(rt.state.error.is_none());
    }

    #[test]
    fn scrolling_loads_distant_thumbnails_and_releases_old_tiles() {
        let dir = tempfile::tempdir().unwrap();
        for index in 0..151 {
            std::fs::write(dir.path().join(format!("{index:03}.gcode")),
                "G28\n; thumbnail begin 1x1 92\n; iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAAC0lEQVR4nGP4DwQACfsD/fteaysAAAAASUVORK5CYII=\n; thumbnail end").unwrap();
        }
        let (wake, events) = mpsc::channel();
        let mut state = State::with_wake(move || {
            let _ = wake.send(());
        });
        state.listing.pending = None;
        state.files = gcode::entries(dir.path(), std::path::Path::new("")).unwrap();
        let mut rt = Runtime::new(state, view::view, (1280., 800.), Env::new(true, 1.));
        rt.poll = Some(State::poll);
        rt.frame(0.016);
        for index in [0, 150] {
            if index != 0 {
                rt.update(|_, tx| {
                    tx.instant();
                    tx.scroll_to("entries-false-", 0., 20000.);
                });
                rt.frame(0.016);
            }
            let deadline = Instant::now() + Duration::from_secs(3);
            while !rt.state.tiles.contains_key(&index) {
                events
                    .recv_timeout(deadline.saturating_duration_since(Instant::now()))
                    .unwrap();
                rt.frame(0.016);
            }
            assert!(rt.state.tiles[&index].thumb.is_some());
        }
        assert!(!rt.state.tiles.contains_key(&0));
    }

    #[test]
    fn saved_mesh_opens_locally_and_rotates_without_changing_samples() {
        use rune::TouchPhase::*;
        let mut s = State::new();
        s.page = 3;
        let mesh = std::sync::Arc::new(crate::machine::Mesh {
            nx: 3,
            ny: 3,
            heights: (0..9).map(|i| i as f32 * 0.02).collect(),
        });
        s.status.saved_mesh = Some(mesh.clone());
        let mut rt = Runtime::new(s, view::view, (1280., 800.), Env::new(true, 1.));
        rt.frame(0.);
        let mut time = 0.;
        let mut touch = |rt: &mut Runtime<State>, phase, x, y| {
            time += 0.04;
            rt.touch(1, phase, x, y, time);
            rt.frame(0.016);
        };
        for (x, y) in [(540., 620.), (1140., 66.)] {
            touch(&mut rt, Started, x, y);
            touch(&mut rt, Ended, x, y);
        }
        assert!(rt.state.surface && rt.state.status.phase == Phase::Idle);
        touch(&mut rt, Started, 390., 360.);
        touch(&mut rt, Moved, 520., 60.);
        assert_ne!(rt.state.mesh_angles[0], MESH_ANGLES[0]);
        assert_eq!(rt.state.mesh_angles[1], 15f32.to_radians());
        touch(&mut rt, Moved, 520., 670.);
        touch(&mut rt, Ended, 520., 670.);
        assert_eq!(rt.state.mesh_angles[1], 75f32.to_radians());
        touch(&mut rt, Started, 690., 725.);
        touch(&mut rt, Ended, 690., 725.);
        assert_eq!(rt.state.mesh_angles, MESH_ANGLES);
        touch(&mut rt, Started, 1040., 710.);
        touch(&mut rt, Ended, 1040., 710.);
        assert_eq!(rt.state.calibration_page, None);
        assert!(std::sync::Arc::ptr_eq(
            rt.state.status.saved_mesh.as_ref().unwrap(),
            &mesh
        ));
    }

    #[test]
    fn screens_use_only_gles_supported_instances() {
        use rune::render::Kind;
        let mut rt = Runtime::new(State::new(), view::view, (1280., 800.), Env::new(true, 1.));
        rt.set_spatial_nodes_enabled(false);
        rt.text.add_font_bytes(MONO_BOLD);
        rt.text.set_families("Inter", "IBM Plex Mono");
        rt.poll = Some(State::poll);
        rt.frame(0.016);

        let checks: &[(&str, fn(&mut State))] = &[
            ("files-bright", |s| {
                s.dark = false;
                s.page = 0;
            }),
            ("files-dark", |s| {
                s.dark = true;
                s.page = 0;
            }),
            ("files-batch", |s| s.enter_batch(0)),
            ("filament", |s| {
                s.exit_batch();
                s.page = 1;
            }),
            ("move", |s| s.page = 2),
            ("calibrate", |s| s.page = 3),
            ("mesh-save", |s| {
                s.status.phase = Phase::Saving;
                s.status.pending_mesh = Some(crate::machine::Mesh {
                    nx: 9,
                    ny: 9,
                    heights: (0..81).map(|i| (i as f32).sin()).collect(),
                });
                s.surface = true;
            }),
            ("z-save", |s| s.status.pending_mesh = None),
            ("print", |s| {
                s.standby_default = false;
                s.status.phase = Phase::Printing;
            }),
            ("offset-modal", |s| s.modal = Some(Modal::Offset(0))),
            ("temp-modal", |s| s.modal = Some(Modal::Temperature(0))),
            ("settings", |s| {
                s.modal = None;
                s.status.phase = Phase::Idle;
                s.page = 4;
            }),
            ("standby-settings", |s| s.settings_cat = 4),
            ("osk", |s| {
                s.open_osk(OskField::MachineName, "Machine name", "Artisan A400");
            }),
        ];
        let unsupported = |instances: &[rune::render::Instance]| {
            instances
                .iter()
                .filter(|item| {
                    item.spatial_id() != 0
                        || item.layer_transform().is_some()
                        || !matches!(
                            item.kind(),
                            Some(
                                Kind::Rect
                                    | Kind::Shadow
                                    | Kind::Glyph
                                    | Kind::Inset
                                    | Kind::Gradient
                                    | Kind::Segment
                                    | Kind::Triangle
                                    | Kind::Image
                                    | Kind::Layer
                                    | Kind::LayerEnd
                                    | Kind::Dashed
                            )
                        )
                })
                .count()
        };
        // Static snapshots bypass the dock's real transition policy.
        rt.touch(3, rune::TouchPhase::Started, 380., 735., 0.001);
        rt.frame(0.016);
        rt.touch(3, rune::TouchPhase::Ended, 380., 735., 0.018);
        rt.frame(0.016);
        assert_eq!(rt.state.page, 1);
        assert_eq!(unsupported(&rt.instances), 0, "dock transition");

        for (name, setup) in checks {
            rt.update(|s, tx| {
                setup(s);
                tx.instant();
            });
            rt.frame(0.016);
            if *name == "print" {
                use rune::TouchPhase::*;
                let mut time = 0.02;
                let mut gesture = |rt: &mut Runtime<State>, phase, x, y, frames| {
                    rt.touch(4, phase, x, y, time);
                    for _ in 0..frames {
                        time += 0.016;
                        rt.frame(0.016);
                        assert_eq!(unsupported(&rt.instances), 0, "print options in motion");
                    }
                };
                gesture(&mut rt, Started, 76., 475., 1);
                gesture(&mut rt, Ended, 76., 475., 16);
                assert!(rt.state.print_options);
                gesture(&mut rt, Started, 370., 174., 1);
                gesture(&mut rt, Moved, 442., 174., 8);
                assert_eq!(rt.state.standby_preview, Some(true));
                assert!(!rt.state.auto_standby);
                gesture(&mut rt, Cancelled, 442., 174., 15);
                assert!(!rt.state.auto_standby);
                gesture(&mut rt, Started, 442., 174., 1);
                gesture(&mut rt, Ended, 442., 174., 16);
                assert!(rt.state.auto_standby);
                gesture(&mut rt, Started, 76., 475., 1);
                gesture(&mut rt, Ended, 76., 475., 16);
                assert!(!rt.state.print_options);
                gesture(&mut rt, Started, 1200., 487., 1);
                gesture(&mut rt, Ended, 1200., 487., 16);
                assert!(!rt.state.auto_standby);
            }
            let bad = unsupported(&rt.instances);
            assert_eq!(
                bad, 0,
                "screen {name} emitted {bad} unsupported GLES instances"
            );
        }

        // Verify mid-flight keycap press_offset & animated progress bar stay GLES-safe.
        rt.update(|s, tx| {
            s.osk = None;
            s.modal = None;
            s.status.phase = Phase::Printing;
            s.status.progress = 0.25;
            tx.instant();
        });
        rt.frame(0.016);
        rt.update(|s, tx| {
            s.status.progress = 0.75;
            tx.animated();
            tx.motion_curve(Curve::tween(0.22, Easing::cubic(0.22, 1.0, 0.36, 1.0)));
        });
        rt.touch(1, rune::TouchPhase::Started, 120., 660., 0.02);
        rt.frame(0.05);
        assert_eq!(
            unsupported(&rt.instances),
            0,
            "mid-animation frame emitted unsupported GLES instances"
        );
        rt.touch(1, rune::TouchPhase::Ended, 120., 660., 0.06);
        rt.frame(0.016);
        assert_eq!(
            unsupported(&rt.instances),
            0,
            "tapping into modal emitted unsupported GLES instances"
        );
        rt.update(|s, tx| {
            s.modal = None;
            tx.instant();
        });
        rt.frame(0.016);

        // A tap must not move the printer. A full hold starts the live probe
        // while the outgoing calibration page still shows completion feedback.
        rt.update(|s, tx| {
            s.status.phase = Phase::Idle;
            s.page = 3;
            tx.instant();
        });
        rt.frame(0.016);
        rt.touch(1, rune::TouchPhase::Started, 960., 620., 0.06);
        rt.frame(0.016);
        rt.touch(1, rune::TouchPhase::Ended, 960., 620., 0.07);
        rt.frame(0.016);
        assert_eq!(rt.state.status.phase, Phase::Idle);
        rt.touch(1, rune::TouchPhase::Started, 960., 620., 0.08);
        rt.frame(0.016);
        rt.state.hold.as_mut().unwrap().1 -= HOLD_DURATION;
        rt.frame(0.016);
        assert_eq!(rt.state.status.phase, Phase::MeasuringLeft);
        assert_eq!(rt.state.feedback_phase(), Some(Phase::Idle));
        assert_eq!(unsupported(&rt.instances), 0);
        rt.touch(1, rune::TouchPhase::Ended, 960., 620., 0.09);
        rt.state.completed_hold.as_mut().unwrap().1 -= HOLD_FEEDBACK;
        rt.frame(0.016);
        assert_eq!(rt.state.feedback_phase(), None);
        assert_eq!(rt.state.status.phase, Phase::MeasuringLeft);

        // Verify hold-to-act registers press ownership on pointer down.
        rt.update(|s, tx| {
            s.status.phase = Phase::Idle;
            s.page = 2;
            tx.instant();
        });
        rt.frame(0.016);
        rt.touch(2, rune::TouchPhase::Started, 200., 58., 0.10);
        rt.frame(0.016);
        assert!(
            matches!(rt.state.hold, Some((HoldAction::Home, _))),
            "hold-to-home should activate on pointer down"
        );
        // An early release queued while rendering must win even if poll runs
        // after the hold deadline.
        rt.state.hold.as_mut().unwrap().1 -= Duration::from_secs(1);
        let before = rt.state.status.xyz;
        rt.touch(2, rune::TouchPhase::Ended, 200., 58., 0.15);
        rt.frame(0.016);
        assert!(rt.state.hold.is_none());
        assert_eq!(rt.state.status.xyz, before);
        assert!(!rt.state.hold_completed(HoldAction::Home));

        rt.touch(3, rune::TouchPhase::Started, 200., 58., 0.20);
        rt.frame(0.016);
        rt.state.hold.as_mut().unwrap().1 -= HOLD_DURATION;
        rt.frame(0.016);
        assert!(rt.state.hold_completed(HoldAction::Home));
        assert_eq!(rt.state.status.xyz, Some([0.; 3]));
        rt.touch(3, rune::TouchPhase::Ended, 200., 58., 0.25);
        rt.state.completed_hold.as_mut().unwrap().1 -= HOLD_FEEDBACK;
        rt.frame(0.016);
        assert!(!rt.state.hold_completed(HoldAction::Home));
        assert!(rt.state.homing);
        rt.touch(3, rune::TouchPhase::Started, 200., 58., 0.26);
        rt.frame(0.016);
        assert!(rt.state.hold.is_none());
        rt.touch(3, rune::TouchPhase::Ended, 200., 58., 0.27);

        rt.update(|s, tx| {
            s.page = 4;
            tx.instant();
        });
        rt.frame(0.016);
        rt.touch(4, rune::TouchPhase::Started, 150., 170., 0.3);
        rt.frame(0.016);
        rt.touch(4, rune::TouchPhase::Ended, 150., 170., 0.32);
        let mut layered = false;
        for _ in 0..12 {
            rt.frame(0.016);
            assert_eq!(unsupported(&rt.instances), 0, "Settings transition");
            layered |= rt.instances.iter().any(|i| i.kind() == Some(Kind::Layer));
        }
        assert_eq!(rt.state.settings_cat, 1);
        assert!(layered, "exercise the offscreen compositing path");
    }
}

#[cfg(all(test, feature = "machine"))]
#[test]
fn light_restore_waits_for_firmware_report_to_close() {
    let (commands, rx) = mpsc::channel();
    let updates = Arc::new(Mutex::new(Status {
        connected: true,
        has_light: true,
        update: Some(crate::firmware::Update::Report("Transfer complete".into())),
        ..Status::default()
    }));
    let mut panel = State::init(|| {}, commands, updates.clone());
    panel.brightness = 80;
    let mut tx = Tx::default();
    panel.poll(0., &mut tx);
    assert!(rx.try_recv().is_err());

    updates.lock().unwrap().update = None;
    panel.poll(0., &mut tx);
    assert!(matches!(rx.try_recv(), Ok(Command::Light(80))));
    updates.lock().unwrap().busy = false;
    panel.poll(0., &mut tx);
    assert!(rx.try_recv().is_err());
}

#[cfg(all(test, feature = "machine"))]
#[test]
fn print_again_queues_one_start_without_waiting_for_finish() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().canonicalize().unwrap().join("part.gcode");
    std::fs::write(&path, "G28\n").unwrap();
    let (commands, rx) = mpsc::channel();
    let mut panel = State::init(|| {}, commands, Arc::new(Mutex::new(Status::default())));
    panel.listing.pending = None;
    panel.files = gcode::entries(dir.path(), std::path::Path::new("")).unwrap();
    panel.selected = Some(0);
    panel.whole_bed = true;
    let info = gcode::inspect(&path).unwrap();
    let revision = info.revision;
    panel.info = Some(info);
    for phase in [Phase::Complete, Phase::Stopped, Phase::Failed] {
        panel.status = Status {
            phase,
            connected: true,
            ..Status::default()
        };
        *panel.updates.lock().unwrap() = panel.status.clone();
        panel.fire_hold(HoldAction::PrintAgain);
        panel.fire_hold(HoldAction::PrintAgain);
        assert!(
            matches!(rx.try_recv(), Ok(Command::Start { path: p, whole: true, revision: r, repeat: true })
            if p == path && r == revision)
        );
        assert!(rx.try_recv().is_err());
    }
}

#[cfg(all(test, not(feature = "machine")))]
#[test]
fn wifi_keyboard_retry_and_forget_preserve_other_networks() {
    use rune::{Env, Runtime, TouchPhase};
    let mut s = State::new();
    s.page = 4;
    s.settings_cat = 1;
    let original = s.wifi.status.connected.clone().unwrap();
    let target = s.wifi.status.networks[0].clone();
    let mut rt = Runtime::new(s, view::view, (1280., 800.), Env::new(true, 1.));
    rt.poll = Some(State::poll);
    rt.frame(0.);
    let mut time = 0.;
    let mut tap = |rt: &mut Runtime<State>, x, y| {
        for phase in [TouchPhase::Started, TouchPhase::Ended] {
            time += 0.02;
            rt.touch(1, phase, x, y, time);
            rt.frame(0.016);
        }
        for _ in 0..18 {
            rt.frame(0.016);
        }
    };
    tap(&mut rt, 600., 345.);
    assert!(rt.state.osk.as_ref().unwrap().secret);
    tap(&mut rt, 970., 312.);
    assert!(!rt.state.osk.as_ref().unwrap().secret);
    rt.update(|s, t| {
        s.osk.as_mut().unwrap().value = "wrongpass".into();
        t.instant();
    });
    rt.frame(0.016);
    tap(&mut rt, 1120., 720.);
    assert!(rt.state.osk.is_none() && rt.state.wifi.status.joining);
    rt.state.wifi.next = Some(Instant::now());
    rt.frame(0.016);
    assert!(!rt.state.wifi.status.error.is_empty() && rt.state.wifi.connected(&original));
    rt.update(|s, t| {
        s.wifi_password();
        assert!(s.osk.as_ref().unwrap().secret);
        s.osk.as_mut().unwrap().value = "test passphrase".into();
        s.commit_osk();
        s.wifi.next = Some(Instant::now());
        t.instant();
    });
    rt.frame(0.016);
    assert!(rt.state.modal.is_none());
    assert_eq!(rt.state.wifi.summary(), target.ssid);
    rt.update(|s, t| {
        s.select_network(s.wifi.status.connected.clone().unwrap());
        s.fire_hold(HoldAction::ForgetWifi);
        t.instant();
    });
    assert!(rt.state.wifi.status.connected.is_none());
    assert!(rt.state.wifi.status.networks.contains(&original));
    assert!(rt.state.wifi.status.networks.contains(&target));
}

#[cfg(all(test, feature = "machine"))]
#[test]
fn startup_check_waits_for_wifi_and_idle_and_only_runs_once() {
    let (commands, rx) = mpsc::channel();
    let updates = Arc::new(Mutex::new(Status {
        connected: true,
        startup_updates: true,
        firmware: Some("V3.0.0".into()),
        ..Status::default()
    }));
    let mut panel = State::init(|| {}, commands, updates.clone());
    let mut tx = Tx::default();
    panel.poll(0., &mut tx);
    assert!(rx.try_recv().is_err());
    panel.wifi.status.connected = Some(crate::wifi::Network {
        ssid: "Workshop".into(),
        security: "WPA2".into(),
        id: 1,
        bars: 4,
    });
    updates.lock().unwrap().busy = true;
    panel.poll(0., &mut tx);
    assert!(rx.try_recv().is_err());
    updates.lock().unwrap().busy = false;
    panel.poll(0., &mut tx);
    assert!(matches!(
        rx.try_recv(),
        Ok(Command::Software(
            crate::controller::software::Action::Startup
        ))
    ));
    updates.lock().unwrap().busy = false;
    panel.poll(0., &mut tx);
    assert!(rx.try_recv().is_err());
}

#[cfg(all(test, feature = "machine"))]
#[test]
fn review_to_stage_requires_explicit_component_selection() {
    use crate::controller::software::Action;
    use rune::{Env, Runtime, TouchPhase};
    let (commands, rx) = mpsc::channel();
    let updates = Arc::new(Mutex::new(Status {
        connected: true,
        firmware: Some("V3.0.0".into()),
        offer: Some(crate::firmware::release::sample_offer()),
        ..Status::default()
    }));
    let mut panel = State::init(|| {}, commands, updates);
    panel.poll(0., &mut Tx::default());
    let mut rt = Runtime::new(panel, view::view, (1280., 800.), Env::new(true, 1.));
    rt.frame(0.);
    let mut time = 0.;
    let mut tap = |rt: &mut Runtime<State>, x, y| {
        for phase in [TouchPhase::Started, TouchPhase::Ended] {
            time += 0.04;
            rt.touch(1, phase, x, y, time);
            rt.frame(0.016);
        }
    };
    tap(&mut rt, 1120., 128.);
    assert_eq!((rt.state.page, rt.state.settings_cat), (4, 5));
    assert_eq!(rt.state.update_selection, Some((true, true)));
    // Desktop machine builds omit Android's startup video row.
    tap(&mut rt, 510., 175.);
    assert_eq!(rt.state.update_selection, Some((false, true)));
    assert!(rx.try_recv().is_err());
    tap(&mut rt, 1110., 380.);
    assert!(matches!(
        rx.try_recv(),
        Ok(Command::Software(Action::Stage {
            panel: false,
            controller: true,
            ..
        }))
    ));
}
