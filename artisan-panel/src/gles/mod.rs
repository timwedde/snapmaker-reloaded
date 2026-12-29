//! Android host for the interactive panel.
mod draw;
mod egl;

use crate::{app::State, view};
use android_activity::{AndroidApp, InputStatus, MainEvent, PollEvent};
use glow::HasContext;
use rune::render::cpu_boot::{attach_text, fill_masks};
use std::time::{Duration, Instant};

use android_activity::input::{InputEvent, MotionAction};
use rune::{Runtime, TouchPhase};

#[link(name = "log")]
unsafe extern "C" {
    fn __android_log_write(
        priority: i32,
        tag: *const libc::c_char,
        msg: *const libc::c_char,
    ) -> i32;
}
pub(crate) fn log(msg: String) {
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
    let egl = unsafe { egl::Egl::new(window.ptr().as_ptr().cast())? };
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

fn run(app: &AndroidApp) -> Result<(), String> {
    app.set_window_flags(
        android_activity::WindowManagerFlags::KEEP_SCREEN_ON,
        android_activity::WindowManagerFlags::empty(),
    );
    let mut surface = None;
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
                rt.window_focus(false);
                surface = None;
            }
            PollEvent::Main(MainEvent::Destroy) => quit = true,
            PollEvent::Main(MainEvent::Resume { .. }) => resumed = true,
            PollEvent::Main(MainEvent::GainedFocus) => rt.window_focus(true),
            PollEvent::Main(MainEvent::Pause | MainEvent::LostFocus) => {
                if matches!(event, PollEvent::Main(MainEvent::Pause)) {
                    resumed = false;
                }
                rt.window_focus(false);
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
            rt.window_focus(false);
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
        fill_masks(&mut rt.text.atlas, 4);
        unsafe { painter.draw(&egl.gl, &mut rt)? }
        egl.swap()?;
        wait = if moving {
            Some(Duration::ZERO)
        } else {
            rt.next_wake()
                .map(|delay| delay.saturating_sub(start.elapsed()))
        };
    }
}
