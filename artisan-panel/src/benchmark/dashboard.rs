//! Values that can change without rebuilding the dashboard's layout.
use crate::app::{LAYERS, SECONDS_PER_LAYER, TEST_SECONDS, TOTAL};
use rune::{Live, LiveRev, LiveText};
use std::{cell::Cell, rc::Rc};

pub const TARGETS: [u32; 3] = [210, 150, 60];

pub fn duration(seconds: u32) -> String {
    format!(
        "{}:{:02}:{:02}",
        seconds / 3600,
        seconds / 60 % 60,
        seconds % 60
    )
}

pub fn wave(t: f32) -> f32 {
    t.sin() * 0.7 + (t * 2.7).cos() * 0.25 + (t * 5.7).sin() * 0.13
}

pub struct Dashboard {
    pub remaining: LiveText,
    pub elapsed: LiveText,
    pub layer: LiveText,
    pub percent: LiveText,
    pub progress: Live<f32>,
    pub temperatures: [LiveText; 3],
    pub phase: Rc<Cell<f32>>,
    pub charts: LiveRev,
}

impl Dashboard {
    pub fn new(elapsed: u32, speed: u32) -> Self {
        let dashboard = Self {
            remaining: LiveText::new(""),
            elapsed: LiveText::new(""),
            layer: LiveText::new(""),
            percent: LiveText::new(""),
            progress: Live::new(0.),
            temperatures: TARGETS.map(|_| LiveText::new("")),
            phase: Rc::default(),
            charts: LiveRev::new(),
        };
        dashboard.update_job(elapsed, speed);
        dashboard.update_temperatures(elapsed, 0.);
        dashboard
    }

    pub fn update_job(&self, elapsed: u32, speed: u32) {
        self.remaining
            .set(duration(((TOTAL - elapsed) * 100).div_ceil(speed)));
        self.elapsed.set(format!("{} elapsed", duration(elapsed)));
        self.layer
            .set(format!("Layer {} / {LAYERS}", layer(elapsed)));
        self.percent.set(format!("{}%", 100 * elapsed / TOTAL));
        self.progress.set(elapsed as f32 / TOTAL as f32);
    }

    pub fn update_temperatures(&self, elapsed: u32, scan: f32) {
        let phase = elapsed as f32 * 0.14 + scan * 4.;
        self.phase.set(phase);
        for (i, target) in TARGETS.into_iter().enumerate() {
            let temp = target as f32 + wave(phase + i as f32 * 2.);
            self.temperatures[i].set(format!("{temp:.1}°"));
        }
        self.charts.bump();
    }
}

pub fn layer(elapsed: u32) -> u32 {
    (elapsed / SECONDS_PER_LAYER + 1).min(LAYERS)
}

pub struct Scan {
    pub countdown: LiveText,
    pub progress: Live<f32>,
    pub offset: Live<[f32; 2]>,
    pub preview_width: Cell<f32>,
    seconds_left: u32,
}

impl Scan {
    pub fn new() -> Self {
        Self {
            countdown: LiveText::new(""),
            progress: Live::new(0.),
            offset: Live::new([0., 0.]),
            preview_width: Cell::new(0.),
            seconds_left: u32::MAX,
        }
    }

    pub fn advance(&mut self, time: f32) {
        let left = (TEST_SECONDS - time).ceil() as u32;
        if left != self.seconds_left {
            self.countdown.set(format!("Stop  ·  {left:02}s"));
            self.seconds_left = left;
        }
        self.progress.set(time / TEST_SECONDS);
        self.offset
            .set([0., self.preview_width.get() * 0.31 * (time * 3.).sin()]);
    }
}
