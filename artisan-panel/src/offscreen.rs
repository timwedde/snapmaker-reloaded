use crate::{
    app::{State, TEST_SECONDS},
    metrics::{Report, Samples},
    view,
};
use rune::{
    App, AppSpec,
    tooling::{HeadlessStepper, HeadlessStepperConfig},
};
use std::{
    sync::{
        Arc,
        atomic::{AtomicBool, Ordering},
    },
    thread::{self, JoinHandle},
    time::{Duration, Instant},
};

pub struct Worker {
    pub handle: JoinHandle<Result<Report, String>>,
    pub started: Instant,
}

impl Worker {
    pub fn start(cancel: Arc<AtomicBool>) -> Result<Self, String> {
        let handle = thread::Builder::new()
            .name("panel-offscreen".into())
            .stack_size(8 * 1024 * 1024)
            .spawn(move || measure(&cancel))
            .map_err(|e| e.to_string())?;
        Ok(Self {
            handle,
            started: Instant::now(),
        })
    }
}

fn scene() -> App<State> {
    App::new(AppSpec::new(
        "Offscreen",
        (1280., 800.),
        State::new,
        view::view,
    ))
}

fn drain(step: &HeadlessStepper<State>) -> Result<(), String> {
    step.gpu()
        .device
        .poll(rune::gpu::PollType::wait_indefinitely())
        .map(|_| ())
        .map_err(|e| format!("GPU wait failed: {e:?}"))
}

fn measure(cancel: &AtomicBool) -> Result<Report, String> {
    let check = || {
        if cancel.load(Ordering::Relaxed) {
            Err("Cancelled".to_string())
        } else {
            Ok(())
        }
    };
    let config = HeadlessStepperConfig::default()
        .scale(1.)
        .gpu_timestamps(false);
    let mut step = HeadlessStepper::new(scene(), config.clone())?;
    step.set_record_history(false);
    for n in 0..8 {
        check()?;
        step.update(|s, _| s.scan = Some(n as f32 / 60.));
        step.step_frame()?;
    }
    drain(&step)?;
    let mut samples = Samples::default();
    let start = Instant::now();
    let limit = Duration::from_secs_f32(TEST_SECONDS);
    while start.elapsed() < limit {
        // Bound queued work on the 32-bit device without waiting after every submit.
        for _ in 0..8 {
            check()?;
            let now = Instant::now();
            let elapsed = now.duration_since(start);
            if elapsed >= limit {
                break;
            }
            step.update(|s, _| s.scan = Some(elapsed.as_secs_f32()));
            let frame = step.step_frame()?;
            samples.frame(now, Some(frame.total_cpu_ms()));
        }
        drain(&step)?;
    }
    let elapsed = start.elapsed();
    let gpu = step.gpu().clone();
    step.finish()?;
    check()?;
    // Rune waits for timestamp query readback. Keep that cost outside throughput.
    if gpu
        .device
        .features()
        .contains(rune::gpu::Features::TIMESTAMP_QUERY)
    {
        let mut timed = HeadlessStepper::with_gpu(scene(), gpu, config.gpu_timestamps(true))?;
        for i in 0..32 {
            check()?;
            timed.update(|s, _| s.scan = Some(i as f32 / 60.));
            let frame = timed.step_frame()?;
            if i >= 2
                && let Some(ms) = frame.gpu_ms
            {
                samples.gpu.push(ms);
            }
        }
        timed.finish()?;
    }
    Ok(samples.finish(elapsed))
}
