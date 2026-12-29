//! Android host for the interactive panel and its GLES benchmark.
mod draw;
mod egl;

use crate::{app::State, view};
#[cfg(feature = "benchmark")]
use crate::{app::TEST_SECONDS, metrics::Samples, offscreen::animate};
use android_activity::{AndroidApp, InputStatus, MainEvent, PollEvent};
use glow::HasContext;
use rune::render::cpu_boot::{attach_text, fill_masks};
use std::time::{Duration, Instant};

use android_activity::input::{InputEvent, MotionAction};
use rune::{Runtime, TouchPhase};
#[cfg(feature = "benchmark")]
use std::sync::atomic::AtomicBool;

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

fn runtime(state: State) -> Runtime<State> {
    let mut rt = Runtime::new(state, view::view, (1280., 800.), rune::Env::new(true, 1.));
    // Rune's native GPU backend owns its uploads. GLES needs the atlas bytes instead.
    let backing = rt.images.backing();
    rt.set_renderer_kind(rune::RendererKind::Gpu);
    rt.images.set_backing(backing);
    rt.set_spatial_nodes_enabled(false);
    attach_text(&mut rt.text.atlas);
    rt
}

fn input(rt: &mut Runtime<State>, event: &InputEvent<'_>) -> InputStatus {
    #[cfg(not(feature = "benchmark"))]
    if let InputEvent::KeyEvent(key) = event
        && key.key_code() == android_activity::input::Keycode::Back
    {
        if key.action() == android_activity::input::KeyAction::Up {
            rt.update(|s, t| {
                t.instant();
                if s.modal.is_some() || s.status.error.is_some() || s.error.is_some() {
                    s.dismiss()
                } else if s.setup {
                    s.setup = false
                } else if s.status.phase == crate::machine::Phase::Idle && !s.status.busy {
                    if s.page == 0 && !s.dir.as_os_str().is_empty() {
                        let mut d = s.dir.clone();
                        d.pop();
                        s.browse(s.usb, d)
                    } else {
                        s.page = 0
                    }
                }
            });
        }
        return InputStatus::Handled;
    }
    let InputEvent::MotionEvent(event) = event else {
        return InputStatus::Unhandled;
    };
    let phase = match event.action() {
        MotionAction::Down | MotionAction::PointerDown => TouchPhase::Started,
        MotionAction::Move => TouchPhase::Moved,
        MotionAction::Up | MotionAction::PointerUp => TouchPhase::Ended,
        MotionAction::Cancel => TouchPhase::Cancelled,
        _ => return InputStatus::Unhandled,
    };
    for p in event.pointers() {
        if matches!(phase, TouchPhase::Moved | TouchPhase::Cancelled)
            || p.pointer_index() == event.pointer_index()
        {
            rt.touch(
                p.pointer_id() as u64,
                phase,
                p.x(),
                p.y(),
                event.event_time() as f64 * 1e-9,
            );
        }
    }
    InputStatus::Handled
}

fn window(app: &AndroidApp) -> Result<(egl::Egl, draw::Painter), String> {
    let window = app.native_window().ok_or("Missing window")?;
    if (window.width(), window.height()) != (1280, 800) {
        return Err(format!(
            "Unexpected size {}x{}",
            window.width(),
            window.height()
        ));
    }
    let egl = unsafe { egl::Egl::new(Some(window.ptr().as_ptr().cast()))? };
    log(unsafe {
        format!(
            "{} {}",
            egl.gl.get_parameter_string(glow::RENDERER),
            egl.gl.get_parameter_string(glow::VERSION)
        )
    });
    let painter = unsafe { draw::Painter::new(&egl.gl)? };
    Ok((egl, painter))
}

fn suspend(rt: &mut Runtime<State>) {
    rt.window_focus(false);
    #[cfg(feature = "benchmark")]
    if rt.state.test.is_some() || rt.state.worker.is_some() {
        rt.update(|s, tx| {
            tx.instant();
            s.stop();
            s.join_worker();
        });
    }
}

fn run(app: &AndroidApp) -> Result<(), String> {
    // Runtime drops first so a cancelled worker releases EGL before the display.
    app.set_window_flags(
        android_activity::WindowManagerFlags::KEEP_SCREEN_ON,
        android_activity::WindowManagerFlags::empty(),
    );
    let mut surface = None;
    #[cfg(feature = "benchmark")]
    let mut rt = runtime(State::new());
    #[cfg(not(feature = "benchmark"))]
    let mut rt = {
        let waker = app.create_waker();
        runtime(State::with_wake(move || waker.wake()))
    };
    rt.poll = Some(State::poll);
    let mut resumed = false;
    let mut quit = false;
    let mut wait = None;
    let mut last = Instant::now();
    loop {
        let mut result = Ok(());
        app.poll_events(wait, |event| match event {
            PollEvent::Main(MainEvent::InitWindow { .. }) => {
                rt.text.atlas.widen_dirty_rows();
                result = window(app).map(|w| surface = Some(w));
            }
            PollEvent::Main(MainEvent::TerminateWindow { .. }) => {
                suspend(&mut rt);
                surface = None;
            }
            PollEvent::Main(MainEvent::Destroy) => quit = true,
            PollEvent::Main(MainEvent::Resume { .. }) => resumed = true,
            PollEvent::Main(MainEvent::GainedFocus) => rt.window_focus(true),
            PollEvent::Main(MainEvent::Pause | MainEvent::LostFocus) => {
                if matches!(event, PollEvent::Main(MainEvent::Pause)) {
                    resumed = false;
                }
                suspend(&mut rt);
            }
            PollEvent::Main(MainEvent::InputAvailable) => {
                if let Ok(mut events) = app.input_events_iter() {
                    while events.next(|e| input(&mut rt, e)) {}
                }
            }
            _ => {}
        });
        result?;
        if quit {
            suspend(&mut rt);
            return Ok(());
        }
        wait = None;
        let Some((egl, painter)) = &mut surface else {
            continue;
        };
        if !resumed {
            continue;
        }
        let start = Instant::now();
        let moving = rt.frame(start.duration_since(last).as_secs_f64());
        last = start;
        #[cfg(feature = "benchmark")]
        let update = start.elapsed();
        fill_masks(&mut rt.text.atlas, 4);
        unsafe { painter.draw(&egl.gl, &mut rt)? }
        #[cfg(feature = "benchmark")]
        if rt.state.test.is_some() {
            rt.state
                .samples
                .borrow_mut()
                .display_frame(start, update, start.elapsed());
        }
        egl.swap()?;
        wait = if moving {
            Some(Duration::ZERO)
        } else {
            rt.next_wake()
                .map(|delay| delay.saturating_sub(start.elapsed()))
        };
    }
}

#[cfg(feature = "benchmark")]
pub(crate) fn measure(cancel: &AtomicBool) -> Result<crate::metrics::Report, String> {
    let egl = unsafe { egl::Egl::new(None)? };
    let gl = &egl.gl;
    let mut painter = unsafe { draw::Painter::new(gl)? };
    let mut rt = runtime(State::new());
    let mut draw = |time: f32| -> Result<(), String> {
        crate::offscreen::check(cancel)?;
        rt.update(|s, tx| animate(s, tx, time));
        rt.frame(1. / 60.);
        fill_masks(&mut rt.text.atlas, 4);
        unsafe { painter.draw(gl, &mut rt) }
    };
    for _ in 0..8 {
        draw(0.)?
    }
    unsafe { gl.finish() };
    let mut samples = Samples::default();
    let start = Instant::now();
    let mut pending = None;
    while start.elapsed().as_secs_f32() < TEST_SECONDS {
        let now = Instant::now();
        draw(now.duration_since(start).as_secs_f32())?;
        samples.frame(now, Some(now.elapsed().as_secs_f64() * 1000.));
        // Keep at most two draws in flight and include the final drain in throughput.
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
    }
    unsafe {
        gl.finish();
        if let Some(last) = pending {
            gl.delete_sync(last)
        }
    }
    Ok(samples.finish(start.elapsed()))
}
