use rune::{App, AppSpec, FrameOutcome, Pixels, Tx};
use std::sync::atomic::{AtomicU32, Ordering};
use std::time::{Duration, Instant};

use crate::view;

pub const LAYERS: u32 = 600;
pub const SECONDS_PER_LAYER: u32 = 12;
pub const TOTAL: u32 = LAYERS * SECONDS_PER_LAYER;
pub const TEST_SECONDS: f32 = 15.0;

// Count only Rune's drawn frames, excluding skipped and unchanged callbacks.
static DRAWN: AtomicU32 = AtomicU32::new(0);

pub struct State {
    pub preview: Pixels,
    pub history: bool,
    pub light: bool,
    pub paused: bool,
    pub elapsed: u32,
    pub speed: u32,
    pub test: Option<Instant>,
    pub test_time: f32,
    pub fps: Option<f32>,
    last_tick: Instant,
    fraction: f64,
}

impl State {
    pub fn new() -> Self {
        let image = rune_codecs::png::decode_rgba8(
            include_bytes!("../assets/helix.png"),
            Default::default(),
        )
        .unwrap();
        let preview = Pixels::new();
        preview.set(image.info.width, image.info.height, image.pixels);
        Self {
            preview,
            history: false,
            light: true,
            paused: false,
            elapsed: TOTAL * 62 / 100,
            speed: 100,
            test: None,
            test_time: 0.,
            fps: None,
            last_tick: Instant::now(),
            fraction: 0.,
        }
    }

    pub fn layer(&self) -> u32 {
        (self.elapsed / SECONDS_PER_LAYER + 1).min(LAYERS)
    }

    pub fn toggle(&mut self) {
        if self.elapsed == TOTAL {
            self.elapsed = 0;
            self.fraction = 0.;
        }
        self.paused = !self.paused;
        self.last_tick = Instant::now();
    }

    pub fn run_test(&mut self) {
        self.history = false;
        self.test_time = 0.;
        self.fps = None;
        DRAWN.store(0, Ordering::Relaxed);
        self.test = Some(Instant::now());
    }

    fn poll(&mut self, _: f64, tx: &mut Tx) -> bool {
        let now = Instant::now();
        let mut redraw = false;
        if !self.paused {
            let dt = now.duration_since(self.last_tick);
            if dt >= Duration::from_secs(1) {
                self.fraction += dt.as_secs_f64() * self.speed as f64 / 100.;
                self.elapsed = self.elapsed.saturating_add(self.fraction as u32).min(TOTAL);
                self.fraction = self.fraction.fract();
                self.last_tick = now;
                self.paused = self.elapsed == TOTAL;
                redraw = true;
            }
            if !self.paused {
                tx.wake_after(Duration::from_secs(1) - now.duration_since(self.last_tick));
            }
        }
        if let Some(start) = self.test {
            self.test_time = now.duration_since(start).as_secs_f32();
            if self.test_time >= TEST_SECONDS {
                self.fps = Some(DRAWN.load(Ordering::Relaxed) as f32 / self.test_time);
                self.test = None;
            } else {
                tx.wake_after(Duration::ZERO);
            }
            redraw = true;
        }
        redraw
    }
}

pub fn start() {
    App::new(AppSpec {
        poll: Some(State::poll),
        min_size: Some((1120., 680.)),
        scenes: &[
            ("activity", |s| s.history = true),
            ("paused", State::toggle),
            ("test", State::run_test),
        ],
        ..AppSpec::new("Artisan Panel", (1280., 800.), State::new, view::view)
    })
    .on_frame_encoded(|frame| {
        if matches!(frame.outcome(), FrameOutcome::Drawn) {
            DRAWN.fetch_add(1, Ordering::Relaxed);
        }
    })
    .run();
}

#[cfg(test)]
mod tests {
    use super::*;
    use rune::{Env, Runtime};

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
        assert!(rt.find("progress").is_some());
        rt.state.test = Some(rt.state.test.unwrap() - Duration::from_secs(16));
        rt.frame(1. / 60.);
        assert!(rt.state.test.is_none() && rt.state.fps.is_some());
        assert!(rt.state.paused && !rt.state.light);
        assert_eq!(rt.state.elapsed, at);
        tap(&mut rt, "speed");
        tap(&mut rt, "pause");
        rt.state.last_tick -= Duration::from_secs(2);
        rt.frame(1. / 60.);
        assert!(rt.state.elapsed >= at + 3);
    }
}
