use crate::{
    app::{State, TEST_SECONDS},
    metrics::{Report, Samples},
    view,
};
#[cfg(not(target_os = "android"))]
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
    time::Instant,
};

const SIZE: (u32, u32) = (1280, 800);

pub struct Worker {
    pub handle: JoinHandle<Result<Report, String>>,
    pub started: Instant,
}

impl Worker {
    pub fn start(cancel: Arc<AtomicBool>, renderer: rune::RendererKind) -> Result<Self, String> {
        let handle = thread::Builder::new()
            .name("panel-offscreen".into())
            .stack_size(8 * 1024 * 1024)
            .spawn(move || match renderer {
                rune::RendererKind::Cpu => measure_cpu(&cancel),
                #[cfg(not(target_os = "android"))]
                rune::RendererKind::Gpu => measure_gpu(&cancel),
                #[cfg(target_os = "android")]
                rune::RendererKind::Gpu => crate::gles::measure(&cancel),
                _ => Err("Unsupported renderer".into()),
            })
            .map_err(|e| e.to_string())?;
        Ok(Self {
            handle,
            started: Instant::now(),
        })
    }
}

pub(crate) fn animate(s: &mut State, tx: &mut rune::Tx, time: f32) {
    if s.scan.is_some() {
        tx.live_only();
    }
    s.advance_scan(time);
}

#[cfg(not(target_os = "android"))]
fn scene() -> App<State> {
    App::new(AppSpec::new(
        "Offscreen",
        (SIZE.0 as f32, SIZE.1 as f32),
        State::new,
        view::view,
    ))
}

#[cfg(not(target_os = "android"))]
fn drain(step: &HeadlessStepper<State>) -> Result<(), String> {
    step.gpu()
        .device
        .poll(rune::gpu::PollType::wait_indefinitely())
        .map(|_| ())
        .map_err(|e| format!("GPU wait failed: {e:?}"))
}

pub(crate) fn check(cancel: &AtomicBool) -> Result<(), String> {
    if cancel.load(Ordering::Relaxed) {
        Err("Cancelled".to_string())
    } else {
        Ok(())
    }
}

#[cfg(not(target_os = "android"))]
fn measure_gpu(cancel: &AtomicBool) -> Result<Report, String> {
    let config = HeadlessStepperConfig::default()
        .scale(1.)
        .gpu_timestamps(false);
    let mut step = HeadlessStepper::new(scene(), config.clone())?;
    step.set_record_history(false);
    for n in 0..8 {
        check(cancel)?;
        step.update(|s, tx| animate(s, tx, n as f32 / 60.));
        step.step_frame()?;
    }
    drain(&step)?;
    let mut samples = Samples::default();
    let start = Instant::now();
    let limit = std::time::Duration::from_secs_f32(TEST_SECONDS);
    while start.elapsed() < limit {
        // Bound queued work on the 32-bit device without waiting after every submit.
        for _ in 0..8 {
            check(cancel)?;
            let now = Instant::now();
            let elapsed = now.duration_since(start);
            if elapsed >= limit {
                break;
            }
            step.update(|s, tx| animate(s, tx, elapsed.as_secs_f32()));
            let frame = step.step_frame()?;
            samples.frame(now, Some(frame.total_cpu_ms()));
        }
        drain(&step)?;
    }
    let elapsed = start.elapsed();
    let gpu = step.gpu().clone();
    step.finish()?;
    check(cancel)?;
    // Rune waits for timestamp query readback. Keep that cost outside throughput.
    if gpu
        .device
        .features()
        .contains(rune::gpu::Features::TIMESTAMP_QUERY)
    {
        let mut timed = HeadlessStepper::with_gpu(scene(), gpu, config.gpu_timestamps(true))?;
        for i in 0..32 {
            check(cancel)?;
            timed.update(|s, tx| animate(s, tx, i as f32 / 60.));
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

fn cpu_renderer() -> impl FnMut(f32, &mut [u8]) -> Result<(), String> {
    use rune::render::cpu_boot::{CpuPainter, Scene, Target, attach_text};
    let (w, h) = SIZE;
    let mut rt = rune::Runtime::new(
        State::new(),
        view::view,
        (w as f32, h as f32),
        rune::Env::new(true, 1.),
    );
    rt.set_renderer_kind(rune::RendererKind::Cpu);
    rt.set_render_tier(Some(rune::RenderTier::SoftwareCpu));
    attach_text(&mut rt.text.atlas);
    let mut painter = CpuPainter::new(
        thread::available_parallelism()
            .map_or(4, |n| n.get())
            .min(12),
    );
    move |time, pixels| {
        rt.update(|s, tx| animate(s, tx, time));
        rt.frame(1. / 60.);
        painter.fill_masks(&mut rt.text.atlas);
        let scene = Scene::new(
            &rt.instances,
            &rt.text.atlas,
            &rt.images,
            (w, h),
            rt.clear_color(),
        )
        .lcd(rt.text.atlas.lcd)
        .srgb_blend(rt.srgb_blend())
        .dither(rt.dither())
        .font_smoothing(rt.font_smoothing())
        .spatial_nodes(rt.spatial_nodes());
        painter
            .paint(&scene, &mut Target::new(pixels, w, h))
            .map_err(|why| why.name().to_owned())?;
        Ok(())
    }
}

fn measure_cpu(cancel: &AtomicBool) -> Result<Report, String> {
    let mut render = cpu_renderer();
    let mut pixels = vec![0; (SIZE.0 * SIZE.1 * 4) as usize];
    let mut draw = |time| {
        check(cancel)?;
        render(time, &mut pixels)
    };
    for n in 0..8 {
        draw(n as f32 / 60.)?;
    }
    let mut samples = Samples::default();
    let start = Instant::now();
    loop {
        let now = Instant::now();
        let elapsed = now.duration_since(start);
        if elapsed.as_secs_f32() >= TEST_SECONDS {
            return Ok(samples.finish(elapsed));
        }
        draw(elapsed.as_secs_f32())?;
        samples.frame(now, Some(now.elapsed().as_secs_f64() * 1000.));
    }
}

#[test]
fn live_frames_repaint_both_the_model_and_the_charts() {
    let mut render = cpu_renderer();
    let mut pixels = vec![0; (SIZE.0 * SIZE.1 * 4) as usize];
    render(0., &mut pixels).unwrap();
    render(0.1, &mut pixels).unwrap();
    let before = pixels.clone();
    render(0.4, &mut pixels).unwrap();
    // Check pixels inside the dashboard, away from the test bar and countdown.
    for x in [80..410, 880..1210] {
        assert!((260..530).any(|y| {
            let start = y * SIZE.0 as usize;
            let region = (start + x.start) * 4..(start + x.end) * 4;
            pixels[region.clone()] != before[region]
        }));
    }
}
