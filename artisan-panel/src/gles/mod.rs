//! Standalone, one-shot Android benchmark. Keep the production Rune host untouched.
mod draw;
mod egl;

use crate::{
    app::{State, TEST_SECONDS},
    metrics::Samples,
    offscreen::animate,
    view,
};
use android_activity::{AndroidApp, InputStatus, MainEvent, PollEvent};
use glow::HasContext;
use rune::render::cpu_boot::{attach_text, fill_masks};
use std::time::{Duration, Instant};

#[link(name = "log")]
unsafe extern "C" {
    fn __android_log_write(
        priority: i32,
        tag: *const libc::c_char,
        msg: *const libc::c_char,
    ) -> i32;
}
fn log(msg: String) {
    let text = std::ffi::CString::new(msg.replace('\0', " ")).unwrap();
    unsafe {
        __android_log_write(4, c"PanelGLES".as_ptr(), text.as_ptr());
    }
}

#[unsafe(no_mangle)]
fn android_main(app: AndroidApp) {
    if let Err(e) = run(&app) {
        log(format!("Failed: {e}"))
    }
}

fn run(app: &AndroidApp) -> Result<(), String> {
    let mut surface = None;
    let mut quit = false;
    let mut poll = |surface: &mut Option<egl::Egl>, wait| -> Result<bool, String> {
        let mut result = Ok(());
        app.poll_events(wait, |event| match event {
            PollEvent::Main(MainEvent::InitWindow { .. }) => {
                result = (|| {
                    let window = app.native_window().ok_or("Missing window")?;
                    if (window.width(), window.height()) != (1280, 800) {
                        return Err(format!(
                            "Unexpected size {}x{}",
                            window.width(),
                            window.height()
                        ));
                    }
                    *surface = Some(unsafe { egl::Egl::new(window.ptr().as_ptr().cast())? });
                    Ok(())
                })();
            }
            PollEvent::Main(
                MainEvent::TerminateWindow { .. } | MainEvent::Destroy | MainEvent::Pause,
            ) => {
                *surface = None;
                quit = true;
            }
            PollEvent::Main(MainEvent::InputAvailable) => {
                if let Ok(mut events) = app.input_events_iter() {
                    while events.next(|_| InputStatus::Unhandled) {}
                }
            }
            _ => {}
        });
        result?;
        Ok(!quit)
    };
    while surface.is_none() {
        if !poll(&mut surface, None)? {
            return Ok(());
        }
    }
    let gl = &surface.as_ref().unwrap().gl;
    log(unsafe {
        format!(
            "{} {}",
            gl.get_parameter_string(glow::RENDERER),
            gl.get_parameter_string(glow::VERSION)
        )
    });
    let mut painter = unsafe { draw::Painter::new(gl)? };
    let mut rt = rune::Runtime::new(
        State::new(),
        view::view,
        (1280., 800.),
        rune::Env::new(true, 1.),
    );
    attach_text(&mut rt.text.atlas);
    let initial_elapsed = rt.state.elapsed;
    let mut last_offscreen = None;
    let mut draw = |egl: &egl::Egl, time: f32, offscreen: bool| -> Result<(), String> {
        rt.update(|s, tx| {
            let elapsed = initial_elapsed + if offscreen { 0 } else { time as u32 };
            if s.elapsed != elapsed {
                s.elapsed = elapsed;
                s.dashboard.update_job(elapsed, s.speed);
            }
            animate(s, tx, time);
        });
        rt.frame(1. / 60.);
        fill_masks(&mut rt.text.atlas, 4);
        if last_offscreen.replace(offscreen) != Some(offscreen) {
            painter.reset_history();
        }
        let age = if offscreen { 1 } else { egl.age() };
        unsafe { painter.draw(&egl.gl, &mut rt, age)? }
        Ok(())
    };
    for offscreen in [false, true] {
        let egl = surface.as_mut().unwrap();
        if offscreen {
            egl.offscreen()?
        } else {
            egl.onscreen()?
        }
        for _ in 0..8 {
            draw(egl, 0., offscreen)?;
            if !offscreen {
                egl.swap()?
            }
        }
        unsafe { egl.gl.finish() };
        let err = unsafe { egl.gl.get_error() };
        if err != glow::NO_ERROR {
            return Err(format!("GL error {err:#x}"));
        }
        log(format!("start offscreen={offscreen}"));
        let mut samples = Samples::default();
        let start = Instant::now();
        let mut pending = None;
        while start.elapsed().as_secs_f32() < TEST_SECONDS {
            if !poll(&mut surface, Some(Duration::ZERO))? {
                return Ok(());
            }
            let egl = surface.as_ref().unwrap();
            let now = Instant::now();
            draw(egl, now.duration_since(start).as_secs_f32(), offscreen)?;
            samples.frame(now, None);
            if offscreen {
                // Submit every frame, overlapping the next one with GPU execution.
                let gl = &egl.gl;
                unsafe {
                    let fence = gl.fence_sync(glow::SYNC_GPU_COMMANDS_COMPLETE, 0)?;
                    gl.flush();
                    if let Some(previous) = pending.replace(fence) {
                        let status = gl.client_wait_sync(previous, 0, 1_000_000_000);
                        gl.delete_sync(previous);
                        if !matches!(status, glow::ALREADY_SIGNALED | glow::CONDITION_SATISFIED) {
                            return Err(format!("GPU wait failed {status:#x}"));
                        }
                    }
                }
            } else {
                egl.swap()?
            }
        }
        let gl = &surface.as_ref().unwrap().gl;
        unsafe {
            gl.finish();
            if let Some(last) = pending {
                gl.delete_sync(last);
            }
        }
        let report = samples.finish(start.elapsed());
        log(format!(
            "{}: {} frames, {:.2} FPS, frame-start P95 {:.2} ms, P99 {:.2} ms",
            if offscreen { "Offscreen" } else { "On screen" },
            report.frames,
            report.fps,
            report.p95.unwrap_or_default(),
            report.p99.unwrap_or_default()
        ));
    }
    Ok(())
}
