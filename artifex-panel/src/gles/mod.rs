//! Android host for the interactive panel.
mod draw;
mod egl;
mod programs;

use crate::{app::State, view};
use android_activity::{AndroidApp, InputStatus, MainEvent, PollEvent};
use glow::HasContext;
use rune::render::cpu_boot::attach_text;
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
    rt.text.add_font_bytes(crate::app::MONO_BOLD);
    rt.text.set_families("Inter", "IBM Plex Mono");
    // Rune's native GPU backend owns its uploads. GLES needs the atlas bytes instead.
    let backing = rt.images.backing();
    rt.set_renderer_kind(rune::RendererKind::Gpu);
    // Resolve scroll clips in Rune so damage tracking and GLES share window coordinates.
    rt.set_spatial_nodes_enabled(false);
    rt.track_marks = true;
    rt.images.set_backing(backing);
    attach_text(&mut rt.text.atlas);
    rt
}

fn input(rt: &mut Runtime<State>, event: &InputEvent<'_>, sliding: bool) -> InputStatus {
    rt.state.idle_input();
    if let InputEvent::KeyEvent(key) = event
        && key.key_code() == android_activity::input::Keycode::Back
    {
        if key.action() == android_activity::input::KeyAction::Up {
            rt.update(|s, t| {
                t.instant();
                if s.print_options
                    || s.osk.is_some()
                    || s.modal.is_some()
                    || s.status.error.is_some()
                    || s.error.is_some()
                {
                    let open = s.print_options;
                    s.dismiss();
                    if open && !s.print_options {
                        t.animated();
                    }
                } else if s.calibration_page.is_some() {
                    s.calibration_page = None
                } else if s.status.phase == crate::machine::Phase::Idle && !s.status.busy {
                    if s.page == 0 && !s.dir.as_os_str().is_empty() {
                        let mut d = s.dir.clone();
                        d.pop();
                        s.browse(s.usb, d)
                    } else {
                        s.navigate(0, t)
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
    // Hit testing uses the resting layout, not the sliding texture.
    if sliding && matches!(phase, TouchPhase::Started) {
        return InputStatus::Handled;
    }
    for p in event.pointers() {
        if matches!(phase, TouchPhase::Moved | TouchPhase::Cancelled)
            || p.pointer_index() == event.pointer_index()
        {
            // Dismiss without swallowing the original control's press or hold.
            if matches!(phase, TouchPhase::Started)
                && let Some(toast) = &rt.state.toast
            {
                let (x, y, w, h) = toast.bounds(1280., 800.);
                if !(x..=x + w).contains(&p.x()) || !(y..=y + h).contains(&p.y()) {
                    rt.update(|s, tx| {
                        s.toast = None;
                        tx.instant();
                    });
                }
            }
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

fn frame(
    (egl, painter): &mut (egl::Egl, draw::Painter),
    rt: &mut Runtime<State>,
    last: &mut Instant,
    force_present: bool,
) -> Result<Option<Duration>, String> {
    let start = Instant::now();
    let mut moving = rt.frame_after_gap(start.duration_since(*last).as_secs_f64());
    if let Some(page) = rt.state.next_page.take()
        && !rt.state.status.busy
        && rt.state.status.phase == crate::machine::Phase::Idle
    {
        moving = painter.activate(rt, page);
    }
    *last = start;
    painter.text.fill_masks(&mut rt.text.atlas);
    if unsafe { painter.present(&egl.gl, rt, force_present)? } {
        egl.swap()?;
    }
    Ok(if moving || painter.animating() {
        Some(Duration::ZERO)
    } else {
        rt.next_wake()
            .map(|delay| delay.saturating_sub(start.elapsed()))
    })
}

fn can_warm(s: &State) -> bool {
    #[cfg(feature = "machine")]
    if s.status.update.is_some() {
        return false;
    }
    s.status.ready()
        && s.status.phase == crate::machine::Phase::Idle
        && s.standby_seconds.is_none()
        && s.calibration_page.is_none()
        && !s.batch_mode
        && s.hold.is_none()
        && s.osk.is_none()
        && s.modal.is_none()
        && !s.camera.full
        && s.error.is_none()
        && s.status.error.is_none()
}

#[cfg(feature = "machine")]
fn standby_light(app: &AndroidApp, blank: bool) -> bool {
    use jni::{JValue, JavaVM, jni_sig, jni_str, objects::JObject, refs::Global};
    // SAFETY: AndroidApp owns both references for the lifetime of this call.
    let vm = unsafe { JavaVM::from_raw(app.vm_as_ptr().cast()) };
    vm.attach_current_thread(|env| -> jni::errors::Result<bool> {
        let raw: jni::sys::jobject = app.activity_as_ptr().cast();
        let activity = unsafe { env.as_cast_raw::<Global<JObject>>(&raw)? };
        env.call_method(
            activity,
            jni_str!("setStandbyLight"),
            jni_sig!("(Z)Z"),
            &[JValue::Bool(blank)],
        )?
        .z()
    })
    .unwrap_or_else(|e| {
        log(format!("Standby light: {e}"));
        false
    })
}

#[cfg(feature = "machine")]
fn play_sound(app: &AndroidApp, sound: crate::sound::Sound, volume: f32) {
    use jni::{JValue, JavaVM, jni_sig, jni_str, objects::JObject, refs::Global};
    // SAFETY: AndroidApp owns both references for the lifetime of this call.
    let vm = unsafe { JavaVM::from_raw(app.vm_as_ptr().cast()) };
    if let Err(e) = vm.attach_current_thread(|env| -> jni::errors::Result<()> {
        let raw: jni::sys::jobject = app.activity_as_ptr().cast();
        let activity = unsafe { env.as_cast_raw::<Global<JObject>>(&raw)? };
        env.call_method(
            activity,
            jni_str!("playSound"),
            jni_sig!("(IF)V"),
            &[JValue::Int(i32::from(sound as u8)), JValue::Float(volume)],
        )?;
        Ok(())
    }) {
        log(format!("Play sound: {e}"));
    }
}

#[cfg(feature = "machine")]
fn advertise(app: &AndroidApp, name: &str) {
    use jni::{JValue, JavaVM, jni_sig, jni_str, objects::JObject, refs::Global};
    // SAFETY: AndroidApp owns both references for the lifetime of this call.
    let vm = unsafe { JavaVM::from_raw(app.vm_as_ptr().cast()) };
    if let Err(e) = vm.attach_current_thread(|env| -> jni::errors::Result<()> {
        let raw: jni::sys::jobject = app.activity_as_ptr().cast();
        let activity = unsafe { env.as_cast_raw::<Global<JObject>>(&raw)? };
        let name = env.new_string(name)?;
        let version = env.new_string(env!("CARGO_PKG_VERSION"))?;
        env.call_method(
            activity,
            jni_str!("advertise"),
            jni_sig!("(Ljava/lang/String;Ljava/lang/String;I)V"),
            &[
                JValue::Object(&name),
                JValue::Object(&version),
                JValue::Int(crate::remote::PORT.into()),
            ],
        )?;
        Ok(())
    }) {
        log(format!("Printer discovery: {e}"));
    }
}

fn run(app: &AndroidApp) -> Result<(), String> {
    #[cfg(feature = "machine")]
    crate::firmware::platform::init(app)?;
    app.set_window_flags(
        android_activity::WindowManagerFlags::KEEP_SCREEN_ON,
        android_activity::WindowManagerFlags::empty(),
    );
    let mut surface = None;
    let mut rt = {
        let waker = app.create_waker();
        runtime(State::with_wake(move || waker.wake()))
    };
    #[cfg(feature = "machine")]
    {
        rt.state.wifi.app = Some(app.clone());
        rt.state.camera.set_app(app.clone());
    }
    rt.poll = Some(State::poll);
    let mut focused = false;
    let mut touching = false;
    let mut warm_at = Instant::now() + Duration::from_secs(2);
    #[cfg(feature = "machine")]
    let mut blanked = false;
    #[cfg(feature = "machine")]
    let mut advertised = String::new();
    let mut resumed = false;
    let mut quit = false;
    let mut wait = None;
    let mut last = Instant::now();
    loop {
        let mut result = Ok(());
        let mut force_present = false;
        let mut redrawn = false;
        let mut timeout = false;
        app.poll_events(wait, |event| match event {
            PollEvent::Timeout => timeout = true,
            PollEvent::Main(MainEvent::InitWindow { .. }) => {
                warm_at = Instant::now() + Duration::from_secs(2);
                // Tear down the old default display before initializing it again.
                surface = None;
                rt.text.atlas.widen_dirty_rows();
                result = window(app).map(|w| surface = Some(w));
            }
            PollEvent::Main(MainEvent::RedrawNeeded { .. }) => {
                // NativeActivity expects the buffer before this callback returns.
                if let Some(surface) = &mut surface {
                    result = frame(surface, &mut rt, &mut last, true).map(|next| wait = next);
                    redrawn = true;
                }
            }
            PollEvent::Main(MainEvent::WindowResized { .. }) => force_present = true,
            PollEvent::Main(MainEvent::TerminateWindow { .. }) => {
                touching = false;
                focused = false;
                rt.state.cancel_jogs();
                rt.state.hold = None;
                rt.window_focus(false);
                surface = None;
            }
            PollEvent::Main(MainEvent::Destroy) => quit = true,
            PollEvent::Main(MainEvent::Resume { .. }) => {
                resumed = true;
                force_present = true;
            }
            PollEvent::Main(MainEvent::GainedFocus) => {
                focused = true;
                rt.window_focus(true);
            }
            PollEvent::Main(MainEvent::Pause | MainEvent::LostFocus) => {
                if matches!(event, PollEvent::Main(MainEvent::Pause)) {
                    resumed = false;
                }
                touching = false;
                focused = false;
                rt.state.cancel_jogs();
                rt.state.hold = None;
                rt.window_focus(false);
            }
            PollEvent::Main(MainEvent::InputAvailable) => {
                warm_at = Instant::now() + Duration::from_secs(1);
                redrawn = false;
                if let Ok(mut events) = app.input_events_iter() {
                    let sliding = surface.as_ref().is_some_and(|(_, p)| p.sliding());
                    while events.next(|e| {
                        if let InputEvent::MotionEvent(m) = e {
                            touching =
                                !matches!(m.action(), MotionAction::Up | MotionAction::Cancel);
                        }
                        input(&mut rt, e, sliding)
                    }) {}
                    #[cfg(feature = "machine")]
                    for (sound, volume) in rt.state.take_sounds() {
                        play_sound(app, sound, volume);
                    }
                }
            }
            _ => {}
        });
        result?;
        #[cfg(feature = "machine")]
        if blanked && (!resumed || !focused || quit) {
            standby_light(app, false);
            blanked = false;
        }
        if quit {
            rt.window_focus(false);
            return Ok(());
        }
        if let Some(surface) = &mut surface
            && resumed
        {
            if !redrawn {
                wait = frame(surface, &mut rt, &mut last, force_present)?;
            }
            #[cfg(feature = "machine")]
            {
                for (sound, volume) in rt.state.take_sounds() {
                    play_sound(app, sound, volume);
                }
                let name = rt.state.discovery_name();
                if name != advertised {
                    advertise(app, name);
                    name.clone_into(&mut advertised);
                }
                let dark = focused
                    && rt.state.status.connected
                    && rt.state.feedback_phase().is_none()
                    && rt.state.status.phase == crate::machine::Phase::Standby
                    && !rt.state.status.busy
                    && rt.state.status.error.is_none()
                    && rt.state.error.is_none();
                if dark != blanked {
                    if standby_light(app, dark) || dark {
                        // A failed blank leaves the visible tap-to-wake screen.
                        blanked = dark;
                    } else {
                        // Retry a failed restore even if the UI is otherwise idle.
                        wait = Some(wait.unwrap_or(Duration::MAX).min(Duration::from_secs(1)));
                    }
                }
            }
            if focused
                && !touching
                && can_warm(&rt.state)
                && !surface.1.animating()
                && wait.is_none_or(|delay| delay > Duration::from_millis(50))
                && let Some(page) = surface.1.cold_page()
            {
                if timeout && Instant::now() >= warm_at {
                    let start = Instant::now();
                    let pause = unsafe { surface.1.warm_turn(&surface.0.gl, &mut rt, page)? };
                    wait = wait.map(|delay| delay.saturating_sub(start.elapsed()));
                    warm_at = Instant::now() + pause;
                }
                let delay = warm_at.saturating_duration_since(Instant::now());
                wait = Some(wait.unwrap_or(delay).min(delay));
            }
        } else {
            wait = None;
        }
    }
}

#[cfg(feature = "machine")]
pub(crate) fn wifi_exchange(
    app: &AndroidApp,
    request: Option<crate::wifi::Request<'_>>,
) -> Result<Option<crate::wifi::Snapshot>, ()> {
    use jni::{
        JValue, JavaVM, jni_sig, jni_str,
        objects::{JObject, JString},
        refs::Global,
    };
    let json = request
        .map(|r| serde_json::to_string(&r))
        .transpose()
        .map_err(|_| ())?;
    // SAFETY: AndroidApp owns both references for the lifetime of this call.
    let vm = unsafe { JavaVM::from_raw(app.vm_as_ptr().cast()) };
    let reply = vm
        .attach_current_thread(|env| -> jni::errors::Result<Option<String>> {
            let raw: jni::sys::jobject = app.activity_as_ptr().cast();
            let activity = unsafe { env.as_cast_raw::<Global<JObject>>(&raw)? };
            let arg = match json {
                Some(data) => env.new_string(data)?,
                None => JString::null(),
            };
            let result = env
                .call_method(
                    activity,
                    jni_str!("wifi"),
                    jni_sig!("(Ljava/lang/String;)Ljava/lang/String;"),
                    &[JValue::Object(&arg)],
                )?
                .l()?;
            if result.is_null() {
                return Ok(None);
            }
            Ok(Some(env.cast_local::<JString>(result)?.try_to_string(env)?))
        })
        .map_err(|_| ())?;
    reply
        .map(|data| serde_json::from_str(&data))
        .transpose()
        .map_err(|_| ())
}

#[cfg(feature = "machine")]
pub(crate) fn camera_info(app: &AndroidApp) -> crate::camera::DeviceInfo {
    use jni::{
        JavaVM, jni_sig, jni_str,
        objects::{JObject, JString},
        refs::Global,
    };
    let vm = unsafe { JavaVM::from_raw(app.vm_as_ptr().cast()) };
    let json = vm
        .attach_current_thread(|env| -> jni::errors::Result<Option<String>> {
            let raw: jni::sys::jobject = app.activity_as_ptr().cast();
            let activity = unsafe { env.as_cast_raw::<Global<JObject>>(&raw)? };
            let res = env
                .call_method(
                    activity,
                    jni_str!("cameraInfo"),
                    jni_sig!("()Ljava/lang/String;"),
                    &[],
                )?
                .l()?;
            if res.is_null() {
                return Ok(None);
            }
            Ok(Some(env.cast_local::<JString>(res)?.try_to_string(env)?))
        })
        .ok()
        .flatten();
    json.and_then(|s| serde_json::from_str(&s).ok())
        .unwrap_or_default()
}

#[cfg(feature = "machine")]
pub(crate) fn camera_open(app: &AndroidApp) -> Option<(i32, Vec<u8>)> {
    use jni::{
        JavaVM, jni_sig, jni_str,
        objects::{JByteArray, JObject},
        refs::Global,
    };
    let vm = unsafe { JavaVM::from_raw(app.vm_as_ptr().cast()) };
    vm.attach_current_thread(|env| -> jni::errors::Result<Option<(i32, Vec<u8>)>> {
        let raw: jni::sys::jobject = app.activity_as_ptr().cast();
        let activity = unsafe { env.as_cast_raw::<Global<JObject>>(&raw)? };
        let fd = env
            .call_method(&activity, jni_str!("cameraOpen"), jni_sig!("()I"), &[])?
            .i()?;
        if fd < 0 {
            return Ok(None);
        }
        let desc_obj = env
            .call_method(
                &activity,
                jni_str!("cameraDescriptors"),
                jni_sig!("()[B"),
                &[],
            )?
            .l()?;
        if desc_obj.is_null() {
            return Ok(None);
        }
        let arr = env.cast_local::<JByteArray>(desc_obj)?;
        let bytes = env.convert_byte_array(arr)?;
        Ok(Some((fd, bytes)))
    })
    .ok()
    .flatten()
}

#[cfg(feature = "machine")]
pub(crate) fn camera_close(app: &AndroidApp) {
    use jni::{JavaVM, jni_sig, jni_str, objects::JObject, refs::Global};
    let vm = unsafe { JavaVM::from_raw(app.vm_as_ptr().cast()) };
    let _ = vm.attach_current_thread(|env| -> jni::errors::Result<()> {
        let raw: jni::sys::jobject = app.activity_as_ptr().cast();
        let activity = unsafe { env.as_cast_raw::<Global<JObject>>(&raw)? };
        env.call_method(activity, jni_str!("cameraClose"), jni_sig!("()V"), &[])?;
        Ok(())
    });
}

#[cfg(feature = "machine")]
pub(crate) fn decode_jpeg(
    app: &AndroidApp,
    jpeg: &[u8],
    src_w: i32,
    src_h: i32,
    max_dim: i32,
) -> Option<(u32, u32, Vec<u8>)> {
    use jni::{
        JValue, JavaVM, jni_sig, jni_str,
        objects::{JByteBuffer, JObject},
        refs::Global,
    };
    let vm = unsafe { JavaVM::from_raw(app.vm_as_ptr().cast()) };
    vm.attach_current_thread(|env| -> jni::errors::Result<Option<(u32, u32, Vec<u8>)>> {
        let raw: jni::sys::jobject = app.activity_as_ptr().cast();
        let activity = unsafe { env.as_cast_raw::<Global<JObject>>(&raw)? };
        let jarr = env.byte_array_from_slice(jpeg)?;
        let res = env
            .call_method(
                activity,
                jni_str!("decodeJpeg"),
                jni_sig!("([BIII)Ljava/nio/ByteBuffer;"),
                &[
                    JValue::Object(&jarr),
                    JValue::Int(src_w),
                    JValue::Int(src_h),
                    JValue::Int(max_dim),
                ],
            )?
            .l()?;
        if res.is_null() {
            return Ok(None);
        }
        let buf = env.cast_local::<JByteBuffer>(res)?;
        let ptr = env.get_direct_buffer_address(&buf)?;
        let cap = env.get_direct_buffer_capacity(&buf)?;
        if ptr.is_null() || cap < 8 {
            return Ok(None);
        }
        let slice = unsafe { std::slice::from_raw_parts(ptr, cap) };
        let w = u32::from_le_bytes([slice[0], slice[1], slice[2], slice[3]]);
        let h = u32::from_le_bytes([slice[4], slice[5], slice[6], slice[7]]);
        let byte_len = (w as usize).saturating_mul(h as usize).saturating_mul(4);
        if 8 + byte_len > cap {
            return Ok(None);
        }
        Ok(Some((w, h, slice[8..8 + byte_len].to_vec())))
    })
    .ok()
    .flatten()
}
