use rune::{Pixels, Tx};
use std::{
    sync::{
        Arc, Mutex,
        atomic::{AtomicBool, Ordering},
    },
    time::Duration,
};
#[cfg(all(target_os = "android", feature = "machine"))]
use std::{
    sync::{Condvar, mpsc},
    time::Instant,
};

#[cfg(any(test, all(target_os = "android", feature = "machine")))]
#[allow(unsafe_code)]
pub mod uvc;

pub const ROTATIONS: [u16; 4] = [0, 90, 180, 270];
pub const RESOLUTIONS: [(u16, u16, &str); 3] = [
    (640, 480, "480p"),
    (1280, 720, "720p"),
    (1920, 1080, "1080p"),
];
pub const FLICKER: [&str; 3] = ["Off", "50 Hz", "60 Hz"];
pub const BRIGHTNESS: [i16; 5] = [-32, -16, 0, 16, 32];
pub const EXPOSURE: [(u32, &str, &str); 5] = [
    (0, "Auto", "Aperture priority (auto)"),
    (40, "1/250", "Manual · 1/250 s (4 ms)"),
    (80, "1/125", "Manual · 1/125 s (8 ms)"),
    (166, "1/60", "Manual · 1/60 s (16.6 ms)"),
    (333, "1/30", "Manual · 1/30 s (33.3 ms)"),
];
pub const WHITE_BALANCE: [(u16, &str, &str); 5] = [
    (0, "Auto", "Automatic color temperature"),
    (3000, "3000K", "Warm LED · 3000 K"),
    (4000, "4000K", "Neutral · 4000 K"),
    (5000, "5000K", "Daylight · 5000 K"),
    (6500, "6500K", "Cool LED · 6500 K"),
];

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct CameraConfig {
    pub rotate: u8,
    pub resolution: u8,
    pub flicker: u8,
    pub brightness: u8,
    pub exposure: u8,
    pub white_balance: u8,
}

impl Default for CameraConfig {
    fn default() -> Self {
        Self {
            rotate: 0,
            resolution: 2,
            flicker: 1,
            brightness: 2,
            exposure: 0,
            white_balance: 0,
        }
    }
}

impl CameraConfig {
    pub fn reset_tuning(&mut self) {
        self.brightness = 2;
        self.exposure = 0;
        self.white_balance = 0;
    }

    pub fn resolution_dims(&self) -> (u16, u16, &'static str) {
        RESOLUTIONS[usize::from(self.resolution).min(RESOLUTIONS.len() - 1)]
    }

    pub fn rotation_deg(&self) -> u16 {
        ROTATIONS[usize::from(self.rotate).min(ROTATIONS.len() - 1)]
    }

    pub fn tuning_summary(&self) -> String {
        let exp = EXPOSURE[usize::from(self.exposure).min(EXPOSURE.len() - 1)].1;
        let wb = WHITE_BALANCE[usize::from(self.white_balance).min(WHITE_BALANCE.len() - 1)].1;
        let b = BRIGHTNESS[usize::from(self.brightness).min(BRIGHTNESS.len() - 1)];
        let sign = if b >= 0 { "+" } else { "" };
        format!("Exp {exp} · WB {wb} · Bright {sign}{b}")
    }
}

#[cfg(all(target_os = "android", feature = "machine"))]
#[derive(Clone, Default, serde::Deserialize)]
#[serde(default)]
pub struct DeviceInfo {
    pub connected: bool,
    pub name: String,
    pub vid: u16,
    pub pid: u16,
}

#[cfg(all(target_os = "android", feature = "machine"))]
struct FrameUpdate {
    width: u32,
    height: u32,
    rgba: Vec<u8>,
    fps: f32,
}

#[cfg(all(target_os = "android", feature = "machine"))]
enum WorkerMsg {
    Frame(FrameUpdate),
    Error(Option<String>),
}

pub struct Camera {
    pub connected: bool,
    pub name: String,
    pub fps: f32,
    pub frame: Pixels,
    pub ratio: Option<f32>,
    pub error: Option<String>,
    pub config: CameraConfig,
    pub full: bool,
    pub print_view: bool,
    streaming: bool,
    stop: Arc<AtomicBool>,
    shared_cfg: Arc<Mutex<(CameraConfig, bool)>>,
    #[cfg(all(target_os = "android", feature = "machine"))]
    rx: Option<mpsc::Receiver<WorkerMsg>>,
    #[cfg(all(target_os = "android", feature = "machine"))]
    next_probe: Instant,
    #[cfg(all(target_os = "android", feature = "machine"))]
    app: Option<android_activity::AndroidApp>,
    #[cfg(not(feature = "machine"))]
    sim_phase: f32,
}

impl Camera {
    pub fn new(config: CameraConfig) -> Self {
        Self {
            connected: cfg!(not(feature = "machine")),
            name: if cfg!(not(feature = "machine")) {
                "Innomaker-U20CAM-1080PD&N-S1".into()
            } else {
                String::new()
            },
            fps: 0.0,
            frame: Pixels::new(),
            ratio: None,
            error: None,
            config,
            full: false,
            print_view: false,
            streaming: false,
            stop: Arc::new(AtomicBool::new(true)),
            shared_cfg: Arc::new(Mutex::new((config, false))),
            #[cfg(all(target_os = "android", feature = "machine"))]
            rx: None,
            #[cfg(all(target_os = "android", feature = "machine"))]
            next_probe: Instant::now(),
            #[cfg(all(target_os = "android", feature = "machine"))]
            app: None,
            #[cfg(not(feature = "machine"))]
            sim_phase: 0.0,
        }
    }

    #[cfg(all(target_os = "android", feature = "machine"))]
    pub fn set_app(&mut self, app: android_activity::AndroidApp) {
        self.app = Some(app);
    }

    pub fn summary(&self) -> String {
        if !self.connected {
            "Not connected".into()
        } else {
            format!("Live · {}", self.config.resolution_dims().2)
        }
    }

    pub fn sync_config(&mut self) {
        if let Ok(mut guard) = self.shared_cfg.lock() {
            guard.0 = self.config;
            guard.1 = self.full;
        }
    }

    pub fn stop_stream(&mut self) {
        self.stop.store(true, Ordering::Relaxed);
        self.streaming = false;
        #[cfg(all(target_os = "android", feature = "machine"))]
        {
            self.rx = None;
        }
        self.fps = 0.0;
    }

    pub fn tick(
        &mut self,
        want_stream: bool,
        watch_presence: bool,
        light_on: bool,
        wake: &(impl Fn() + Clone + Send + 'static),
        tx: &mut Tx,
    ) -> bool {
        let mut dirty = false;

        // Probe USB camera attachment periodically when Settings or active print is open.
        #[cfg(all(target_os = "android", feature = "machine"))]
        if watch_presence && Instant::now() >= self.next_probe {
            self.next_probe = Instant::now() + Duration::from_secs(if self.streaming { 2 } else { 1 });
            if let Some(app) = &self.app {
                let info = crate::gles::camera_info(app);
                if info.connected != self.connected || info.name != self.name {
                    self.connected = info.connected;
                    self.name = info.name;
                    if !self.connected {
                        self.stop_stream();
                        self.full = false;
                        self.print_view = false;
                        self.ratio = None;
                        self.error = None;
                    }
                    dirty = true;
                }
            }
        }
        #[cfg(not(all(target_os = "android", feature = "machine")))]
        let _ = watch_presence;

        // Start/stop streaming based on whether any camera preview is visible.
        let active = want_stream && self.connected;
        if active && !self.streaming {
            self.start_stream(wake.clone());
            dirty = true;
        } else if !active && self.streaming {
            self.stop_stream();
            dirty = true;
        }

        if self.streaming {
            self.sync_config();
            #[cfg(all(target_os = "android", feature = "machine"))]
            {
                let mut latest = None;
                let mut disconnected = false;
                if let Some(rx) = &self.rx {
                    loop {
                        match rx.try_recv() {
                            Ok(WorkerMsg::Frame(f)) => latest = Some(f),
                            Ok(WorkerMsg::Error(e)) => {
                                self.error = e;
                                dirty = true;
                            }
                            Err(mpsc::TryRecvError::Empty) => break,
                            Err(mpsc::TryRecvError::Disconnected) => {
                                disconnected = true;
                                break;
                            }
                        }
                    }
                }
                if let Some(f) = latest {
                    let next_ratio = Some(f.width as f32 / f.height.max(1) as f32);
                    let prev_fps_i = self.fps.round() as u32;
                    let next_fps_i = f.fps.round() as u32;
                    let meta_changed =
                        self.ratio != next_ratio || self.error.is_some() || prev_fps_i != next_fps_i;
                    self.ratio = next_ratio;
                    self.fps = f.fps;
                    self.error = None;
                    // Pixels::set wakes the image node directly; only rebuild the view tree
                    // when dimensions, error state, or rounded FPS text actually changes.
                    self.frame.set(f.width, f.height, f.rgba);
                    dirty |= meta_changed;
                }
                if disconnected {
                    self.streaming = false;
                    self.rx = None;
                    self.next_probe = Instant::now() + Duration::from_millis(750);
                    tx.wake_after(Duration::from_millis(750));
                }
            }
            #[cfg(not(feature = "machine"))]
            {
                let _ = wake;
                self.sim_phase = (self.sim_phase + 0.04) % std::f32::consts::TAU;
                let (w, h, rgba) = render_simulated_frame(&self.config, light_on, self.sim_phase);
                self.ratio = Some(w as f32 / h.max(1) as f32);
                self.fps = 30.0;
                self.frame.set(w, h, rgba);
                dirty = true;
                tx.wake_after(Duration::from_millis(66));
            }
            #[cfg(all(feature = "machine", not(target_os = "android")))]
            {
                let _ = (light_on, tx);
            }
        } else if watch_presence {
            tx.wake_after(Duration::from_secs(1));
        }

        let _ = light_on;
        dirty
    }

    fn start_stream(&mut self, wake: impl Fn() + Send + 'static) {
        self.stop_stream();
        self.error = None;
        self.streaming = true;
        let stop = Arc::new(AtomicBool::new(false));
        self.stop = stop.clone();
        self.sync_config();

        #[cfg(all(target_os = "android", feature = "machine"))]
        {
            let Some(app) = self.app.clone() else {
                self.error = Some("Android USB host unavailable.".into());
                self.streaming = false;
                return;
            };
            let shared_cfg = self.shared_cfg.clone();
            let (tx, rx) = mpsc::channel();
            self.rx = Some(rx);
            std::thread::spawn(move || {
                android_camera_loop(app, stop, shared_cfg, tx, wake);
            });
        }
        #[cfg(not(all(target_os = "android", feature = "machine")))]
        {
            let _ = wake;
        }
    }
}

#[cfg(all(target_os = "android", feature = "machine"))]
struct LatestJpeg {
    data: Vec<u8>,
    src_w: u16,
    src_h: u16,
    fps: f32,
}

#[cfg(all(target_os = "android", feature = "machine"))]
fn android_camera_loop(
    app: android_activity::AndroidApp,
    stop: Arc<AtomicBool>,
    shared_cfg: Arc<Mutex<(CameraConfig, bool)>>,
    tx: mpsc::Sender<WorkerMsg>,
    wake: impl Fn() + Send + 'static,
) {
    let Some((fd, raw_desc)) = crate::gles::camera_open(&app) else {
        let _ = tx.send(WorkerMsg::Error(Some(
            "Could not open USB camera via Android UsbManager.".into(),
        )));
        wake();
        return;
    };
    let layout = match uvc::parse_descriptors(&raw_desc) {
        Ok(l) => l,
        Err(e) => {
            crate::gles::camera_close(&app);
            let _ = tx.send(WorkerMsg::Error(Some(e)));
            wake();
            return;
        }
    };
    if let Err(e) = uvc::stream::claim_interfaces(fd, &layout) {
        crate::gles::camera_close(&app);
        let _ = tx.send(WorkerMsg::Error(Some(e)));
        wake();
        return;
    }

    // Decouple USB URB reaping from JPEG decoding so USB runs at full 30 fps
    // without stalls, while the decoder always processes only the latest frame.
    let mailbox: Arc<(Mutex<Option<LatestJpeg>>, Condvar)> =
        Arc::new((Mutex::new(None), Condvar::new()));
    let dec_stop = stop.clone();
    let dec_box = mailbox.clone();
    let dec_cfg = shared_cfg.clone();
    let dec_app = app.clone();
    let dec_tx = tx.clone();
    let dec_handle = std::thread::spawn(move || {
        let mut last_decode = Instant::now() - Duration::from_secs(1);
        while !dec_stop.load(Ordering::Relaxed) {
            let item = {
                let (lock, cv) = &*dec_box;
                let mut guard = lock.lock().unwrap();
                while guard.is_none() && !dec_stop.load(Ordering::Relaxed) {
                    let (g, _) = cv.wait_timeout(guard, Duration::from_millis(100)).unwrap();
                    guard = g;
                }
                guard.take()
            };
            let Some(pkt) = item else { continue };
            let (cfg, is_full) = *dec_cfg.lock().unwrap();
            let min_gap = Duration::from_millis(if is_full { 40 } else { 50 });
            if last_decode.elapsed() < min_gap {
                continue;
            }
            last_decode = Instant::now();
            let max_dim = if is_full { 960 } else { 480 };
            if let Some((w, h, rgba)) = crate::gles::decode_jpeg(
                &dec_app,
                &pkt.data,
                i32::from(pkt.src_w),
                i32::from(pkt.src_h),
                max_dim,
            ) {
                let (rw, rh, rotated) = rotate_rgba(w, h, rgba, cfg.rotate);
                if dec_tx
                    .send(WorkerMsg::Frame(FrameUpdate {
                        width: rw,
                        height: rh,
                        rgba: rotated,
                        fps: pkt.fps,
                    }))
                    .is_ok()
                {
                    wake();
                } else {
                    break;
                }
            }
        }
    });

    while !stop.load(Ordering::Relaxed) {
        let (mut applied_cfg, _) = *shared_cfg.lock().unwrap();
        let (want_w, want_h, _) = applied_cfg.resolution_dims();
        uvc::stream::apply_controls(fd, &layout, &applied_cfg);

        let mut fps_start = Instant::now();
        let mut fps_count = 0u32;
        let mut current_fps = 30.0f32;

        let res = uvc::stream::stream_mjpeg(
            fd,
            &layout,
            want_w,
            want_h,
            &stop,
            |fd, layout| {
                let (cfg, _) = *shared_cfg.lock().unwrap();
                if cfg.resolution != applied_cfg.resolution {
                    return true;
                }
                if cfg.brightness != applied_cfg.brightness
                    || cfg.flicker != applied_cfg.flicker
                    || cfg.exposure != applied_cfg.exposure
                    || cfg.white_balance != applied_cfg.white_balance
                {
                    uvc::stream::apply_controls(fd, layout, &cfg);
                    applied_cfg = cfg;
                }
                false
            },
            |jpeg| {
                fps_count += 1;
                let dt = fps_start.elapsed().as_secs_f32();
                if dt >= 1.0 {
                    current_fps = fps_count as f32 / dt;
                    fps_count = 0;
                    fps_start = Instant::now();
                }
                let (lock, cv) = &*mailbox;
                if let Ok(mut guard) = lock.lock() {
                    *guard = Some(LatestJpeg {
                        data: jpeg.to_vec(),
                        src_w: want_w,
                        src_h: want_h,
                        fps: current_fps,
                    });
                    cv.notify_one();
                }
            },
        );

        if let Err(e) = res {
            if !stop.load(Ordering::Relaxed) {
                let _ = tx.send(WorkerMsg::Error(Some(e)));
            }
            break;
        }
    }

    stop.store(true, Ordering::Relaxed);
    mailbox.1.notify_all();
    let _ = dec_handle.join();
    uvc::stream::release_interfaces(fd, &layout);
    crate::gles::camera_close(&app);
}

pub fn rotate_rgba(w: u32, h: u32, src: Vec<u8>, rot: u8) -> (u32, u32, Vec<u8>) {
    let w_us = w as usize;
    let h_us = h as usize;
    if src.len() < w_us * h_us * 4 {
        return (w, h, src);
    }
    match rot % 4 {
        0 => (w, h, src),
        2 => {
            // 180 degrees: reverse pixel order
            let mut dst = vec![0u8; w_us * h_us * 4];
            let total = w_us * h_us;
            for i in 0..total {
                let si = i * 4;
                let di = (total - 1 - i) * 4;
                dst[di..di + 4].copy_from_slice(&src[si..si + 4]);
            }
            (w, h, dst)
        }
        1 => {
            // 90 degrees clockwise: (x, y) -> (h - 1 - y, x)
            let mut dst = vec![0u8; w_us * h_us * 4];
            for y in 0..h_us {
                for x in 0..w_us {
                    let si = (y * w_us + x) * 4;
                    let dx = h_us - 1 - y;
                    let dy = x;
                    let di = (dy * h_us + dx) * 4;
                    dst[di..di + 4].copy_from_slice(&src[si..si + 4]);
                }
            }
            (h, w, dst)
        }
        _ => {
            // 270 degrees clockwise: (x, y) -> (y, w - 1 - x)
            let mut dst = vec![0u8; w_us * h_us * 4];
            for y in 0..h_us {
                for x in 0..w_us {
                    let si = (y * w_us + x) * 4;
                    let dx = y;
                    let dy = w_us - 1 - x;
                    let di = (dy * h_us + dx) * 4;
                    dst[di..di + 4].copy_from_slice(&src[si..si + 4]);
                }
            }
            (h, w, dst)
        }
    }
}

#[cfg(not(feature = "machine"))]
fn render_simulated_frame(cfg: &CameraConfig, light_on: bool, phase: f32) -> (u32, u32, Vec<u8>) {
    let w = 320u32;
    let h = 180u32;
    let mut buf = vec![0u8; (w * h * 4) as usize];
    let bright = 1.0 + f32::from(BRIGHTNESS[usize::from(cfg.brightness).min(4)]) / 96.0
        + match cfg.exposure {
            1 => -0.18,
            2 => -0.08,
            3 => 0.04,
            4 => 0.16,
            _ => 0.0,
        };
    let (wb_r, wb_g, wb_b) = if !light_on {
        (1.0, 1.0, 1.0)
    } else {
        match cfg.white_balance {
            1 => (1.12, 1.02, 0.86),
            2 => (1.04, 1.01, 0.96),
            4 => (0.90, 0.98, 1.12),
            _ => (1.0, 1.0, 1.0),
        }
    };
    let head_x = 160 + (phase.sin() * 44.0) as i32;
    for y in 0..h as i32 {
        for x in 0..w as i32 {
            let mut r = 14.0f32;
            let mut g = 18.0f32;
            let mut b = 24.0f32;
            // Chamber bed perspective trapezoid
            if y >= 98 && y <= 168 {
                let t = (y - 98) as f32 / 70.0;
                let half = 68.0 + t * 56.0;
                if (x as f32 - 160.0).abs() <= half {
                    r = 24.0;
                    g = 32.0;
                    b = 44.0;
                    if (y - 98) % 18 == 0 || ((x - 160).abs() as f32 % (22.0 + t * 14.0)) < 1.3 {
                        r = 44.0;
                        g = 56.0;
                        b = 76.0;
                    }
                }
            }
            // Printed orange vase in center
            if y >= 82 && y <= 148 && (x - 160).abs() <= 24 {
                r = 245.0;
                g = 92.0;
                b = 34.0;
                if y % 12 == 0 {
                    r *= 0.82;
                    g *= 0.82;
                    b *= 0.82;
                }
            }
            // Moving printhead carriage
            if y >= 26 && y <= 58 && (x - head_x).abs() <= 26 {
                r = 42.0;
                g = 48.0;
                b = 60.0;
                if (x - head_x).abs() <= 4 && y >= 50 {
                    r = 38.0;
                    g = 132.0;
                    b = 255.0;
                }
            }
            if !light_on {
                let luma = 0.299 * r + 0.587 * g + 0.114 * b;
                r = luma;
                g = luma;
                b = luma;
            }
            let idx = ((y as u32 * w + x as u32) * 4) as usize;
            buf[idx] = (r * bright * wb_r).clamp(0.0, 255.0) as u8;
            buf[idx + 1] = (g * bright * wb_g).clamp(0.0, 255.0) as u8;
            buf[idx + 2] = (b * bright * wb_b).clamp(0.0, 255.0) as u8;
            buf[idx + 3] = 255;
        }
    }
    rotate_rgba(w, h, buf, cfg.rotate)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rotates_rgba_pixels_correctly() {
        // 2x1 image: [R, G]
        let src = vec![255, 0, 0, 255, 0, 255, 0, 255];
        let (w, h, rot90) = rotate_rgba(2, 1, src.clone(), 1);
        assert_eq!((w, h), (1, 2));
        assert_eq!(rot90, src);
        let (w, h, rot180) = rotate_rgba(2, 1, src, 2);
        assert_eq!((w, h), (2, 1));
        assert_eq!(rot180, vec![0, 255, 0, 255, 255, 0, 0, 255]);
    }
}
