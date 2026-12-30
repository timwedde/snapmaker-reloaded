use crate::{
    gcode::{self, Entry, Info},
    machine::{Command, Phase, Status},
    settings::{self, Saved},
    view,
};
use rune::{App, AppSpec, Curve, Easing, Pixels, Tx};
#[cfg(feature = "machine")]
use std::sync::{Arc, Mutex};
use std::{
    collections::BTreeSet,
    path::PathBuf,
    sync::mpsc::{self, Receiver},
    time::{Duration, Instant},
};

pub const MONO_BOLD: &[u8] = include_bytes!("../assets/IBMPlexMono-Bold.ttf");

#[derive(Clone, Copy, PartialEq, Eq)]
pub enum Modal {
    Temperature(usize),
    Offset(usize),
    LevelTemp,
}

#[derive(Clone, Copy, PartialEq, Eq)]
pub enum HoldAction {
    StartPrint,
    PrintAgain,
    StopPrint,
    Home,
    DeleteSelected,
    ClearOsk,
}

impl HoldAction {
    pub fn duration(self) -> Duration {
        match self {
            Self::ClearOsk => Duration::from_millis(380),
            _ => Duration::from_millis(750),
        }
    }
}

#[derive(Clone, PartialEq, Eq)]
pub enum OskField {
    RenameFile(usize),
    MachineName,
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

struct Preview {
    info: Info,
    image: Option<rune_codecs::png::DecodedPng>,
}

impl Preview {
    fn decode(mut info: Info) -> Self {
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

struct TileBatch {
    generation: u64,
    files: Vec<(usize, PathBuf)>,
    folders: Vec<(usize, PathBuf)>,
    first: Option<mpsc::Sender<PreviewResult>>,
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
            let mut batch = rx.try_iter().last().unwrap_or(batch);
            let mut last_wake = Instant::now();
            let files = batch.files.into_iter().map(|(i, p)| (i, p, false));
            let folders = batch.folders.into_iter().map(|(i, p)| (i, p, true));
            for (idx, path, folder) in files.chain(folders) {
                if let Ok(newer) = rx.try_recv() {
                    pending = Some(newer);
                    break;
                }
                let first = batch.first.is_some();
                let tile = if folder {
                    Tile::Folder(gcode::child_count(&path))
                } else {
                    // Reuse the initial selection's PNG and metadata for its thumbnail.
                    // Explicit taps have a separate worker so they never wait for the grid.
                    let result = gcode::inspect(&path).map(Preview::decode);
                    let tile = result.as_ref().ok().map(Preview::tile);
                    if let Some(reply) = batch.first.take() {
                        let _ = reply.send(result);
                    }
                    let Some(tile) = tile else {
                        if first {
                            wake();
                        }
                        continue;
                    };
                    Tile::File(tile)
                };
                if results.send((batch.generation, idx, tile)).is_err() {
                    return;
                }
                if first || last_wake.elapsed() >= Duration::from_millis(50) {
                    wake();
                    last_wake = Instant::now();
                }
            }
            wake();
        }
    });
    (tx, tiles)
}

type PreviewResult = Result<Preview, String>;
type Request = (PathBuf, mpsc::Sender<PreviewResult>);

fn preview_worker(wake: impl Fn() + Send + 'static) -> mpsc::Sender<Request> {
    let (tx, rx) = mpsc::channel::<Request>();
    std::thread::spawn(move || {
        while let Ok(request) = rx.recv() {
            // Coalesce taps while a slow USB read is in flight.
            let (path, reply) = rx.try_iter().last().unwrap_or(request);
            let result = gcode::inspect(&path).map(Preview::decode);
            if reply.send(result).is_ok() {
                wake();
            }
        }
    });
    tx
}

pub struct State {
    pub status: Status,
    pub dark: bool,
    pub page: usize,
    pub settings_cat: usize,
    pub machine_name: String,
    pub tool: usize,
    pub step: usize,
    pub jog_speed: [u16; 2],
    pub z_step: usize,
    pub whole_bed: bool,
    pub setup: bool,
    pub grid: usize,
    pub bed_temp: u16,
    pub surface: bool,
    pub modal: Option<Modal>,
    pub osk: Option<OskState>,
    pub hold: Option<(HoldAction, Instant)>,
    pub draft: u16,
    pub fresh: bool,
    pub usb: bool,
    pub usb_available: bool,
    next_usb_check: Instant,
    pub waiting_for_storage: bool,
    pub dir: PathBuf,
    pub files: Vec<Entry>,
    pub tiles: Vec<Option<TilePreview>>,
    pub selected: Option<usize>,
    pub batch_mode: bool,
    pub batch_sel: BTreeSet<usize>,
    pub info: Option<Info>,
    pub preview: Pixels,
    pub ratio: Option<f32>,
    pub error: Option<String>,
    previews: mpsc::Sender<Request>,
    loading: Option<Receiver<PreviewResult>>,
    tile_req: mpsc::Sender<TileBatch>,
    tile_rx: Receiver<TileResult>,
    tile_gen: u64,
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

fn library(usb: bool) -> PathBuf {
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
        #[cfg(feature = "machine")]
        let (commands, updates) = {
            let wake = wake.clone();
            let (commands, rx) = mpsc::channel();
            // Keep only the latest state while the Android surface is suspended.
            let updates = Arc::new(Mutex::new(Status::default()));
            let shared = updates.clone();
            std::thread::spawn(move || {
                let path = std::env::var_os("ARTISAN_UART")
                    .map(PathBuf::from)
                    .unwrap_or_else(|| "/dev/ttyMSM2".into());
                let publish = |next: &Status| {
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
                    state.connected = false;
                    state.xyz = None;
                    state.busy = false;
                    state.error = Some(e);
                    drop(state);
                    wake();
                }
            });
            (commands, updates)
        };
        Self::init(
            wake,
            #[cfg(feature = "machine")]
            commands,
            #[cfg(feature = "machine")]
            updates,
        )
    }

    fn init(
        wake: impl Fn() + Clone + Send + 'static,
        #[cfg(feature = "machine")] commands: mpsc::Sender<Command>,
        #[cfg(feature = "machine")] updates: Arc<Mutex<Status>>,
    ) -> Self {
        let previews = preview_worker(wake.clone());
        let (tile_req, tile_rx) = tile_worker(wake);
        let saved = if local_storage_ready() {
            settings::load()
        } else {
            Saved::default()
        };
        let mut s = Self {
            status: Status::default(),
            dark: saved.dark,
            page: 0,
            settings_cat: 0,
            machine_name: saved.machine_name,
            tool: 0,
            step: 2,
            jog_speed: saved.jog_speed,
            z_step: 0,
            whole_bed: saved.whole_bed,
            setup: false,
            grid: saved.grid,
            bed_temp: saved.bed_temp,
            surface: false,
            modal: None,
            osk: None,
            hold: None,
            draft: 0,
            fresh: true,
            usb: false,
            usb_available: usb_available(),
            next_usb_check: Instant::now() + USB_INTERVAL,
            waiting_for_storage: false,
            dir: Default::default(),
            files: vec![],
            tiles: vec![],
            selected: None,
            batch_mode: false,
            batch_sel: BTreeSet::new(),
            info: None,
            preview: Pixels::new(),
            ratio: None,
            error: None,
            previews,
            loading: None,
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
            s.status.connected = true;
            s.status.actual = [24., 24., 23.];
        }
        s.browse(false, PathBuf::new());
        s
    }
    pub fn browse(&mut self, usb: bool, dir: PathBuf) {
        if self.status.busy {
            return;
        }
        if matches!(
            self.osk.as_ref().map(|o| &o.field),
            Some(OskField::RenameFile(_))
        ) {
            self.osk = None;
        }
        self.usb = usb;
        self.dir = dir;
        self.loading = None;
        self.selected = None;
        self.batch_mode = false;
        self.batch_sel.clear();
        self.info = None;
        self.error = None;
        self.ratio = None;
        self.waiting_for_storage = !usb && !local_storage_ready();
        self.tile_gen = self.tile_gen.wrapping_add(1);
        if self.waiting_for_storage {
            self.files.clear();
            self.tiles.clear();
            return;
        }
        let root = library(usb);
        #[cfg(not(feature = "machine"))]
        if !usb && !root.exists() {
            self.files = crate::simulator::examples();
            self.tiles = self
                .files
                .iter()
                .enumerate()
                .map(|(i, e)| {
                    Some(TilePreview::from_raw(
                        Preview::decode(crate::simulator::example(i, &e.name)).tile(),
                    ))
                })
                .collect();
            self.select(0);
            return;
        }
        if !usb && let Err(e) = std::fs::create_dir_all(&root) {
            self.files.clear();
            self.tiles.clear();
            self.error = Some(e.to_string());
            return;
        }
        self.files = gcode::entries(&root, &self.dir).unwrap_or_else(|e| {
            self.error = Some(format!(
                "{} storage unavailable. {e}",
                if usb { "USB" } else { "Local" }
            ));
            vec![]
        });
        self.tiles = (0..self.files.len()).map(|_| None).collect();
        let paths = |folders: bool| {
            self.files
                .iter()
                .enumerate()
                .filter(move |(_, e)| e.folder == folders)
                .map(|(i, e)| (i, e.path.clone()))
        };
        let files: Vec<_> = paths(false).take(128).collect();
        let first = files.first().map(|(i, _)| {
            let (tx, rx) = mpsc::channel();
            self.selected = Some(*i);
            self.loading = Some(rx);
            tx
        });
        let _ = self.tile_req.send(TileBatch {
            generation: self.tile_gen,
            files,
            folders: paths(true).collect(),
            first,
        });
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
        self.loading = None;
        self.selected = Some(i);
        self.info = None;
        self.ratio = None;
        #[cfg(not(feature = "machine"))]
        if file.path.is_relative() {
            let name = file.name.clone();
            self.set_info(Preview::decode(crate::simulator::example(i, &name)));
            return;
        }
        let (tx, rx) = mpsc::channel();
        if self.previews.send((file.path.clone(), tx)).is_ok() {
            self.loading = Some(rx);
        } else {
            self.error = Some("File reader stopped".into());
        }
    }
    pub fn enter_batch(&mut self, i: usize) {
        if self.status.busy || self.files.get(i).is_none_or(|e| e.folder) {
            return;
        }
        self.batch_mode = true;
        self.batch_sel.clear();
        self.batch_sel.insert(i);
    }
    pub fn toggle_batch_item(&mut self, i: usize) {
        if self.files.get(i).is_none_or(|e| e.folder) {
            return;
        }
        if !self.batch_sel.insert(i) {
            self.batch_sel.remove(&i);
        }
    }
    pub fn toggle_batch_all(&mut self) {
        let all: BTreeSet<usize> = self
            .files
            .iter()
            .enumerate()
            .filter_map(|(i, e)| (!e.folder).then_some(i))
            .collect();
        if self.batch_sel.len() == all.len() {
            self.batch_sel.clear();
        } else {
            self.batch_sel = all;
        }
    }
    pub fn exit_batch(&mut self) {
        self.batch_mode = false;
        self.batch_sel.clear();
    }
    pub fn delete_selected_files(&mut self) {
        if self.batch_sel.is_empty() {
            return;
        }
        let indices = std::mem::take(&mut self.batch_sel);
        let mut failed = None;
        let mut changed_on_disk = false;
        for &i in indices.iter().rev() {
            let Some(entry) = self.files.get(i) else {
                continue;
            };
            if entry.folder {
                continue;
            }
            if entry.path.is_absolute() {
                if let Err(e) = std::fs::remove_file(&entry.path) {
                    failed = Some(format!("Could not delete {}: {e}", entry.name));
                    continue;
                }
            }
            changed_on_disk |= entry.path.is_absolute();
            self.files.remove(i);
            if i < self.tiles.len() {
                self.tiles.remove(i);
            }
        }
        if changed_on_disk {
            self.browse(self.usb, self.dir.clone());
            if failed.is_some() {
                self.error = failed;
            }
            return;
        }
        self.loading = None;
        self.batch_mode = false;
        if let Some(err) = failed {
            self.error = Some(err);
        }
        self.selected = None;
        self.info = None;
        self.ratio = None;
        if let Some(first) = self.files.iter().position(|e| !e.folder) {
            self.select(first);
        }
    }
    fn apply_saved(&mut self, saved: Saved) {
        self.dark = saved.dark;
        self.machine_name = saved.machine_name;
        self.grid = saved.grid;
        self.bed_temp = saved.bed_temp;
        self.jog_speed = saved.jog_speed;
        self.whole_bed = saved.whole_bed;
    }
    pub fn save_settings(&self) {
        settings::save(&Saved {
            dark: self.dark,
            machine_name: self.machine_name.clone(),
            grid: self.grid,
            bed_temp: self.bed_temp,
            jog_speed: self.jog_speed,
            whole_bed: self.whole_bed,
        });
    }
    pub fn set_dark(&mut self, dark: bool) {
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
    pub fn set_jog_speed(&mut self, group: usize, speed: u16) {
        if self.jog_speed[group] != speed {
            self.jog_speed[group] = speed;
            self.save_settings();
        }
    }
    pub fn toggle_whole_bed(&mut self) {
        self.whole_bed = !self.whole_bed;
        self.save_settings();
    }
    pub fn open_osk(
        &mut self,
        field: OskField,
        label: impl Into<String>,
        value: impl Into<String>,
    ) {
        self.open_osk_with(field, label, value, false);
    }
    #[allow(dead_code)]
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
        let val = osk.value.trim().to_owned();
        if val.is_empty() {
            return;
        }
        match osk.field {
            OskField::MachineName => {
                self.machine_name = val;
                self.save_settings();
            }
            OskField::RenameFile(i) => self.rename_file(i, &val),
        }
    }
    fn rename_file(&mut self, i: usize, raw_name: &str) {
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
            let next_path = entry.path.with_file_name(&final_name);
            if next_path != entry.path {
                if next_path.exists() {
                    self.error = Some("A file with that name already exists.".into());
                    return;
                }
                if let Err(e) = std::fs::rename(&entry.path, &next_path) {
                    self.error = Some(format!("Rename failed: {e}"));
                    return;
                }
            }
            if let Some(slot) = self.files.get_mut(i) {
                slot.name = final_name;
                slot.path = next_path;
            }
        } else if let Some(slot) = self.files.get_mut(i) {
            slot.name = final_name.clone();
            slot.path = PathBuf::from(final_name);
        }
        self.batch_mode = false;
        self.batch_sel.clear();
        self.select(i);
    }
    pub fn hold_progress(&self, action: HoldAction) -> f32 {
        match self.hold {
            Some((a, start)) if a == action => {
                (start.elapsed().as_secs_f32() / action.duration().as_secs_f32()).clamp(0., 1.)
            }
            _ => 0.,
        }
    }
    pub fn set_hold(&mut self, action: HoldAction, pressing: bool, tx: &mut Tx) {
        if pressing {
            self.hold = Some((action, Instant::now()));
            tx.wake_after(Duration::from_millis(16));
        } else if self.hold.is_some_and(|(a, _)| a == action) {
            self.hold = None;
            tx.instant();
        }
    }
    fn fire_hold(&mut self, action: HoldAction) {
        match action {
            HoldAction::StartPrint | HoldAction::PrintAgain => {
                if self.status.read_only {
                    self.error = Some(
                        "The controller did not confirm a clear, versioned fault report. Check for faults and install matching Reloaded controller firmware before using machine controls."
                            .into(),
                    );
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
            HoldAction::StopPrint => {
                self.modal = None;
                self.send(Command::Stop);
            }
            HoldAction::Home => {
                if self.status.ready() {
                    self.send(Command::Home);
                }
            }
            HoldAction::DeleteSelected => self.delete_selected_files(),
            HoldAction::ClearOsk => {
                if let Some(osk) = &mut self.osk {
                    osk.value.clear();
                }
            }
        }
    }
    fn set_info(&mut self, Preview { info, image }: Preview) {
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
    pub fn dismiss(&mut self) {
        if self.osk.take().is_some() {
            self.hold = None;
            return;
        }
        if self.error.take().is_some() {
            return;
        }
        if self.status.error.is_some() {
            self.status.error = None;
            #[cfg(feature = "machine")]
            {
                self.updates.lock().unwrap().error = None;
            }
            if self.status.connected && !self.status.busy {
                self.send(Command::ClearError)
            }
        } else {
            self.modal = None
        }
    }
    pub fn send(&mut self, cmd: Command) {
        if self.status.busy && !matches!(cmd, Command::Cancel | Command::Stop) {
            return;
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
            if self.commands.send(cmd).is_err() {
                self.error = Some("Connection closed. Restart the panel to reconnect.".into())
            } else {
                self.status.busy = true;
                shared.busy = true;
            }
        }
        #[cfg(not(feature = "machine"))]
        self.sim.execute(&mut self.status, cmd, self.info.as_ref());
    }
    pub(crate) fn poll(&mut self, _: f64, tx: &mut Tx) -> bool {
        let mut dirty = false;
        if let Some((action, start)) = self.hold {
            // Rune polls before dispatching queued release/cancel events.
            if tx.input_waiting() {
                tx.wake_after(Duration::ZERO);
            } else if start.elapsed() >= action.duration() {
                self.hold = None;
                self.fire_hold(action);
            } else {
                tx.wake_after(Duration::from_millis(16));
            }
            dirty = true;
        }
        // Only watch removable storage while browsing. A running job owns its snapshot.
        if self.page == 0 && self.status.phase == Phase::Idle && !self.status.busy {
            let now = Instant::now();
            if now >= self.next_usb_check {
                self.next_usb_check = now + USB_INTERVAL;
                let available = usb_available();
                dirty |= self.usb_available != available;
                self.usb_available = available;
                if self.usb && (!available || !library(true).join(&self.dir).is_dir()) {
                    self.browse(false, PathBuf::new());
                    dirty = true;
                }
            }
            tx.wake_after(self.next_usb_check.saturating_duration_since(now));
        }
        if self.waiting_for_storage {
            if !self.status.busy && local_storage_ready() {
                self.apply_saved(settings::load());
                self.browse(false, PathBuf::new());
                #[cfg(target_os = "android")]
                crate::gles::log(format!(
                    "Local storage mounted, {} entries",
                    self.files.len()
                ));
                dirty = true;
            } else {
                tx.wake_after(Duration::from_millis(250));
            }
        }
        while let Ok((generation, idx, tile)) = self.tile_rx.try_recv() {
            if generation != self.tile_gen || idx >= self.files.len() {
                continue;
            }
            match tile {
                Tile::File(raw) => self.tiles[idx] = Some(TilePreview::from_raw(raw)),
                Tile::Folder(count) => self.files[idx].children = count,
            }
            dirty |= self.page == 0 && self.status.phase == Phase::Idle;
        }
        if let Some(rx) = &self.loading {
            match rx.try_recv() {
                Err(mpsc::TryRecvError::Empty) => {
                    #[cfg(not(target_os = "android"))]
                    tx.wake_after(Duration::from_millis(16));
                }
                result => {
                    self.loading = None;
                    dirty = true;
                    match result {
                        Ok(Ok(info)) => self.set_info(info),
                        Ok(Err(e)) => {
                            self.selected = None;
                            self.error = Some(e)
                        }
                        Err(_) => self.error = Some("File reader stopped".into()),
                    }
                }
            }
        }
        let mut telemetry_changed = false;
        let previous = self.status.phase;
        #[cfg(feature = "machine")]
        {
            let next = self.updates.lock().unwrap();
            // Keep raw sensor readings current, including across safety thresholds.
            // Idle pages that do not display them need no commit for sensor noise.
            if self.status.phase == Phase::Idle
                && !self.setup
                && self.page != 1
                && self.modal.is_none()
            {
                self.status.actual = next.actual;
            }
            if self.status != *next {
                if !next.connected {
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
                dirty = true;
                telemetry_changed = true;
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
        if dirty {
            if telemetry_changed && previous == self.status.phase && self.hold.is_none() {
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
    App::new(AppSpec {
        fonts: &[MONO_BOLD],
        families: ("Inter", "IBM Plex Mono"),
        poll: Some(State::poll),
        min_size: Some((1280., 800.)),
        ..AppSpec::new("Artisan Panel", (1280., 800.), State::new, view::view)
    })
    .run();
}

#[cfg(all(test, not(feature = "machine")))]
mod tests {
    use super::*;
    use rune::{Env, Runtime};
    #[test]
    fn rapid_selection_only_displays_the_latest_preview() {
        let dir = tempfile::tempdir().unwrap();
        std::fs::write(dir.path().join("a.gcode"), "M3").unwrap();
        std::fs::write(dir.path().join("b.gcode"), "G28").unwrap();
        let (wake, events) = mpsc::channel();
        let mut state = State::with_wake(move || {
            let _ = wake.send(());
        });
        state.files = gcode::entries(dir.path(), std::path::Path::new("")).unwrap();
        state.select(0);
        state.select(1);
        let mut rt = Runtime::new(state, view::view, (1280., 800.), Env::new(true, 1.));
        rt.poll = Some(State::poll);
        while rt.state.loading.is_some() {
            events.recv_timeout(Duration::from_secs(2)).unwrap();
            rt.frame(0.016);
        }
        assert_eq!(rt.state.info.as_ref().unwrap().name, "b.gcode");
        assert!(rt.state.error.is_none());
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
            ("print", |s| s.status.phase = Phase::Printing),
            ("offset-modal", |s| s.modal = Some(Modal::Offset(0))),
            ("temp-modal", |s| s.modal = Some(Modal::Temperature(0))),
            ("settings", |s| {
                s.modal = None;
                s.status.phase = Phase::Idle;
                s.page = 4;
            }),
            ("osk", |s| {
                s.open_osk(OskField::MachineName, "Machine name", "Artisan A400");
            }),
        ];
        let unsupported = |instances: &[rune::render::Instance]| {
            instances
                .iter()
                .filter(|item| {
                    item.spatial_id() != 0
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

        // Verify hold-to-act registers press ownership on pointer down.
        rt.update(|s, tx| {
            s.status.phase = Phase::Idle;
            s.page = 2;
            tx.instant();
        });
        rt.frame(0.016);
        rt.touch(2, rune::TouchPhase::Started, 200., 610., 0.10);
        rt.frame(0.016);
        assert!(
            matches!(rt.state.hold, Some((HoldAction::Home, _))),
            "hold-to-home should activate on pointer down"
        );
        // An early release queued while rendering must win even if poll runs
        // after the hold deadline.
        rt.state.hold.as_mut().unwrap().1 -= Duration::from_secs(1);
        let before = rt.state.status.xyz;
        rt.touch(2, rune::TouchPhase::Ended, 200., 610., 0.15);
        rt.frame(0.016);
        assert!(rt.state.hold.is_none());
        assert_eq!(rt.state.status.xyz, before);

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
fn print_again_queues_one_start_without_waiting_for_finish() {
    let dir = tempfile::tempdir().unwrap();
    let path = dir.path().canonicalize().unwrap().join("part.gcode");
    std::fs::write(&path, "G28\n").unwrap();
    let (commands, rx) = mpsc::channel();
    let mut panel = State::init(|| {}, commands, Arc::new(Mutex::new(Status::default())));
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
