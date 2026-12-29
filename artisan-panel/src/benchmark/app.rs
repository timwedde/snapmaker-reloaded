use crate::{
    dashboard::{self, Dashboard, Scan},
    metrics::{Report, Samples},
    offscreen::Worker,
    view,
};
use rune::{App, AppSpec, FrameGate, Pixels, Tx};
use std::cell::RefCell;
use std::rc::Rc;
use std::sync::{
    Arc,
    atomic::{AtomicBool, Ordering},
};
use std::time::{Duration, Instant};

pub const LAYERS: u32 = 600;
pub const SECONDS_PER_LAYER: u32 = 12;
pub const TOTAL: u32 = LAYERS * SECONDS_PER_LAYER;
pub const TEST_SECONDS: f32 = 15.0;

#[derive(Clone, Copy, PartialEq, Eq)]
pub enum Page {
    Print,
    Activity,
    Bench,
}

pub struct State {
    pub preview: Pixels,
    pub page: Page,
    pub light: bool,
    pub paused: bool,
    pub elapsed: u32,
    pub speed: u32,
    pub test: Option<Instant>,
    pub scan: Option<Scan>,
    pub dashboard: Dashboard,
    pub screen: Option<Report>,
    pub offscreen: Option<Report>,
    pub worker: Option<Worker>,
    pub error: Option<String>,
    pub(crate) samples: Rc<RefCell<Samples>>,
    gate: FrameGate,
    cancel: Arc<AtomicBool>,
    last_tick: Instant,
    fraction: f64,
}

impl State {
    pub fn new() -> Self {
        let image = rune_codecs::png::decode_rgba8(
            include_bytes!("../../assets/helix.png"),
            Default::default(),
        )
        .unwrap();
        let preview = Pixels::new();
        preview.set(image.info.width, image.info.height, image.pixels);
        let elapsed = TOTAL * 62 / 100;
        let speed = 100;
        Self {
            preview,
            page: Page::Print,
            light: true,
            paused: false,
            elapsed,
            speed,
            dashboard: Dashboard::new(elapsed, speed),
            test: None,
            scan: None,
            screen: None,
            offscreen: None,
            worker: None,
            error: None,
            samples: Default::default(),
            gate: FrameGate::new(false),
            cancel: Default::default(),
            last_tick: Instant::now(),
            fraction: 0.,
        }
    }

    pub fn layer(&self) -> u32 {
        dashboard::layer(self.elapsed)
    }

    pub fn toggle(&mut self) {
        if self.elapsed == TOTAL {
            self.elapsed = 0;
            self.fraction = 0.;
            self.dashboard.update_job(self.elapsed, self.speed);
            self.dashboard.update_temperatures(self.elapsed, 0.);
        }
        self.paused = !self.paused;
        self.last_tick = Instant::now();
    }

    pub fn cycle_speed(&mut self) {
        self.speed = match self.speed {
            100 => 150,
            150 => 200,
            200 => 50,
            _ => 100,
        };
        self.dashboard.update_job(self.elapsed, self.speed);
    }

    pub fn advance_scan(&mut self, time: f32) {
        self.scan.get_or_insert_with(Scan::new).advance(time);
        self.dashboard.update_temperatures(self.elapsed, time);
    }

    pub fn run_test(&mut self) {
        self.page = Page::Print;
        self.error = None;
        self.cancel.store(false, Ordering::Relaxed);
        *self.samples.borrow_mut() = Samples::default();
        self.gate.set_enabled(true);
        self.advance_scan(0.);
        self.test = Some(Instant::now());
    }

    pub fn run_offscreen(&mut self, renderer: rune::RendererKind) {
        self.error = None;
        self.cancel.store(false, Ordering::Relaxed);
        match Worker::start(self.cancel.clone(), renderer) {
            Ok(worker) => self.worker = Some(worker),
            Err(e) => self.error = Some(e),
        }
    }

    pub(crate) fn join_worker(&mut self) {
        if let Some(worker) = self.worker.take() {
            let _ = worker.handle.join();
        }
    }

    pub fn stop(&mut self) {
        self.cancel.store(true, Ordering::Relaxed);
        self.gate.set_enabled(false);
        self.test = None;
        self.scan = None;
        self.dashboard.update_temperatures(self.elapsed, 0.);
        self.page = Page::Bench;
    }

    pub(crate) fn poll(&mut self, _: f64, tx: &mut Tx) -> bool {
        let now = Instant::now();
        let mut redraw = false;
        if !self.paused {
            let dt = now.duration_since(self.last_tick);
            if dt >= Duration::from_secs(1) {
                let old_layer = self.layer();
                self.fraction += dt.as_secs_f64() * self.speed as f64 / 100.;
                self.elapsed = self.elapsed.saturating_add(self.fraction as u32).min(TOTAL);
                self.fraction = self.fraction.fract();
                self.last_tick = now;
                self.paused = self.elapsed == TOTAL;
                self.dashboard.update_job(self.elapsed, self.speed);
                if self.test.is_none() {
                    self.dashboard.update_temperatures(self.elapsed, 0.);
                }
                redraw = self.paused || (self.page == Page::Activity && old_layer != self.layer());
            }
            if !self.paused {
                tx.wake_after(Duration::from_secs(1) - now.duration_since(self.last_tick));
            }
        }
        if let Some(start) = self.test {
            let elapsed = now.duration_since(start);
            if self.cancel.load(Ordering::Relaxed) {
                tx.instant();
                self.stop();
            } else if elapsed.as_secs_f32() >= TEST_SECONDS {
                tx.instant();
                self.screen = Some(self.samples.take().finish(elapsed));
                self.stop();
            } else {
                self.advance_scan(elapsed.as_secs_f32());
                tx.wake_after(Duration::ZERO);
                if !redraw {
                    tx.live_only();
                    return false;
                }
            }
            redraw = true;
        }
        if let Some(worker) = &self.worker {
            tx.instant();
            if worker.handle.is_finished() {
                let result = self
                    .worker
                    .take()
                    .unwrap()
                    .handle
                    .join()
                    .unwrap_or_else(|_| Err("Renderer stopped".into()));
                if !self.cancel.load(Ordering::Relaxed) {
                    match result {
                        Ok(report) => self.offscreen = Some(report),
                        Err(e) => self.error = Some(e),
                    }
                }
            } else {
                tx.wake_after(Duration::from_millis(250));
            }
            redraw = true;
        }
        redraw
    }
}

impl Drop for State {
    fn drop(&mut self) {
        self.cancel.store(true, Ordering::Relaxed);
        self.join_worker();
    }
}

pub fn start() {
    #[cfg(not(target_os = "android"))]
    if std::env::args().nth(1).as_deref() == Some("--offscreen") {
        let report = Worker::start(Default::default(), rune::RendererKind::Gpu)
            .unwrap()
            .handle
            .join()
            .unwrap()
            .expect("offscreen benchmark");
        println!("{report:#?}");
        return;
    }
    panel().run();
}

fn panel() -> App<State> {
    let state = State::new();
    let samples = state.samples.clone();
    let gate = state.gate.clone();
    let cancel = state.cancel.clone();
    App::new(AppSpec {
        poll: Some(State::poll),
        min_size: Some((1120., 680.)),
        scenes: &[
            ("activity", |s| s.page = Page::Activity),
            ("paused", State::toggle),
            ("test", State::run_test),
            ("bench", |s| s.page = Page::Bench),
        ],
        ..AppSpec::new("Artisan Panel", (1280., 800.), State::new, view::view)
    })
    .with_state(state)
    .on_window_focus(move |event| {
        if !event.focused() {
            cancel.store(true, Ordering::Relaxed);
        }
    })
    .on_frame_observation_when(gate, move |event| samples.borrow_mut().observe(event))
}

#[cfg(test)]
mod tests {
    use super::*;
    use rune::{Env, Runtime};

    #[test]
    fn a_clock_tick_updates_the_dashboard_without_rebuilding_it() {
        use std::sync::atomic::AtomicUsize;
        static BUILDS: AtomicUsize = AtomicUsize::new(0);
        let mut rt = Runtime::new(
            State::new(),
            |s, cx| {
                BUILDS.fetch_add(1, Ordering::Relaxed);
                view::view(s, cx)
            },
            (1280., 800.),
            Env::new(true, 1.),
        );
        rt.poll = Some(State::poll);
        rt.frame(0.);
        let before = BUILDS.load(Ordering::Relaxed);
        let elapsed = rt.state.dashboard.elapsed.get();
        let rev = rt.state.dashboard.charts.get();
        rt.state.last_tick -= Duration::from_secs(2);
        rt.frame(1.);
        assert_ne!(rt.state.dashboard.elapsed.get(), elapsed);
        assert!(rt.state.dashboard.charts.get() > rev);
        assert_eq!(BUILDS.load(Ordering::Relaxed), before);
    }

    #[test]
    fn benchmark_and_navigation_preserve_a_paused_job() {
        let mut rt = Runtime::new(State::new(), view::view, (1280., 800.), Env::new(true, 1.));
        rt.poll = Some(State::poll);
        rt.frame(0.);
        fn tap(rt: &mut Runtime<State>, key: &str) {
            let (x, y) = rt.find(key).unwrap_or_else(|| panic!("missing {key}"));
            rt.pointer_down(x, y);
            rt.pointer_up(x, y);
            rt.frame(1. / 60.);
        }
        tap(&mut rt, "pause");
        let at = rt.state.elapsed;
        tap(&mut rt, "Activity");
        assert!(rt.find("layers").is_some());
        tap(&mut rt, "light");
        tap(&mut rt, "benchmark");
        tap(&mut rt, "screen");
        assert!(rt.find("progress").is_some());
        rt.state.test = Some(rt.state.test.unwrap() - Duration::from_secs(16));
        rt.frame(1. / 60.);
        assert!(rt.state.test.is_none() && rt.state.screen.is_some());
        assert!(rt.state.paused && !rt.state.light);
        assert_eq!(rt.state.elapsed, at);
        tap(&mut rt, "Print");
        tap(&mut rt, "speed");
        tap(&mut rt, "pause");
        rt.state.last_tick -= Duration::from_secs(2);
        rt.frame(1. / 60.);
        assert!(rt.state.elapsed >= at + 3);
    }
}
