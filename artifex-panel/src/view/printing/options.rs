use super::*;

const SLIDERS: &str = "M3 6H7M11 6H21M3 17H14M18 17H21M9 4a2 2 0 1 0 0 4a2 2 0 1 0 0 -4M16 15a2 2 0 1 0 0 4a2 2 0 1 0 0 -4";
const CLOSE: &str = "M5 5L19 19M5 19L19 5";
const POWER: &str = "M12 2V11M6 5a9 9 0 1 0 12 0";

const GLIDE: Curve = Curve::tween(0.21, Easing::cubic(0.22, 0.85, 0.25, 1.));
const SNAP: Curve = Curve::tween(0.21, Easing::cubic(0.32, 1.66, 0.56, 1.));
const POP: Curve = Curve::tween(0.18, Easing::cubic(0.2, 1.54, 0.48, 1.));

fn toggle_panel(s: &mut State, tx: &mut Tx) {
    s.play(crate::sound::Sound::Tap);
    s.print_options = !s.print_options;
    s.standby_preview = None;
    tx.motion_curve(GLIDE);
}

pub(super) fn preview(s: &State, t: Theme, h: f32) -> El {
    let w = 456.;
    let open = s.print_options;
    let show_cam = s.camera.print_view && s.camera.connected && !open;
    let content = if open {
        col()
            .size(w, h)
            .gap(18.)
            .key("print-options")
            .child(mono("PRINT OPTIONS", 16., 700., t.oled_ink))
            .child(
                row()
                    .size(w, 106.)
                    .radius(14.)
                    .padding(17.)
                    .fill(c(t.oled_card))
                    .center_y()
                    .child(
                        col()
                            .gap(6.)
                            .child(label("Auto standby", 24., 750., t.oled_ink))
                            .child(mono("AFTER COOLDOWN", 15., 600., t.oled_dim)),
                    )
                    .child(spacer())
                    .child(rocker(s)),
            )
    } else if show_cam {
        super::super::camera::print_preview(s, t, w, h).key("print-camera")
    } else {
        preview_box(s, t, w, h)
            .key("print-preview")
            .role("button")
            .on_press(toggle_panel)
    };
    // Only the two views travel. Keep the corner hit target stationary.
    let glide =
        Transition::offset(0., if open { 28. } else { -20. }).combined(Transition::opacity());
    let icon_layer = |path, visible, angle| {
        icon(path, 34., 0xd0d2d7)
            .absolute(20., 20.)
            .rotate(if visible { 0. } else { angle })
            .rotate_motion(GLIDE)
            .opacity(if visible { 1. } else { 0. })
            .opacity_motion(GLIDE)
    };
    let turn = std::f32::consts::FRAC_PI_3;
    let button = el()
        .key("toggle-options")
        .role("button")
        .size(74., 74.)
        .absolute(0., h - 74.)
        .radius(13.)
        .fill(c(0x212327))
        .child(icon_layer(SLIDERS, !open, turn))
        .child(icon_layer(CLOSE, open, -turn))
        .child(
            el().absolute(57., 8.)
                .size(9., 9.)
                .radius(5.)
                .fill(c(ORANGE))
                .opacity(if s.auto_standby && !open { 1. } else { 0. })
                .opacity_motion(GLIDE),
        )
        .on_press(toggle_panel);
    let mut out = el().size(w, h)
        .child(
            content
                .absolute(0., 0.)
                .transition(glide)
                .transition_motion(GLIDE, GLIDE)
                .transition_opacity_motion(
                    Curve::tween(0.21, Easing::EASE),
                    Curve::tween(0.21, Easing::EASE),
                ),
        )
        .child(button);
    if s.camera.connected && !open {
        let cam_btn = el()
            .key("toggle-print-camera")
            .role("button")
            .size(74., 74.)
            .absolute(86., h - 74.)
            .radius(13.)
            .fill(c(if show_cam { 0x172722 } else { 0x212327 }))
            .border(1.5, c(if show_cam { GREEN } else { 0x212327 }))
            .child(
                icon(
                    super::super::camera::CAMERA_ICON,
                    32.,
                    if show_cam { GREEN } else { 0xd0d2d7 },
                )
                .absolute(21., 21.),
            )
            .child(
                el().absolute(57., 8.)
                    .size(9., 9.)
                    .radius(5.)
                    .fill(c(GREEN))
                    .opacity(if show_cam { 1. } else { 0. })
                    .opacity_motion(GLIDE),
            )
            .on_press(|s: &mut State, tx: &mut Tx| {
                s.play(crate::sound::Sound::Tap);
                s.camera.print_view = !s.camera.print_view;
                tx.motion_curve(GLIDE);
            });
        out = out.child(cam_btn);
    }
    out
}

fn rocker(s: &State) -> El {
    let on = s.standby_preview.unwrap_or(s.auto_standby);
    let half = |value| {
        let ink = if on != value {
            0xa5a9b0
        } else if value {
            WHITE
        } else {
            0x141518
        };
        row()
            .size(68., 62.)
            .center()
            .child(mono(if value { "ON" } else { "OFF" }, 18., 700., ink))
    };
    row()
        .key("standby-switch")
        .role("slider")
        .size(144., 70.)
        .padding(4.)
        .radius(12.)
        .fill(c(0x0b0c0e))
        .child(
            el().absolute(4., 4.)
                .size(68., 62.)
                .radius(9.)
                .fill(c(if on { ORANGE } else { 0xf3f2ed }))
                .offset(if on { 68. } else { 0. }, 0.)
                .offset_motion(SNAP),
        )
        .child(half(false))
        .child(half(true))
        .touch_drag_axis(true)
        .on_drag(|s: &mut State, d: &mut rune::Drag, tx| {
            if !s.print_options {
                return;
            }
            let on = d.x >= 72.;
            if d.phase == rune::Phase::Up {
                s.standby_preview = None;
                if !d.cancelled() {
                    if on {
                        if !s.auto_standby {
                            s.play_toggle(true);
                        }
                        s.auto_standby = true;
                    } else {
                        if s.auto_standby {
                            s.play_toggle(false);
                        }
                        s.cancel_standby();
                    }
                }
            } else {
                if s.standby_preview != Some(on) {
                    s.standby_preview = Some(on);
                    s.play(crate::sound::Sound::Tick);
                }
            }
            tx.animated();
            tx.motion_curve(GLIDE);
        })
}

pub(super) fn badge() -> El {
    row()
        .key("disarm-standby")
        .role("button")
        .size(382., 68.)
        .radius(12.)
        .center()
        .gap(14.)
        .fill(c(0x2a1b13))
        .child(icon(POWER, 26., ORANGE))
        .child(mono("Standby after cooldown", 18., 700., 0xff854e))
        // Keep the hairline crisp and let Rune scale the primitives in place.
        // Our GLES compositor only supports 1:1 offscreen layers.
        .child(el().size(1., 30.).screen_box(true).fill(c(0x794329)))
        .child(icon(CLOSE, 22., 0xff854e))
        .transition(Transition::scale_anchor(0.76, rune::Vec2::new(0.9, 0.5)).allow_small_scale())
        .transition_motion(POP, POP)
        .transition_opacity_motion(
            Curve::tween(0.18, Easing::EASE),
            Curve::tween(0.18, Easing::EASE),
        )
        .on_press(|s: &mut State, tx: &mut Tx| {
            s.play_toggle(false);
            s.cancel_standby();
            tx.motion_curve(GLIDE);
        })
}

pub(super) fn cooldown(s: &State, t: Theme) -> El {
    let title = match s.standby_seconds {
        None => "Cooling down".into(),
        Some(0) => "Entering standby…".into(),
        Some(sec) => format!("Standby in {sec}s"),
    };
    let top = oled(t, FULL_W, FULL_H - 184.)
        .gap(16.)
        .child(status_dot(GREEN, "PRINT COMPLETE", 16.))
        .child(
            row()
                .w_full()
                .grow(1.)
                .center_y()
                .gap(32.)
                .child(preview_box(s, t, 460., 460.))
                .child(
                    col()
                        .w(660.)
                        .gap(22.)
                        .child(mono("AUTO STANDBY", 17., 700., ORANGE))
                        .child(label(title, 48., 800., t.oled_ink))
                        .child(label(display_name(s), 25., 700., t.oled_dim).w_full().max_lines(1))
                        .child(oled_rule(t))
                        .child(
                            row()
                                .gap(12.)
                                .child(metric_col(
                                    192.,
                                    "LEFT NOZZLE",
                                    format!("{:.0}°", s.status.actual[0]),
                                    t.oled_dim,
                                    t.oled_ink,
                                ))
                                .child(metric_col(
                                    192.,
                                    "RIGHT NOZZLE",
                                    format!("{:.0}°", s.status.actual[1]),
                                    t.oled_dim,
                                    t.oled_ink,
                                ))
                                .child(metric_col(
                                    220.,
                                    "BED · HOTTEST",
                                    format!("{:.0}°", s.status.actual[2].max(s.status.outer_bed)),
                                    t.oled_dim,
                                    t.oled_ink,
                                )),
                        )
                        .child(label(
                            if s.standby_seconds.is_none() {
                                "Waiting for idle and all zones at 45 °C or below."
                            } else {
                                "Tap the screen to wake the printer from standby."
                            },
                            20.,
                            550.,
                            t.oled_dim,
                        )),
                ),
        );
    col().size(FULL_W, FULL_H).gap(16.).child(top).child(
        key_button(
            t,
            "cancel-standby",
            "Cancel standby",
            FULL_W,
            168.,
            KeyStyle::Orange,
            s.auto_standby,
            State::cancel_standby,
        )
        .on_pressing_change(|s: &mut State, down: bool, tx: &mut Tx| {
            // A finger already on Cancel wins over the countdown deadline.
            if down && s.auto_standby {
                s.cancel_standby();
                tx.instant();
            }
        }),
    )
}

pub(crate) fn sleeping(s: &State) -> El {
    let area = el().w_full().h_full().fill(c(0x000000));
    if s.status.phase == Phase::Standby && !s.status.busy {
        tap(
            area.center()
                .child(label("Tap to wake", 34., 700., 0x8e949c)),
            "wake-printer",
            |s| s.send(Command::Wake),
        )
    } else {
        area.center()
            .child(label("Waking printer…", 38., 750., WHITE))
    }
}
