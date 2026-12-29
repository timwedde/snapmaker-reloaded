use rune::{FrameObservation, FrameOutcome};
use std::time::{Duration, Instant};

#[derive(Debug)]
pub struct Report {
    pub frames: usize,
    pub fps: f64,
    pub cpu: Option<f64>,
    pub update: Option<f64>,
    pub after_paint: Option<f64>,
    pub gpu: Option<f64>,
    pub gpu_count: usize,
    pub p95: Option<f64>,
    pub p99: Option<f64>,
    pub hz: Option<f64>,
    pub missed: Option<usize>,
}

#[derive(Default)]
pub struct Samples {
    frames: usize,
    cpu: Vec<f64>,
    update: Vec<f64>,
    after_paint: Vec<f64>,
    last_encoded: Option<Instant>,
    pub gpu: Vec<f64>,
    intervals: Vec<f64>,
    last: Option<Instant>,
    hz: Option<f64>,
    first_seq: Option<u64>,
}

impl Samples {
    pub fn observe(&mut self, event: FrameObservation<'_>) {
        match event {
            FrameObservation::Encoded(f) if matches!(f.outcome(), FrameOutcome::Drawn) => {
                self.first_seq.get_or_insert(f.seq());
                self.hz = f
                    .refresh_hz()
                    .filter(|v| v.is_finite() && *v > 0.)
                    .or(self.hz);
                if let Some(ms) = f.update_ms() {
                    self.update.push(ms);
                }
                // Off-thread presentation can overlap the next frame. Only
                // measure elapsed time from encoding to the next frame start.
                if let (Some(end), Some(start)) = (self.last_encoded.replace(f.at()), f.started()) {
                    self.after_paint
                        .push(start.saturating_duration_since(end).as_secs_f64() * 1000.);
                }
                self.frame(
                    f.started().unwrap_or(f.at()),
                    f.update_ms().zip(f.encode_ms()).map(|(a, b)| a + b),
                );
                if let Some(us) = f.gpu_stats().and_then(|stats| stats.gpu_us) {
                    self.gpu.push(us as f64 / 1000.);
                }
            }
            // Older timestamp queries may resolve after a new test starts.
            FrameObservation::GpuTime(t) if self.first_seq.is_some_and(|seq| t.seq >= seq) => {
                self.gpu.push(t.gpu_us as f64 / 1000.);
            }
            _ => {}
        }
    }

    #[cfg(target_os = "android")]
    pub fn display_frame(&mut self, start: Instant, update: Duration, encode: Duration) {
        self.hz = Some(60.);
        self.update.push(update.as_secs_f64() * 1000.);
        if let Some(end) = self.last_encoded.replace(start + encode) {
            self.after_paint
                .push(start.saturating_duration_since(end).as_secs_f64() * 1000.);
        }
        self.frame(start, Some(encode.as_secs_f64() * 1000.));
    }

    pub fn frame(&mut self, start: Instant, cpu: Option<f64>) {
        self.frames += 1;
        if let Some(last) = self.last.replace(start) {
            self.intervals
                .push(start.saturating_duration_since(last).as_secs_f64() * 1000.);
        }
        if let Some(ms) = cpu {
            self.cpu.push(ms);
        }
    }

    pub fn finish(mut self, elapsed: Duration) -> Report {
        self.intervals.sort_unstable_by(f64::total_cmp);
        let percentile = |p: usize| {
            (self.intervals.len() * p)
                .div_ceil(100)
                .checked_sub(1)
                .map(|i| self.intervals[i])
        };
        let mean = |values: &[f64]| {
            (!values.is_empty()).then(|| values.iter().sum::<f64>() / values.len() as f64)
        };
        let seconds = elapsed.as_secs_f64();
        Report {
            frames: self.frames,
            fps: self.frames as f64 / seconds,
            cpu: mean(&self.cpu),
            update: mean(&self.update),
            after_paint: mean(&self.after_paint),
            gpu: mean(&self.gpu),
            gpu_count: self.gpu.len(),
            p95: percentile(95),
            p99: percentile(99),
            hz: self.hz,
            // Estimate only the shortfall against the reported refresh budget.
            missed: self
                .hz
                .map(|hz| ((seconds * hz).round() as usize).saturating_sub(self.frames)),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn slow_tail_and_refresh_shortfall_are_separate_from_cpu_cost() {
        let mut data = Samples {
            hz: Some(100.),
            ..Default::default()
        };
        let mut start = Instant::now();
        for n in 0..=100 {
            data.frame(start, Some(3.));
            start += Duration::from_millis(if n >= 98 { 60 } else { 10 });
        }
        let r = data.finish(Duration::from_millis(1110));
        assert_eq!((r.p95, r.p99), (Some(10.), Some(60.)));
        assert_eq!((r.missed, r.cpu, r.gpu), (Some(10), Some(3.), None));
    }
}
